package dev.pocketagent.agent.display

import dev.pocketagent.obstacle.HumanReason

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) and HKUDS/PhoneGo (MIT) — waiting for the owner inside one run.
 *
 *   Mika:  app/src/main/java/com/wangzan101/mika/takeover/Takeover.kt (the hand-over exchange)
 *          core/src/main/kotlin/com/wangzan101/mika/core/general/HandleObstacle.kt (naming what is in the way)
 *   PhoneGo: phoneagent/core/agent.py (`ask_user`/`hand_over` wait in the same run, not as a new send)
 *
 * The change this enables is the one the backlog calls the most common wall: a run that needs a person must
 * **wait**, not end. Before this, `ask_user` ended the run and the answer arrived as a brand-new send — which lost
 * the screen it was looking at and started over. Mika keeps the run alive inside its `TaskState.WaitingTakeover`;
 * PhoneGo's `_ask` blocks the same task. This port keeps the run alive the same way.
 *
 * What that costs, and why it is safe:
 *  - the wait must not spend the run's budget, or a slow owner ends a task that was about to finish. The loop
 *    already has [PausableClock] for exactly this (approvals use it), so a wait brackets the same pause;
 *  - a wait must be answerable from outside the run and cancellable by Stop, so [WaitForOwner] is a suspend call
 *    with a resume value rather than a polled flag: Stop cancels the job, and the wait returns at once.
 */

/** What the owner did while a run was waiting. */
sealed interface OwnerAnswer {
    /** "Handled it": the agent reads the screen and carries on with the same task. */
    data object Handled : OwnerAnswer

    /** "I finished it myself": the run verifies and ends without acting again. */
    data object FinishedMyself : OwnerAnswer

    /** "Skip": nothing happened, continue as if the obstacle were gone. */
    data object Skipped : OwnerAnswer

    /** An answer to a question: what the owner typed. */
    data class Said(val text: String) : OwnerAnswer
}

/**
 * The wait itself: blocks until the owner answers, the run is stopped, or [timeoutMs] passes.
 *
 * A timeout is not a failure and not an answer — it hands the run back with the reason, so a task nobody is
 * watching does not sit frozen forever. The budget pause belongs to the caller ([DisplayAgentLoop]) because it is
 * the thing that knows when the wait started.
 */
fun interface WaitForOwner {
    /**
     * Waits for [reason] to be resolved.
     *
     * @param question what was asked, when the wait is a question; null for an obstacle the agent cannot pass.
     * @return the owner's answer, or null when the wait ended without one (timeout or cancellation).
     */
    suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer?

    /**
     * The same wait, with the gate's own words for what stopped the step (TOOLS-1124 c10, requirement 4).
     *
     * A hand-over used to carry only a [HumanReason] or a question, and an engine reason outside those four kinds
     * (`foreground_mismatch`, `target_unobservable`, …) arrived as **null**: the card said "this step needs you" and
     * named nothing, which on 5560 made a misclassified settings row indistinguishable from a real captcha. [detail]
     * is the rule's own wire name — a fact, not a sentence — and the session renders it through its copy table.
     *
     * Defaulted to the two-argument call, so a host (and every test) that predates this still compiles and behaves
     * exactly as before: a host that cannot name the rule is no worse than one that never could.
     */
    suspend fun await(
        reason: HumanReason?,
        question: String?,
        timeoutMs: Long,
        detail: String?,
    ): OwnerAnswer? = await(reason, question, timeoutMs)
    suspend fun ask(question: String, timeoutMs: Long, choices: List<String>): OwnerAnswer? =
        await(null, question, timeoutMs)
}
