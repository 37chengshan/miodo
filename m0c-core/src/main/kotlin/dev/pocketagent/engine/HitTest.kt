package dev.pocketagent.engine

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
    /**
     * True when this window belongs to pocket-agent and is the whitelisted target activity (the
     * bundled inbox). Every other window of ours — capsule, approval sheet, settings, chat — is an
     * overlay and occludes.
     */
    val isTargetActivity: Boolean = false,
) {
    fun contains(x: Int, y: Int): Boolean = x >= left && x < right && y >= top && y < bottom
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
    fun test(x: Int, y: Int, targetWindowId: Int, windows: List<OcclusionWindow>): HitTestResult {
        if (windows.isEmpty()) return HitTestResult.OffScreen(OFF_SCREEN)
        val covering = windows.filter { it.contains(x, y) }
        if (covering.isEmpty()) return HitTestResult.OffScreen(OFF_SCREEN)
        // The platform draws these in layer order; ties cannot happen for real windows, but if two
        // report the same layer the later one in the list is treated as higher (stable decision,
        // not a coin flip).
        val top = covering.maxWithOrNull(compareBy<OcclusionWindow> { it.layer }.thenBy { windows.indexOf(it) })
            ?: return HitTestResult.OffScreen(OFF_SCREEN)
        if (top.windowId == targetWindowId) return HitTestResult.Clear
        return HitTestResult.Occluded(
            reason = OCCLUDED,
            windowType = top.type,
            pkg = top.pkg,
            layer = top.layer,
        )
    }
}
