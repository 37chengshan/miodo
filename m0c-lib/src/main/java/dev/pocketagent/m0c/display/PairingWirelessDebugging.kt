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
    /** Cancels the code-entry prompt by notification id (the service may not be alive to do it). */
    private val cancelPrompt: () -> Unit = {},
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
    /**
     * Drops the shell and whatever it owned when the channel itself goes away.
     *
     * Separate from [clearProof]: forgetting a pairing deletes the credential and must prevent a later re-arm;
     * losing Wi-Fi or switching wireless debugging off keeps the credential and may re-arm, but the old shell is
     * dead now and must not answer the next task as if it were usable. The service wires this to
     * `clearShellTransport`; no code here reaches into the service.
     */
    private val onTransportLost: () -> Unit = {},
    /**
     * Watches the two things that make a re-arm worth trying: wireless debugging being switched on, and a
     * Wi-Fi network appearing. Injected so the whole trigger path is a JVM test (the real one needs Android
     * system services and a network).
     */
    private val environment: () -> PairingEnvironment? = { null },
) : WirelessDebugging {

    private val mutableState = MutableStateFlow<DebugConnectionState>(initialState())
    override val state: StateFlow<DebugConnectionState> = mutableState.asStateFlow()

    /**
     * The last ending, kept in step with [notice] and [beginPairing] rather than at each call site.
     *
     * There are five ways an attempt can end (expired, cancelled, wrong code, dead port, other) spread over three
     * methods, and a page needs the same answer for all of them. Deciding it in one place is what keeps a sixth
     * ending from being the one that forgets; [PairingEndingTest] drives the contract through the public API.
     */
    private val mutableEnding = MutableStateFlow<PairingNotice?>(null)
    override val lastEnding: StateFlow<PairingNotice?> = mutableEnding.asStateFlow()

    /** True while an arm is in flight; see [armAndPublish] for why it must not run twice at once. */
    private val arming = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Publishes a step, and keeps [lastEnding] in step with it.
     *
     * The ending is derived here rather than written at each of the five places an attempt can end, so a page has
     * one answer for all of them and a sixth ending cannot forget to say why. Every prompt, progress line and a
     * successful pairing clear it: only "[the attempt is over and did not pair]" is something to explain.
     */
    /**
     * The notice stream, for a test and for any host that wants to observe every step.
     *
     * The production wiring hands [notice] to the foreground service at construction; this is the same stream, with
     * several listeners, so "paired then connected" can be asserted in order.
     */
    private val noticeListeners = java.util.concurrent.CopyOnWriteArrayList<(PairingNotice) -> Unit>()

    fun observeNotices(listener: (PairingNotice) -> Unit) {
        noticeListeners += listener
    }

    /** "The code is right" was said and how the connection went was not yet. Whichever attempt ends first says it. */
    private val verdictOwed = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun announce(step: PairingNotice) {
        noticeListeners.forEach { runCatching { it(step) } }
        mutableEnding.value = when (step) {
            PairingNotice.WaitExpired, PairingNotice.Cancelled -> step
            is PairingNotice.Failed -> step
            // Not an ending: a prompt, progress, a successful pairing, or the owner's own forget.
            PairingNotice.Working, is PairingNotice.PortFound, PairingNotice.Paired, PairingNotice.NotConnected,
            PairingNotice.Connected, PairingNotice.Forgotten -> null
        }
        notice(step)
    }

    /** The live environment watchers, or null when auto-rearm is off. */
    @Volatile
    private var rearmWatcher: AutoCloseable? = null

    /** The port the owner's pairing service is listening on, once mDNS found it. */
    @Volatile
    private var pairingPort: Int = -1

    fun currentPairingPort(): Int = pairingPort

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

    /**
     * Whether this phone was **paired**, not merely whether an identity key exists.
     *
     * F10: the key on disk is the TLS identity the handshake *uses*, and `Pairing` mints it before the handshake so a
     * later arm reads the same key. That made `hasPairingKey()` true after any attempt — including a wrong code —
     * which is how a fresh install showed "paired" for a pairing adbd had refused.
     *
     * The proof is the marker written only after the SPAKE2 exchange succeeds ([PAIRED_MARK]). An install from before
     * the marker existed has a key and no marker; it is migrated by the first successful arm, so an owner who paired
     * with an older build is never asked to pair again.
     */
    fun hasPairingKey(): Boolean = runCatching {
        val dir = pairingDir() ?: return@runCatching false
        // The key's own directory is where the markers live: `pairingKeyFile` is the injected handle a test and the
        // production wiring both use, and the marks are written beside the key by construction.
        val key = pairingKeyFile() ?: return@runCatching false
        val marksDir = key.parentFile ?: File(dir)
        // The credential comes first: a marker without its key is a stale proof (the owner deleted the key, or a
        // forget half-finished), and answering "paired" would let the app build a shell it has no credential for.
        if (!key.isFile || key.length() <= 0) return@runCatching false
        val mark = File(marksDir, PAIRED_MARK)
        if (mark.isFile && mark.length() > 0) return@runCatching true
        // No proof yet. A key this app minted for an attempt that never proved itself is not a pairing:
        // `pair-unproven` is removed only when SPAKE2 succeeds.
        if (File(marksDir, dev.pocketagent.m0c.display.pairing.Pairing.UNPROVEN_MARK).isFile) return@runCatching false
        // A legacy install (paired before the proofs existed) has a real key and no marker of any kind; the next
        // successful arm writes the proof, so a working owner is never asked to pair again.
        true
    }.getOrDefault(false)

    /**
     * Records that the handshake succeeded, which is the only thing "paired" may be based on.
     *
     * Written by [finishPairing] on success, and by a successful arm for an install that predates the marker.
     */
    private fun markPaired() {
        val dir = pairingKeyFile()?.parentFile ?: pairingDir()?.let(::File) ?: return
        runCatching {
            dir.mkdirs()
            File(dir, PAIRED_MARK).writeText("pa-spake2-ok\n" + System.currentTimeMillis())
            File(dir, dev.pocketagent.m0c.display.pairing.Pairing.UNPROVEN_MARK).delete()
        }
    }

    /** The result notice's "retry": the service is already searching, and the page must say so. */
    fun onRetry() {
        if (pairing) return
        pairing = true
        PairingCodeReader.setPairingActive(true)
        mutableState.value = DebugConnectionState.Pairing
        mutableEnding.value = null
    }

    override fun beginPairing() {
        if (pairing) return
        pairing = true
        PairingCodeReader.setPairingActive(true)
        mutableState.value = DebugConnectionState.Pairing
        pairingPort = -1
        // A fresh attempt has no ending: leaving the previous "it expired" here would show it over the new attempt.
        mutableEnding.value = null
        startPairingService()
    }

    fun awaitingCode(): Boolean = pairing

    /**
     * Our own window on the owner's time ran out (or the service was stopped by the system before they finished).
     *
     * Deliberately *not* a failure: nothing was attempted, so there is no wrong code and no dead port to report —
     * the honest state is the one they can retry from, plus a sentence saying the wait is over. It is also the
     * path that makes the platform's limit harmless: by the time the system would act, this already ran.
     */
    fun onWaitExpired() {
        if (!pairing) return
        pairing = false
        PairingCodeReader.setPairingActive(false)
        pairingPort = -1
        stopPairingService()
        // The service may not be running (a wait that expired after the process was recreated, a pairing completed
        // elsewhere): the prompt is cancelled by id as well, so no path can leave the code box in the shade.
        cancelPrompt()
        mutableState.value = if (hasPairingKey()) lastLinkedState() else DebugConnectionState.Unpaired
        announce(PairingNotice.WaitExpired)
    }

    override fun cancelPairing() {
        if (!pairing) return
        pairing = false
        PairingCodeReader.setPairingActive(false)
        pairingPort = -1
        stopPairingService()
        cancelPrompt()
        mutableState.value = if (hasPairingKey()) {
            // A cancel says nothing about the link; keep the last known truth instead of inventing a failure.
            lastLinkedState()
        } else {
            DebugConnectionState.Unpaired
        }
        announce(PairingNotice.Cancelled)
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
        announce(PairingNotice.PortFound(port))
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
            announce(PairingNotice.Failed(PairingFailure.NO_PORT))
            return
        }
        announce(PairingNotice.Working)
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
        PairingCodeReader.setPairingActive(false)
        pairingPort = -1
        if (!result.ok) {
            stopPairingService()
            cancelPrompt()
            val failure = classify(result)
            mutableState.value = if (hasPairingKey()) {
                // A failed attempt does not disconnect an existing pairing.
                lastLinkedState()
            } else {
                DebugConnectionState.Unpaired
            }
            announce(PairingNotice.Failed(failure))
            return
        }
        // Paired: the key is on disk. The prompt asked for a code that has now been accepted, so it goes; the
        // result notice takes its place. (On vivo stopForeground alone left it spinning next to 4712.)
        stopPairingService()
        cancelPrompt()
        // F10: the handshake succeeded, so this is a pairing — recorded before anything claims it (the key alone is
        // not evidence: it exists from before the attempt).
        markPaired()
        announce(PairingNotice.Paired)
        verdictOwed.set(true)
        armAndPublish()
    }

    /**
     * One bounded attempt to build the shell for an existing pairing. Safe to call repeatedly.
     *
     * Single-flight: the two automatic triggers (wireless debugging switched on, a Wi-Fi network appearing)
     * often fire within the same second, and two concurrent arms would each build a shell and the loser's would
     * be registered against a display the winner owns. A second call while one is in flight is a no-op.
     */
    fun armAndPublish() {
        if (!arming.compareAndSet(false, true)) return
        mutableState.value = DebugConnectionState.Connecting
        background {
            try {
                val ok = runCatching { arm() }.getOrDefault(false)
                // An install from before PAIRED_MARK existed proves itself here, by arming. A successful arm is the
                // same evidence as a completed handshake, so an owner who paired with an older build never has to
                // pair again.
                if (ok) runCatching { markPaired() }
                mutableState.value = if (ok) {
                    // F10: "connected" is said only here — after the shell was armed, which includes the probe
                    // that proves it answers. A SPAKE2 success alone is [PairingNotice.Paired], not this.
                    verdictOwed.set(false)
                    announce(PairingNotice.Connected)
                    DebugConnectionState.Ready(DebugConnectionId(UUID.randomUUID().toString()))
                } else {
                    // The last thing said was "the code is right": it must not stand there as if it were the end.
                    if (verdictOwed.getAndSet(false)) announce(PairingNotice.NotConnected)
                    // Not a timeout: the pairing stands, this app just could not build its shell.
                    DebugConnectionState.Disconnected(DebugDisconnectReason.LINK_FAILED)
                }
            } finally {
                arming.set(false)
            }
        }
    }

    /**
     * A shell was built and proved itself outside [armAndPublish]: at start, or by a task that needed a screen.
     *
     * The service arms on those paths itself, and the state here never heard of it: the owner was told "disconnected"
     * over a working connection (5560, 11-24). No notice: nobody asked for a connection just now.
     */
    fun onShellInstalled() {
        when (state.value) {
            is DebugConnectionState.Ready, DebugConnectionState.Connecting, DebugConnectionState.Pairing -> return
            else -> if (hasPairingKey()) {
                mutableState.value = DebugConnectionState.Ready(DebugConnectionId(UUID.randomUUID().toString()))
            }
        }
    }

    /**
     * Starts watching for the two events that should bring a paired link back by themselves.
     *
     * This is what the pairing page's sentence promises — "turn wireless debugging on and it connects" — and
     * without it the promise was a lie: the only triggers were start-up and a task actually building a screen.
     * Idempotent, and [stopAutoRearm] releases the watchers so a stopped app leaves no observer behind.
     */
    fun startAutoRearm() {
        if (rearmWatcher != null) return
        val env = environment() ?: return
        rearmWatcher = env.watch(
            onDebuggingEnabled = { onEnvironmentMayHaveReturned() },
            onWifiAvailable = { onEnvironmentMayHaveReturned() },
            onDebuggingDisabled = {
                // The owner turned it off: say exactly that, not "the link failed". The shell is dead before the
                // state changes, so no task can use it in the window between this callback and the next arm; the
                // service callback also drops the old lease's shell (its displays are reaped by the next task).
                if (state.value !is DebugConnectionState.Unpaired) {
                    runCatching { onTransportLost() }
                    mutableState.value = DebugConnectionState.Disconnected(DebugDisconnectReason.DEBUGGING_DISABLED)
                }
            },
            onWifiLost = {
                // A working link on a Wi-Fi/network that disappeared is not usable any more. Keep the pairing key:
                // when the network or wireless debugging comes back, onWifiAvailable re-arms it.
                if (state.value is DebugConnectionState.Ready) {
                    runCatching { onTransportLost() }
                    mutableState.value = DebugConnectionState.Disconnected(DebugDisconnectReason.LINK_FAILED)
                }
            },
        )
    }

    /** Releases the watchers. Called when the process stops owning the link. */
    fun stopAutoRearm() {
        rearmWatcher?.close()
        rearmWatcher = null
    }

    /**
     * Something that could make a shell buildable again just happened.
     *
     * Only a paired link that is *not* up is retried: an owner who switched wireless debugging on while
     * already connected should not have their working shell replaced.
     */
    private fun onEnvironmentMayHaveReturned() {
        // One check, not two: the key is the precondition for a link existing at all, so "there is a key and the
        // link is down" is the whole condition. Split into two early returns, the key test could never be
        // observed on its own — an unpaired phone is Unpaired, which the second test already rejects — and a
        // guard that can never fire is one nobody can prove is right.
        if (!canAutoRearm()) return
        // Bounded retry: the port adbd ends up listening on is not the one mDNS may still be advertising, and
        // the first attempt after a toggle routinely lands before the new listener exists. Three tries two
        // seconds apart covers that window; giving up quietly after one would look like "still not connected"
        // for no stated reason.
        armWithRetry(attempts = 3, gapMs = 2_000)
    }

    /**
     * Whether an automatic trigger should try to build the shell now.
     *
     * Public so a test can pin the decision directly rather than inferring it from whether an arm happened.
     */
    fun canAutoRearm(): Boolean {
        if (!hasPairingKey()) return false
        val current = state.value
        return current is DebugConnectionState.Disconnected || current is DebugConnectionState.AuthorizationRevoked
    }

    /** Bounded, off-main-thread retry of [armAndPublish]. Stops early as soon as the link is up. */
    private fun armWithRetry(attempts: Int, gapMs: Long) {
        armAndPublish()
        background {
            var remaining = attempts - 1
            while (remaining > 0) {
                if (state.value is DebugConnectionState.Ready) return@background
                if (!hasPairingKey()) return@background
                Thread.sleep(gapMs)
                if (state.value is DebugConnectionState.Ready) return@background
                armAndPublish()
                remaining--
            }
        }
    }

    override suspend fun pair(port: Int, code: CharArray) {
        submitCode(port, code)
    }

    /**
     * The owner pressed "reconnect".
     *
     * With wireless debugging off there is nothing to build and no port that could appear, so this answers
     * [DebugDisconnectReason.DEBUGGING_DISABLED] at once instead of spending the arm's budget on a scan that
     * cannot succeed — the reported symptom was exactly that: a press with no log and a state stuck on
     * "disconnected" for minutes. Every other case goes through the same budgeted, single-flight arm as the task
     * path, so a reconnect cannot be the one entry point without a ten-second answer.
     */
    override suspend fun reconnect() {
        if (!hasPairingKey()) {
            mutableState.value = DebugConnectionState.Unpaired
            return
        }
        if (state.value == DebugConnectionState.Pairing) return
        if (!environment()?.debuggingEnabled().orTrue()) {
            mutableState.value = DebugConnectionState.Disconnected(DebugDisconnectReason.DEBUGGING_DISABLED)
            announce(PairingNotice.Failed(PairingFailure.DEBUGGING_OFF))
            return
        }
        armAndPublish()
    }

    /** Null-safe read of [PairingEnvironment.debuggingEnabled], which the interface cannot default through `?.`. */
    private fun Boolean?.orTrue(): Boolean = this ?: true

    override suspend fun forget() {
        pairing = false
        PairingCodeReader.setPairingActive(false)
        pairingPort = -1
        // The pairing key is the credential; the proof is only how a connection is judged, so both go.
        runCatching { pairingKeyFile()?.delete() }
        runCatching { File(pairingDir() ?: "", PAIRED_CERT).delete() }
        // The proofs go with the key: a forgotten pairing must not be resurrected by a stale marker.
        runCatching { File(pairingDir() ?: "", PAIRED_MARK).delete() }
        runCatching {
            File(pairingDir() ?: "", dev.pocketagent.m0c.display.pairing.Pairing.UNPROVEN_MARK).delete()
        }
        runCatching { clearProof() }
        mutableState.value = DebugConnectionState.Unpaired
        announce(PairingNotice.Forgotten)
    }

    /** The system revoked this phone in its wireless-debugging list; a new pairing is the only way back. */
    fun onAuthorizationRevoked() {
        mutableState.value = DebugConnectionState.AuthorizationRevoked
    }

    /**
     * Wireless debugging was turned off, the network dropped, or the link timed out.
     *
     * F10: this used to move the state only when it was already Ready, so a Connecting state could stay "connecting"
     * after the network was gone. The rule now follows what actually happened:
     *  - a link that was up, or an arm in flight, has lost something: say [reason];
     *  - a link that was never up has lost nothing, and saying "the network dropped" would invent a transition that
     *    never happened — it stays "paired, not linked" (the honesty rule [PairingStateHonestyTest] pins);
     *  - an active pairing attempt owns its own sentence.
     */
    fun onDisconnected(reason: DebugDisconnectReason) {
        when (state.value) {
            DebugConnectionState.Pairing -> return
            is DebugConnectionState.Ready, DebugConnectionState.Connecting ->
                mutableState.value = DebugConnectionState.Disconnected(reason)
            else -> if (hasPairingKey()) mutableState.value = lastLinkedState()
        }
    }

    /**
     * Why one attempt failed, decided on the exception's *type* wherever it can be.
     *
     * F14: the rule used to match words in the detail string, so a failure whose exception carried a different
     * message was classified as "wrong code" or not by luck. A wrong pairing code is a message-authentication
     * failure — `AEADBadTagException` from the encrypted peer-info step, or a SPAKE2 disagreement — and the port
     * being gone is a socket error. Both are unambiguous by type.
     *
     * The text fallback stays for the parts of the handshake that report a reason as a string (`Result(false, "…")`):
     * those have no exception to look at, and dropping the fallback would turn a real wrong-code reply into OTHER.
     */
    internal fun classify(result: Pairing.Result): PairingFailure {
        val failure = result.failure
        if (failure != null) {
            // The cause chain, because a wrapper's class name says nothing about what went wrong inside it.
            var t: Throwable? = failure
            while (t != null) {
                when {
                    t is javax.crypto.AEADBadTagException -> return PairingFailure.WRONG_CODE
                    t is java.net.ConnectException -> return PairingFailure.NO_PORT
                    t is java.net.SocketTimeoutException ||
                        t is java.net.UnknownHostException -> return PairingFailure.NO_PORT
                    else -> t = t.cause
                }
            }
        }
        val detail = result.detail
        return when {
            detail.contains("ConnectException", ignoreCase = true) ||
                detail.contains("SocketTimeout", ignoreCase = true) -> PairingFailure.NO_PORT
            // The handshake's own string reasons, in both languages it writes them in: "配对码被拒绝" is a wrong
            // code, and a rule that only knew English words would report it as OTHER and offer no next step.
            detail.contains("AEADBadTag", ignoreCase = true) ||
                detail.contains("auth", ignoreCase = true) ||
                detail.contains("SPAKE", ignoreCase = true) ||
                detail.contains("pairing", ignoreCase = true) ||
                detail.contains("配对码") ||
                detail.contains("配对失败") -> PairingFailure.WRONG_CODE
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
        /** Written only after a successful SPAKE2 exchange: the evidence that a pairing really happened. */
        private const val PAIRED_MARK = "pair-ok.txt"
        private const val PAIRED_CERT = "pair-cert.pem"
    }
}

/**
 * The two Android signals that mean "a paired link might connect now".
 *
 * An interface rather than two direct registrations because both need system services and real events; with
 * this seam the trigger logic is a JVM test and the Android plumbing is one small class that only forwards.
 */
interface PairingEnvironment {
    fun watch(
        onDebuggingEnabled: () -> Unit,
        onWifiAvailable: () -> Unit,
        onDebuggingDisabled: () -> Unit,
        onWifiLost: () -> Unit,
    ): AutoCloseable

    /**
     * Whether wireless debugging is on **right now**.
     *
     * A watcher answers "did it change"; a reconnect the owner asked for needs "is it on", because when it is off
     * there is nothing to build and no port that could appear. Defaults to "unknown" (true) so an environment that
     * cannot read the setting never blocks an attempt — the attempt's own budget still bounds it.
     */
    fun debuggingEnabled(): Boolean = true
}

/** What the service should show, one notice per step. */
sealed interface PairingNotice {
    data object Working : PairingNotice
    data class PortFound(val port: Int) : PairingNotice
    /**
     * The SPAKE2 handshake succeeded: the code was accepted and the key is on disk.
     *
     * Not the same thing as a working connection (F10): the shell still has to be armed and probed, and a wrong
     * code that *looks* paired is exactly what this distinction exists to prevent. [Connected] is the notice that
     * means the link answered.
     */
    data object Paired : PairingNotice

    /** The code was right, but the shell could not be built straight after. */
    data object NotConnected : PairingNotice

    /** The shell was armed and answered a probe: the pairing is real and usable. */
    data object Connected : PairingNotice
    data object Forgotten : PairingNotice

    /**
     * The wait for a code ended without one: our own [PairingWindow] ran out, or the system stopped the service.
     *
     * Its own notice rather than a [Failed]: nothing was attempted, so there is no code to blame, and the next
     * step is "start again" rather than "check the code you typed".
     */
    data object WaitExpired : PairingNotice
    data object Cancelled : PairingNotice
    data class Failed(val reason: PairingFailure) : PairingNotice
}

/** The three failures an owner can act on differently. */
enum class PairingFailure {
    WRONG_CODE,
    NO_PORT,
    OTHER,

    /**
     * The owner asked to reconnect while wireless debugging is off.
     *
     * Its own value because it is the one failure the owner fixes in one tap (turn the switch on), and telling them
     * "connection failed" would send them looking at their network instead.
     */
    DEBUGGING_OFF,
}
