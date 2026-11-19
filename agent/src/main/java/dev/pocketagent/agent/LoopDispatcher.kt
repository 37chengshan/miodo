package dev.pocketagent.agent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

/**
 * Where a task's loop runs.
 *
 * The loop blocks: `submit` waits for the owner's approval (up to the TTL) and the observation reads the
 * accessibility tree. Both on the main thread means the approval card cannot be drawn and answered — the run
 * deadlocks against the very person it is waiting for — and every long observation blocks the UI.
 *
 * One thread, not a pool: `observe` and `submit` must stay in order with each other, so two of them running at
 * once would be a bug of its own. A single thread gives that ordering for free and keeps the loop's blocking
 * calls off Main.
 */
object LoopDispatcher {

    /**
     * The one thread every loop runs on.
     *
     * Daemon so a stuck loop cannot keep the process alive after the owner leaves; the session cancels the job
     * explicitly, which is what actually ends a run.
     */
    const val LOOP_THREAD = "pocket-agent-loop"

    val single: CoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, LOOP_THREAD).apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /** True when the calling thread is the loop's own thread (the name may carry a coroutine suffix). */
    fun onLoopThread(): Boolean = Thread.currentThread().name.startsWith(LOOP_THREAD)
}
