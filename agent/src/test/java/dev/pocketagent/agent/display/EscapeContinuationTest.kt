package dev.pocketagent.agent.display

import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.RunContinuation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b10 item 1: the escape question is not a dead end.
 *
 * What was wrong: Auto asked "may I use your screen", the owner said yes, and the run ended anyway with
 * `HandedBack(ESCAPED_TO_MAIN, detail = "resume_on_main")`. The button promised the rest of the task and delivered a
 * stop. These pin the decision as a value so the session cannot re-derive it wrongly, and pin what a continuation
 * carries so "do not redo it" is not a comment.
 */
class EscapeContinuationTest {

    // ---- the decision ------------------------------------------------------------------------------

    @Test
    fun anOwnerWhoSaidYesContinuesOnTheirScreen() {
        assertEquals(EscapeOutcome.ContinueOnMain, EscapeOutcome.resolve(RunMode.Auto, onOwnerScreen = false, answer = true))
    }

    @Test
    fun anOwnerWhoSaidNoStopsAndIsNotAFailure() {
        assertEquals(EscapeOutcome.Stop(declined = true), EscapeOutcome.resolve(RunMode.Auto, onOwnerScreen = false, answer = false))
    }

    @Test
    fun nobodyAskedMeansTheRunNeverLeftItsScreen() {
        assertEquals(EscapeOutcome.CarryOn, EscapeOutcome.resolve(RunMode.Foreground, onOwnerScreen = true, answer = null))
        assertEquals(EscapeOutcome.CarryOn, EscapeOutcome.resolve(RunMode.Auto, onOwnerScreen = true, answer = null))
    }

    @Test
    fun virtualOnlyNeverAsksAndNeverContinues() {
        // The mode exists so "the hidden screen is gone" cannot become a task in front of someone.
        assertEquals(EscapeOutcome.Stop(declined = false), EscapeOutcome.resolve(RunMode.VirtualOnly, onOwnerScreen = false, answer = null))
        // Not even a "yes" can talk this mode into the owner's screen: nobody is asked, so nobody can answer one.
        assertEquals(EscapeOutcome.Stop(declined = false), EscapeOutcome.resolve(RunMode.VirtualOnly, onOwnerScreen = false, answer = true))
    }

    // ---- what a continuation carries ---------------------------------------------------------------

    @Test
    fun aContinuationCarriesTheVerifiedStepsIntoItsGoal() {
        val c = RunContinuation(done = listOf("opened Settings", "read the version"))
        // The template is the app's own resume line, already rendered by the caller (TextKey.ResumeAlreadyDone).
        val goal = c.goalFor("check the version", "already done: 2\n- opened Settings\n- read the version")
        assertTrue("the plan's goal is kept: $goal", goal.startsWith("check the version"))
        assertTrue("and the steps are named so they are not redone: $goal", "opened Settings" in goal && "read the version" in goal)
    }

    @Test
    fun aContinuationWithNothingDoneIsThePlainGoal() {
        assertEquals("check the version", RunContinuation().goalFor("check the version", "ignored"))
    }

    @Test
    fun anUnknownSendOutcomeSurvivesTheMove() {
        // The one fact that must not be lost when a run moves: "it may or may not have been sent" is never retried.
        val unknown = RunContinuation.of(
            LoopResult.HandedBack(LoopHandback.UNCERTAIN, SendSettledUnconfirmed),
            record = listOf("typed the message"),
        )
        assertTrue("the unknown is recorded", unknown.sendUnknown)
        assertTrue("and blocks a second send", unknown.alreadySent)
        assertEquals(listOf("typed the message"), unknown.done)
    }

    @Test
    fun anEscapeItselfIsNotASentMessage() {
        // The control: an escape means the app moved, not that anything was dispatched.
        val moved = RunContinuation.of(LoopResult.HandedBack(LoopHandback.ESCAPED_TO_MAIN, "com.google.android.settings.intelligence"))
        assertFalse("nothing was sent", moved.alreadySent)
        assertFalse("so a send may still happen on the owner's screen", moved.sendUnknown)
    }

    private companion object {
        /** The detail [SendSettled] writes when a send's outcome could not be confirmed. */
        const val SendSettledUnconfirmed = "send_unconfirmed"
    }
}
