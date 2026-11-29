package dev.pocketagent.appui.ui

import org.junit.Assert.assertTrue
import org.junit.Test

/** The Grok-style cluster (tt 11-29): round, every dot twinkles, never all lit at once. */
class ThinkingDotsTest {
    @Test fun theClusterIsRound() {
        (0 until DotCluster.N).forEach { i ->
            val (x, y) = DotCluster.position(i)
            assertTrue("dot $i outside the circle", x * x + y * y <= 1.0001f)
        }
    }

    @Test fun everyDotTwinklesAndFewAreBrightAtOnce() {
        (0 until DotCluster.N).forEach { i ->
            val seen = (0..200).map { DotCluster.light(i, it / 200f) }
            assertTrue("dot $i never lights", seen.max() > 0.8f)
            assertTrue("dot $i never dims", seen.min() < 0.1f)
        }
        val counts = (0..100).map { s -> (0 until DotCluster.N).count { DotCluster.light(it, s / 100f) > 0.6f } }
        assertTrue("never a flood: $counts", counts.all { it <= DotCluster.N / 2 })
    }

    @Test fun theLoopHasNoSeam() {
        (0 until DotCluster.N).forEach { i -> assertTrue(kotlin.math.abs(DotCluster.light(i, 0f) - DotCluster.light(i, 1f)) < 1e-3f) }
    }
}
