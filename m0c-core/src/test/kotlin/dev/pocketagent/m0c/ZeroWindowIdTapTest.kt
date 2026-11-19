package dev.pocketagent.m0c

import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.HitTest
import dev.pocketagent.engine.HitTestResult
import dev.pocketagent.engine.OcclusionWindow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The e2e shape that made every `focus` step fail: a tap aimed at a real element, with
 * `windowId = 0` in the request, refused by the window it actually lives in.
 *
 * ## The evidence
 *
 * In the recorded e2e cases, every `focus` step ends `NOT_DISPATCHED / occluded_by_window` with
 * `windowType=APPLICATION pkg=dev.pocketagent.appui.proto layer=0` — the inbox's *own* window — and
 * the target is `ref=dev.pocketagent.appui.proto:id/input`. The cases still pass only because a
 * later step does the work the focus tap was supposed to do.
 *
 * ## The cause
 *
 * `ScriptedPlan.request()` builds every target with `windowId = 0`. A zero id means "whichever
 * window matches" to `resolveNode`, so observation and node lookup both work; but [HitTest]
 * compares `windowId` for identity, and `0` never equals a real window id. So the topmost window at
 * the point is the inbox, the target id is 0, they differ, and the tap is refused as occluded by
 * itself.
 *
 * ## The fix, and what it must not become
 *
 * A missing id is resolved from the window the target node is really in. It is **not** "same package
 * passes": our own overlays share the package, and they must keep occluding.
 */
class ZeroWindowIdTapTest {

    private val inboxWindowId = 12

    private fun inbox() = OcclusionWindow(
        windowId = inboxWindowId,
        pkg = "dev.pocketagent.appui.proto",
        layer = 0,
        type = WindowType.APPLICATION,
        left = 0,
        top = 0,
        right = 1080,
        bottom = 2400,
    )

    private fun ownOverlay() = OcclusionWindow(
        windowId = 99,
        pkg = "dev.pocketagent.appui.proto",
        layer = 5,
        type = WindowType.ACCESSIBILITY_OVERLAY,
        left = 0,
        top = 0,
        right = 1080,
        bottom = 900,
    )

    @Test
    fun aZeroWindowIdResolvesToTheElementsWindowAndIsNotOccluded() {
        // The exact e2e shape: windowId 0, point inside the inbox, the inbox is what is on top.
        assertEquals(
            HitTestResult.Clear,
            HitTest.test(
                x = 540,
                y = 300,
                targetWindowId = 0,
                windows = listOf(inbox()),
                resolvedTargetWindowId = inboxWindowId,
            ),
            "a tap whose window id was not filled in resolves to the element's own window",
        )
    }

    @Test
    fun aZeroWindowIdStillRefusesWhenAnOverlayOfTheSamePackageCoversThePoint() {
        // Same package, higher layer. The fix must not degrade into "same package passes".
        val verdict = HitTest.test(
            x = 540,
            y = 300,
            targetWindowId = 0,
            windows = listOf(inbox(), ownOverlay()),
            resolvedTargetWindowId = inboxWindowId,
        )
        val occluded = verdict as? HitTestResult.Occluded
            ?: throw AssertionError("our own overlay must still refuse the tap, got $verdict")
        assertEquals(WindowType.ACCESSIBILITY_OVERLAY, occluded.windowType)
        assertEquals(ownOverlay().windowId, occluded.windowId)
        assertEquals(ownOverlay().pkg, occluded.pkg)
    }

    @Test
    fun aKnownWindowIdIsStillComparedStrictly() {
        // A real id must not be silently replaced by the element's window: a stale or wrong id is
        // exactly what the hit test exists to catch.
        val other = OcclusionWindow(
            windowId = 77,
            pkg = "com.example.other",
            layer = 6,
            type = WindowType.APPLICATION,
            left = 0,
            top = 0,
            right = 1080,
            bottom = 900,
        )
        val verdict = HitTest.test(
            x = 540,
            y = 300,
            targetWindowId = inboxWindowId,
            windows = listOf(inbox(), other),
            resolvedTargetWindowId = inboxWindowId,
        )
        assertEquals(
            HitTestResult.Occluded::class.java,
            verdict::class.java,
            "a covering window that is not the named target still refuses",
        )
    }

    @Test
    fun aZeroWindowIdWithNothingResolvableIsRefused() {
        // Nothing to resolve from: fail closed rather than guess "it is probably the inbox".
        val verdict = HitTest.test(
            x = 540,
            y = 300,
            targetWindowId = 0,
            windows = listOf(inbox()),
            resolvedTargetWindowId = null,
        )
        val occluded = verdict as? HitTestResult.Occluded
            ?: throw AssertionError("an unresolvable target must not be waved through, got $verdict")
        assertEquals(HitTest.OCCLUDED, occluded.reason)
    }
}
