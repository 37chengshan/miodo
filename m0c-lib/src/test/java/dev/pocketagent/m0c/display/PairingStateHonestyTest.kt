package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.Pairing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * VD-PROD-B-FIX2: what the owner is told after a pairing that worked.
 *
 * The device run showed "超时：配对码只有两分钟" right after a *successful* pairing. Nothing had timed out —
 * the arm that follows a pairing failed, and every failure was being labelled `CONNECTION_TIMEOUT`. A wrong
 * reason is worse than no reason: it sends the owner to regenerate a code that was never the problem.
 */
class PairingStateHonestyTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("vd-honest").toFile()
    private val keyFile get() = File(tmp, "pair-key.pem")

    private fun link(armResult: Boolean, keyOnDisk: Boolean = false): PairingWirelessDebugging {
        if (keyOnDisk) keyFile.writeText("PRIVATE KEY")
        return PairingWirelessDebugging(
            pairingDir = { tmp.absolutePath },
            pairer = { _, _, _, _ -> Pairing.Result(true, "ok") },
            arm = { armResult },
            startPairingService = {},
            stopPairingService = {},
            background = { block -> block() },
            pairingKeyFile = { keyFile },
            clearProof = {},
        )
    }

    @Test
    fun aSuccessfulPairingWhoseArmFailsIsNotATimeout() {
        // The device symptom: paired, then "the code expired". The code did not expire.
        val subject = link(armResult = false, keyOnDisk = true)
        subject.armAndPublish()

        val state = subject.state.value
        assertTrue("a failed arm must still be a disconnect: $state", state is DebugConnectionState.Disconnected)
        assertEquals(
            "a failed arm is not an expired code",
            DebugDisconnectReason.LINK_FAILED,
            (state as DebugConnectionState.Disconnected).reason,
        )
    }

    @Test
    fun aPairedLinkThatIsNotUpDoesNotClaimATimeout() {
        // Start-up with a key on disk: paired, link not established yet. Nothing expired.
        val state = link(armResult = false, keyOnDisk = true).state.value
        assertEquals(
            DebugDisconnectReason.LINK_FAILED,
            (state as DebugConnectionState.Disconnected).reason,
        )
    }

    @Test
    fun aFailedAttemptDoesNotDisconnectAnExistingPairing() {
        // The owner mistypes a code on a phone that was already paired: the pairing stands, the link is unmoved.
        keyFile.writeText("PRIVATE KEY")
        var armCalls = 0
        val subject = PairingWirelessDebugging(
            pairingDir = { tmp.absolutePath },
            pairer = { _, _, _, _ -> Pairing.Result(false, "auth failed") },
            arm = { armCalls++; true },
            startPairingService = {},
            stopPairingService = {},
            background = { block -> block() },
            pairingKeyFile = { keyFile },
            clearProof = {},
        )
        subject.finishPairing(37000, Pairing.Result(false, "auth failed"))

        assertTrue("the key must survive", subject.hasPairingKey())
        assertEquals("a failed attempt must not arm anything", 0, armCalls)
        assertTrue(subject.state.value is DebugConnectionState.Disconnected)
    }

    @Test
    fun aTerminalPairingNeverReportsTheExpiryReason() {
        // The three terminal outcomes, none of which is "the code expired".
        listOf(
            Pairing.Result(true, "ok") to DebugDisconnectReason.LINK_FAILED,
            Pairing.Result(false, "auth") to DebugDisconnectReason.LINK_FAILED,
            Pairing.Result(false, "ConnectException: refused") to DebugDisconnectReason.LINK_FAILED,
        ).forEach { (result, expected) ->
            keyFile.writeText("PRIVATE KEY")
            val subject = link(armResult = false, keyOnDisk = true)
            subject.finishPairing(37000, result)
            val state = subject.state.value
            if (state is DebugConnectionState.Disconnected) {
                assertEquals("$result produced the wrong reason", expected, state.reason)
            }
        }
    }

    @Test
    fun aDroppedLinkStillMovesAReadyLink() {
        // The UI's reconnect row hangs off this; it must keep working.
        val subject = link(armResult = true, keyOnDisk = true)
        subject.armAndPublish()
        assertTrue(subject.state.value is DebugConnectionState.Ready)

        subject.onDisconnected(DebugDisconnectReason.DEBUGGING_DISABLED)

        assertEquals(
            DebugDisconnectReason.DEBUGGING_DISABLED,
            (subject.state.value as DebugConnectionState.Disconnected).reason,
        )
    }

    @Test
    fun aDroppedLinkDoesNotFabricateAStateWhenNeverUp() {
        val subject = link(armResult = false, keyOnDisk = true)
        val before = subject.state.value
        subject.onDisconnected(DebugDisconnectReason.NETWORK_LOST)
        assertEquals("a link that was never up must not claim it just dropped", before, subject.state.value)
        assertFalse(before !is DebugConnectionState.Disconnected)
    }
}
