package dev.pocketagent.appui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Grok-style sphere (tt 11-29): a ball of dots, different motion per state. */
class ThinkingDotsTest {
    private fun dark(mode: DotMode, t: Float) = DotSphere.frame(mode, t).count { it.alpha > 0.85f }

    @Test fun itIsABall() {
        listOf(0f, 0.13f, 0.5f, 0.91f).forEach { t ->
            DotSphere.frame(DotMode.Thinking, t).forEach { d -> assertTrue(d.x * d.x + d.y * d.y <= 1.0001f) }
        }
        // Drawn back to front, and the near side is bigger than the far side.
        val f = DotSphere.frame(DotMode.Done, 0f)
        assertEquals(f.sortedBy { it.depth }.map { it.depth }, f.map { it.depth })
        assertTrue(f.last().scale > f.first().scale)
    }

    @Test fun thinkingFlaresMoreThanWorkingAndNeverFloods() {
        val ts = (0..300).map { it / 300f }
        val thinking = ts.map { dark(DotMode.Thinking, it) }
        val working = ts.map { dark(DotMode.Working, it) }
        assertTrue("thinking " + thinking.average() + " vs working " + working.average(), thinking.average() > working.average())
        assertTrue("never a flood: " + thinking, thinking.all { it <= DotSphere.N / 2 })
    }

    @Test fun doneIsStillAndWaitingDoesNotTurn() {
        assertEquals(DotSphere.frame(DotMode.Done, 0.1f).map { it.x }, DotSphere.frame(DotMode.Done, 0.7f).map { it.x })
        assertEquals(DotSphere.frame(DotMode.Waiting, 0.1f).map { it.x }.sorted(), DotSphere.frame(DotMode.Waiting, 0.6f).map { it.x }.sorted())
    }

    @Test fun theLoopHasNoSeam() {
        DotMode.values().forEach { m ->
            DotSphere.frame(m, 0f).zip(DotSphere.frame(m, 1f)).forEach { (p, q) ->
                assertTrue(m.name, kotlin.math.abs(p.x - q.x) < 1e-3f && kotlin.math.abs(p.alpha - q.alpha) < 1e-3f)
            }
        }
    }
}
