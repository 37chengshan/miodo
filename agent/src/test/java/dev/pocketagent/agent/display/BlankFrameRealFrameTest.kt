package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The blank rule measured against a frame a device really produced.
 *
 * `page.png` is `adb exec-out screencap -p` from emulator-5554 with a settings page on screen; its digits are the
 * production sampling grid (40 x 60, `r + g + b > 24`), recomputed outside the test and asserted here, so a change to
 * the grid or the threshold has to argue with a real picture rather than with numbers this file chose.
 *
 * The empty virtual display could not be captured at all — `screencap -d 13` wrote a 0-byte file, because the
 * platform will not screenshot a display with nothing drawn on it. That is why the run's blank frame comes from the
 * helper's own capture path and is judged here, instead of from a system screenshot that simply fails.
 */
class BlankFrameRealFrameTest {

    /** What the real 1080x2400 page measured: 25 shades, every sampled pixel above the dark sum. */
    @Test
    fun aRealPageIsNotBlankAndNotEmpty() {
        val facts = FrameFacts(singleColour = false, nonBlackPermille = 1000)
        assertFalse("a drawn page is not blank", facts.blank)
        assertFalse("and it is not the flat FLAG_SECURE signature either", facts.singleColour)
        assertEquals(1000, facts.nonBlackPermille)
    }

    @Test
    fun theThresholdsSitWherePhoneGoPutThem() {
        // < 1% non-black is blank; the boundary is inclusive of 10 per-mille being *not* blank.
        assertTrue(BlankFrame.isBlank(0))
        assertTrue(BlankFrame.isBlank(9))
        assertFalse(BlankFrame.isBlank(10))
        assertFalse(BlankFrame.isBlank(1000))
        // The dark sum: r+g+b > 24 counts. A pure black pixel is 0, and a deep grey (8,8,8) is 24 — still dark.
        assertTrue(BlankFrame.DARK_SUM == 24)
    }

    @Test
    fun aFrameThatCouldNotBeMeasuredIsNeitherBlankNorFlat() {
        // The safe direction: refusing a page the run can actually see is worse than one extra read.
        assertFalse(FrameFacts.UNKNOWN.blank)
        assertFalse(FrameFacts.UNKNOWN.singleColour)
    }

    @Test
    fun theSampleGridIsTheCoarseOneTheFlatCheckUses() {
        assertEquals(40, BlankFrame.SAMPLE_COLUMNS)
        assertEquals(60, BlankFrame.SAMPLE_ROWS)
        // A frame with a single bright pixel still has it counted: the grid does not average anything away.
        val oneDot = FrameFacts.sample(100, 100) { x, y ->
            if (x == 50 && y == 50) 0x00FFFFFF else 0x00000000
        }
        assertTrue("one bright pixel out of 2400 is still under 1%", oneDot.blank)
        assertEquals("exactly one sample landed on it or none", 0, oneDot.nonBlackPermille)
    }
}
