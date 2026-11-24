package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 a21 item 1: the last turn is answer-only, and "no action from the model" is not an action.
 *
 * The review's finding: on the final turn `TurnContext.allows` refused `NoAction` and the step answered
 * `FinalTurnRefused`, which the loop turns into `TURNS`. That is the wrong ending — nothing ran out of turns; the
 * model answered in prose again after two reminders, which is what MODEL_NO_ACTION means. The owner would read
 * "the task ran out of time" for a model that simply would not act.
 */
class FinalTurnNoActionTest {

    private fun lastTurn() = TurnContext(turn = 4, maxTurns = 5)

    @Test
    fun theLastTurnStillRefusesAnAction() {
        assertFalse("a tap there would have no owner to see its result", lastTurn().allows(DisplayTool.Tap("x")))
        assertFalse(lastTurn().allows(DisplayTool.Scroll("x", ScrollDirection.FORWARD)))
        assertFalse(lastTurn().allows(DisplayTool.Wait))
    }

    @Test
    fun theLastTurnAllowsTheAnswersItAlwaysAllowed() {
        assertTrue(lastTurn().allows(DisplayTool.Done("finished")))
        assertTrue(lastTurn().allows(DisplayTool.AskUser("which one?", null)))
    }

    @Test
    fun theLastTurnAllowsNoActionBecauseItIsNotAnAction() {
        // NoAction is the model declining to act. Refusing it here rewrote the ending from MODEL_NO_ACTION to TURNS,
        // and the loop's NoAction branch is where that verdict is produced.
        assertTrue(
            "a prose answer on the last turn is MODEL_NO_ACTION, not a spent budget",
            lastTurn().allows(DisplayTool.NoAction(final = true)),
        )
        assertTrue(lastTurn().allows(DisplayTool.NoAction(final = false)))
        // `AppOpened` is not asserted here: the step returns it *before* the answer-only check (a launch is what
        // moved the screen), so `allows` never sees one and a claim about it would test nothing.
    }

    @Test
    fun aTurnThatIsNotTheLastAllowsAnything() {
        val middle = TurnContext(turn = 1, maxTurns = 5)
        assertEquals("not a special turn", true, middle.allows(DisplayTool.Tap("x")))
    }
}
