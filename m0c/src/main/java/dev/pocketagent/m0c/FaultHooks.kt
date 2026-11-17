package dev.pocketagent.m0c

import android.os.Process
import android.util.Log
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Stage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Debug-only in-process fault injection:
 * - `authorized` kills right after that journal line is persisted;
 * - `dispatched` kills after the physical send event;
 * - `barrier=dispatched` blocks after the DISPATCHED line until `cmd release`;
 * - `delayGestureMs` delays the gesture completion callback beyond the wait.
 */
object FaultHooks {
    @Volatile
    private var killAfter: Stage? = null

    @Volatile
    private var barrierAfterDispatched = false

    @Volatile
    var gestureCallbackDelayMs: Long = 0L
        private set

    @Volatile
    var onBarrier: (() -> Unit)? = null

    @Volatile
    private var pauseAfterFinal = false
    @Volatile
    private var pauseAdmission = false
    private var finalLatch: CountDownLatch? = null
    private var admissionLatch: CountDownLatch? = null
    @Volatile
    var onPause: ((String) -> Unit)? = null

    @Volatile
    private var barrierActionId: String? = null

    private val lock = Any()
    private var barrierLatch: CountDownLatch? = null

    fun configure(
        stageName: String?,
        barrier: Boolean,
        delayGestureMs: Long,
        barrierActionId: String? = null,
        pauseFinal: Boolean = false,
        pauseAdmission: Boolean = false,
    ) {
        killAfter = stageName?.takeIf { it.isNotBlank() }?.let { Stage.fromWire(it) }
        synchronized(lock) {
            barrierAfterDispatched = barrier
            barrierLatch = if (barrier) CountDownLatch(1) else null
        }
        gestureCallbackDelayMs = delayGestureMs.coerceAtLeast(0L)
        this.barrierActionId = barrierActionId
        synchronized(lock) {
            this.pauseAfterFinal = pauseFinal
            this.pauseAdmission = pauseAdmission
            finalLatch = if (pauseFinal) CountDownLatch(1) else null
            admissionLatch = if (pauseAdmission) CountDownLatch(1) else null
        }
        Log.i(
            M0cService.TAG,
            "fault configured kill=${killAfter?.wire} barrier=$barrier delayGestureMs=$delayGestureMs",
        )
    }

    fun clear() {
        killAfter = null
        synchronized(lock) {
            barrierAfterDispatched = false
            barrierLatch?.countDown()
            barrierLatch = null
        }
        barrierActionId = null
        gestureCallbackDelayMs = 0L
        onBarrier = null
        synchronized(lock) {
            pauseAfterFinal = false
            pauseAdmission = false
            finalLatch?.countDown()
            admissionLatch?.countDown()
            finalLatch = null
            admissionLatch = null
        }
    }

    fun releaseBarrier() {
        Log.i(M0cService.TAG, "fault-barrier-release")
        synchronized(lock) { barrierLatch?.countDown() }
    }

    fun afterFinalObservation(actionId: String) {
        if (!BuildConfig.DEBUG) return
        val latch = synchronized(lock) {
            if (!pauseAfterFinal) return
            if (barrierActionId != null && actionId != barrierActionId) return
            finalLatch
        }
        Log.i(M0cService.TAG, "fault-after-final-held")
        onPause?.invoke("after-final")
        latch?.await(20, TimeUnit.SECONDS)
    }

    fun releaseFinalObservation() {
        synchronized(lock) { finalLatch?.countDown() }
    }

    fun afterAdmission(actionId: String) {
        if (!BuildConfig.DEBUG) return
        val latch = synchronized(lock) {
            if (!pauseAdmission) return
            if (barrierActionId != null && actionId != barrierActionId) return
            admissionLatch
        }
        Log.i(M0cService.TAG, "fault-admission-held")
        onPause?.invoke("admission")
        latch?.await(20, TimeUnit.SECONDS)
    }

    fun releaseAdmission() {
        synchronized(lock) { admissionLatch?.countDown() }
    }

    /** Barrier at the final commit point, after backend preparation. */
    fun afterPreparation(actionId: String) {
        if (!BuildConfig.DEBUG || !barrierAfterDispatched) return
        if (barrierActionId != null && actionId != barrierActionId) return
        Log.i(M0cService.TAG, "fault-barrier-claim-held")
        onBarrier?.invoke()
        synchronized(lock) { barrierLatch }?.await(20, TimeUnit.SECONDS)
    }

    fun afterJournal(event: JournalEvent) {
        if (!BuildConfig.DEBUG) return
        if (event.stage == Stage.DISPATCHED) return
        if (killAfter == event.stage) killNow("journal:${event.stage.wire}")
    }

    fun killsAfterDispatch(): Boolean = killAfter == Stage.DISPATCHED

    fun afterDispatch(actionId: String) {
        if (!BuildConfig.DEBUG) return
        if (killAfter != Stage.DISPATCHED) return
        if (actionId.contains("-set-text-")) return
        killNow("dispatch:${Stage.DISPATCHED.wire}")
    }

    private fun killNow(where: String) {
        Log.i(M0cService.TAG, "fault-kill where=$where pid=${Process.myPid()}")
        Process.killProcess(Process.myPid())
    }
}

class HookedJournalStore(private val delegate: JournalStore) : JournalStore {
    override fun append(event: JournalEvent) {
        delegate.append(event)
        FaultHooks.afterJournal(event)
    }

    override fun readAll(): List<JournalEvent> = delegate.readAll()
}
