package dev.pocketagent.m0c.display.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * VD-PROD-B-FIX1: the key a pairing uses must be the key a later connection presents.
 *
 * The bug this pins is subtle and only shows on a device: `pair()` generated a key in memory while
 * `credentials()` generated *another* one and wrote that to disk. adbd authorises the key it was paired with, so
 * the phone paired successfully and then failed every handshake as "certificate unknown" — which reads exactly
 * like a wrong pairing code, so it survives review.
 *
 * Everything here is a pure file test: the identity resolver is the seam.
 */
class PairingIdentityTest {

    private val dir: File = kotlin.io.path.createTempDirectory("vd-identity").toFile()
    private val keyFile get() = File(dir, "pair-key.pem")
    private val certFile get() = File(dir, "pair-cert.pem")

    private fun publicKeyOf(identity: Pairing.Identity): String =
        Base64.getEncoder().encodeToString(identity.keys.public.encoded).take(64)

    @Test
    fun aFreshDirectoryYieldsOneIdentityAndStoresIt() {
        val identity = Pairing.resolvedIdentity(dir.absolutePath)

        assertTrue("the key must be on disk before it is used", keyFile.isFile && keyFile.length() > 0)
        assertTrue("and so must the certificate", certFile.isFile && certFile.length() > 0)
        assertEquals(publicKeyOf(identity), publicKeyOf(Pairing.resolvedIdentity(dir.absolutePath)))
    }

    @Test
    fun theSecondResolveReturnsTheSameKeyNotAFreshOne() {
        // This is the whole bug: a second resolve that minted a new key would pair one identity and arm another.
        val first = Pairing.resolvedIdentity(dir.absolutePath)
        val second = Pairing.resolvedIdentity(dir.absolutePath)
        assertEquals(
            "a later arm must present the key the pairing used",
            publicKeyOf(first),
            publicKeyOf(second),
        )
    }

    @Test
    fun credentialsAndResolvedIdentityAgree() {
        // `credentials()` is what the shell presents; it must describe the same identity the pairing used.
        val identity = Pairing.resolvedIdentity(dir.absolutePath)
        val (certPem, keyPem) = Pairing.credentials(dir.absolutePath)

        assertEquals(
            "credentials() must hand back the stored certificate",
            Base64.getMimeEncoder().encodeToString(identity.cert.encoded).take(40).replace("\r", ""),
            decodePem(certPem, "CERTIFICATE").take(40).replace("\r", ""),
        )
        assertTrue("and the stored private key", keyPem.isNotEmpty())
        // Re-resolving must still agree after credentials() ran: it is not allowed to rewrite anything.
        assertEquals(publicKeyOf(identity), publicKeyOf(Pairing.resolvedIdentity(dir.absolutePath)))
    }

    @Test
    fun aHalfWrittenStoreIsRegeneratedNotHalfTrusted() {
        // A crash between writing the key and the certificate leaves one file. Mixing it with a fresh half
        // produces a key/certificate pair that cannot handshake, so the store must be treated as absent.
        val original = Pairing.resolvedIdentity(dir.absolutePath)
        certFile.delete()

        val regenerated = Pairing.resolvedIdentity(dir.absolutePath)

        assertTrue("both files must exist again", keyFile.isFile && certFile.isFile)
        assertFalse(
            "a key without its certificate is not usable and must not be reused",
            publicKeyOf(original) == publicKeyOf(regenerated),
        )
    }

    @Test
    fun aCertificateForAnotherKeyIsRejected() {
        // Replace the certificate with one signed for a different key: the pair disagrees, so it is not trusted.
        val first = Pairing.resolvedIdentity(dir.absolutePath)
        certFile.delete()
        val otherDir = kotlin.io.path.createTempDirectory("vd-identity-2").toFile()
        val other = Pairing.resolvedIdentity(otherDir.absolutePath)
        File(otherDir, "pair-cert.pem").copyTo(certFile)

        val resolved = Pairing.resolvedIdentity(dir.absolutePath)

        assertFalse(
            "a certificate that does not match the key must not be handed out",
            publicKeyOf(resolved) == publicKeyOf(first) && resolved.cert == first.cert,
        )
        // And whatever it returns is internally consistent.
        assertEquals(resolved.keys.public, resolved.cert.publicKey)
    }

    private fun decodePem(pem: ByteArray, label: String): String =
        String(pem).substringAfter("-----BEGIN $label-----").substringBefore("-----END $label-----")
            .replace(Regex("\\s"), "")
}
