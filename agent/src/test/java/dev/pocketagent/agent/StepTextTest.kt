package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Every step line the loop writes reaches the card as words, never as its wire form. */
class StepTextTest {
    private val texts = FixedTexts

    @Test
    fun systemAndSearchStepsAreWorded() {
        assertEquals("Opened a settings page", LoopOutcome.stepText("system:OpenSettings", texts))
        assertEquals("Set an alarm", LoopOutcome.stepText("system:SetAlarm", texts))
        assertEquals("Tapped text on screen", LoopOutcome.stepText("tapText:#3", texts))
        assertEquals("Scrolled to “Wi-Fi”", LoopOutcome.stepText("scroll_to:Wi-Fi", texts))
        assertEquals("Waited for “Done” to go", LoopOutcome.stepText("wait_until:Done (gone)", texts))
        listOf("system:SetTimer", "system:AddEvent", "wait_until:Saved").forEach { line ->
            val worded = LoopOutcome.stepText(line, texts)
            assertFalse("raw wire on the card: $worded", worded.contains(':') && worded.startsWith(line.substringBefore(':')))
        }
    }
}
