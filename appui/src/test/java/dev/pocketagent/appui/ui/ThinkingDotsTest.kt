package dev.pocketagent.appui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The thinking mark is Grok's own measured motion (GrokDotsData): two loops played back, nothing invented. */
class ThinkingDotsTest {
    private fun frame(loop: GrokDots.Loop, t: Float): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        GrokDots.draw(loop, t) { x, y, r, a -> out += floatArrayOf(x, y, r, a) }
        return out
    }

    @Test fun bothLoopsDecodeToGroksLattice() {
        listOf(GrokDots.thinking, GrokDots.searching).forEach { loop ->
            assertTrue(loop.frames >= 90)
            (0 until loop.frames).forEach { f -> assertTrue("frame $f has ${loop.count(f)} dots", loop.count(f) in 6..22) }
        }
        assertEquals(GrokDotsData.THINKING_FRAMES, GrokDots.thinking.frames)
        assertEquals(GrokDotsData.SEARCHING_FRAMES, GrokDots.searching.frames)
    }

    @Test fun everyDotStaysInsideTheMark() {
        listOf(GrokDots.thinking, GrokDots.searching).forEach { loop ->
            (0..200).map { it / 200f }.forEach { t ->
                frame(loop, t).forEach { (x, y, r, a) ->
                    assertTrue(x * x + y * y <= 1.0001f && r in 0f..1f && a in 0f..1f)
                }
            }
        }
    }

    @Test fun thinkingIsDarkerThanSearching() {
        fun black(loop: GrokDots.Loop) = (0 until 300).map { it / 300f }.map { t -> frame(loop, t).count { it[3] > 0.8f } }.average()
        assertTrue("thinking ${black(GrokDots.thinking)} vs searching ${black(GrokDots.searching)}", black(GrokDots.thinking) > black(GrokDots.searching) + 1)
    }

    @Test fun itMovesAndTheLoopClosesOnItself() {
        val a = frame(GrokDots.thinking, 0f); val b = frame(GrokDots.thinking, 0.25f)
        assertTrue(a.map { it[0] } != b.map { it[0] })
        val end = frame(GrokDots.thinking, 0.99999f)
        assertEquals(a.size.toFloat(), end.size.toFloat(), 3f)
    }

    @Test fun stepsMapToGroksTwoPaces() {
        assertEquals(DotMode.Searching, dotModeForStep("搜索中 m6mini"))
        assertEquals(DotMode.Searching, dotModeForStep("打开微信"))
        assertEquals(DotMode.Thinking, dotModeForStep("Summarizing the Mac mini M6 details"))
        assertEquals(DotMode.Thinking, dotModeForStep(null))
        assertEquals(listOf("Thinking", "Searching", "Done"), DotMode.entries.map { it.name })
    }
}
