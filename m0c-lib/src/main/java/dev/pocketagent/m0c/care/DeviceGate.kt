/*
 * Portions derived from wangzan101/mika (Apache-2.0) — the "wait for unlock" case of TaskGate.
 *
 *   Source:   https://github.com/wangzan101/mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/task/TaskGate.kt (the `locked.value` branch only)
 *   Licence:  Apache-2.0 — full text at third_party/mika/LICENSE, see also NOTICE.
 *
 * Mika's TaskGate also handles a shell going down and the owner moving the task to their own screen; those are
 * other backlog items (W1c, W2a) and are not ported here. What is kept is the one rule this task is about: a
 * guarded step suspends while the phone is locked or dark, resumes by itself after the unlock, and the waiting
 * time is not charged to the run's budget.
 *
 * Deliberate difference: Mika can also try to wake and unlock unattended (a scheduled task holding the PIN).
 * This app never holds credentials, so [DeviceGate] only ever *waits*.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.pocketagent.m0c.care

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a run is doing about the phone, for the task card and for tests. */
enum class GateStatus {
    /** The phone is usable; the run may act. */
    Ready,

    /** Suspended: the phone is locked or dark. Clears by itself when the owner unlocks. */
    WaitingUnlock,
}

/** Why [DeviceGate.awaitUsable] gave up instead of returning "usable". */
enum class GateRefusal {
    /** The phone stayed locked past the per-wait cap. */
    StillLocked,

    /** The run already used its [DeviceGate.MAX_WAITS]. */
    TooManyWaits,
}

/**
 * The one place a run asks "may I touch the screen now?".
 *
 * [locked] is a [StateFlow] so a caller can read it without suspending (the card says "waiting for you to
 * unlock"). [onWaitStart] / [onWaitEnd] bracket the suspension: the loop passes its budget pause in there, so
 * waiting for a person is not charged to the ninety seconds the task may spend — the same rule the approval
 * gate already follows through `PausableClock`.
 *
 * The check is made *before* every guarded step and never after: an action dispatched into a dark screen is
 * dropped by the platform and the engine would then have to report an uncertain dispatch, which is exactly the
 * state this gate exists to prevent.
 */
class DeviceGate(
    private val locked: StateFlow<Boolean>,
    /**
     * Re-reads the platform before deciding. A screen-off broadcast may not have been processed yet, so the
     * flow's last value can be a few hundred milliseconds stale; acting on it would dispatch into the dark.
     */
    private val refresh: () -> Boolean = { locked.value },
    private val onWaitStart: () -> Unit = {},
    private val onWaitEnd: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /** Injected so a test does not really sleep; production passes [delay]. */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    /** How many waits one run may have, as a backstop against a stuck "locked" reading. */
    private val maxWaits: Int = MAX_WAITS,
    /** How long one wait may last before the gate gives up and lets the caller hand the task back. */
    private val waitCapMs: Long = WAIT_CAP_MS,
) {
    private val _status = MutableStateFlow(GateStatus.Ready)
    val status: StateFlow<GateStatus> = _status.asStateFlow()

    /** How many times this run has waited for an unlock; read by the card and by the report. */
    @Volatile
    var waits: Int = 0
        private set

    /** Wall time this run has spent waiting, in milliseconds. The loop removes it from its budget. */
    @Volatile
    var waitedMs: Long = 0L
        private set

    /** Why the last [awaitUsable] gave up, or null when it did not. */
    @Volatile
    var lastRefusal: GateRefusal? = null
        private set

    /**
     * Suspends while the phone is unusable.
     *
     * Returns true when the phone is usable now and the caller may act. Returns false when it is not: the run
     * has used its waits, or the cap elapsed while still locked. A false answer must end the run — a locked
     * phone cannot be driven, and retrying in a loop is how a task burns its whole budget on nothing.
     *
     * A usable phone costs one platform read and never suspends.
     */
    suspend fun awaitUsable(): Boolean {
        if (!blocked()) {
            lastRefusal = null
            return true
        }
        if (waits >= maxWaits) {
            lastRefusal = GateRefusal.TooManyWaits
            return false
        }
        waits++
        val startedAt = clock()
        _status.value = GateStatus.WaitingUnlock
        onWaitStart()
        try {
            while (true) {
                if (clock() - startedAt >= waitCapMs) {
                    lastRefusal = GateRefusal.StillLocked
                    return false
                }
                if (!locked.value) {
                    lastRefusal = null
                    return true
                }
                sleep(POLL_STEP_MS)
                // Re-read the platform, not just the flow: this is the case the polling exists for.
                if (!blocked()) {
                    lastRefusal = null
                    return true
                }
            }
        } finally {
            waitedMs += clock() - startedAt
            _status.value = GateStatus.Ready
            onWaitEnd()
        }
    }

    /** True when the phone is unusable right now. Never suspends. */
    fun blocked(): Boolean = runCatching { refresh() }.getOrDefault(locked.value)

    companion object {
        /** Two waits per run: a task that needs a third unlock is not going to finish unattended. */
        const val MAX_WAITS = 2

        /** Ten minutes: long enough to walk back to the phone, short enough not to hang a run all night. */
        const val WAIT_CAP_MS = 10 * 60_000L

        /** The poll step, matched to [DeviceStateWatcher.POLL_MS]. */
        const val POLL_STEP_MS = 500L
    }
}
