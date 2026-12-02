package dev.pocketagent.appui.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TaskCardActsTest {
    private fun a(label: String) = CardAct(Glyph.Check, label) {}

    @Test fun oneFilledAtMostThreeStepsNeverFilled() {
        val acts = taskCardActs(fix = a("fix"), resume = a("resume"), restart = a("restart"), steps = a("steps"))
        assertEquals(listOf("fix", "resume", "restart"), acts.map { it.label })
        assertEquals(listOf(true, false, false), acts.map { it.primary })
    }

    @Test fun resumeLeadsWhenThereIsNothingToFix() {
        val acts = taskCardActs(fix = null, resume = a("resume"), restart = a("restart"), steps = a("steps"))
        assertEquals(listOf("resume" to true, "restart" to false, "steps" to false), acts.map { it.label to it.primary })
    }

    @Test fun aDoneCardOnlyOpensItsSteps() {
        assertEquals(listOf("steps" to false), taskCardActs(null, null, null, a("steps")).map { it.label to it.primary })
    }
}
