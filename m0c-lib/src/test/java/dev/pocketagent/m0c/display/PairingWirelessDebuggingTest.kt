package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.Pairing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * VD-PROD-B: the wireless-debugging link's state machine.
 *
 * Everything here runs on a JVM with an injected "background" runner that executes inline, so the
 * transitions are deterministic and the pairing code can be inspected after use. That is the point: the
 * code must be gone, the key must be what survives, and a failed attempt must not be indistinguishable
 * from a successful one.
 */
class PairingWirelessDebuggingTest {

    private val tmp: File = kotlin.io.path.createTempDirectory("vd-pairing").toFile()
    private val keyFile: File get() = File(tmp, "pair-key.pem")

    private fun paired(onDisk: Boolean = true): Unit {
        if (onDisk) keyFile.writeText("PRIVATE KEY")
    }

    private class Harness(
        val subject: PairingWirelessDebugging,
        val notices: MutableList<PairingNotice>,
        val armed: MutableList<Boolean>,
        val proofCleared: MutableList<Int>,
    )

    private fun harness(
        pairResult: (String) -> Pairing.Result = { Pairing.Result(true, "ok") },
        armResult: Boolean = true,
        keyOnDisk: Boolean = false,
    ): Harness {
        if (keyOnDisk) keyFile.writeText("PRIVATE KEY")
        val notices = mutableListOf<PairingNotice>()
        val armed = mutableListOf<Boolean>()
        val proofCleared = mutableListOf<Int>()
        var armCalls = 0
        val subject = PairingWirelessDebugging(
            pairingDir = { tmp.absolutePath },
            pairer = { _, _, code, _ -> pairResult(code) },
            arm = { armCalls++; armResult.also { armed += it } },
            startPairingService = {},
            stopPairingService = {},
            notice = { notices += it },
            // Inline: a test that waits for a thread is a flaky test.
            background = { block -> block() },
            pairingKeyFile = { keyFile },
            clearProof = { proofCleared += 1 },
        )
        return Harness(subject, notices, armed, proofCleared)
    }

    @Test
    fun noKeyOnDiskIsUnpaired() {
        assertEquals(DebugConnectionState.Unpaired, harness().subject.state.value)
    }

    @Test
    fun aKeyOnDiskMeansPairedEvenWithTheLinkDown() {
        // The property that a memory-only pin could not keep: reinstall and reboot both start here.
        val state = harness(keyOnDisk = true).subject.state.value
        assertTrue("a stored key must not read as Unpaired: $state", state !is DebugConnectionState.Unpaired)
    }

    @Test
    fun beginPairingAsksTheServiceAndSaysPairing() {
        val h = harness()
        h.subject.beginPairing()
        assertEquals(DebugConnectionState.Pairing, h.subject.state.value)
    }

    @Test
    fun aSuccessfulPairingArmsAndBecomesReady() {
        val h = harness(pairResult = { Pairing.Result(true, "ok") })
        h.subject.beginPairing()
        h.subject.onPairingPortFound(37000)
        h.subject.submitCode(37000, "123456".toCharArray())

        assertTrue("the shell must be established right after pairing", h.armed == listOf(true))
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)
        assertEquals(PairingNotice.Paired, h.notices.first { it is PairingNotice.Paired })
    }

    @Test
    fun theCodeIsDroppedAfterOneUse() {
        // The spec's hard rule: the code lives only as long as the attempt.
        var seen: String? = null
        val h = harness(pairResult = { code -> seen = code; Pairing.Result(true, "ok") })
        val code = "123456".toCharArray()
        h.subject.beginPairing()
        h.subject.onPairingPortFound(37000)
        h.subject.submitCode(37000, code)

        assertEquals("123456", seen)
        assertTrue("the code must be zeroed after use", code.all { it == '\u0000' })
    }

    @Test
    fun theCodeNeverReachesTheNotices() {
        // A notice ends up in a notification; the code must not.
        val h = harness(pairResult = { Pairing.Result(true, "ok") })
        h.subject.beginPairing()
        h.subject.onPairingPortFound(37000)
        h.subject.submitCode(37000, "123456".toCharArray())

        val rendered = h.notices.joinToString(" ")
        assertFalse("a notice carried the code: $rendered", rendered.contains("123456"))
    }

    @Test
    fun aWrongCodeIsItsOwnFailure() {
        val h = harness(pairResult = { Pairing.Result(false, "Spake failed: auth") })
        h.subject.beginPairing()
        h.subject.onPairingPortFound(37000)
        h.subject.submitCode(37000, "000000".toCharArray())

        assertEquals(
            PairingNotice.Failed(PairingFailure.WRONG_CODE),
            h.notices.last { it is PairingNotice.Failed },
        )
        assertTrue("a wrong code must not leave Ready", h.subject.state.value !is DebugConnectionState.Ready)
    }

    @Test
    fun anUnreachablePortIsItsOwnFailure() {
        val h = harness(pairResult = { Pairing.Result(false, "ConnectException: refused") })
        h.subject.beginPairing()
        h.subject.onPairingPortFound(37000)
        h.subject.submitCode(37000, "123456".toCharArray())

        assertEquals(
            PairingNotice.Failed(PairingFailure.NO_PORT),
            h.notices.last { it is PairingNotice.Failed },
        )
    }

    @Test
    fun noPortAtAllIsItsOwnFailure() {
        // mDNS never found the pairing service, and the owner typed the code anyway.
        val h = harness()
        h.subject.beginPairing()
        h.subject.submitCode(-1, "123456".toCharArray())

        assertEquals(PairingNotice.Failed(PairingFailure.NO_PORT), h.notices.last())
    }

    @Test
    fun cancelReturnsToUnpairedWhenThereWasNoKey() {
        val h = harness()
        h.subject.beginPairing()
        h.subject.cancelPairing()
        assertEquals(DebugConnectionState.Unpaired, h.subject.state.value)
        assertEquals(PairingNotice.Cancelled, h.notices.last())
    }

    @Test
    fun reconnectWithoutAKeyStaysUnpaired() {
        val h = harness()
        var completed = false
        val job = Thread { runCatching { kotlinx.coroutines.runBlocking { h.subject.reconnect() } }.also { completed = true } }
        job.start(); job.join(2000)
        assertTrue(completed)
        assertEquals(DebugConnectionState.Unpaired, h.subject.state.value)
        assertTrue("nothing to arm: no key", h.armed.isEmpty())
    }

    @Test
    fun reconnectWithAKeyArmsAndBecomesReady() {
        val h = harness(keyOnDisk = true, armResult = true)
        val job = Thread { kotlinx.coroutines.runBlocking { h.subject.reconnect() } }
        job.start(); job.join(2000)
        assertEquals(listOf(true), h.armed)
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)
    }

    @Test
    fun reconnectThatCannotArmIsDisconnectedNotReady() {
        val h = harness(keyOnDisk = true, armResult = false)
        val job = Thread { kotlinx.coroutines.runBlocking { h.subject.reconnect() } }
        job.start(); job.join(2000)
        assertTrue(h.subject.state.value is DebugConnectionState.Disconnected)
    }

    @Test
    fun forgetDeletesBothFilesAndSaysUnpaired() {
        paired()
        File(tmp, "pair-cert.pem").writeText("CERT")
        val h = harness(keyOnDisk = true)
        val job = Thread { kotlinx.coroutines.runBlocking { h.subject.forget() } }
        job.start(); job.join(2000)

        assertEquals(DebugConnectionState.Unpaired, h.subject.state.value)
        assertFalse("the key must be deleted, not just forgotten", keyFile.exists())
        assertFalse(File(tmp, "pair-cert.pem").exists())
    }

    @Test
    fun forgetClearsTheCertificateProof() {
        // Forget is the owner saying "this phone is no longer trusted"; the in-memory proof must go with it,
        // or the next process would still accept the certificate the owner just disowned.
        paired()
        val h = harness(keyOnDisk = true)

        val job = Thread { kotlinx.coroutines.runBlocking { h.subject.forget() } }
        job.start(); job.join(2000)

        assertEquals("forget must drop the proof too", listOf(1), h.proofCleared)
    }

    @Test
    fun aRevokedAuthorizationIsItsOwnState() {
        val h = harness(keyOnDisk = true)
        h.subject.onAuthorizationRevoked()
        assertEquals(DebugConnectionState.AuthorizationRevoked, h.subject.state.value)
        // Still not Unpaired: the key is there, the system just stopped trusting it.
        assertTrue(h.subject.hasPairingKey())
    }

    @Test
    fun aDroppedLinkOnlyMovesAReadyLink() {
        val h = harness(keyOnDisk = true, armResult = true)
        val job = Thread { kotlinx.coroutines.runBlocking { h.subject.reconnect() } }
        job.start(); job.join(2000)
        assertTrue(h.subject.state.value is DebugConnectionState.Ready)

        h.subject.onDisconnected(DebugDisconnectReason.DEBUGGING_DISABLED)
        assertTrue(h.subject.state.value is DebugConnectionState.Disconnected)
    }
}
