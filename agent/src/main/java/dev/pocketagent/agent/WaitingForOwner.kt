package dev.pocketagent.agent

/**
 * Why a run is waiting for the owner, and everything the UI needs to offer them.
 *
 * One value, published by [AgentSession.waitingForOwner] for exactly as long as the wait lasts. Two things make
 * this different from a `Waiting.Handoff` card: the run is still **alive** (its screen, budget and verified steps
 * are kept), and every answer names this specific request, so a button on a stale card cannot resume a newer run.
 *
 * Ported from wangzan101/Mika's `Takeover` [stage/problem pair] and PhoneGo's `ask_user`/`hand_over` (MIT), reshaped
 * for this app's one-value UI contract: Mika publishes `stage` and `problem` separately because its overlay reads
 * them at different rates; here they are one immutable value, which cannot be read half-updated.
 *
 * [actions] is not decoration: a captcha cannot be *answered*, a question cannot be *taken over*, and offering the
 * wrong button is how the owner ends up pressing something that does nothing. The list is what the card may show.
 */
data class WaitingForOwner(
    /**
     * Identifies this wait. Every method that answers takes it (or null for the in-app button), and an answer for a
     * different [waitKey] is refused — the same rule Mika's notification buttons follow.
     */
    val waitKey: Int,
    val kind: Kind,
    /** What is in the way, in the owner's words: the captcha's own words, the payment button's label, the question. */
    val detail: String?,
    /** What the owner can do, in the order the card should offer it. */
    val actions: List<Action>,
    val startedAtMs: Long,
    /**
     * Why a take-over could not move the app, when it could not. The app is still on the task's screen in that case,
     * and the owner is meant to act through the live view instead (VD-INTEGRATION S2: `move-stack` is unverified on
     * API 37 and on OEM builds).
     */
    val problem: Problem? = null,
    val modelQuestion: Boolean = false,
    val choices: List<String> = emptyList(),
) {
    enum class Kind {
        /** A human-verification puzzle: slider, "verify you are human". */
        Captcha,

        /** Sign-in, or a verification code the app sent. */
        Login,

        /** Paying, entering a payment password, or an identity check before it. */
        Payment,

        /** The model asked something only the owner knows. */
        Question,

        /** The gate refused a step and wants a person (no words on screen to name why). */
        Blocked,
    }

    enum class Action {
        /** "I'll take it": move the app to the owner's screen (or tell them it could not be moved). */
        TakeOver,

        /** "Handled it": re-read the screen and carry on in the same run. */
        Handled,

        /** "I finished it myself": verify and end, without acting again. */
        FinishedMyself,

        /** "Skip": nothing happened; continue as if the obstacle were gone. */
        Skip,

        /** Type an answer (only for [Kind.Question]). */
        Answer,

        /** "Cancel the task": the run ends stopped. Always offered. */
        Cancel,
    }

    enum class Problem {
        /** `am display move-stack` was refused, or did not land where it was asked to. */
        MoveToMainFailed,

        /** The app could not be put back on the task's screen, so the run will not carry on there. */
        MoveBackFailed,

        /** The task's own screen is gone; there is nowhere to move back to. */
        NoTaskDisplay,
    }

    /** Where a take-over starts: see [takeOverFrom]. */
    enum class TakeOverFrom { OwnerScreen, TaskDisplay, LostDisplay }

    companion object {
        /**
         * Where a take-over starts. The service's live leases name the task's screen, but a service the system
         * rebound mid-run holds none, and reading that as a Foreground run told the owner the app was on their
         * screen while it was still on the hidden one (11-22, device). The run's own record of its display breaks
         * the tie: the app is out of reach of a move, and the card says so.
         */
        fun takeOverFrom(serviceDisplay: Int, runDisplay: Int): TakeOverFrom = when {
            serviceDisplay != dev.pocketagent.contracts.MAIN_DISPLAY_ID -> TakeOverFrom.TaskDisplay
            runDisplay != dev.pocketagent.contracts.MAIN_DISPLAY_ID -> TakeOverFrom.LostDisplay
            else -> TakeOverFrom.OwnerScreen
        }

        /**
         * What a card may offer for [kind].
         *
         * A question is answered, not taken over: moving the app to the owner's screen would not help them know
         * which account to use. A captcha is taken over *and* skipped, because a person may decide it is not worth
         * it; a payment is never skipped for them (only cancelled), because "skip" there would read as "pay".
         */
        /**
         * Which card a wait opens. A structured reason is a hand-over and wins: need_verification also carries the
         * model's description, and checking the question first turned its Take over card into a reply box (11-22,
         * OCR). A question with no reason is the model asking the owner something.
         */
        fun kindFor(reason: dev.pocketagent.obstacle.HumanReason?, question: String?): Kind = when {
            reason == dev.pocketagent.obstacle.HumanReason.CAPTCHA -> Kind.Captcha
            reason == dev.pocketagent.obstacle.HumanReason.PAYMENT -> Kind.Payment
            reason == dev.pocketagent.obstacle.HumanReason.LOGIN ||
                reason == dev.pocketagent.obstacle.HumanReason.VERIFICATION_CODE -> Kind.Login
            question != null -> Kind.Question
            else -> Kind.Blocked
        }

        fun actionsFor(kind: Kind): List<Action> = when (kind) {
            Kind.Question -> listOf(Action.Answer, Action.Skip, Action.Cancel)
            Kind.Captcha, Kind.Login -> listOf(Action.TakeOver, Action.Handled, Action.FinishedMyself, Action.Skip, Action.Cancel)
            Kind.Payment -> listOf(Action.TakeOver, Action.Handled, Action.Cancel)
            Kind.Blocked -> listOf(Action.TakeOver, Action.Handled, Action.FinishedMyself, Action.Skip, Action.Cancel)
        }
    }
}
