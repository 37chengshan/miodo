package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.LocalAdbEndpoints
import dev.pocketagent.m0c.display.PeerCertificate
import dev.pocketagent.m0c.display.ShellProof
import dev.pocketagent.m0c.display.ShellProofChannel
import dev.pocketagent.m0c.display.ShellProofGate
import dev.pocketagent.m0c.display.ShellTrustManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator

/**
 * VD-PROD trust model: a certificate cannot say which process is behind a loopback socket, so the
 * shell proves it instead.
 *
 * The cases here are the spec's, one test each: the same leaf passes without a round trip; a new leaf
 * must prove itself on its own connection; a timeout, a wrong nonce and a replay are all refusals; and
 * a connection that never presents a certificate is refused before anything else happens.
 *
 * The proof is a broadcast only `android.permission.DUMP` can send, so "the peer can run a shell
 * command of ours" is what these fakes stand in for: a fake that answers is a peer that could reach
 * the receiver, and a fake that does not is the stranger on the port.
 */
class ShellProofTest {

    @After
    fun cleanup() {
        LocalAdbEndpoints.forget()
        ShellProofChannel.shared.clear()
    }

    private fun leaf(): String {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        return PeerCertificate.sha256(TestCertificates.selfSigned(keys, "CN=local-adbd").encoded)
    }

    private fun gate(channel: ShellProofChannel, receiver: String = "dev.pocketagent.appui.proto/dev.pocketagent.m0c.ShellProofReceiver") =
        ShellProofGate(receiver, channel)

    /** A channel whose clock a test moves, so "expired" is a fact rather than a sleep. */
    private class Clock(private val step: Long = 10L) {
        var now = 1_000L
        fun channel() = ShellProofChannel(
            clock = { now },
            pause = { now += step },
        )
    }

    @Test
    fun anAlreadyProvenLeafIsAcceptedWithoutAnotherRoundTrip() {
        val leaf = leaf()
        LocalAdbEndpoints.markProven(leaf)
        var commands = 0
        gate(Clock().channel()).verify(leaf) { commands++; "" }
        assertEquals("a proven peer must not be asked to prove itself again", 0, commands)
    }

    @Test
    fun aNewLeafProvesItselfOnThisConnectionAndThenCounts() {
        val channel = Clock().channel()
        val leaf = leaf()
        val sent = mutableListOf<String>()
        gate(channel).verify(leaf) { command ->
            sent += command
            // The peer runs our command, so the receiver sees the nonce the command carried.
            channel.accept(command.substringAfter("--es n ").trim())
            ""
        }
        assertEquals(1, sent.size)
        val command = sent.single()
        assertTrue("the proof must be our broadcast", command.startsWith("am broadcast -a ${ShellProof.ACTION}"))
        assertTrue("it must name our receiver", command.contains("dev.pocketagent.m0c.ShellProofReceiver"))
        assertTrue("and it must carry a nonce", command.contains("--es n "))
        assertTrue("a proven leaf is remembered for the process", LocalAdbEndpoints.isProven(leaf))
        assertEquals(1, LocalAdbEndpoints.provenCount)
    }

    @Test
    fun aPeerThatNeverAnswersIsRefused() {
        try {
            gate(Clock().channel()).verify(leaf()) { "" }
            fail("a peer that cannot deliver the broadcast is not this phone's adbd")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("did not prove"))
        }
    }

    @Test
    fun aBroadcastThatFailsToRunIsRefusedNotFatalToTheCaller() {
        try {
            // The shell command itself threw: no nonce can come back, so the verdict is still "unproven".
            gate(Clock().channel()).verify(leaf()) { throw IllegalStateException("shell closed") }
            fail("a failed proof command must not count as a proof")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("did not prove"))
        }
    }

    @Test
    fun aWrongNonceNeverBecomesAProof() {
        val channel = Clock().channel()
        try {
            gate(channel).verify(leaf()) {
                // Somebody guessed: a well-formed, unrelated value arrives at the receiver.
                channel.accept("deadbeef".repeat(4))
                ""
            }
            fail("a nonce we never minted proves nothing")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("did not prove"))
        }
    }

    @Test
    fun aNonceWorksOnceAndAReplayIsAStranger() {
        val channel = Clock().channel()
        val nonce = channel.issue()
        assertTrue("the first use is the proof", channel.accept(nonce))
        // A replay *before* the waiting connection consumes it: this is the case a shared value would
        // pass, so it has to be refused while the receipt is still outstanding.
        assertFalse("a second delivery of the same nonce is not a second proof", channel.accept(nonce))
        assertTrue("the original receipt is still the one proof", channel.await(nonce, timeoutMs = 0))
        assertFalse("and there is nothing left for a later connection", channel.await(nonce, timeoutMs = 0))
    }

    @Test
    fun anotherConnectionsReceiptDoesNotVerifyThisOne() {
        val channel = Clock().channel()
        val proofForSomeoneElse = channel.issue()
        val mine = channel.issue()
        assertTrue(channel.accept(proofForSomeoneElse))
        // Both are outstanding; the completed one must not stand in for the connection still waiting.
        assertFalse("a receipt belongs to the nonce it carries", channel.await(mine, timeoutMs = 0))
        assertTrue("and the other connection keeps its own", channel.await(proofForSomeoneElse, timeoutMs = 0))
    }

    @Test
    fun anExpiredNonceIsRefused() {
        val clock = Clock()
        val channel = clock.channel()
        val nonce = channel.issue()
        clock.now += ShellProofChannel.VALIDITY_MS + 1
        assertFalse("a nonce past its window is not evidence", channel.accept(nonce))
        assertFalse(channel.await(nonce, timeoutMs = 0))
    }

    @Test
    fun aNonceIssuedButNotYetAnsweredStopsWaitingAtItsWindow() {
        val clock = Clock(step = 1_000L)
        val channel = clock.channel()
        val nonce = channel.issue()
        val startedAt = clock.now
        assertFalse("the wait must end rather than block forever", channel.await(nonce, timeoutMs = 60_000))
        assertTrue(
            "the wait ends at the nonce's window, not at the caller's ceiling",
            clock.now - startedAt <= ShellProofChannel.VALIDITY_MS + 2_000,
        )
    }

    @Test
    fun aHandshakeWithNoCertificateIsRefused() {
        try {
            ShellTrustManager.checkServerTrusted(emptyArray(), "ECDHE_RSA")
            fail("a server with no certificate cannot be this phone's adbd")
        } catch (expected: java.security.cert.CertificateException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun theHandshakeItselfNeverAcceptsAClientCertificate() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        try {
            ShellTrustManager.checkClientTrusted(
                arrayOf(TestCertificates.selfSigned(keys, "CN=someone")),
                "ECDHE_RSA",
            )
            fail("the trust manager must not accept a client certificate")
        } catch (expected: java.security.cert.CertificateException) {
            assertTrue(expected.message!!.contains("client certificate"))
        }
    }

    @Test
    fun aLoopbackListenerIsRefusedNotBecauseOfItsCertificateButBecauseItCannotProveItself() {
        // The spec's impostor: it answers on loopback, it completes TLS with its own certificate, and it
        // runs our command line — but it is not a shell, so our receiver never hears the nonce.
        val impostorLeaf = leaf()
        try {
            gate(Clock().channel()).verify(impostorLeaf) { command ->
                // It pretends: it echoes the command, and nothing else happens.
                "Broadcasting: Intent { act=${ShellProof.ACTION} }"
            }
            fail("a listener that cannot deliver the broadcast must not be treated as adbd")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("prove"))
        }
        assertFalse(LocalAdbEndpoints.isProven(impostorLeaf))
    }

    @Test
    fun noTransportCanBeBuiltWithoutAProof() {
        // The review's second finding: a `proof` parameter with a default of null is a fail-open switch
        // in the one place where fail-open is a shell for any loopback listener. It is now required at
        // every layer, so this is a *compile-time* rule — the assertion here is that it stays that way.
        val shell = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/display/pairing/AdbShell.kt").readText()
        val pairing = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/display/PairingShellTransport.kt").readText()
        val adb = java.io.File("../m0c-lib/src/main/java/dev/pocketagent/m0c/display/AdbShellTransport.kt").readText()
        listOf(shell to "AdbShell", pairing to "PairingShellTransport", adb to "AdbShellTransport").forEach { (src, name) ->
            assertFalse(
                "$name must not allow a null proof",
                Regex("proof:\\s*[^,\\n]*ShellProofGate\\?").containsMatchIn(src),
            )
        }
        // And every public shell entry point really takes it, rather than looking it up somewhere else. There
        // are three: `shell` (text only), `shellResult` (text and the protocol's exit code), and the private
        // `rawShell` used by the proof itself — which takes the gate's nonce, not the gate.
        // Three: `shell` (text only), `shellResult` (text and the protocol's exit code) and `openShell` (the
        // long-lived stream the helper speaks over). All three take the gate; the private `rawShell` is the proof
        // itself and takes the nonce instead.
        val publicEntries = Regex("fun (shell|shellResult|openShell)\\(").findAll(shell).count()
        assertEquals("three public entry points", 3, publicEntries)
        assertEquals(
            "every public entry point takes the gate",
            publicEntries,
            Regex("proof: dev\\.pocketagent\\.m0c\\.display\\.ShellProofGate,").findAll(shell).count(),
        )
    }

    @Test
    fun theProofCommandNamesTheReceiverAndCarriesTheNonce() {
        val command = ShellProof.broadcastCommand("dev.pocketagent.appui.proto/dev.pocketagent.m0c.ShellProofReceiver", "abc123")
        assertEquals(
            "am broadcast -a dev.pocketagent.SHELL_PROOF " +
                "-n dev.pocketagent.appui.proto/dev.pocketagent.m0c.ShellProofReceiver --es n abc123",
            command,
        )
    }
}
