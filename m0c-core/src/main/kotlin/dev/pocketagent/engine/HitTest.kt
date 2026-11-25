package dev.pocketagent.engine

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.WindowType

/**
 * What the dispatcher must know about one window before a coordinate tap: which window draws
 * on top at this point, and may we inject there.
 *
 * Data only, so the platform layer can fill it from `AccessibilityWindowInfo` and a JVM test can
 * fill it from a literal. [layer] follows the platform: a **higher** layer is drawn above a lower
 * one.
 */
data class OcclusionWindow(
    val windowId: Int,
    val pkg: String,
    val layer: Int,
    val type: WindowType,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val displayId: Int = MAIN_DISPLAY_ID,
) {
    fun contains(x: Int, y: Int): Boolean = x >= left && x < right && y >= top && y < bottom

    companion object {
        /**
         * The package recorded for a window whose owner cannot be determined.
         *
         * A window with no readable root is *exactly* the kind that occludes and must not be
         * skipped: a secure window, a keyguard surface, some system overlays. So an unknown owner
         * is a placeholder, not a reason to drop the window.
         */
        const val UNKNOWN_PKG: String = "?"

        /**
         * Pure mapping from one platform window's fields to an [OcclusionWindow].
         *
         * [bounds] is null only when the platform would not report geometry at all; the caller
         * turns that into a fail-closed refusal, because a window we cannot place might be
         * anywhere. [rootPkg] null means the owner is unreadable, which is *not* fatal: the window
         * still occupies its rectangle and therefore still occludes.
         *
         * [platformType] is `AccessibilityWindowInfo.getType()`; the constants are Android API
         * values and are stable, repeated here so this stays a pure JVM function.
         */
        fun fromPlatform(
            windowId: Int,
            platformType: Int,
            layer: Int,
            bounds: Bounds?,
            rootPkg: String?,
            displayId: Int = MAIN_DISPLAY_ID,
        ): OcclusionWindow? {
            if (bounds == null) return null
            return OcclusionWindow(
                windowId = windowId,
                pkg = rootPkg?.takeIf { it.isNotEmpty() } ?: UNKNOWN_PKG,
                layer = layer,
                type = typeOf(platformType),
                left = bounds.left,
                top = bounds.top,
                right = bounds.right,
                bottom = bounds.bottom,
                displayId = displayId,
            )
        }

        /** `AccessibilityWindowInfo.TYPE_*` to the contract's kinds; anything odd reads as SYSTEM. */
        fun typeOf(platformType: Int): WindowType = when (platformType) {
            1 -> WindowType.APPLICATION          // TYPE_APPLICATION
            2 -> WindowType.INPUT_METHOD         // TYPE_INPUT_METHOD
            4 -> WindowType.ACCESSIBILITY_OVERLAY // TYPE_ACCESSIBILITY_OVERLAY
            else -> WindowType.SYSTEM            // 3 TYPE_SYSTEM, 5 SPLIT_SCREEN_DIVIDER, and unknown
        }

        /**
         * Every captured window, or an empty list when the screen could not be read.
         *
         * Empty is the fail-closed answer: [HitTest.test] refuses a tap with no windows, so a
         * failed capture can never be mistaken for "nothing is covering the point".
         */
        fun capture(platform: List<OcclusionWindow?>): List<OcclusionWindow> =
            if (platform.any { it == null }) emptyList() else platform.filterNotNull()
    }
}

/** The verdict for one coordinate tap. */
sealed interface HitTestResult {
    /** Nothing between the finger and the intended window. */
    data object Clear : HitTestResult

    /**
     * Something else is on top at that point. [reason] is the journal reason (`occluded_by_window`);
     * [windowType]/[pkg] are what covered it — never a title or any text from it.
     */
    data class Occluded(
        val reason: String,
        val windowType: WindowType,
        val pkg: String,
        val layer: Int,
        /** The covering window's platform id. Not text from it; useful when diagnosing a report. */
        val windowId: Int = 0,
    ) : HitTestResult

    /** The point is not inside any window we were given, or the list was empty. */
    data class OffScreen(val reason: String) : HitTestResult
}

/**
 * Point-in-window hit testing before a coordinate injection.
 *
 * The gate already checks the *target element* and its window type, but a tap is delivered at
 * coordinates: between observing the screen and injecting, our own approval sheet, a system dialog
 * or another app's window can be on top of the same point, and the tap then lands on whatever is
 * actually drawn there. So the last question before injecting is "what is on top at this exact
 * pixel", and the only acceptable answer is "the window the target lives in".
 *
 * Pure by design: the device side collects [OcclusionWindow]s, this decides. That keeps the rule
 * testable without a device and readable in one screen.
 */
object HitTest {

    /** The reason string a refusal records. Matches the journal's snake_case reasons. */
    const val OCCLUDED: String = "occluded_by_window"

    /** The app's own next window took the target's place: the screen moved, nothing was put over it. */
    const val REPLACED: String = "window_replaced"

    /** The reason the covered tap is refused with. Only the target app's own page counts as the screen having moved. */
    fun refusal(occluded: HitTestResult.Occluded, targetPkg: String, sensitive: Boolean): String =
        if (!sensitive && occluded.windowType == WindowType.APPLICATION && occluded.pkg == targetPkg) REPLACED
        else occluded.reason

    /** The reason when the point is outside every window, or no windows were captured. */
    const val OFF_SCREEN: String = "point_off_screen"

    /**
     * Decide whether a tap at ([x], [y]) aimed at [targetWindowId] may be injected.
     *
     * [windows] may be in any order; the highest [OcclusionWindow.layer] that contains the point
     * wins, which is what the platform actually draws there. When that topmost window is not the
     * target's, the tap is refused — including when the thing on top is one of our own overlays,
     * because "ours" is not "the one we meant to touch".
     */
    fun test(
        x: Int,
        y: Int,
        targetWindowId: Int,
        windows: List<OcclusionWindow>,
        /**
         * The window the target element is really in, when the request did not name one.
         *
         * `windowId = 0` means "not filled in" throughout the contract: `resolveNode` treats it as
         * "whichever window matches". Comparing that literal 0 against real window ids made a tap
         * be refused by the very window it belonged to. Keep this fallback for the main display.
         * A secondary display requires a positive window id from its observed target.
         */
        resolvedTargetWindowId: Int? = null,
        targetDisplayId: Int = MAIN_DISPLAY_ID,
    ): HitTestResult {
        if (targetDisplayId < MAIN_DISPLAY_ID) return HitTestResult.OffScreen(OFF_SCREEN)
        val covering = windows.filter { it.displayId == targetDisplayId && it.contains(x, y) }
        if (covering.isEmpty()) return HitTestResult.OffScreen(OFF_SCREEN)
        // The platform draws these in layer order; ties cannot happen for real windows, but if two
        // report the same layer the later one in the list is treated as higher (stable decision,
        // not a coin flip).
        val top = covering.withIndex().maxWithOrNull(
            compareBy<IndexedValue<OcclusionWindow>> { it.value.layer }.thenBy { it.index },
        )?.value
            ?: return HitTestResult.OffScreen(OFF_SCREEN)
        val expected = when {
            targetWindowId > 0 -> targetWindowId
            targetDisplayId == MAIN_DISPLAY_ID -> resolvedTargetWindowId
            else -> null
        }
        if (top.windowId == expected) return HitTestResult.Clear
        return HitTestResult.Occluded(
            reason = OCCLUDED,
            windowType = top.type,
            pkg = top.pkg,
            layer = top.layer,
            windowId = top.windowId,
        )
    }
}
