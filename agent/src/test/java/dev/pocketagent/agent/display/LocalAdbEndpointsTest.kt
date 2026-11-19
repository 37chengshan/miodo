package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.LocalAdbEndpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate

/**
 * S1 endpoint identity: the TLS peer must be this phone's own adbd.
 *
 * Upstream trusted any certificate. These tests are the counterexamples the spec asks for: a
 * listener that answers on loopback with its own certificate must be refused.
 */
class LocalAdbEndpointsTest {

    private fun selfSigned() : X509Certificate {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        return TestCertificates.selfSigned(keys, "CN=local-adbd")
    }

    @Test
    fun aCertificateIsNotTrustedBeforeAnyPairingPinnedOne() {
        LocalAdbEndpoints.forget()
        val stranger = selfSigned()
        assertFalse("no anchor means no trust", LocalAdbEndpoints.matches(stranger))
        try {
            LocalAdbEndpoints.trustManager.checkServerTrusted(arrayOf(stranger), "ECDHE_RSA")
            fail("a handshake must not succeed without a pinned certificate")
        } catch (expected: java.security.cert.CertificateException) {
            assertTrue(expected.message!!.contains("not the pinned"))
        }
    }

    @Test
    fun thePinnedCertificateIsAcceptedAndAnyOtherIsRefused() {
        val paired = selfSigned()
        LocalAdbEndpoints.pin(paired)
        assertTrue(LocalAdbEndpoints.matches(paired))
        LocalAdbEndpoints.trustManager.checkServerTrusted(arrayOf(paired), "ECDHE_RSA")

        // Same subject, different key: the fake listener the spec names.
        val impostor = selfSigned()
        assertFalse(LocalAdbEndpoints.matches(impostor))
        try {
            LocalAdbEndpoints.trustManager.checkServerTrusted(arrayOf(impostor), "ECDHE_RSA")
            fail("a certificate we never pinned must be refused")
        } catch (expected: java.security.cert.CertificateException) {
            assertNotNull(expected.message)
        }
        LocalAdbEndpoints.forget()
    }

    @Test
    fun clientCertificatesAreNeverAccepted() {
        LocalAdbEndpoints.pin(selfSigned())
        try {
            LocalAdbEndpoints.trustManager.checkClientTrusted(arrayOf(selfSigned()), "ECDHE_RSA")
            fail("the trust manager must not accept a client certificate")
        } catch (expected: java.security.cert.CertificateException) {
            assertTrue(expected.message!!.contains("client certificate"))
        }
        LocalAdbEndpoints.forget()
    }

    @Test
    fun onlyLoopbackAddressesAreEligible() {
        assertTrue(LocalAdbEndpoints.isLoopback("127.0.0.1"))
        assertTrue(LocalAdbEndpoints.isLoopback("127.12.34.56"))
        assertTrue(LocalAdbEndpoints.isLoopback("::1"))
        assertTrue(LocalAdbEndpoints.isLoopback("[::1]"))
        // A name is not an address: it can resolve anywhere.
        assertFalse(LocalAdbEndpoints.isLoopback("localhost"))
        assertFalse(LocalAdbEndpoints.isLoopback("192.168.1.10"))
        assertFalse(LocalAdbEndpoints.isLoopback("10.0.2.2"))
        assertFalse(LocalAdbEndpoints.isLoopback("::ffff:127.0.0.1"))
    }

    @Test
    fun aNonLoopbackPeerIsRefusedBeforeTlsEvenWithAPinnedCertificate() {
        LocalAdbEndpoints.pin(selfSigned())
        try {
            LocalAdbEndpoints.requireVerifiedEndpoint("192.168.1.10")
            fail("a remote peer must never be treated as this phone's adbd")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("loopback"))
        }
        // Missing address is unknown, not safe.
        try {
            LocalAdbEndpoints.requireVerifiedEndpoint(null)
            fail("an unknown peer address must be refused")
        } catch (expected: IllegalStateException) {
            assertNotNull(expected.message)
        }
        LocalAdbEndpoints.forget()
    }

    @Test
    fun aLoopbackPeerStillNeedsAnAnchor() {
        LocalAdbEndpoints.forget()
        try {
            LocalAdbEndpoints.requireVerifiedEndpoint("127.0.0.1")
            fail("loopback alone is not authentication")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("pinned"))
        }
        LocalAdbEndpoints.pin(selfSigned())
        LocalAdbEndpoints.requireVerifiedEndpoint("127.0.0.1")
        LocalAdbEndpoints.forget()
    }

    @Test
    fun forgettingTheAnchorDropsTrustImmediately() {
        val paired = selfSigned()
        LocalAdbEndpoints.pin(paired)
        assertTrue(LocalAdbEndpoints.hasAnchor)
        LocalAdbEndpoints.forget()
        assertFalse(LocalAdbEndpoints.hasAnchor)
        assertFalse(LocalAdbEndpoints.matches(paired))
        assertNull(runCatching { LocalAdbEndpoints.trustManager.acceptedIssuers }.getOrNull()?.firstOrNull())
    }

    @Test
    fun theAnchorDigestIsStableForTheSameCertificate() {
        val cert = selfSigned()
        LocalAdbEndpoints.pin(cert)
        assertTrue(LocalAdbEndpoints.matches(cert))
        // Pinning the same certificate twice (a second pairing with the same key) stays valid.
        LocalAdbEndpoints.pin(cert)
        assertTrue(LocalAdbEndpoints.matches(cert))
        LocalAdbEndpoints.forget()
        assertEquals(
            "a forgotten anchor must not leave a usable digest behind",
            false,
            LocalAdbEndpoints.matches(cert),
        )
    }
}
