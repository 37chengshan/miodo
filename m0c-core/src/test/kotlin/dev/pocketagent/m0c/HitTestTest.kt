package dev.pocketagent.m0c

import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.HitTest
import dev.pocketagent.engine.HitTestResult
import dev.pocketagent.engine.OcclusionWindow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The pre-injection hit test, on its own.
 *
 * A tap is delivered at a coordinate, so the only safe question before injecting is "what is drawn
 * at this pixel *right now*". These cases are the ones the review named: the target on top, our own
 * overlay, a system window, a harmless overlap elsewhere, and a point that is in no window at all.
 */
class HitTestTest {

    private val screen = 1080

    private fun window(
        id: Int,
        layer: Int,
        type: WindowType = WindowType.APPLICATION,
        pkg: String = TARGET_PKG,
        bounds: IntArray = intArrayOf(0, 0, screen, 2400),
        isTarget: Boolean = false,
    ) = OcclusionWindow(
        windowId = id,
        pkg = pkg,
        layer = layer,
        type = type,
        left = bounds[0],
        top = bounds[1],
        right = bounds[2],
        bottom = bounds[3],
        isTargetActivity = isTarget,
    )

    @Test
    fun theTargetWindowOnTopLetsTheTapThrough() {
        val verdict = HitTest.test(
            x = 540,
            y = 1200,
            targetWindowId = 10,
            windows = listOf(window(10, layer = 2), window(11, layer = 0, bounds = intArrayOf(0, 0, 540, 2400))),
        )
        assertEquals(HitTestResult.Clear, verdict)
    }

    @Test
    fun ourOwnOverlayCoveringThePointIsRefused() {
        // The capsule / approval sheet: same package, higher layer, and not the whitelisted target
        // activity. "Ours" does not mean "the window we meant to touch".
        val overlay = window(
            id = 20,
            layer = 5,
            type = WindowType.ACCESSIBILITY_OVERLAY,
            pkg = OWN_PKG,
            bounds = intArrayOf(400, 1100, 700, 1300),
        )
        val verdict = HitTest.test(540, 1200, targetWindowId = 10, windows = listOf(window(10, layer = 2), overlay))
        val occluded = verdict as? HitTestResult.Occluded
            ?: throw AssertionError("an own overlay must refuse the tap, got $verdict")
        assertEquals(HitTest.OCCLUDED, occluded.reason)
        assertEquals(WindowType.ACCESSIBILITY_OVERLAY, occluded.windowType)
        assertEquals(OWN_PKG, occluded.pkg)
    }

    @Test
    fun aSystemWindowCoveringThePointIsRefused() {
        // The notification shade pulled down over the target.
        val shade = window(id = 30, layer = 9, type = WindowType.SYSTEM, pkg = "com.android.systemui")
        val verdict = HitTest.test(540, 1200, targetWindowId = 10, windows = listOf(window(10, layer = 2), shade))
        val occluded = verdict as? HitTestResult.Occluded
            ?: throw AssertionError("a system window must refuse the tap, got $verdict")
        assertEquals(WindowType.SYSTEM, occluded.windowType)
        assertEquals("com.android.systemui", occluded.pkg)
    }

    @Test
    fun anOverlapThatDoesNotCoverThePointLetsTheTapThrough() {
        // A floating window on the other half of the screen: it may be higher, but not here.
        val floating = window(id = 40, layer = 7, bounds = intArrayOf(700, 200, 1080, 600))
        val verdict = HitTest.test(540, 1200, targetWindowId = 10, windows = listOf(window(10, layer = 2), floating))
        assertEquals(HitTestResult.Clear, verdict)
    }

    @Test
    fun aPointOutsideEveryWindowIsRefused() {
        val verdict = HitTest.test(
            x = 540,
            y = 5000,
            targetWindowId = 10,
            windows = listOf(window(10, layer = 2)),
        )
        assertEquals(HitTestResult.OffScreen(HitTest.OFF_SCREEN), verdict)
    }

    @Test
    fun anEmptyWindowListIsRefused() {
        // No windows means we could not see the screen: that is unknown, not safe.
        assertEquals(HitTestResult.OffScreen(HitTest.OFF_SCREEN), HitTest.test(540, 1200, 10, emptyList()))
    }

    @Test
    fun theOwnTargetActivityIsNotAnOccluderForItself() {
        // The bundled inbox is ours and is the target: it must behave like any target window.
        val inbox = window(10, layer = 2, pkg = OWN_PKG, isTarget = true)
        assertEquals(HitTestResult.Clear, HitTest.test(540, 1200, targetWindowId = 10, windows = listOf(inbox)))
    }

    @Test
    fun aWindowListedOutOfOrderStillPicksTheTopOne() {
        // The device sorts by layer, but the decision must not depend on the caller remembering to.
        val overlay = window(id = 20, layer = 5, bounds = intArrayOf(0, 0, 1080, 2400))
        val verdict = HitTest.test(540, 1200, targetWindowId = 10, windows = listOf(overlay, window(10, layer = 2)))
        assertTrue(verdict is HitTestResult.Occluded, "the higher layer wins regardless of list order: $verdict")
    }

    @Test
    fun boundsAreHalfOpenSoAdjacentWindowsDoNotBothClaimAPoint() {
        // A window ending at x=540 must not claim x=540: otherwise a tap at the seam is ambiguous.
        val left = window(id = 11, layer = 5, bounds = intArrayOf(0, 0, 540, 2400))
        val right = window(id = 12, layer = 4, bounds = intArrayOf(540, 0, 1080, 2400))
        val verdict = HitTest.test(540, 1200, targetWindowId = 12, windows = listOf(left, right))
        assertEquals(HitTestResult.Clear, verdict)
        assertFalse(left.contains(540, 1200), "the right edge is exclusive")
        assertTrue(right.contains(540, 1200), "the left edge is inclusive")
    }
}
