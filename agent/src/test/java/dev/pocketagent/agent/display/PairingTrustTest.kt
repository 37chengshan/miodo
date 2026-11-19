package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.LocalAdbEndpoints
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate

/**
 * Which certificate a pairing handshake accepts, and which a later connection accepts.
 *
 * The bug this pins down: using the pinned-only manager during pairing made the very first pairing
 * impossible (nothing is pinned yet), and the alternative — accepting everything forever — would
 * leave later connections unauthenticated.
 */
class PairingTrustTest {

    private fun cert(): X509Certificate {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        return TestCertificates.selfSigned(keys, "CN=local-adbd")
    }

    @After
    fun cleanup() {
        LocalAdbEndpoints.forget()
    }

    @Test
    fun thePairingHandshakeAcceptsACertificateThatIsNotPinnedYet() {
        LocalAdbEndpoints.forget()
        // This is the first pairing: refusing here is exactly the bug being fixed.
        LocalAdbEndpoints.pairingTrustManager.checkServerTrusted(arrayOf(cert()), "ECDHE_RSA")
        assertFalse("accepting the handshake must not pin anything by itself", LocalAdbEndpoints.hasAnchor)
    }

    @Test
    fun thePairingHandshakeStillRefusesAnEmptyChain() {
        LocalAdbEndpoints.forget()
        try {
            LocalAdbEndpoints.pairingTrustManager.checkServerTrusted(emptyArray(), "ECDHE_RSA")
            fail("a server with no certificate cannot be this phone's adbd")
        } catch (expected: java.security.cert.CertificateException) {
            // expected
        }
    }

    @Test
    fun pairingNeverAcceptsAClientCertificate() {
        try {
            LocalAdbEndpoints.pairingTrustManager.checkClientTrusted(arrayOf(cert()), "ECDHE_RSA")
            fail("the trust manager must not accept a client certificate")
        } catch (expected: java.security.cert.CertificateException) {
            assertTrue(expected.message!!.contains("client certificate"))
        }
    }

    @Test
    fun afterPairingPinsTheLeafLaterConnectionsRequireIt() {
        val paired = cert()
        // What Pairing.pair does on success.
        LocalAdbEndpoints.pin(paired)
        LocalAdbEndpoints.trustManager.checkServerTrusted(arrayOf(paired), "ECDHE_RSA")

        // A different certificate (as if adbd were replaced, or an impostor answered) is refused.
        try {
            LocalAdbEndpoints.trustManager.checkServerTrusted(arrayOf(cert()), "ECDHE_RSA")
            fail("a shell connection must require the pinned certificate")
        } catch (expected: java.security.cert.CertificateException) {
            assertTrue(expected.message!!.contains("not the pinned"))
        }
    }

    @Test
    fun aFailedPairingLeavesNoPin() {
        // The failure path in pair() returns before pin(); nothing may have been pinned by the
        // handshake itself, so a wrong code cannot leave a certificate trusted.
        LocalAdbEndpoints.forget()
        LocalAdbEndpoints.pairingTrustManager.checkServerTrusted(arrayOf(cert()), "ECDHE_RSA")
        assertFalse("a handshake that did not finish pairing must not establish trust", LocalAdbEndpoints.hasAnchor)
    }
}
