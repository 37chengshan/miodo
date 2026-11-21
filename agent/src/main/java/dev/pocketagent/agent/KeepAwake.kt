package dev.pocketagent.agent

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — keeping the screen on while a task runs.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/KeepAwake.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Edits: this app has no `TaskState.Held` (no capacity queue), so "still working" is exactly `Running`; and the
 * state it reads is this app's [TaskState] rather than Mika's. Everything else — the grace period, the shared
 * lease, the level and the hold ceiling — is unchanged, and the reasons are Mika's, still true here.
 */

/** How the screen lock is held; a test swaps this so the rule can be checked without a device. */
interface WakeLockPort {
    fun acquire()
    fun release()
}

/**
 * The screen does not go dark while a task runs: hold a screen wake lock, without changing any system setting or
 * the brightness.
 *
 * Once the screen goes dark the system discards injected touches and then locks, so the agent must keep it awake
 * while it works. The owner is not looking, so the screen does not need to be bright: the system's own timeout
 * still dims it (see [ScreenWakeLock]).
 *
 * Held while [TaskState.Running]. Every other state gets a grace period ([GRACE_MS]) instead of an immediate
 * release, because the owner is probably about to act; [close] is what releases immediately. A task that runs after
 * the owner pressed power still lets the screen go dark (no `ACQUIRE_CAUSES_WAKEUP`), and the gate then waits for
 * an unlock.
 */
class KeepAwake(private val lock: WakeLockPort, private val scope: CoroutineScope) {
    private var held = false
    private var pendingRelease: Job? = null
    private var closed = false

    @Synchronized
    fun onState(state: TaskState) {
        if (closed) return
        when (state) {
            // Every other state (needs you, your turn, done, failed, stopped) is not "working": it gets the grace
            // period, so the screen does not go dark in the owner's hands while they read the result.
            TaskState.Running -> hold()
            else -> releaseLater()
        }
    }

    private fun hold() {
        pendingRelease?.cancel()
        pendingRelease = null
        if (!held) {
            lock.acquire()
            held = true
        }
    }

    private fun releaseLater() {
        if (held && pendingRelease == null) {
            pendingRelease = scope.launch {
                delay(GRACE_MS)
                synchronized(this@KeepAwake) {
                    pendingRelease = null
                    release()
                }
            }
        }
    }

    @Synchronized
    fun release() {
        pendingRelease?.cancel()
        pendingRelease = null
        if (held) {
            lock.release()
            held = false
        }
    }

    /** The task is over: release, and ignore any state that arrives later from a background coroutine. */
    @Synchronized
    fun close() {
        closed = true
        release()
    }

    companion object {
        const val GRACE_MS = 30_000L
    }
}

/**
 * One screen lock shared by several tasks: each takes a [lease], the first holder acquires, the last one to let go
 * releases. A lease remembers whether it holds, so a repeated acquire or release is not counted twice.
 */
class SharedWakeLock(private val lock: WakeLockPort) {
    private var count = 0

    fun lease(): WakeLockPort = object : WakeLockPort {
        private var held = false

        override fun acquire() {
            synchronized(this@SharedWakeLock) {
                if (held) return
                held = true
                if (count++ == 0) lock.acquire()
            }
        }

        override fun release() {
            synchronized(this@SharedWakeLock) {
                if (!held) return
                held = false
                if (--count == 0) lock.release()
            }
        }
    }
}

/**
 * `SCREEN_DIM_WAKE_LOCK`: the screen stays on, the system still dims it after the owner's timeout, and touching it
 * restores the brightness. No system brightness change and no raise.
 *
 * The level is deprecated in favour of a window's `FLAG_KEEP_SCREEN_ON`, but this agent has no window of its own
 * while it runs in the background, and a foreground service's lock still works. Kept for that reason, as in Mika.
 */
class ScreenWakeLock(context: Context) : WakeLockPort {
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(LEVEL, "PocketAgent:task")
        .apply { setReferenceCounted(false) }

    override fun acquire() = lock.acquire(MAX_HOLD_MS)
    override fun release() {
        if (lock.isHeld) lock.release()
    }

    companion object {
        /** Keep the screen lit but let the system dim it on its own timeout. */
        @Suppress("DEPRECATION")
        const val LEVEL = PowerManager.SCREEN_DIM_WAKE_LOCK

        /** A ceiling, so a path that forgets to release cannot hold the screen for longer than a task may run. */
        private const val MAX_HOLD_MS = 6 * 60 * 60 * 1000L
    }
}
