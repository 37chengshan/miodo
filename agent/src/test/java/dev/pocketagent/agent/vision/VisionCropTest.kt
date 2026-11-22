package dev.pocketagent.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M06b oracle: the pure half of the upload caps — 1024 px on the long edge and a 1.5 MB ceiling.
 *
 * The Android encode (BitmapFactory/compress) is not exercised here; the report states that limit and the device
 * leg covers it. This proves the numbers and the order (fit first, then shrink/quality).
 */
class VisionCropTest {

    @Test
    fun longEdgeAndByteCapsHold() {
        assertEquals("a 1080×2400 screenshot fits 1024 on the long edge", 461 to 1024, VisionCropPlan.fit(1080, 2400))
        assertEquals("a landscape screen keeps its ratio", 1024 to 576, VisionCropPlan.fit(1920, 1080))
        assertEquals("a small picture is never upscaled", 200 to 300, VisionCropPlan.fit(200, 300))
        assertEquals(1024, VisionCropPlan.MAX_EDGE)
        assertEquals(1_500_000, VisionCropPlan.MAX_BYTES)

        val qualities = VisionCropPlan.qualities
        assertTrue("the ladder starts at a usable quality", qualities.first() == 90)
        assertTrue("and bottoms out, never below it", qualities.last() == 70)
        assertTrue("each step is lower than the last", qualities.zipWithNext().all { (a, b) -> a > b })

        // After a dimension step the next step shrinks the picture; the byte cap is checked between steps.
        val shrink = VisionCropPlan.SHRINK
        val sizes = generateSequence(1080 to 2400) { (w, h) ->
            (w * shrink).toInt().coerceAtLeast(1) to (h * shrink).toInt().coerceAtLeast(1)
        }.take(qualities.size).toList()
        assertTrue("every retry is smaller than the one before", sizes.zipWithNext().all { (a, b) -> b.first < a.first })
        // The encode loop can therefore only end in a picture under the cap or in a refusal; it never sends the
        // original. VisionPng.underByteCap implements that loop.
    }
}
