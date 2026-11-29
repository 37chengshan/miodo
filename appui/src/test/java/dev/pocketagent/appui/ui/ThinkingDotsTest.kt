package dev.pocketagent.appui.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingDotsTest {
    private fun litCount(t: Float, over: Float = 0.5f) = (0 until DotField.N).sumOf { x -> (0 until DotField.N).count { y -> DotField.light(x, y, t) > over } }

    @Test fun theRippleStartsInTheCentreAndReachesTheCorners() {
        val c = DotField.N / 2
        assertTrue(DotField.light(c, c, 0.01f) > 0.6f)
        assertTrue(DotField.light(0, 0, 0.01f) < 0.1f)
        assertTrue((0..40).any { DotField.light(0, 0, it / 100f) > 0.6f })
    }

    @Test fun sparksLightOnlyAFewDotsAtATime() {
        val counts = (50..90).map { litCount(it / 100f) }
        assertTrue("some sparks: $counts", counts.any { it > 0 })
        assertTrue("never a flood: $counts", counts.all { it <= DotField.N * DotField.N / 3 })
    }

    @Test fun theLoopSeamIsDark() {
        // End and start of the loop meet without a jump: almost nothing lit at t = 1, only the centre at t = 0.
        assertTrue(litCount(0.999f, 0.3f) <= 1)
    }
}
