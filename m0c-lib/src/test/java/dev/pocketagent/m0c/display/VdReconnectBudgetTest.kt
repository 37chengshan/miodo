package dev.pocketagent.m0c.display

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AUTO-STALL, the other entry point on the same arming path: the settings page's "reconnect".
 *
 * `reconnect()` reaches the same `armAndPublish()` the task display does, so without this it inherits the same
 * two-minute wait. The report from the device was worse than slow: with wireless debugging **off** a press produced
 * no log at all and the state stayed "disconnected", because the arm spent its budget looking for a port that
 * cannot exist.
 *
 * The rule pinned here: with the switch off, the answer is [DebugDisconnectReason.DEBUGGING_DISABLED] immediately
 * and no arm is attempted — the owner needs "turn this on", not a scan.
 */
class VdReconnectBudgetTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("vd-reconnect").toFile()
    private val keyFile: File get() = File(tmp, "adbkey")

    private class Environment(
        private val enabled: Boolean,
        val watched: MutableList<String> = mutableListOf(),
    ) : PairingEnvironment {
        override fun watch(
            onDebuggingEnabled: () -> Unit,
            onWifiAvailable: () -> Unit,
            onDebuggingDisabled: () -> Unit,
            onWifiLost: () -> Unit,
        ): AutoCloseable = AutoCloseable {}

        override fun debuggingEnabled(): Boolean = enabled
    }

    private fun link(
        armed: MutableList<Boolean>,
        environment: PairingEnvironment,
        notices: MutableList<PairingNotice> = mutableListOf(),
    ) = PairingWirelessDebugging(
        pairingDir = { tmp.absolutePath },
        pairer = { _, _, _, _ -> error("pairing is not part of this test") },
        arm = { armed += true; true },
        startPairingService = {},
        stopPairingService = {},
        background = { block -> block() },
        pairingKeyFile = { keyFile },
        clearProof = {},
        notice = { notices += it },
        environment = { environment },
    )

    @Test
    fun reconnectingWithWirelessDebuggingOffAnswersAtOnceAndSaysSo() = runBlocking {
        keyFile.writeText("PRIVATE KEY")
        val armed = mutableListOf<Boolean>()
        val notices = mutableListOf<PairingNotice>()
        val subject = link(armed, Environment(enabled = false), notices)

        val startedAt = System.nanoTime()
        subject.reconnect()
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue("nothing may be armed while the switch is off", armed.isEmpty())
        assertEquals(
            "the state must name the switch, not a failed connection",
            DebugDisconnectReason.DEBUGGING_DISABLED,
            (subject.state.value as DebugConnectionState.Disconnected).reason,
        )
        assertTrue(
            "the owner must be told which switch to turn on",
            notices.any { it is PairingNotice.Failed && it.reason == PairingFailure.DEBUGGING_OFF },
        )
        assertTrue("the answer must be immediate, took ${elapsedMs}ms", elapsedMs < 1_000)
    }

    @Test
    fun reconnectingWithTheSwitchOnStillArms() = runBlocking {
        // The gate must not break the working case: the switch is on, so the same call reaches the arm.
        keyFile.writeText("PRIVATE KEY")
        val armed = mutableListOf<Boolean>()
        val subject = link(armed, Environment(enabled = true))
        subject.reconnect()
        assertEquals(1, armed.size)
        assertTrue(subject.state.value is DebugConnectionState.Ready)
    }

    @Test
    fun withoutAKeyReconnectReportsUnpairedAndArmsNothing() = runBlocking {
        val armed = mutableListOf<Boolean>()
        val subject = link(armed, Environment(enabled = true))
        subject.reconnect()
        assertTrue(armed.isEmpty())
        assertTrue(subject.state.value is DebugConnectionState.Unpaired)
    }
}
