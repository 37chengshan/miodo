package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ScreenSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Event-driven screen-settle and condition waiter for [GateScreenPort].
 *
 * Replaces the no-op `waitStable` with Mika's quiet-window approach: wait until the host's live accessibility
 * content version has stayed unchanged for [quietMs], bounded by a hard `timeoutMs` cap so a constantly animating
 * screen never stalls the loop. Uses cancellable [sleep] (`kotlinx.coroutines.delay` in production) so Stop cancels
 * the wait immediately.
 *
 * When [contentVersion] returns `null` (for example in unit tests that do not wire an accessibility service),
 * [waitStable] returns `true` immediately without sleeping so fake-clock tests stay instant and deterministic.
 */
internal class ScreenQuietWaiter(
    private val contentVersion: () -> Long?,
    private val quietMs: Long = DEFAULT_QUIET_MS,
    private val pollMs: Long = DEFAULT_POLL_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: suspend (Long) -> Unit = { ms -> delay(ms) },
) {
    /** Cancellable short wait routed through [sleep] so fake-clock tests advance deterministically. */
    suspend fun pause(ms: Long) {
        if (ms > 0L) sleep(ms)
    }

    /**
     * Waits until [contentVersion] stays unchanged for [quietMs], or returns `false` when [timeoutMs] expires first.
     */
    suspend fun waitStable(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L) return true
        var lastVersion = contentVersion() ?: return true
        val start = nowMs()
        val deadline = start + timeoutMs
        var lastChangeAt = start
        while (true) {
            val now = nowMs()
            val curVersion = contentVersion() ?: return true
            if (curVersion != lastVersion) {
                lastVersion = curVersion
                lastChangeAt = now
            }
            val quietFor = now - lastChangeAt
            if (quietFor >= quietMs) return true
            val remaining = deadline - now
            if (remaining <= 0L) return false
            val step = minOf(quietMs - quietFor, remaining).coerceIn(1L, pollMs)
            sleep(step)
        }
    }

    /**
     * Waits for one of Mika's `phone_wait` conditions (`stable`, `appear`, `disappear`, `activity`) up to [timeoutMs].
     */
    suspend fun waitFor(
        condition: String,
        value: String?,
        timeoutMs: Long,
        peek: suspend () -> ScreenSnapshot,
        hasActivity: (String) -> Boolean,
    ): Boolean {
        if (condition == "stable") return waitStable(timeoutMs)
        val wanted = value?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val deadline = nowMs() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val matched = when (condition) {
                "appear" -> peek().elements.any { it.name.contains(wanted, ignoreCase = true) }
                "disappear" -> peek().elements.none { it.name.contains(wanted, ignoreCase = true) }
                "activity" -> hasActivity(wanted)
                else -> return false
            }
            if (matched) return true
            val remaining = deadline - nowMs()
            if (remaining <= 0L) return false
            sleep(minOf(remaining, WAIT_FOR_POLL_MS).coerceAtLeast(1L))
            if (nowMs() >= deadline) return false
        }
    }

    companion object {
        /** Quiet window tuned for fast post-action settle (~15 frames at 60Hz with zero a11y events). */
        const val DEFAULT_QUIET_MS = 200L

        /** Polling cadence for [waitStable] (inside Mika's 10–100 ms range). */
        const val DEFAULT_POLL_MS = 40L

        /** Polling cadence for `appear`/`disappear`/`activity` checks. */
        const val WAIT_FOR_POLL_MS = 80L
    }
}
