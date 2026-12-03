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

    @Test
    fun aVirtualImeKeyUsesItsOwnWindowAndStillRespectsOcclusion() {
        val display = 7
        val ime = OcclusionWindow.fromPlatform(
            windowId = 21, platformType = 2, layer = 4,
            bounds = dev.pocketagent.contracts.Bounds(0, 1500, 1080, 2400),
            rootPkg = "com.example.ime", displayId = display,
        )!!
        val mainOverlay = window(30, layer = 99, type = WindowType.SYSTEM)
        val virtualOverlay = mainOverlay.copy(displayId = display)
        assertEquals(HitTestResult.Clear, HitTest.test(
            800, 1800, ime.windowId, listOf(ime, mainOverlay), targetDisplayId = display,
        ))
        assertEquals(virtualOverlay.windowId, (HitTest.test(
            800, 1800, ime.windowId, listOf(ime, virtualOverlay), targetDisplayId = display,
        ) as HitTestResult.Occluded).windowId)
    }

    private fun window(
        id: Int,
        layer: Int,
        type: WindowType = WindowType.APPLICATION,
        pkg: String = TARGET_PKG,
        bounds: IntArray = intArrayOf(0, 0, screen, 2400),
    ) = OcclusionWindow(
        windowId = id,
        pkg = pkg,
        layer = layer,
        type = type,
        left = bounds[0],
        top = bounds[1],
        right = bounds[2],
        bottom = bounds[3],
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
    fun theTargetsOwnWindowIsNotAnOccluderForItself() {
        // Our own inbox is a legitimate target; identity is the window id, and package is not part
        // of the decision (an unreadable package must not change it either).
        val inbox = window(10, layer = 2, pkg = OWN_PKG)
        assertEquals(HitTestResult.Clear, HitTest.test(540, 1200, targetWindowId = 10, windows = listOf(inbox)))
    }

    @Test
    fun aWindowWithAnUnreadableOwnerStillOccludes() {
        // The fail-open this pins: a secure window or the keyguard hides its root. Skipping it
        // because the package is unknown is exactly backwards — it is the window most likely to be
        // covering the point, and the tap must not pass through it.
        val secure = OcclusionWindow.fromPlatform(
            windowId = 31,
            platformType = 3, // TYPE_SYSTEM
            layer = 9,
            bounds = dev.pocketagent.contracts.Bounds(0, 0, screen, 2400),
            rootPkg = null,
        ) ?: throw AssertionError("a window with geometry must be mapped even with no package")
        assertEquals(OcclusionWindow.UNKNOWN_PKG, secure.pkg)

        val verdict = HitTest.test(540, 1200, targetWindowId = 10, windows = listOf(window(10, layer = 2), secure))
        val occluded = verdict as? HitTestResult.Occluded
            ?: throw AssertionError("an unreadable-root window must still refuse the tap, got $verdict")
        assertEquals(WindowType.SYSTEM, occluded.windowType)
        assertEquals(OcclusionWindow.UNKNOWN_PKG, occluded.pkg)
    }

    @Test
    fun aWindowWithNoGeometryMakesTheWholeCaptureFailClosed() {
        // Geometry is the one thing that cannot be guessed: a window we cannot place might be
        // anywhere, so the capture reports nothing and the tap is refused.
        val mapped = listOf(
            OcclusionWindow.fromPlatform(1, 1, 2, dev.pocketagent.contracts.Bounds(0, 0, 100, 100), TARGET_PKG),
            OcclusionWindow.fromPlatform(2, 3, 9, null, null),
        )
        assertEquals(emptyList<OcclusionWindow>(), OcclusionWindow.capture(mapped))
        // And an empty capture is a refusal, not a pass.
        assertEquals(
            HitTestResult.OffScreen(HitTest.OFF_SCREEN),
            HitTest.test(540, 1200, 10, OcclusionWindow.capture(mapped)),
        )
    }

    @Test
    fun thePlatformTypeMappingKeepsUnknownsOnTheSafeSide() {
        assertEquals(WindowType.APPLICATION, OcclusionWindow.typeOf(1))
        assertEquals(WindowType.INPUT_METHOD, OcclusionWindow.typeOf(2))
        assertEquals(WindowType.SYSTEM, OcclusionWindow.typeOf(3))
        assertEquals(WindowType.ACCESSIBILITY_OVERLAY, OcclusionWindow.typeOf(4))
        // An unknown constant must never read as the target's own application window.
        assertEquals(WindowType.SYSTEM, OcclusionWindow.typeOf(99))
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

    @Test
    fun `only the target app's own page, on an ordinary action, counts as the screen having moved`() {
        fun covered(type: WindowType, pkg: String) =
            HitTestResult.Occluded(HitTest.OCCLUDED, type, pkg, layer = 0)
        val own = covered(WindowType.APPLICATION, TARGET_PKG)
        assertEquals(HitTest.REPLACED, HitTest.refusal(own, TARGET_PKG, sensitive = false))
        assertEquals(HitTest.OCCLUDED, HitTest.refusal(own, TARGET_PKG, sensitive = true))
        assertEquals(HitTest.OCCLUDED, HitTest.refusal(covered(WindowType.APPLICATION, "other.app"), TARGET_PKG, sensitive = false))
        for (type in WindowType.entries.filter { it != WindowType.APPLICATION }) {
            assertEquals(HitTest.OCCLUDED, HitTest.refusal(covered(type, TARGET_PKG), TARGET_PKG, sensitive = false))
        }
    }
}
