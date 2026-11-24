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

    @Test
    fun gesturesAndKeysAreWorded() {
        // "swipe:up" was on the ball (5560, 2026-11-23).
        assertEquals("Scrolled", LoopOutcome.stepText("swipe:up", texts))
        assertEquals("Held “Wi-Fi”", LoopOutcome.stepText("long_press:Wi-Fi", texts))
        assertEquals("Went back", LoopOutcome.stepText("key:back", texts))
        assertEquals("Pressed a key", LoopOutcome.stepText("key:tab", texts))
        assertEquals("Tapped “search box”", LoopOutcome.stepText("locate:search box", texts))
    }

    @Test
    fun anElementWithNoWordsIsNotNamedAfterItsRole() {
        assertEquals("Tapped the screen", LoopOutcome.stepText("tap:other", texts))
        assertEquals("Tapped the screen", LoopOutcome.stepText("tap:node", texts))
        assertEquals("Typed text", LoopOutcome.stepText("type:edit_text", texts))
        assertEquals("Pressed and held", LoopOutcome.stepText("long_press:list_item", texts))
    }
}
