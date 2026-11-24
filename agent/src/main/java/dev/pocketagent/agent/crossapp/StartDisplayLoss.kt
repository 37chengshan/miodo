package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.DegradeCause
import dev.pocketagent.agent.RunMode

/**
 * b19 item 1: what a staged task does when the hidden display is lost **before its first stage starts**.
 *
 * This is the same event as a display lost mid-stage and must get the same answer, but the code path is different:
 * there is no loop yet, no engine, no observer, and nothing has been done — so a "yes" starts the stages on the
 * owner's screen from stage 0, and a "no" leaves nothing to clean up. Before this rule that shape ended with
 * DISPLAY_LOST without ever asking, which is a task the owner would have been glad to finish.
 *
 * Pure on purpose: the session reads the mode and, if needed, the answer; this says what that means.
 */
object StartDisplayLoss {

    /** What to do when the display the staged task was given is already gone. */
    sealed interface Action {
        /** Ask the owner (Auto). Nothing has run; a yes starts at stage 0 on their screen. */
        data object Ask : Action

        /** Stop and say the hidden screen is gone. */
        data class Stop(val cause: DegradeCause) : Action
    }

    fun decide(mode: RunMode): Action = when (mode) {
        // Never takes the owner's screen, so there is no question it may ask: say what happened and stop.
        RunMode.VirtualOnly -> Action.Stop(DegradeCause.DISCONNECTED)
        // Already on the owner's screen by request: a display it never wanted going away is not its problem, and
        // nothing was lost — the stages simply run there.
        RunMode.Foreground -> Action.Stop(DegradeCause.DISCONNECTED)
        // Hidden screen first, and it could not be had: the one question Auto always asks.
        RunMode.Auto -> Action.Ask
    }

    /**
     * What the answer means, once given.
     *
     * [answer] is null when nobody was asked (VirtualOnly, Foreground): those never run on MAIN from an ask.
     */
    fun continueOnMainInStart(mode: RunMode, answer: Boolean?): Boolean =
        mode == RunMode.Auto && answer == true
}
