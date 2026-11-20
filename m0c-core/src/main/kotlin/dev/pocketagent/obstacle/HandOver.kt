package dev.pocketagent.obstacle

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the hand-over state machine.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/takeover/Takeover.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Edits of substance, each stated where it happens:
 *   - Mika's `Takeover` owns a coroutine timer that re-notifies the owner every 15 minutes. Here the deadline is
 *     a value ([HandOver.remindAtMs]) the session's own scheduler checks: this class stays pure, and the "waiting
 *     is never a failure" rule is a property a test can assert without a clock.
 *   - the web-tab branch (`showWeb`/`returnWeb`) is not ported: there is no built-in browser in this app.
 *   - muting the handed-over app's audio (`setSound`) is not ported: W1d owns muting, and coupling the two would
 *     make either one unusable alone.
 *   - Mika's `TakeoverQueue` (several tasks taking turns on the owner's screen) is not ported: this app runs one
 *     task at a time. The rule it protected — only one thing on the owner's screen — is true by construction.
 *
 * What is kept is the part that is easy to get wrong and expensive on a phone: neither "waiting for the owner"
 * nor "the owner is using it" may end the run or spend its budget, a move that failed leaves the task where it
 * was (never on a screen nobody is looking at), and every answer belongs to one specific request ([waitKey]) so a
 * late button press from an older request cannot resume a newer one.
 */

/** How a hand-over currently stands. */
enum class HandOverStage {
    /** No request: the task is running on its own. */
    None,

    /** The owner was asked and has not taken it yet. The task is frozen here; this wait is not a failure. */
    Waiting,

    /** The owner has the app on their own screen. The task is frozen and its budget paused. */
    HandedOver,
}

/** What went wrong, if anything. The task keeps its screen when a move fails: it is never moved twice by accident. */
enum class HandOverProblem {
    /** Moving the task to the owner's screen was refused (`am display move-stack` is unverified on API 37/OEMs). */
    MoveToMainFailed,

    /** Moving it back to the task's own screen was refused. The owner can finish by hand; the run must not act there. */
    MoveBackFailed,

    /** The task's own screen is gone (the display was released): there is nowhere to move back to. */
    NoTaskDisplay,

    /** The task disappeared while the owner had it (they finished and closed it). */
    TaskGone,
}

/** Where the owner is in the exchange. */
enum class HandOverAnswer {
    /** "Handled it" — the agent reads the screen and carries on with the same task. */
    Handled,

    /** "I finished it myself" — the agent verifies and ends, without acting again. */
    FinishedMyself,

    /** "Skip" — nothing happened; the agent continues as if the obstacle were gone. */
    Skipped,

    /** "Cancel the task" — the run ends stopped. */
    Cancelled,
}

/**
 * What carrying out an answer requires, decided by the state machine so the caller cannot forget a step.
 *
 * [moveBack] is true for the answers that must put the app back on the task's screen before the agent may act
 * again: `Handled` and `FinishedMyself`. `Skipped` never moved anything, and `Cancelled` leaves the app where the
 * owner can see it (Mika: "不从用户眼前抽走").
 */
data class HandOverDecision(
    val answer: HandOverAnswer,
    val moveBack: Boolean,
    /** True when the app is already on the owner's screen for the whole run, so there is nothing to move back. */
    val nothingToMove: Boolean,
)

/**
 * One request to hand the screen over.
 *
 * [waitKey] identifies it: every answer carries the key of the request it is answering, and an answer for an
 * older request is refused rather than applied — a button on a stale card must never resume a newer run.
 */
data class HandOver(
    val waitKey: Int,
    val reason: HumanReason?,
    /** What the screen showed, in the owner's terms (a captcha's own words, a payment button's label). */
    val detail: String?,
    val handOverAtMs: Long,
    val remindAtMs: Long,
    val stage: HandOverStage = HandOverStage.Waiting,
    val problem: HandOverProblem? = null,
    /** Whether the app itself runs on the owner's screen: there is nothing to move, so a hand-over is only waiting. */
    val onOwnScreen: Boolean = false,
)

/**
 * The state machine.
 *
 * Its rules are the ones Mika's `Takeover` enforces, in the same order:
 *
 *  - a request starts `Waiting`; a person taking it starts `HandedOver` *before* anything is moved, so a watcher
 *    that sees the app leave the task's screen does not conclude the owner took it by accident;
 *  - a failed move goes back to `Waiting` with [HandOverProblem.MoveToMainFailed] — the task keeps running where
 *    it was, and the owner is told to use the live screen instead of nothing happening;
 *  - answering `Handled`/`FinishedMyself` moves the task back first, and if that fails the answer is refused with
 *    [HandOverProblem.MoveBackFailed]: carrying on while the app sits on the owner's screen would have the agent
 *    acting on a screen a person is using;
 *  - `Skipped` never moves anything (Mika: "没有发生交回") and never claims the app was handled;
 *  - ending the wait (any other state) releases everything and refuses later answers.
 *
 * Pure: every method answers what to do, and the caller performs it. That is what makes the refusals testable.
 */
class HandOverState(
    private val remindAfterMs: Long = REMIND_AFTER_MS,
) {
    var current: HandOver? = null
        private set

    /** The next wait key. Monotonic per session, so an old card's key can never match a new request. */
    private var nextKey = 0

    val stage: HandOverStage get() = current?.stage ?: HandOverStage.None
    val waiting: Boolean get() = stage == HandOverStage.Waiting
    val handedOver: Boolean get() = stage == HandOverStage.HandedOver

    /**
     * Asks for a hand-over and returns the request. Replaces any previous one — a task reports one obstacle at a
     * time, and a second obstacle means the first is gone.
     */
    fun request(reason: HumanReason?, detail: String?, nowMs: Long, onOwnScreen: Boolean = false): HandOver {
        val request = HandOver(
            waitKey = ++nextKey,
            reason = reason,
            detail = detail,
            handOverAtMs = nowMs,
            remindAtMs = nowMs + remindAfterMs,
            onOwnScreen = onOwnScreen,
        )
        current = request
        return request
    }

    /**
     * "I'll take it": the move to the owner's screen may start. Returns false when there is nothing to take, or the
     * key belongs to an older request.
     *
     * The stage moves to [HandOverStage.HandedOver] here, before the caller moves anything: if the move then fails,
     * [moveFailed] puts it back, and a watcher reading the stage in between must not read "still waiting" for an
     * app that is already on its way to the person.
     */
    fun take(key: Int?, nowMs: Long): HandOver? {
        val request = current ?: return null
        if (request.stage != HandOverStage.Waiting || !matches(request, key)) return null
        val taken = request.copy(stage = HandOverStage.HandedOver, problem = null, handOverAtMs = nowMs, remindAtMs = Long.MAX_VALUE)
        current = taken
        return taken
    }

    /** The move was refused: back to waiting, with the reason the owner needs to read. */
    fun moveFailed(problem: HandOverProblem): HandOver? {
        val request = current ?: return null
        current = request.copy(stage = HandOverStage.Waiting, problem = problem)
        return current
    }

    /**
     * The owner answered. Returns what to carry out, or null when the answer does not apply (a stale key, or no
     * request at all).
     *
     * The request is **not** cleared here: the caller performs [HandOverDecision.moveBack] and then calls
     * [confirmed]. That order is the whole point — a task reported as handed back while its app is still on the
     * owner's screen would have the agent driving a screen a person is using.
     */
    fun answer(key: Int?, answer: HandOverAnswer): HandOverDecision? {
        val request = current ?: return null
        if (!matches(request, key)) return null
        if (request.stage == HandOverStage.None) return null
        return HandOverDecision(
            answer = answer,
            moveBack = answer == HandOverAnswer.Handled || answer == HandOverAnswer.FinishedMyself,
            nothingToMove = request.onOwnScreen,
        )
    }

    /** The answer was carried out (including any move back): the request is over. */
    fun confirmed(): HandOver? {
        val request = current ?: return null
        current = null
        return request
    }

    /** The wait is over for another reason (the run ended, the owner cancelled, the task closed): release it. */
    fun end(): HandOver? {
        val request = current ?: return null
        current = null
        return request
    }

    /** Whether the reminder is due; a page checks this on its own slow tick, so waiting needs no timer here. */
    fun reminderDue(nowMs: Long): Boolean {
        val request = current ?: return false
        return request.stage == HandOverStage.Waiting && nowMs >= request.remindAtMs
    }

    /** Applies a reminder: the next one is [remindAfterMs] later, and the wait is unchanged otherwise. */
    fun reminded(nowMs: Long): HandOver? {
        val request = current ?: return null
        if (request.stage != HandOverStage.Waiting) return request
        current = request.copy(remindAtMs = nowMs + remindAfterMs)
        return current
    }

    private fun matches(request: HandOver, key: Int?): Boolean = key == null || key == request.waitKey

    companion object {
        /** Mika's interval: an unanswered hand-over is re-announced, never failed. Fifteen minutes. */
        const val REMIND_AFTER_MS = 15L * 60 * 1000
    }
}
