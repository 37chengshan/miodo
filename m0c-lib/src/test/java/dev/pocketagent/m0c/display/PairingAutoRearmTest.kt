package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.Pairing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * VD-AUTO-REARM: the pairing page says "turn wireless debugging on and it connects by itself".
 *
 * Before this, nothing listened: the only triggers were start-up and a task actually building a screen, so that
 * sentence was a promise with no mechanism behind it.
 *
 * The environment is injected, so every trigger is a plain call here — no system service, no network, no
 * thread timing. What is pinned is the decision, not Android's delivery of the event.
 */
class PairingAutoRearmTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("vd-rearm").toFile()
    private val keyFile get() = File(tmp, "pair-key.pem")

    /** Collects the callbacks so a test can fire them exactly as Android would. */
    private class FakeEnvironment : PairingEnvironment {
        var onEnabled: (() -> Unit)? = null
        var onWifi: (() -> Unit)? = null
        var onDisabled: (() -> Unit)? = null
        var onLost: (() -> Unit)? = null
        var closed = 0
        var watches = 0

        override fun watch(
            onDebuggingEnabled: () -> Unit,
            onWifiAvailable: () -> Unit,
            onDebuggingDisabled: () -> Unit,
            onWifiLost: () -> Unit,
        ): AutoCloseable {
            watches++
            onEnabled = onDebuggingEnabled
            onWifi = onWifiAvailable
            onDisabled = onDebuggingDisabled
            onLost = onWifiLost
            return AutoCloseable { closed++ }
        }
    }

    private class Harness(
        val subject: PairingWirelessDebugging,
        val env: FakeEnvironment,
        val armCalls: AtomicInteger,
        val lostCalls: AtomicInteger = AtomicInteger(),
    )

    private fun harness(
        keyOnDisk: Boolean,
        armSucceeds: Boolean = true,
        armDelays: Long = 0,
    ): Harness {
        if (keyOnDisk) keyFile.writeText("PRIVATE KEY")
        val env = FakeEnvironment()
        val armCalls = AtomicInteger(0)
        val lostCalls = AtomicInteger(0)
        val subject = PairingWirelessDebugging(
            pairingDir = { tmp.absolutePath },
            pairer = { _, _, _, _ -> Pairing.Result(true, "ok") },
            arm = {
                armCalls.incrementAndGet()
                if (armDelays > 0) Thread.sleep(armDelays)
                armSucceeds
            },
            startPairingService = {},
            stopPairingService = {},
            // Synchronous so "did it arm" is answered when the call returns.
            background = { block -> block() },
            pairingKeyFile = { keyFile },
            clearProof = {},
            onTransportLost = { lostCalls.incrementAndGet() },
            environment = { env },
        )
        return Harness(subject, env, armCalls, lostCalls)
    }

    @Test
    fun watchingIsIdempotentAndReleasingClosesTheWatcher() {
        val h = harness(keyOnDisk = true)
        h.subject.startAutoRearm()
        h.subject.startAutoRearm()
        assertEquals("a second start must not register a second watcher", 1, h.env.watches)

        h.subject.stopAutoRearm()
        assertEquals("releasing must close it exactly once", 1, h.env.closed)
        h.subject.stopAutoRearm()
        assertEquals("a second release must not close it again", 1, h.env.closed)
    }

    @Test
    fun switchingWirelessDebuggingOnArmsOnce() {
        // The 0 -> 1 transition the owner performs in settings.
        val h = harness(keyOnDisk = true)
        h.subject.startAutoRearm()
        h.subject.onDisconnected(DebugDisconnectReason.LINK_FAILED)

        h.env.onEnabled!!.invoke()

        assertEquals("one switch-on, one arm", 1, h.armCalls.get())
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)
    }

    @Test
    fun aBurstOfTriggersStillArmsOnce() {
        // The two signals fire within the same second after a toggle, and a chatty network stack can repeat
        // onAvailable. Single-flight must hold: two concurrent arms would build two shells.
        val h = harness(keyOnDisk = true, armDelays = 120)
        h.subject.startAutoRearm()
        h.subject.onDisconnected(DebugDisconnectReason.LINK_FAILED)

        val a = Thread { h.env.onEnabled!!.invoke() }
        val b = Thread { h.env.onWifi!!.invoke() }
        a.start(); b.start(); a.join(); b.join()

        assertEquals("concurrent triggers must not arm twice", 1, h.armCalls.get())
    }

    @Test
    fun theDecisionItselfRequiresAKeyAndADownLink() {
        // The case that makes the key check load-bearing: a link that looks down (it was connected, then dropped)
        // while the key has gone. Without the key test this would answer "yes" and start building a shell the
        // phone has no credential for.
        val h = harness(keyOnDisk = true)
        h.subject.armAndPublish()
        h.subject.onDisconnected(DebugDisconnectReason.LINK_FAILED)
        assertTrue("precondition: paired and down", h.subject.canAutoRearm())
        keyFile.delete()
        assertFalse("a key that is gone must veto auto re-arm even though the state still looks down", h.subject.canAutoRearm())

        val unpaired = harness(keyOnDisk = false)
        assertFalse("no key must mean no auto re-arm", unpaired.subject.canAutoRearm())

        val connected = harness(keyOnDisk = true)
        connected.subject.armAndPublish()
        assertTrue(connected.subject.state.value is DebugConnectionState.Ready)
        assertFalse("a link that is up has nothing to re-arm", connected.subject.canAutoRearm())

        val down = harness(keyOnDisk = true)
        down.subject.onDisconnected(DebugDisconnectReason.LINK_FAILED)
        assertTrue("a paired, down link is exactly when auto re-arm applies", down.subject.canAutoRearm())
    }

    @Test
    fun noKeyMeansNoArm() {
        // Unpaired: switching wireless debugging on must not start building shells that can only be refused.
        val h = harness(keyOnDisk = false)
        h.subject.startAutoRearm()
        h.env.onEnabled!!.invoke()
        h.env.onWifi!!.invoke()
        assertEquals(0, h.armCalls.get())
    }

    @Test
    fun aLinkThatIsAlreadyUpIsNotReplaced() {
        // The owner toggles something while connected: the working shell must survive.
        val h = harness(keyOnDisk = true)
        h.subject.startAutoRearm()
        h.subject.armAndPublish()
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)
        val before = h.armCalls.get()

        h.env.onWifi!!.invoke()

        assertEquals("a Ready link must not be re-armed", before, h.armCalls.get())
    }

    @Test
    fun turningWirelessDebuggingOffSaysExactlyThat() {
        // Not LINK_FAILED: the owner did this on purpose and the sentence must match the cause.
        val h = harness(keyOnDisk = true)
        h.subject.startAutoRearm()
        h.subject.armAndPublish()
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)

        h.env.onDisabled!!.invoke()

        assertEquals(
            DebugDisconnectReason.DEBUGGING_DISABLED,
            (h.subject.state.value as DebugConnectionState.Disconnected).reason,
        )
    }

    @Test
    fun turningItOffDoesNotTouchAnUnpairedPhone() {
        val h = harness(keyOnDisk = false)
        h.subject.startAutoRearm()
        h.env.onDisabled!!.invoke()
        assertEquals("an unpaired phone has nothing to disconnect", DebugConnectionState.Unpaired, h.subject.state.value)
    }

    @Test
    fun theAutomaticRetryStopsAsSoonAsTheLinkComesUp() {
        // Bounded: 3 attempts, and a successful first one must not be followed by two more.
        val h = harness(keyOnDisk = true, armSucceeds = true)
        h.subject.startAutoRearm()
        h.subject.onDisconnected(DebugDisconnectReason.LINK_FAILED)

        h.env.onEnabled!!.invoke()

        assertEquals("a successful arm must end the retry", 1, h.armCalls.get())
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)
    }

    @Test
    fun aFailedArmDoesNotLeaveTheLinkClaimingToBeUp() {
        val h = harness(keyOnDisk = true, armSucceeds = false)
        h.subject.startAutoRearm()
        h.subject.onDisconnected(DebugDisconnectReason.LINK_FAILED)

        h.env.onWifi!!.invoke()

        assertTrue(h.subject.state.value !is DebugConnectionState.Ready)
        assertFalse("an automatic attempt must actually run", h.armCalls.get() == 0)
    }

    @Test
    fun aShellBuiltElsewhereMakesTheStateConnected() {
        // 5560, 11-24: the arm at start succeeded and the home page said "disconnected" over it.
        val h = harness(keyOnDisk = true)
        assertTrue(h.subject.state.value is DebugConnectionState.Disconnected)
        h.subject.onShellInstalled()
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)
        assertEquals("nothing is armed twice", 0, h.armCalls.get())
    }

    @Test
    fun aShellThatFinishesAfterForgetDoesNotBringThePairingBack() {
        val h = harness(keyOnDisk = false)
        h.subject.onShellInstalled()
        assertEquals(DebugConnectionState.Unpaired, h.subject.state.value)
    }

    @Test
    fun aShellBuiltElsewhereDoesNotEndAPairingInProgress() {
        val h = harness(keyOnDisk = true)
        h.subject.beginPairing()
        h.subject.onShellInstalled()
        assertEquals(DebugConnectionState.Pairing, h.subject.state.value)
    }

    @Test
    fun aConnectionThatIsUpKeepsItsIdentity() {
        val h = harness(keyOnDisk = true)
        h.subject.onShellInstalled()
        val before = h.subject.state.value
        h.subject.onShellInstalled()
        assertEquals(before, h.subject.state.value)
    }

    @Test
    fun switchingWirelessDebuggingOffDropsTheDeadShellButKeepsTheKey() {
        val h = harness(keyOnDisk = true)
        h.subject.startAutoRearm()
        h.subject.armAndPublish()
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)

        h.env.onDisabled!!.invoke()

        assertEquals("the old shell must be cleared exactly once", 1, h.lostCalls.get())
        assertEquals(
            "the owner's switch is the reason, not a generic link failure",
            DebugDisconnectReason.DEBUGGING_DISABLED,
            (h.subject.state.value as DebugConnectionState.Disconnected).reason,
        )
        assertTrue("the pairing credential survives a switch-off", keyFile.exists())
    }

    @Test
    fun losingWifiClearsOnlyAReadyLinkAndKeepsThePairing() {
        val h = harness(keyOnDisk = true)
        h.subject.startAutoRearm()
        h.subject.armAndPublish()
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)

        h.env.onLost!!.invoke()

        assertEquals("a lost network drops the ready shell once", 1, h.lostCalls.get())
        assertEquals(
            DebugDisconnectReason.LINK_FAILED,
            (h.subject.state.value as DebugConnectionState.Disconnected).reason,
        )
        assertTrue("the key remains for the next network", keyFile.exists())

        // A second loss while already down must not clear/aggregate into a second shell decision.
        h.env.onLost!!.invoke()
        assertEquals(1, h.lostCalls.get())
    }

    @Test
    fun anUnpairedPhoneLosingWifiOrSwitchingOffHasNothingToClear() {
        val h = harness(keyOnDisk = false)
        h.subject.startAutoRearm()
        h.env.onLost!!.invoke()
        h.env.onDisabled!!.invoke()
        assertEquals(0, h.lostCalls.get())
        assertEquals(DebugConnectionState.Unpaired, h.subject.state.value)
    }
}
