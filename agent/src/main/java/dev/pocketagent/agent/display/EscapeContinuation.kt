package dev.pocketagent.agent.display

import dev.pocketagent.agent.LaunchAttempt
import dev.pocketagent.agent.SendSettled
import dev.pocketagent.agent.RunContinuation

/**
 * The ordered steps of "finish this escaped task on the owner's screen" (b11 D1).
 *
 * The order is the whole bug: `continueOnMain` launched the target through `launchTargetFromForeground`, which asks
 * `service.currentTaskDisplay()` where to open things. At that moment the task's virtual lease is still bound, so the
 * app was opened **back onto the hidden display** while the new loop observed MAIN. The lease also has to go before
 * the launch (otherwise the platform still believes the task lives there), and the live picture belongs to the old
 * display.
 *
 * This is a value-and-effect object with no Android types: every device touch is an injected lambda, so the sequence
 * is testable with a fake — which is exactly what the coordinator asked for.
 */
class EscapeContinuation(
    /** Stops the live stream and drops the frames belonging to the old display. */
    private val stopStream: () -> Unit,
    /** Releases the task's lease by the existing rules; idempotent. */
    private val releaseLease: suspend () -> Unit,
    /** Records which display the run is on now: take-over and EscapePolicy read it. */
    private val setRunDisplay: (Int) -> Unit,
    /** Opens the app on that same display, and answers what actually happened. */
    private val launch: (displayId: Int) -> LaunchAttempt,
    /** Reads the app in front on a display; null when nothing can be read. */
    private val frontOn: (Int) -> String?,
    /** Builds the second loop for the given display and carries the continuation's facts. */
    private val startSecondLoop: suspend (displayId: Int, LaunchAttempt, RunContinuation, SendSettled) -> LoopResult,
    private val log: (String) -> Unit = {},
) {

    /** Everything the caller needs to know about how a continuation went. */
    sealed interface Outcome {
        /** The task ran a second time on the owner's screen. */
        data class Ran(val result: LoopResult, val launched: LaunchAttempt) : Outcome

        /** The app could not be put in front of the owner; the task ends, with the cause. */
        data class CouldNotStart(val cause: LaunchAttempt, val why: String) : Outcome
    }

    /**
     * Runs the sequence. [alreadySent] / [sendUnknown] come from the earlier loop and are handed to the second one
     * unchanged, so a settled or unknown send is never repeated.
     */
    suspend fun run(
        continuation: RunContinuation,
        settlement: SendSettled,
        mainDisplay: Int = dev.pocketagent.contracts.MAIN_DISPLAY_ID,
    ): Outcome {
        // 1. The old picture belongs to the display the app left; keeping it would show the owner a screen the run
        //    is not looking at any more.
        stopStream()
        // 2. The lease goes before anything is opened: a bound task makes the platform route the launch back to the
        //    hidden display, which is exactly how the run ended up driving MAIN while the app sat elsewhere.
        releaseLease()
        // 3. From here the run *is* on the owner's display; everything that reads it (take-over, the escape rule,
        //    the card) must agree.
        setRunDisplay(mainDisplay)

        val launched = launch(mainDisplay)
        if (launched is LaunchAttempt.Refused) {
            log("vd-escape continuation refused pkg=${launched.pkg} cause=${launched.reason}")
            return Outcome.CouldNotStart(launched, launched.reason.name.lowercase())
        }
        // 4. Confirmed, not assumed: the owner's screen has to actually show the app before a loop drives it.
        val front = frontOn(mainDisplay)
        if (front != null && front != launched.pkg) {
            log("vd-escape continuation not in front pkg=${launched.pkg} front=$front")
            return Outcome.CouldNotStart(
                LaunchAttempt.Refused(launched.pkg, LaunchAttempt.Cause.LAUNCH_FAILED, "front=$front"),
                "not_in_front",
            )
        }
        // 5. Only now the loop: a new engine/observer bound to MAIN, reading the owner's screen from scratch.
        val result = startSecondLoop(mainDisplay, launched, continuation, settlement)
        return Outcome.Ran(result, launched)
    }
}
