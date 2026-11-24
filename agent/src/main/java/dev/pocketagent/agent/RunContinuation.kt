package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopResult

/**
 * What a run that moves to the owner's screen takes with it (b10, item 1).
 *
 * The owner agreed to "finish it on my screen". That is a *continuation*, not a restart: the work already verified
 * must not be done again, and anything already sent must not be sent twice. Nothing else can express that — the
 * loop bound to the hidden display is gone, and a new loop started from the original sentence would redo the plan.
 *
 * What is deliberately **not** carried: the old observations, refs and stamps. Those describe a display that no
 * longer holds the app; the new run reads the owner's screen afresh, which is what keeps it honest.
 */
data class RunContinuation(
    /** Verified steps, in order, as the record has them. Never replayed. */
    val done: List<String> = emptyList(),
    /**
     * True when this run has already had something settled as sent.
     *
     * A continuation must not send again on the strength of a fresh screen: the message that may or may not have
     * gone out is already the owner's problem, and the new loop is not allowed to make it twice. See
     * [SendSettled.verdict]: with this true, a second send is refused rather than repeated.
     */
    val alreadySent: Boolean = false,
    /**
     * True when the earlier loop ended with an *unknown* send outcome.
     *
     * Kept apart from [alreadySent] because it is the one fact that must survive even a restart: "it may or may not
     * have been sent" is never re-attempted, and the continuation ends saying so instead of running the send again.
     */
    val sendUnknown: Boolean = false,
) {
    /**
     * The sentence the continuation is asked to finish, given the plan's own goal.
     *
     * It says what is already done in the same shape the resume path uses (`ResumeAlreadyDone`), so the model reads
     * one convention rather than two: "these are behind you; finish the rest".
     */
    fun goalFor(goal: String, alreadyDone: String): String =
        if (done.isEmpty()) goal else goal + "\n\n" + alreadyDone

    companion object {
        /** Builds the continuation from a loop result that ended the run. */
        fun of(result: LoopResult, record: List<String> = emptyList()): RunContinuation {
            val unknown = result is LoopResult.HandedBack &&
                result.reason == dev.pocketagent.agent.display.LoopHandback.UNCERTAIN
            return RunContinuation(done = record, alreadySent = unknown, sendUnknown = unknown)
        }
    }
}
