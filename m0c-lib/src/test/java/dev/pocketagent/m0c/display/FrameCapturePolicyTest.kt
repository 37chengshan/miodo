package dev.pocketagent.m0c.display

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FrameCapturePolicyTest {
    @Test
    fun onlyAStaleHelperCanFallBackAndTheWindowFailureKeepsItsCause() = runBlocking {
        var refusal = "no_lease_for_display"
        var windowCalls = 0
        suspend fun capture() = captureVirtualFrame({ null }, { refusal }) {
            windowCalls++
            refusal = "window_moved"
            null
        }
        assertNull(capture())
        assertEquals(0, windowCalls)
        assertEquals("no_lease_for_display", refusal)

        refusal = "vd_frame_stale"
        assertNull(capture())
        assertEquals(1, windowCalls)
        assertEquals("window_moved", refusal)
    }

    @Test
    fun windowFallbackDemandsACaptureMadeForThisRequest() {
        assertFalse(freshWindowTimestamp(0L, requestedAt = 5_000L, now = 5_200L))
        assertFalse(freshWindowTimestamp(4_999L, requestedAt = 5_000L, now = 5_200L))
        assertFalse(freshWindowTimestamp(5_010L, requestedAt = 5_000L, now = 7_011L))
        assertTrue(freshWindowTimestamp(5_010L, requestedAt = 5_000L, now = 5_200L))
    }
}
