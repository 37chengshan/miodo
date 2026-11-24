package dev.pocketagent.agent.display

import dev.pocketagent.agent.RunMode

/**
 * What to do when the app escaped to the owner's screen and the pull-back budget is spent.
 *
 * VD-1124 §6. Three modes, three honest answers, and the answer is **one rule** so the session cannot invent a second
 * one:
 *
 *  - **Auto**: ask the owner whether the rest of the task may run on their own screen ([Action.Ask]). The question is
 *    the existing `DegradeNotice`/`answerDegrade` flow — not a new prompt — and a no ends the task with the cause.
 *  - **VirtualOnly**: never touch the owner's screen. Stop with the cause ([Action.Stop]): that mode exists precisely
 *    so "the hidden screen is gone" cannot become a task in front of someone.
 *  - **Foreground**: the run is *already* on the owner's screen, so nothing escaped and nothing is asked
 *    ([Action.Stay]): stopping here would be the app refusing to do the task it was told to do.
 *
 * Why a separate object instead of a branch inside the session: the same question is asked from the loop's handback
 * and (for Auto) has to survive a wait for a person; the rule itself is a pure function of the mode, and the review
 * asked that it not become a second question mechanism.
 */
object EscapePolicy {

    /** The one thing the caller may do. */
    enum class Action {
        /** The run is on the owner's screen already: carry on there. */
        Stay,

        /** Ask whether the rest of the task may run on the owner's screen. */
        Ask,

        /** Do not take the owner's screen: end the task with the cause. */
        Stop,
    }

    /**
     * The action for [mode].
     *
     * [onOwnerScreen] is true for a run that was started on the owner's screen (Foreground, or Auto that already
     * asked): there is nothing left to ask or to protect, and stopping would be the app quitting on purpose.
     */
    fun actionFor(mode: RunMode, onOwnerScreen: Boolean): Action = when {
        onOwnerScreen -> Action.Stay
        mode == RunMode.Foreground -> Action.Stay
        mode == RunMode.VirtualOnly -> Action.Stop
        else -> Action.Ask
    }
}
