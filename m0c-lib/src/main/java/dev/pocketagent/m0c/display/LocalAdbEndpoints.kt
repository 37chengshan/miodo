package dev.pocketagent.m0c.display

import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a TLS peer that claims to be this phone's `adbd` really is it.
 *
 * Two checks, in this order:
 *  1. **Address.** Only a loopback peer is eligible at all. [requireVerifiedEndpoint] runs before a
 *     socket is created; a remote address is refused no matter what it presents.
 *  2. **Shell proof.** A certificate is not an identity here. The pairing certificate of the adbd
 *     *pairing* service is not the certificate of the adbd *connect* port, and both change when the
 *     owner toggles wireless debugging, so a pinned leaf can never be the rule. Instead the first
 *     time a given leaf is seen, the transport runs one shell command on that very connection:
 *
 *         am broadcast -a dev.pocketagent.SHELL_PROOF -n <app>/<ShellProofReceiver> --es n <nonce>
 *
 *     [ShellProofReceiver] is exported and guarded by `android.permission.DUMP`, which only the shell
 *     (and adb) holds. A process that merely answers on a loopback port cannot make that broadcast
 *     happen, so a nonce arriving at our own receiver proves the peer really is this phone's adbd.
 *     A TCP relay to the real adbd is harmless: TLS terminates at adbd itself.
 *
 * A proven digest is remembered **in memory only**: it is a fact about the current boot's adbd, and
 * writing it to disk would outlive the thing it describes.
 *
 * Everything unknown fails closed: an unproven certificate may only be used for the one connection
 * that carries the proof, and only until that proof fails.
 */
object LocalAdbEndpoints {

    /** Leaf digests that answered a shell proof during this process's life. */
    private val proven = ConcurrentHashMap<String, Boolean>()

    /** Diagnostics only: how many distinct adbd leaves were proven. */
    val provenCount: Int get() = proven.size

    /** True when [sha256Hex] (a peer leaf digest) already passed a shell proof. */
    fun isProven(sha256Hex: String): Boolean = proven.containsKey(sha256Hex)

    /** Records a leaf that just passed the shell proof. */
    fun markProven(sha256Hex: String) {
        proven[sha256Hex] = true
    }

    /** Drops every proof. A later connection has to prove itself again. */
    fun forget() {
        proven.clear()
    }

    /**
     * Guard for a socket before it may be upgraded to TLS.
     *
     * A peer that is not loopback can never be this phone's adbd, so it is refused before any
     * credential leaves the process. [peerAddress] is what the caller read off the connected socket,
     * not what it asked to connect to: a name or a redirect is not an address.
     */
    fun requireVerifiedEndpoint(peerAddress: String?) {
        if (peerAddress == null || !isLoopback(peerAddress)) {
            throw IllegalStateException("peer is not a loopback address: $peerAddress")
        }
    }

    /** Loopback v4/v6 only. `localhost` is deliberately not accepted: it is a name, not an address. */
    fun isLoopback(address: String): Boolean {
        val a = address.trim().removePrefix("[").removeSuffix("]")
        return a == "127.0.0.1" || a == "::1" || a.startsWith("127.")
    }
}
