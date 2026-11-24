package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.VirtualDisplayLease
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app a finished task left open on the agent's own screen, and the lease that holds it.
 *
 * tt 11-23: a task that opened an app released its display in `finally`, so the app vanished with it, the live
 * window closed, and the follow-up sentence ran on a brand-new display where that app was not open — the model then
 * asked which app. The screen is the agent's workspace, not the task's scratch pad: a task that ends with an app in
 * front should leave it there for the next sentence.
 *
 * One class owns that decision, because "keep a display alive" is the kind of thing that leaks a helper process and
 * a hidden window forever if any one ending forgets:
 *
 *  - **keep** only a *virtual* lease from a run that ended done with the app in front;
 *  - **reuse** it for the next task only while the lease is still healthy and the app is still on it; otherwise it
 *    is released and the next task gets a fresh display, exactly as before;
 *  - **release** on every other trigger: the owner closing it, the idle timeout, a failed or stopped run, the app
 *    process going away, pairing loss. There is no path that ends a lease's life without running the release, and
 *    a lease is released at most once.
 *
 * Pure JVM: the lease, the health check, the clock and the executor are all injected, so the lifecycle is a replay
 * instead of an emulator run.
 */
class LingeringScreen(
    /** Whether the lease is still usable and [pkg] still has a task on it. Answer from the device layer. */
    private val healthy: (VirtualDisplayLease, String) -> Boolean,
    /** A run starts on a kept screen: reuse is not a lease this object still owns. */
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    /** Runs a release off the caller's thread (the loop's frame, a timer, a UI command). Inline for a test. */
    private val launch: (suspend () -> Unit) -> Unit = { block -> kotlinx.coroutines.runBlocking { block() } },
    /** One line per decision, in the form the owner's logs already use. */
    private val log: (String) -> Unit = {},
) {

    /**
     * What the UI needs to keep the floating window up for a screen no task is driving.
     *
     * [pkg] and [label] are the app that is open, [displayId] the helper's own id, [lease] what the next run may
     * reuse. The lease stays in this holder, so there is exactly one owner of a live resource.
     */
    data class Held(
        val lease: VirtualDisplayLease,
        val pkg: String,
        val label: String,
        val keptAtMs: Long,
        /**
         * Ends the display. The object that made it owns how (it also removes the display's tasks first), so the
         * caller hands the same closure it would have run in its `finally`.
         */
        val close: suspend () -> Unit,
    )

    /** Why a screen was released. Every value is a trigger the spec names, so a log line can say which fired. */
    enum class ReleaseReason {
        /** The owner closed it from the live window. */
        OWNER,

        /** No run for [idleTimeoutMs]. */
        IDLE,

        /** A newer screen replaced this one. */
        REPLACED,

        /** The app's task is gone, or the helper died. */
        PROCESS_GONE,

        /** Pairing was lost: the lease shell went with it. */
        PAIRING_LOST,

        /** A session that is going away. */
        SESSION_CLOSED,
    }

    private val mutable = MutableStateFlow<Held?>(null)

    /** The lingering screen, or null while nothing lingers. The UI collects this. */
    val state: StateFlow<Held?> = mutable.asStateFlow()

    private val lock = Any()

    /** Lease ids already released: the second trigger for one lease must not touch the display again. */
    private val released = HashSet<String>()

    /** The lease a run is driving right now; it is not lingering while it is being used. */
    @Volatile
    private var inUse: String? = null

    /**
     * Keeps [held] for the next task.
     *
     * An unhealthy lease is released immediately instead of being kept: a screen that cannot be reused is a leak
     * that only shows up when the idle timer finally fires.
     */
    fun keep(held: Held): Boolean {
        if (!runCatching { healthy(held.lease, held.pkg) }.getOrDefault(false)) {
            log("vd-linger skip why=unhealthy display=${held.lease.displayId} pkg=${held.pkg}")
            markAndRelease(held, ReleaseReason.PROCESS_GONE)
            return false
        }
        val replaced = synchronized(lock) {
            val previous = mutable.value
            inUse = null
            mutable.value = held
            previous
        }
        // A replaced screen still owns a helper process: releasing it is not optional.
        if (replaced != null && replaced.lease.leaseId != held.lease.leaseId) {
            markAndRelease(replaced, ReleaseReason.REPLACED)
        }
        log("vd-linger keep display=${held.lease.displayId} pkg=${held.pkg} label=${held.label}")
        return true
    }

    /**
     * The screen kept for the next sentence, without taking it (A4's "which apps may be in front").
     *
     * [take] is the only way to *use* one; this is a read, so a run asking what it may be looking at cannot steal
     * the screen another sentence is about to open on.
     */
    fun peek(): Held? = synchronized(lock) { mutable.value }

    /**
     * Hands the lingering screen to a new run, or returns null.
     *
     * Reuse runs the same health check as keeping: a helper that died while the phone sat idle must not be handed
     * to a task that would then act on a display nobody is drawing.
     */
    fun take(): Held? {
        val held: Held
        synchronized(lock) {
            held = mutable.value ?: return null
            if (!runCatching { healthy(held.lease, held.pkg) }.getOrDefault(false)) {
                mutable.value = null
            } else {
                inUse = held.lease.leaseId
                mutable.value = null
                log("vd-linger reuse display=${held.lease.displayId} pkg=${held.pkg}")
                return held
            }
        }
        markAndRelease(held, ReleaseReason.PROCESS_GONE)
        return null
    }

    /**
     * Gives a taken screen back without releasing it.
     *
     * The run ended done with the app in front: it lingers again, with the same lease, so the next sentence sees
     * the screen the task left.
     */
    fun giveBack(held: Held, label: String): Boolean {
        inUse = null
        return keep(held.copy(label = label, keptAtMs = clock()))
    }

    /** The run that took the screen is over and the screen must go (a failure, a stop, an app that left). */
    fun discard(held: Held, reason: ReleaseReason) {
        if (inUse == held.lease.leaseId) inUse = null
        markAndRelease(held, reason)
    }

    /** The idle timer. A screen a run is driving is never idle. */
    fun tick(nowMs: Long = clock()): Boolean {
        val held: Held
        synchronized(lock) {
            val current = mutable.value ?: return false
            if (inUse != null) return false
            if (nowMs - current.keptAtMs < idleTimeoutMs) return false
            mutable.value = null
            held = current
        }
        log("vd-linger idle display=${held.lease.displayId} after=${nowMs - held.keptAtMs}ms")
        markAndRelease(held, ReleaseReason.IDLE)
        return true
    }

    /** The owner closed it, pairing was lost, or the session is going away. */
    fun releaseNow(reason: ReleaseReason): Boolean {
        val held: Held
        synchronized(lock) {
            held = mutable.value ?: return false
            mutable.value = null
        }
        inUse = null
        markAndRelease(held, reason)
        return true
    }

    /** The lease ended by itself (helper death): forget it without trying to end the display a second time. */
    fun forget(leaseId: String) {
        synchronized(lock) {
            val held = mutable.value
            if (held != null && held.lease.leaseId == leaseId) mutable.value = null
            if (inUse == leaseId) inUse = null
        }
    }

    private fun markAndRelease(held: Held, reason: ReleaseReason) {
        val first = synchronized(lock) { released.add(held.lease.leaseId) }
        if (!first) {
            log("vd-linger already-released display=${held.lease.displayId}")
            return
        }
        log("vd-linger release display=${held.lease.displayId} why=${reason.name.lowercase()}")
        launch {
            runCatching { held.close() }
                .onFailure { log("vd-linger release-failed display=${held.lease.displayId} ${it.javaClass.simpleName}") }
        }
    }

    companion object {
        /** Ten minutes without a run: long enough for a follow-up after a pause, short enough not to hold a helper all day. */
        const val IDLE_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
