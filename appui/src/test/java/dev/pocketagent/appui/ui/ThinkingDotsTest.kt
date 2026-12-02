package dev.pocketagent.appui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

/** Dot-matrix Rubik-style variable-speed 3D rotation tests. */
class ThinkingDotsTest {

    @Test fun itPreservesTheDotMatrixShapeAndDepthOrder() {
        listOf(0f, 0.13f, 0.37f, 0.5f, 0.91f).forEach { t ->
            val dots = DotSphere.frame(DotMode.Thinking, t)
            assertEquals(DotSphere.N, dots.size)
            dots.forEach { d ->
                assertTrue("dot ($d) within unit circle", d.x * d.x + d.y * d.y <= 1.0001f)
            }
            assertEquals("drawn back to front", dots.sortedBy { it.depth }.map { it.depth }, dots.map { it.depth })
        }
        val still = DotSphere.frame(DotMode.Done, 0f)
        assertTrue("near dots larger than far dots", still.last().scale > still.first().scale)
        assertTrue("near dots brighter than far dots", still.last().alpha > still.first().alpha)
    }

    @Test fun variableSpeedRubikEaseAcceleratesInMiddleAndSettlesSmoothly() {
        assertEquals(0f, DotSphere.rubikEase(0f), 1e-4f)
        assertEquals(1f, DotSphere.rubikEase(1f), 1e-4f)
        // Anticipation phase (0..0.08) and lock-in settle phase (0.88..1.0) move slower than the brisk mid-twist.
        val windUpSpeed = abs(DotSphere.rubikEase(0.08f) - DotSphere.rubikEase(0.0f)) / 0.08f
        val midTwistSpeed = abs(DotSphere.rubikEase(0.55f) - DotSphere.rubikEase(0.45f)) / 0.10f
        val settleSpeed = abs(DotSphere.rubikEase(1.0f) - DotSphere.rubikEase(0.90f)) / 0.10f
        assertTrue("mid twist ($midTwistSpeed) must outpace wind-up ($windUpSpeed)", midTwistSpeed > windUpSpeed * 4f)
        assertTrue("mid twist ($midTwistSpeed) must outpace settle ($settleSpeed)", midTwistSpeed > settleSpeed * 4f)
        // Monotonically bounded without erratic overshoot.
        for (i in 0..100) {
            val v = DotSphere.rubikEase(i / 100f)
            assertTrue("value $v in [0, 1]", v in -1e-4f..1.0001f)
        }
    }

    @Test fun thinkingMovesMoreDynamicallyThanWorkingAndNeverFloods() {
        fun totalMotion(mode: DotMode): Float {
            val steps = 80
            var prev = DotSphere.frame(mode, 0f)
            var sum = 0f
            for (i in 1..steps) {
                val cur = DotSphere.frame(mode, i / steps.toFloat())
                // Compare centroid/spread shift across frames via sorted x/y profiles.
                val px = prev.map { it.x }.sorted()
                val cx = cur.map { it.x }.sorted()
                val py = prev.map { it.y }.sorted()
                val cy = cur.map { it.y }.sorted()
                for (j in px.indices) sum += hypot(cx[j] - px[j], cy[j] - py[j])
                prev = cur
            }
            return sum
        }
        val thinkingMotion = totalMotion(DotMode.Thinking)
        val workingMotion = totalMotion(DotMode.Working)
        assertTrue("Thinking ($thinkingMotion) should rotate actively", thinkingMotion > 5f)
        assertTrue("Working ($workingMotion) should rotate steadily", workingMotion > 2f)
        assertTrue("Thinking ($thinkingMotion) > Working ($workingMotion)", thinkingMotion > workingMotion)
    }

    @Test fun doneIsStillAndWaitingDoesNotTurn() {
        assertEquals(DotSphere.frame(DotMode.Done, 0.1f).map { it.x }, DotSphere.frame(DotMode.Done, 0.7f).map { it.x })
        assertEquals(DotSphere.frame(DotMode.Waiting, 0.1f).map { it.x }.sorted(), DotSphere.frame(DotMode.Waiting, 0.6f).map { it.x }.sorted())
    }

    @Test fun theLoopHasNoSeam() {
        DotMode.values().forEach { m ->
            val start = DotSphere.frame(m, 0f).sortedWith(compareBy<DotSphere.Dot>({ it.x }, { it.y }))
            val end = DotSphere.frame(m, 1f).sortedWith(compareBy<DotSphere.Dot>({ it.x }, { it.y }))
            start.zip(end).forEach { (p, q) ->
                assertTrue(
                    "${m.name}: seam mismatch (${p.x},${p.y},${p.alpha}) vs (${q.x},${q.y},${q.alpha})",
                    abs(p.x - q.x) < 1e-2f && abs(p.y - q.y) < 1e-2f && abs(p.alpha - q.alpha) < 1e-2f,
                )
            }
        }
    }
}
