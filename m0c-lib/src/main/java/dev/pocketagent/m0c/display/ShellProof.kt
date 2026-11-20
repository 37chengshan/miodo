package dev.pocketagent.m0c.display

import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap

/**
 * The one-time nonce a shell proof hands to the peer, and the receipt that proves the peer is adbd.
 *
 * A certificate cannot identify this phone's adbd (`LocalAdbEndpoints` says why). One thing can: only
 * a process holding `android.permission.DUMP` — i.e. the shell — can deliver a broadcast to
 * [ShellProofReceiver]. So the transport asks the peer to run one `am broadcast` carrying a nonce it
 * minted a moment ago, and waits for our own receiver to report it back. A stranger on a loopback
 * port cannot make that happen; a TCP relay to the real adbd is harmless, because TLS then terminates
 * at adbd itself.
 *
 * Rules this class enforces, each of which a test drives:
 *  - a nonce is valid for [VALIDITY_MS] at most, measured from issue;
 *  - a nonce works **once**: the receipt consumes it, and a second broadcast of the same nonce is not
 *    an accepted proof;
 *  - an unknown, expired or already-used nonce never becomes a proof.
 *
 * Pure: no Android types, and the clock and the wait are injected, so the timing rules are tested
 * without a device and without sleeping in real time.
 */
class ShellProofChannel(
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {

    /** Nonces handed out but not yet answered: nonce -> issued at. */
    private val issued = ConcurrentHashMap<String, Long>()

    /** Nonces the receiver has reported back, not yet consumed by a waiter: nonce -> received at. */
    private val received = ConcurrentHashMap<String, Long>()

    /**
     * Mints a nonce and remembers when it expires.
     *
     * Six digits would be guessable; this is 128 bits of randomness, because the value travels through
     * a shell command line where anything short could be replayed by another local app that merely
     * reads logs.
     */
    fun issue(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonce = bytes.joinToString("") { "%02x".format(it) }
        issued[nonce] = clock()
        return nonce
    }

    /**
     * Called from the receiver with whatever the broadcast carried.
     *
     * Returns true only for a nonce this channel issued, still inside its window, and not already
     * answered. The nonce is then spent: [issued] loses it, so a replay is a stranger again.
     */
    fun accept(nonce: String): Boolean {
        if (nonce.isBlank()) return false
        // Removed, not read: the receipt is the proof, and a value that can be delivered twice is a
        // shared secret rather than a one-time one.
        val issuedAt = issued.remove(nonce) ?: return false
        val now = clock()
        if (now - issuedAt > VALIDITY_MS) return false
        received[nonce] = now
        return true
    }

    /**
     * Waits up to [timeoutMs] for the receipt of [nonce].
     *
     * A receipt that arrived before the wait started counts: the broadcast can complete while the
     * command's own output is still travelling back. A successful wait spends the receipt, so the
     * same nonce can never verify a second connection.
     */
    fun await(nonce: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Boolean {
        val deadline = clock() + timeoutMs
        while (true) {
            if (received.remove(nonce) != null) {
                issued.remove(nonce)
                return true
            }
            // A nonce that expired before an answer arrived will never be answered usefully.
            val issuedAt = issued[nonce]
            if (issuedAt == null || clock() - issuedAt > VALIDITY_MS) return false
            if (clock() >= deadline) return false
            pause(POLL_MS)
        }
    }

    /** Drops every outstanding nonce and receipt: a run that ended must leave nothing to be replayed. */
    fun clear() {
        issued.clear()
        received.clear()
    }

    companion object {
        /** How long a minted nonce may still be answered. The spec's ceiling is 5 s. */
        const val VALIDITY_MS: Long = 5_000

        /** How long a connection waits for its own receipt; shorter than the validity on purpose. */
        const val DEFAULT_TIMEOUT_MS: Int = 4_000

        private const val POLL_MS = 50L

        /** The process-wide channel: receiver and transport are in the same process by construction. */
        val shared = ShellProofChannel()
    }
}

/** Where the proof broadcast goes and what it is called; fixed here so both sides cannot disagree. */
object ShellProof {
    const val ACTION = "dev.pocketagent.SHELL_PROOF"

    /** The receiver's class, which is stable across renames of the app's id. */
    const val RECEIVER_CLASS = "dev.pocketagent.m0c.ShellProofReceiver"

    /** The extra carrying the nonce. */
    const val EXTRA_NONCE = "n"

    val channel: ShellProofChannel get() = ShellProofChannel.shared

    /** The exact command a peer must run; [receiver] is `<applicationId>/<RECEIVER_CLASS>`. */
    fun broadcastCommand(receiver: String, nonce: String): String =
        "am broadcast -a $ACTION -n $receiver --es $EXTRA_NONCE $nonce"

    /** Called by [ShellProofReceiver] on the app's side of the broadcast. */
    fun accept(nonce: String): Boolean = channel.accept(nonce)
}

/**
 * The gate every TLS shell connection passes through.
 *
 * A leaf that already passed a proof in this process is accepted with no round trip: re-proving on
 * every command would put an `am broadcast` in front of every shell call and make a task slower than
 * the thing it is driving. A leaf never seen before is accepted **only** after the peer, on this very
 * connection, delivers a nonce this process just minted.
 */
class ShellProofGate(
    private val receiver: String,
    private val channel: ShellProofChannel = ShellProofChannel.shared,
) {

    /**
     * Verifies the peer of a connection that is already inside TLS.
     *
     * [leafSha256] is the digest recorded during this connection's handshake; [runOnThisConnection]
     * runs one command on it. Throws when the proof did not come back in time — the caller then closes
     * the connection, which is the only safe response to a peer we cannot identify.
     */
    fun verify(leafSha256: String, runOnThisConnection: (String) -> String) {
        if (leafSha256.isBlank()) {
            throw IllegalStateException("peer leaf was not recorded during the handshake")
        }
        if (LocalAdbEndpoints.isProven(leafSha256)) return
        val nonce = channel.issue()
        runCatching { runOnThisConnection(ShellProof.broadcastCommand(receiver, nonce)) }
        if (!channel.await(nonce)) {
            throw IllegalStateException(
                "the peer did not prove it is this phone's adbd (no shell proof for the nonce)",
            )
        }
        LocalAdbEndpoints.markProven(leafSha256)
    }
}

/** The one digest the trust layer uses: a peer leaf, hex-encoded. */
object PeerCertificate {
    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The leaf digest of a finished handshake, or null when the peer presented nothing. */
    fun leafOf(session: javax.net.ssl.SSLSession?): String? = runCatching {
        val leaf = session?.peerCertificates?.firstOrNull() as? X509Certificate ?: return null
        return sha256(leaf.encoded)
    }.getOrNull()
}

/**
 * The TLS trust manager every shell connection installs.
 *
 * It requires a certificate and accepts the handshake, and that is all: `adbd`'s leaf is self-signed,
 * changes whenever wireless debugging is toggled, and is *not* the certificate the pairing service
 * presented — so no stored certificate can be the right one for a later connection. What matters is
 * not who signed it but who is behind the socket, and that is answered after the handshake by
 * [ShellProofGate], a check a certificate cannot fake.
 *
 * Stateless on purpose: the leaf digest the gate keys its proof on is read from the finished session,
 * so nothing leaks between connections.
 */
object ShellTrustManager : javax.net.ssl.X509TrustManager {

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw java.security.cert.CertificateException("client certificates are never accepted")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        // A chain is required, so "no certificate at all" is still refused; which certificate it is
        // does not matter here, because nothing is learned from it (see the class comment).
        if (chain.isEmpty()) throw java.security.cert.CertificateException("no server certificate")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}
