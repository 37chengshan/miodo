package dev.pocketagent.engine

/**
 * What one captured window is, as far as choosing the screen is concerned.
 *
 * Deliberately not the platform's `AccessibilityWindowInfo`: this decision is about evidence, and it is worth
 * testing without Android. The backends map their windows onto this.
 */
data class WindowFacts(
    val pkg: String,
    val windowId: Int,
    val layer: Int,
    /** The platform's `isActive || isFocused`. On a virtual display nothing sets it; on the main display it can. */
    val active: Boolean,
    val focused: Boolean,
    val elements: Int,
)

/**
 * Which captured window is "the screen" for an observation.
 *
 * Written because the two backends disagreed, and the disagreement was a user-visible bug. The virtual-display
 * backend had been fixed (FIX3) to ignore the active flag: on a display nothing marks as active, the flag is not
 * evidence of anything, and an empty window is not a screen. The main-display backend still chose by the flag,
 * so a window the platform did not mark active was dropped and every read came back empty — on a phone whose
 * accessibility service could read the tree perfectly well.
 *
 * The rule, in one sentence: **the topmost window that has content; the active flag only breaks a tie.**
 *
 * [windows] must be sorted by layer, ascending — the last one is the one in front.
 */
object ActiveWindowChoice {
    fun choose(windows: List<WindowFacts>): WindowFacts? {
        if (windows.isEmpty()) return null
        val withContent = windows.filter { it.elements > 0 }
        // Nothing has content: every candidate is a page that has drawn no nodes yet. That is a loading screen,
        // and the topmost one is what the caller should wait on — returning null would make "still loading"
        // indistinguishable from "nothing is there".
        if (withContent.isEmpty()) return windows.last()
        // The active window wins when it has content: it is the platform's own answer to "what is in front", and
        // it is worth preferring when it agrees with having content.
        withContent.lastOrNull { it.active }?.let { return it }
        // Otherwise content decides, topmost first. This is the fix: the flag is not evidence that a window is
        // not the screen.
        return withContent.last()
    }

    /**
     * [windows] (by layer, ascending) with the one the observation was read from in front.
     *
     * The planning layer takes the last application window as the foreground one and keeps only its elements. A
     * tooltip of the same app above the page (Clock's first run, 5560, 11-24) was that last window, the elements were
     * the page's, and the run waited for a screen it could already read. Only windows of the *same* app may be stepped
     * over: another app's window above the page stays in front, and is refused as before.
     */
    fun <T> chosenInFront(windows: List<T>, chosen: T?, pkg: (T) -> String): List<T> {
        val at = windows.indexOf(chosen)
        if (chosen == null || at < 0) return windows
        if (windows.drop(at + 1).any { pkg(it) != pkg(chosen) }) return windows
        return windows.filterIndexed { i, _ -> i != at } + chosen
    }

    /**
     * The same app's windows above [chosen] — a tooltip, a popup menu, a guide bubble — exactly the ones
     * [chosenInFront] steps over.
     *
     * B1 (11-29 walk): stepping over them kept the page as "the screen", but the page's controls under them are
     * refused as occluded_by_window. Clock's bedtime tooltip sat over its + button; only the page's nodes reached the
     * model, which was told to dismiss a window it had never been shown, and five refused taps later the guard ended
     * the run. Their elements are read with the page's, each keeping its own window. Another app above the page
     * adds nothing: that page is not in front.
     */
    fun <T> sameAppAbove(windows: List<T>, chosen: T?, pkg: (T) -> String): List<T> {
        val at = windows.indexOf(chosen)
        if (chosen == null || at < 0) return emptyList()
        val above = windows.drop(at + 1)
        return if (above.any { pkg(it) != pkg(chosen) }) emptyList() else above
    }
}
