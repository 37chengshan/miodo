package dev.pocketagent.m0c.display

import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * Whether a TLS peer that claims to be this phone's `adbd` really is it.
 *
 * Upstream PhoneGo trusted any certificate: "the peer is adbd on this same phone". That reasoning
 * assumes the socket already goes to loopback, which is not something TLS can check, and it turns
 * any local process that opens a listener into a trusted shell. This object is the missing check.
 *
 * The verdict has two parts, in this order:
 *  1. **Address.** Only a loopback peer is eligible at all. This is decided by the caller, before
 *     the handshake, and passed in; a remote address is refused no matter what certificate it
 *     presents.
 *  2. **Certificate.** The peer's leaf certificate must be the very certificate this phone's adbd
 *     was paired with. ADB's pairing hands us that certificate; a certificate we have never stored
 *     is refused. Matching is on the DER digest, not the subject: adbd's certificates are
 *     self-signed and some OEM builds reuse a constant subject for many devices.
 *
 * Everything unknown fails closed. There is no "trust on first use" here on purpose: the first
 * pairing already establishes the anchor, so a later certificate is never new.
 *
 * **Unresolved on purpose:** this authenticates *which certificate* the peer holds, not *which
 * process* serves it. Another app able to bind a port and present a copied certificate would pass.
 * A stronger check needs the platform to report the owning uid of a loopback socket, which is not
 * available to an app without root. Callers that cannot accept that residual risk must keep
 * [LocalAdbEndpoints.requireVerifiedEndpoint] false and stay on host adb.
 */
object LocalAdbEndpoints {

    /** Set true only after the anchor was established by a completed pairing. */
    @Volatile
    private var pinnedLeafSha256: String? = null

    /** Diagnostics only: the digest itself is not secret but has no value in a log for long. */
    val hasAnchor: Boolean get() = pinnedLeafSha256 != null

    /**
     * Records the certificate a successful pairing presented. Called once per pairing, before the
     * happy-path shell tries to use it.
     */
    fun pin(certificate: X509Certificate) {
        pinnedLeafSha256 = sha256(certificate.encoded)
    }

    /** Drops the anchor. Every later handshake is refused until a new pairing pins one. */
    fun forget() {
        pinnedLeafSha256 = null
    }

    /** True when [certificate] is exactly the pinned leaf. */
    fun matches(certificate: X509Certificate): Boolean {
        val pinned = pinnedLeafSha256 ?: return false
        return constantTimeEquals(pinned, sha256(certificate.encoded))
    }

    /**
     * The trust manager a *pairing* handshake uses.
     *
     * A first pairing has no pinned leaf yet, so the pinned-only manager would refuse the very
     * handshake that is supposed to establish the pin. The ADB pairing protocol does not rely on the
     * TLS certificate for server identity: the password is the code concatenated with 64 bytes of
     * exported keying material, so a wrong code or a man in the middle fails in SPAKE2 before any
     * credential is sent. This manager therefore accepts the handshake; the caller pins the leaf
     * only after SPAKE2 and the peer-info exchange succeeded, and every later connection uses
     * [trustManager].
     */
    val pairingTrustManager: X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            throw java.security.cert.CertificateException("client certificates are never accepted")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            // Identity is established by SPAKE2 with the pairing code, not by this certificate.
            if (chain.isEmpty()) {
                throw java.security.cert.CertificateException("no server certificate")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    /**
     * The trust manager both TLS users install.
     *
     * [checkServerTrusted] is called only after the platform verified the chain against the system
     * anchors. adbd's leaf is self-signed, so that check normally fails; the direct pin below is
     * what makes it succeed, and it succeeds only for the one pinned certificate.
     */
    val trustManager: X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            throw java.security.cert.CertificateException("client certificates are never accepted")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull()
                ?: throw java.security.cert.CertificateException("no server certificate")
            if (!matches(leaf)) {
                throw java.security.cert.CertificateException(
                    "peer certificate is not the pinned local adbd certificate " +
                        "(peer ${sha256(leaf.encoded).take(12)}, pinned ${pinnedLeafSha256?.take(12)})",
                )
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    /**
     * Guard for a socket before it may be upgraded to TLS.
     *
     * A peer that is not loopback can never be this phone's adbd, so it is refused before any
     * credential leaves the process. [peerAddress] is what the caller read off the connected
     * socket, not what it asked to connect to: a name or a redirect is not an address.
     */
    fun requireVerifiedEndpoint(peerAddress: String?, pinned: Boolean = hasAnchor) {
        if (peerAddress == null || !isLoopback(peerAddress)) {
            throw java.lang.IllegalStateException("peer is not a loopback address: $peerAddress")
        }
        if (!pinned) {
            throw java.lang.IllegalStateException("no paired adbd certificate is pinned")
        }
    }

    /** Loopback v4/v6 only. `localhost` is deliberately not accepted: it is a name, not an address. */
    fun isLoopback(address: String): Boolean {
        val a = address.trim().removePrefix("[").removeSuffix("]")
        return a == "127.0.0.1" || a == "::1" || a.startsWith("127.")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Same length here, but keep the habit: digests get compared a lot. */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}
