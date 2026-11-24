package dev.pocketagent.agent.display

import dev.pocketagent.agent.RunMode

/**
 * What the session does after the app escaped to the owner's screen and the pull-back budget is spent.
 *
 * VD-1124 §6, corrected (b10): the earlier code returned [EscapePolicy.Action.Ask] and then, when the owner said
 * yes, ended the run with `HandedBack(ESCAPED_TO_MAIN, detail = "resume_on_main")`. The button was a dead end: the
 * owner had just agreed to have the rest of the task run on their screen, and the task stopped anyway.
 *
 * The decision is still one pure rule ([EscapePolicy.actionFor]); this value says what the *outcome* of asking is,
 * so the session and its tests cannot disagree about it:
 *
 *  - [ContinueOnMain] — the rest of the run happens on the owner's display, from a fresh read of it, with the work
 *    already verified carried over (see `RunContinuation`). This is what a "yes" means.
 *  - [Stop] — end with the cause and touch nothing: VirtualOnly always, and a "no" in Auto.
 *  - [CarryOn] — the run never left the screen it is using (Foreground, or Auto already on the owner's screen): its
 *    own ending stands and nothing is asked.
 */
sealed interface EscapeOutcome {
    /** The owner agreed: rebuild the run on the owner's display and finish the task there. */
    data object ContinueOnMain : EscapeOutcome

    /** End the task with the cause; nothing on the owner's screen is touched. */
    data class Stop(val declined: Boolean) : EscapeOutcome

    /** Nothing escaped from the screen in use: the run's own result stands. */
    data object CarryOn : EscapeOutcome

    companion object {
        /**
         * The outcome of an escape, given the answer when there was a question.
         *
         * [onOwnerScreen] is where the run was drawing before the escape; [answer] is null when nobody was asked.
         * Pure on purpose — this is the rule the b10 report is about, and it has to be testable without a device.
         */
        fun resolve(mode: RunMode, onOwnerScreen: Boolean, answer: Boolean?): EscapeOutcome =
            when (EscapePolicy.actionFor(mode, onOwnerScreen)) {
                EscapePolicy.Action.Stay -> CarryOn
                EscapePolicy.Action.Stop -> Stop(declined = false)
                EscapePolicy.Action.Ask -> if (answer == true) ContinueOnMain else Stop(declined = true)
            }
    }
}
