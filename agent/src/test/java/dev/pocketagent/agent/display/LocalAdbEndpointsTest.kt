package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.LocalAdbEndpoints
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * What the *address* check still decides, now that the certificate no longer identifies the peer.
 *
 * Only loopback is eligible: a remote peer can never be this phone's adbd, so it is refused before a
 * byte leaves the process. Everything about *which* process is behind a loopback socket is answered by
 * the shell proof instead (see [ShellProofTest]); this file is the other half of the rule.
 */
class LocalAdbEndpointsTest {

    @After
    fun cleanup() = LocalAdbEndpoints.forget()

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
    fun aRemotePeerIsRefusedBeforeTls() {
        try {
            LocalAdbEndpoints.requireVerifiedEndpoint("192.168.1.10")
            fail("a remote peer must never be treated as this phone's adbd")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("loopback"))
        }
    }

    @Test
    fun anUnknownPeerAddressIsRefused() {
        try {
            LocalAdbEndpoints.requireVerifiedEndpoint(null)
            fail("an unknown peer address must be refused")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("loopback"))
        }
    }

    @Test
    fun loopbackAloneIsNotAuthenticationButIsTheOnlyPlaceToStart() {
        // The address check passes for a loopback peer: whether that peer is adbd is decided afterwards,
        // by the shell proof. This test pins that split, because merging the two was the old pin design.
        LocalAdbEndpoints.requireVerifiedEndpoint("127.0.0.1")
        assertFalse("an address is not a proof", LocalAdbEndpoints.isProven("00".repeat(32)))
    }

    @Test
    fun aProofIsKeptInMemoryAndCanBeDropped() {
        val digest = "ab".repeat(32)
        LocalAdbEndpoints.markProven(digest)
        assertTrue(LocalAdbEndpoints.isProven(digest))
        LocalAdbEndpoints.forget()
        assertFalse("a forgotten proof must not survive", LocalAdbEndpoints.isProven(digest))
        assertTrue(LocalAdbEndpoints.provenCount == 0)
    }
}
