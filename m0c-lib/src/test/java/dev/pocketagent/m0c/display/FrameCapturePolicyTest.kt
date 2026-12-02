package dev.pocketagent.m0c.display

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameCapturePolicyTest {
    @Test
    fun staleAndDeadLeaseRefusalsNeverFallBackToWindowCapture() = runBlocking {
        for (nonFallback in listOf(
            "vd_frame_stale",
            "no_lease_for_display",
            "stale_lease_binding",
            "no_task_device",
            "no_live_lease",
            "not_usable",
            "no_session",
        )) {
            var refusal = nonFallback
            var windowCalls = 0
            val actual = captureVirtualFrame({ null }, { refusal }) {
                windowCalls++
                refusal = "window_moved"
                null
            }
            assertNull("non-fallback refusal $nonFallback must return null", actual)
            assertEquals("window fallback must never run on $nonFallback", 0, windowCalls)
            assertEquals("refusal $nonFallback must not be overwritten", nonFallback, refusal)
        }
    }

    @Test
    fun transientInlineFailureFallsBackToVerifiedWindowAndKeepsWindowRefusal() = runBlocking {
        var refusal = "inline_timeout"
        var windowCalls = 0
        val failedWindow = captureVirtualFrame({ null }, { refusal }) {
            windowCalls++
            refusal = "window_moved"
            null
        }
        assertNull(failedWindow)
        assertEquals(1, windowCalls)
        assertEquals("window_moved", refusal)

        refusal = "helper_error:encode"
        val png = byteArrayOf(1, 2, 3)
        val recovered = captureVirtualFrame({ null }, { refusal }) {
            windowCalls++
            refusal = "none"
            CapturedFrame(png = png, originX = 12, originY = 34, windowId = 7)
        }
        assertNotNull(recovered)
        assertArrayEquals(png, recovered!!.png)
        assertEquals(12, recovered.originX)
        assertEquals(34, recovered.originY)
        assertEquals(2, windowCalls)
    }

    @Test
    fun freshCaptureBoundsCombinesRollingCutoffAndCausalMutationFloor() {
        assertEquals(38_000L to null, freshCaptureBounds(nowMs = 40_000L, lastMutationAtMs = null))
        assertEquals(38_000L to 10_000L, freshCaptureBounds(nowMs = 40_000L, lastMutationAtMs = 10_000L))
        assertEquals(39_500L to 39_500L, freshCaptureBounds(nowMs = 40_000L, lastMutationAtMs = 39_500L))
    }

    @Test
    fun windowFallbackDemandsACaptureMadeForThisRequest() {
        assertFalse(freshWindowTimestamp(0L, requestedAt = 5_000L, now = 5_200L))
        assertFalse(freshWindowTimestamp(4_999L, requestedAt = 5_000L, now = 5_200L))
        assertFalse(freshWindowTimestamp(5_010L, requestedAt = 5_000L, now = 7_011L))
        assertTrue(freshWindowTimestamp(5_010L, requestedAt = 5_000L, now = 5_200L))
    }
}
