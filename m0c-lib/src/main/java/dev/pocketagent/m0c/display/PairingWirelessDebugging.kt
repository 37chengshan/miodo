package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.Pairing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

/**
 * The wireless-debugging link the owner can actually reach (VD-PROD-B).
 *
 * Everything a person does — pair with a code, reconnect after toggling wireless debugging off and on,
 * forget — ends up here, and this is the only place that decides what [state] says. The Android parts
 * (a foreground service asking for the code, notifications, mDNS) are injected, so the whole state
 * machine runs in a JVM test with no phone, no service and no clock.
 *
 * The rules it exists to keep:
 *  - **The pairing is the only credential.** A successful pairing writes the key to `files/pairing`; that
 *    file, not a certificate pinned in memory, is what later arms use. A reinstall or a reboot therefore
 *    keeps working, which a memory-only pin never did.
 *  - **The code is not kept.** [submitCode] hands the code to the pairer and drops it. It is never put in
 *    [state], never logged, and never put in an Intent that outlives the attempt.
 *  - **Arming happens off the main thread.** [arm] is called from a worker; the caller is responsible for
 *    that, and [PairingForegroundService] is the caller.
 */
class PairingWirelessDebugging(
    /** Where the pairing key and certificate live; the same directory `Pairing` was given. */
    private val pairingDir: () -> String?,
    /** Runs the SPAKE2 pairing. Blocking; always called from a worker thread. */
    private val pairer: (host: String, port: Int, code: String, dir: String?) -> Pairing.Result,
    /**
     * Establishes the shell for an existing pairing. Blocking, and must leave [LocalAdbEndpoints] holding
     * whatever it proved. Returns whether a shell is now usable.
     */
    private val arm: () -> Boolean,
    /** Starts the foreground service that asks the owner for the code. */
    private val startPairingService: () -> Unit,
    /** Stops that service, e.g. on cancel or after the notice was read. */
    private val stopPairingService: () -> Unit,
    /** Publishes owner-visible progress; the service turns these into notifications. */
    private val notice: (PairingNotice) -> Unit = {},
    /** Off-main-thread runner. Injected so a test is deterministic. */
    private val background: (block: () -> Unit) -> Unit = { block -> Thread(block, "vd-pairing").start() },
    /** The pairing key file; [forget] deletes it. */
    private val pairingKeyFile: () -> File? = { pairingDir()?.let { File(it, PAIRED_KEY) } },
    /**
     * Drops the connection proof. Injected so [forget] can be judged on what it *did* rather than on which
     * object it called: worker A owns the trust model, and this file must not depend on its shape to be tested.
     */
    private val clearProof: () -> Unit = { LocalAdbEndpoints.forget() },
) : WirelessDebugging {

    private val mutableState = MutableStateFlow<DebugConnectionState>(initialState())
    override val state: StateFlow<DebugConnectionState> = mutableState.asStateFlow()

    /** The port the owner's pairing service is listening on, once mDNS found it. */
    @Volatile
    private var pairingPort: Int = -1

    @Volatile
    private var pairing = false

    private fun initialState(): DebugConnectionState =
        if (hasPairingKey()) lastLinkedState() else DebugConnectionState.Unpaired

    /**
     * What to say about a paired link that is not currently up.
     *
     * Not a timeout: nothing expired. The honest state is "paired, link not established yet", which is what
     * the first arm after start-up will replace.
     */
    private fun lastLinkedState(): DebugConnectionState =
        DebugConnectionState.Disconnected(DebugDisconnectReason.LINK_FAILED)

    /** A pairing key on disk means this phone was paired, even if the link is down right now. */
    fun hasPairingKey(): Boolean = runCatching {
        val file = pairingKeyFile() ?: return@runCatching false
        file.isFile && file.length() > 0
    }.getOrDefault(false)

    override fun beginPairing() {
        if (pairing) return
        pairing = true
        mutableState.value = DebugConnectionState.Pairing
        pairingPort = -1
        startPairingService()
    }

    override fun cancelPairing() {
        if (!pairing) return
        pairing = false
        pairingPort = -1
        stopPairingService()
        mutableState.value = if (hasPairingKey()) {
            // A cancel says nothing about the link; keep the last known truth instead of inventing a failure.
            lastLinkedState()
        } else {
            DebugConnectionState.Unpaired
        }
        notice(PairingNotice.Cancelled)
    }

    /**
     * mDNS found the system's `_adb-tls-pairing._tcp` service.
     *
     * Called from the service; the port is remembered so the reply that carries the code still has it even
     * if this process was restarted between the two (the code itself travels in the reply Intent).
     */
    fun onPairingPortFound(port: Int) {
        if (!pairing || port !in 1..65535) return
        pairingPort = port
        notice(PairingNotice.PortFound(port))
    }

    /**
     * The owner finished typing the code. The code lives only for this call.
     *
     * [onFinished] runs on the worker thread once the attempt is over — success or failure. The service uses it
     * to stay in the foreground until then: stopping before the pairing finishes leaves the process cached and
     * killable, and the attempt then dies silently with no key and no notice.
     */
    fun submitCode(port: Int, code: CharArray, onFinished: () -> Unit = {}) {
        val target = if (port in 1..65535) port else pairingPort
        if (target !in 1..65535) {
            notice(PairingNotice.Failed(PairingFailure.NO_PORT))
            return
        }
        notice(PairingNotice.Working)
        // Off the main thread: the SPAKE2 exchange does socket I/O and must never touch the UI thread.
        background {
            val result = try {
                pairer("127.0.0.1", target, String(code), pairingDir())
            } catch (t: Throwable) {
                // Classified below; the message is kept out of the notice so it never carries the code.
                Pairing.Result(false, t.javaClass.simpleName)
            } finally {
                // Drop the code the moment it has been used: nothing below can hold it.
                code.fill('\u0000')
            }
            try {
                finishPairing(target, result)
            } finally {
                onFinished()
            }
        }
    }

    /**
     * Turns one pairing attempt into a state and a notice.
     *
     * Split out so the SPAKE2 result never decides the wording itself: the three failure notices are
     * distinguished by what the owner can act on (wrong code / port gone / something else), and the caller
     * needs the same classification whether or not a real socket was involved.
     */
    fun finishPairing(port: Int, result: Pairing.Result) {
        pairing = false
        pairingPort = -1
        if (!result.ok) {
            stopPairingService()
            val failure = classify(result)
            mutableState.value = if (hasPairingKey()) {
                // A failed attempt does not disconnect an existing pairing.
                lastLinkedState()
            } else {
                DebugConnectionState.Unpaired
            }
            notice(PairingNotice.Failed(failure))
            return
        }
        // Paired: the key is on disk. Bring the shell up now so the next task finds it armed.
        notice(PairingNotice.Paired)
        armAndPublish()
    }

    /** One bounded attempt to build the shell for an existing pairing. Safe to call repeatedly. */
    fun armAndPublish() {
        mutableState.value = DebugConnectionState.Connecting
        background {
            val ok = runCatching { arm() }.getOrDefault(false)
            mutableState.value = if (ok) {
                DebugConnectionState.Ready(DebugConnectionId(UUID.randomUUID().toString()))
            } else {
                // Not a timeout: the pairing stands, this app just could not build its shell.
                DebugConnectionState.Disconnected(DebugDisconnectReason.LINK_FAILED)
            }
        }
    }

    override suspend fun pair(port: Int, code: CharArray) {
        submitCode(port, code)
    }

    override suspend fun reconnect() {
        if (!hasPairingKey()) {
            mutableState.value = DebugConnectionState.Unpaired
            return
        }
        if (state.value == DebugConnectionState.Pairing) return
        armAndPublish()
    }

    override suspend fun forget() {
        pairing = false
        pairingPort = -1
        // The pairing key is the credential; the proof is only how a connection is judged, so both go.
        runCatching { pairingKeyFile()?.delete() }
        runCatching { File(pairingDir() ?: "", PAIRED_CERT).delete() }
        runCatching { clearProof() }
        mutableState.value = DebugConnectionState.Unpaired
        notice(PairingNotice.Forgotten)
    }

    /** The system revoked this phone in its wireless-debugging list; a new pairing is the only way back. */
    fun onAuthorizationRevoked() {
        mutableState.value = DebugConnectionState.AuthorizationRevoked
    }

    /** Wireless debugging was turned off, the network dropped, or the link timed out. */
    fun onDisconnected(reason: DebugDisconnectReason) {
        if (state.value is DebugConnectionState.Ready) {
            mutableState.value = DebugConnectionState.Disconnected(reason)
        }
    }

    private fun classify(result: Pairing.Result): PairingFailure {
        // `Pairing` reports a wrong code as a SPAKE2 failure and an unreachable port as a socket error, so the
        // distinction is made on the text it already produces rather than on a new exception type there.
        val detail = result.detail
        return when {
            detail.contains("ConnectException", ignoreCase = true) -> PairingFailure.NO_PORT
            detail.contains("auth", ignoreCase = true) ||
                detail.contains("SPAKE", ignoreCase = true) ||
                detail.contains("pairing", ignoreCase = true) -> PairingFailure.WRONG_CODE
            else -> PairingFailure.OTHER
        }
    }

    companion object {
        /**
         * The names [Pairing] itself writes into its store directory.
         *
         * They are not ours to choose: `Pairing.credentials(dir)` reads exactly these, so a forget that deleted
         * a differently-named file would leave the pairing intact while reporting it gone.
         */
        private const val PAIRED_KEY = "pair-key.pem"
        private const val PAIRED_CERT = "pair-cert.pem"
    }
}

/** What the service should show, one notice per step. */
sealed interface PairingNotice {
    data object Working : PairingNotice
    data class PortFound(val port: Int) : PairingNotice
    data object Paired : PairingNotice
    data object Forgotten : PairingNotice
    data object Cancelled : PairingNotice
    data class Failed(val reason: PairingFailure) : PairingNotice
}

/** The three failures an owner can act on differently. */
enum class PairingFailure { WRONG_CODE, NO_PORT, OTHER }
