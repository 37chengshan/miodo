package dev.pocketagent.appui.gate

import dev.pocketagent.appui.ui.PreviewScript
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * CHATS-FIX1: the thinking preview wrote its scripted reasoning on a `delay()` loop.
 *
 * A delay is not tied to being seen. Pressing Home leaves the preview composed, so the loop kept appending and
 * resetting the script for as long as the process lived. The script now has no clock of its own: it moves only
 * when [PreviewScript.frame] is called, and the activity calls it from the composition's frame clock — which a
 * stopped activity does not deliver. This pins that: no frames, no progress.
 */
class PreviewScriptTest {

    @Test
    fun noFramesNoProgress() {
        // The whole point: nothing happens until somebody draws. A `delay()` loop advanced on its own, which is
        // exactly what an activity behind another app used to do; this one only moves inside frame().
        var shown = ""
        val ticker = PreviewScript("abcdefghij") { shown = it }
        ticker.frame(0)
        // ...no more frames, and any amount of time passing changes nothing, because nothing is called.
        assertEquals("nothing is written without a frame", "", shown)
    }

    @Test
    fun framesAdvanceTheScript() {
        var shown = ""
        val ticker = PreviewScript("abcdefghij") { shown = it }
        ticker.frame(0) // the first frame only starts the clock
        assertEquals("", shown)
        ticker.frame(50)
        assertEquals("abc", shown)
        ticker.frame(100)
        assertEquals("abcdef", shown)
    }

    @Test
    fun itStartsOverAfterThePause() {
        var shown = ""
        val ticker = PreviewScript("abcdef") { shown = it }
        var now = 0L
        repeat(6) { ticker.frame(now); now += 50 }
        assertEquals("the whole script is on screen", "abcdef", shown)
        // The pause belongs to the end of the text: no reset before it.
        ticker.frame(now); now += 50
        assertEquals("abcdef", shown)
        now += 2_000
        ticker.frame(now)
        assertEquals("it loops, so the gallery shows a loop", "", shown)
    }

    /** Progress is a function of frames, not of elapsed time: the same frames give the same text. */
    @Test
    fun theSameFramesGiveTheSameText() {
        var a = ""
        var b = ""
        val first = PreviewScript("abcdefghij") { a = it }
        val second = PreviewScript("abcdefghij") { b = it }
        repeat(8) { i -> first.frame(i * 16L); second.frame(i * 16L + 5_000) }
        assertEquals(a, b)
    }
}
