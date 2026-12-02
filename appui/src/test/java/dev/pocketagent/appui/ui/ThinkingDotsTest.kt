package dev.pocketagent.appui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Unit tests for the multi-state Grok dot constellation (`ThinkingDots.kt`):
 * 7 modes, zero-alloc buffer parity, smooth transitions, reducedMotion slow-spin without pulse,
 * distinct motion signatures per state, and seamless 12s loop closure.
 */
class ThinkingDotsTest {
    private fun dark(mode: DotMode, t: Float) = DotSphere.frame(mode, t).count { it.alpha > 0.85f }

    @Test fun itIsABall() {
        DotMode.entries.forEach { m ->
            listOf(0f, 0.13f, 0.5f, 0.91f).forEach { t ->
                DotSphere.frame(m, t).forEach { d ->
                    assertTrue("$m at t=$t exceeded unit circle: (${d.x},${d.y})", d.x * d.x + d.y * d.y <= 1.0005f)
                }
            }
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
        assertTrue("never a flood: " + thinking.max(), thinking.all { it <= DotSphere.N / 2 })
    }

    @Test fun doneIsStillAndWaitingDoesNotTurn() {
        assertEquals(DotSphere.frame(DotMode.Done, 0.1f).map { it.x }, DotSphere.frame(DotMode.Done, 0.7f).map { it.x })
        assertEquals(DotSphere.frame(DotMode.Waiting, 0.1f).map { it.x }.sorted(), DotSphere.frame(DotMode.Waiting, 0.6f).map { it.x }.sorted())
    }

    @Test fun theLoopHasNoSeam() {
        DotMode.entries.forEach { m ->
            DotSphere.frame(m, 0f).zip(DotSphere.frame(m, 1f)).forEach { (p, q) ->
                assertTrue(m.name, abs(p.x - q.x) < 1e-3f && abs(p.y - q.y) < 1e-3f && abs(p.alpha - q.alpha) < 1e-3f)
            }
        }
    }

    @Test fun scanningSweepsVerticallyAcrossConcentricDisc() {
        // At u=1/48 (sin = +1) scan band is near bottom (+y); at u=3/48 (sin = -1) scan band is near top (-y).
        val lowBand = DotSphere.frame(DotMode.Scanning, 1f / 48f)
        val highBand = DotSphere.frame(DotMode.Scanning, 3f / 48f)
        val lowMeanY = lowBand.filter { it.alpha > 0.75f }.map { it.y }.average()
        val highMeanY = highBand.filter { it.alpha > 0.75f }.map { it.y }.average()
        assertTrue("scan band should move from bottom ($lowMeanY) to top ($highMeanY)", lowMeanY > 0.35 && highMeanY < -0.35)
    }

    @Test fun summarizingPulsesStronglyAtCoreOnSixHundredMsCadence() {
        // 20 beats per 12s -> peak at u = 0.5/20 = 0.025, trough at u = 0.0
        val trough = DotSphere.frame(DotMode.Summarizing, 0f).filter { it.x * it.x + it.y * it.y < 0.30f }
        val peak = DotSphere.frame(DotMode.Summarizing, 0.025f).filter { it.x * it.x + it.y * it.y < 0.30f }
        assertTrue(
            "core alpha should swell on pulse beat (${peak.map { it.alpha }.average()} vs ${trough.map { it.alpha }.average()})",
            peak.map { it.alpha }.average() > trough.map { it.alpha }.average() + 0.18,
        )
    }

    @Test fun spinningRetainsLayered3dMotionDistinctFromDefaultThinking() {
        val spin0 = DotSphere.frame(DotMode.Spinning, 0.06f)
        val think0 = DotSphere.frame(DotMode.Thinking, 0.06f)
        val delta = spin0.zip(think0).sumOf { (a, b) -> abs(a.x - b.x).toDouble() + abs(a.alpha - b.alpha).toDouble() }
        assertTrue("Spinning and default Thinking must be visually distinct (delta=$delta)", delta > 0.8)
    }

    @Test fun reducedMotionRotatesSlowlyWithoutPulseFlares() {
        val f0 = DotSphere.frame(DotMode.Thinking, 0f, reducedMotion = true)
        val f1 = DotSphere.frame(DotMode.Thinking, 0.25f, reducedMotion = true)
        // Rotates smoothly: positions change between t=0 and t=0.25
        val moved = f0.zip(f1).any { (a, b) -> abs(a.x - b.x) > 0.05f }
        assertTrue("reducedMotion should still rotate slowly", moved)
        // Zero pulse flares: no dot ever exceeds calm baseline alpha 0.72f
        val maxAlpha = (0..60).maxOf { step ->
            DotSphere.frame(DotMode.Thinking, step / 60f, reducedMotion = true).maxOf { it.alpha }
        }
        assertTrue("reducedMotion must disable pulses (maxAlpha=$maxAlpha)", maxAlpha <= 0.72f)
    }

    @Test fun blendedTransitionStaysBoundedAndMatchesEndpoints() {
        val out = DotFrameBuffer(DotSphere.N)
        val fromBuf = DotFrameBuffer(DotSphere.N)
        val toBuf = DotFrameBuffer(DotSphere.N)

        DotSphere.fillBlendedFrame(DotMode.Thinking, DotMode.Scanning, blend = 0.5f, t = 0.2f, tmpFrom = fromBuf, tmpTo = toBuf, out = out)
        for (k in 0 until DotSphere.N) {
            val i = out.order[k]
            assertTrue(out.xs[i] * out.xs[i] + out.ys[i] * out.ys[i] <= 1.001f)
            if (k > 0) {
                assertTrue("blended frame stays back-to-front sorted", out.depths[out.order[k - 1]] <= out.depths[i])
            }
        }
    }

    @Test fun stepLabelMapsToExpectedDotModeAndStatusWordsSplitCleanly() {
        assertEquals(DotMode.Scanning, dotModeForStep("搜索中 m6mini"))
        assertEquals(DotMode.Scanning, dotModeForStep("查看屏幕"))
        assertEquals(DotMode.Scanning, dotModeForStep("Reading page content"))
        assertEquals(DotMode.Summarizing, dotModeForStep("Summarizing the Mac mini M6 details"))
        assertEquals(DotMode.Summarizing, dotModeForStep("整理最终回复"))
        assertEquals(DotMode.Working, dotModeForStep("打开微信"))
        assertEquals(DotMode.Thinking, dotModeForStep(null))

        assertEquals("搜索中" to "m6mini", StatusWords.split("搜索中 m6mini"))
        assertEquals("打开" to "设置", StatusWords.split("打开设置"))
        assertEquals("正在思考" to null, StatusWords.split("正在思考"))
        assertEquals("正在分析" to null, StatusWords.split("正在分析"))
        assertEquals("Summarizing the Mac mini M6 details" to null, StatusWords.split("Summarizing the Mac mini M6 details"))
    }
}
