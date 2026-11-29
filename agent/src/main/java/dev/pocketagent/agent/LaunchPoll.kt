package dev.pocketagent.agent

import kotlinx.coroutines.delay

/**
 * Review #3 (d): the front-window poll after a launch, cancellable on the Mika path.
 *
 * `openAppDuringRun` used a bare `Thread.sleep` inside a suspend call: Stop cancelled the coroutine, but the poll
 * kept a loop thread asleep for up to [OPEN_APP_WAIT_MS]. This awaits the same fact with a suspending pause, and
 * asks the caller before every read so Stop, the session's own liveness and the deadline all win.
 *
 * The synchronous old-loop caller keeps its own blocking loop; only the path handed to Mika uses this.
 */
object LaunchPoll {

    /** How often the front package is read while waiting for a launch to land. */
    const val POLL_MS = 100L

    /**
     * Waits until [front] answers [pkg], or [deadline] passes / [continueWaiting] turns false.
     *
     * Returns the last answer (which may be a different package), so the caller can log what was actually in front.
     */
    suspend fun awaitFront(
        pkg: String,
        deadline: Long,
        now: () -> Long,
        front: () -> String?,
        pause: suspend (Long) -> Unit = { delay(it) },
        continueWaiting: () -> Boolean = { true },
    ): String? {
        var last: String? = null
        while (now() < deadline) {
            if (!continueWaiting()) return last
            last = front()
            if (last == pkg) return last
            pause(POLL_MS)
        }
        return last
    }
}
