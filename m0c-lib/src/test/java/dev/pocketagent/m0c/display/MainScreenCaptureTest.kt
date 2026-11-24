package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 F4: which screen a capture is asked of, and what may be in it.
 *
 * The device log that started this: `ocr-fallback display=0 outcome=no_capture why=no_task_device` on a main-screen
 * run — the fallback asked for a task display that does not exist by design. The rule this pins is the routing: the
 * owner's display goes to the accessibility screenshot, a leased display goes to the helper.
 */
class MainScreenCaptureTest {

    @Test
    fun theOwnersDisplayIsTheAccessibilityScreenshot() {
        // 0 is the only display with no lease; it is also the only one the service may screenshot.
        assertTrue(MainScreenCapture.isAccessibilityScreenshot(displayId = 0, mainDisplayId = 0))
    }

    @Test
    fun aLeasedDisplayIsTheHelpers() {
        assertFalse(MainScreenCapture.isAccessibilityScreenshot(displayId = 7, mainDisplayId = 0))
    }

    @Test
    fun theTwoScreenshotSourcesAreOrderedSoTheCostlyOneIsLast() {
        // A leased display tries: helper still -> helper's stored picture -> accessibility screenshot. The last one
        // is the only cross-process route and belongs after the two cheap ones.
        assertEquals(
            listOf("helper_still", "helper_recapture", "accessibility_screenshot"),
            MainScreenCapture.attempts(leased = true),
        )
        assertEquals(
            listOf("accessibility_screenshot"),
            MainScreenCapture.attempts(leased = false),
        )
    }

    @Test
    fun aCardInReviewMeansNoPicture() {
        // The ball must not be captured (it is ours, not the page), and a card in Review cannot be hidden without
        // taking the owner's question off screen. So the capture is refused and the caller says "no picture".
        assertFalse(MainScreenCapture.mayCaptureScreenshot(showsReviewCard = true, canHideBall = true))
        assertTrue(MainScreenCapture.mayCaptureScreenshot(showsReviewCard = false, canHideBall = true))
        assertTrue(
            "with no ball on screen there is nothing to hide",
            MainScreenCapture.mayCaptureScreenshot(showsReviewCard = false, canHideBall = false),
        )
    }
}
