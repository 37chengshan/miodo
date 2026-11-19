package dev.pocketagent.engine

/**
 * Which screen a task is on, and what is in front there.
 *
 * The foreground check used to ask the owner's screen for every task. On a virtual display the owner is looking
 * at something else, so a target that was the only thing on the task's screen read as not-in-front, and the task
 * was handed back as `foreground_launch_blocked` before it ran anything. Keeping the rule here — no Android
 * types — is what lets it be tested against the exact shape that failed.
 */
object ScreenTarget {

    /** The parts of a captured window this rule needs. */
    data class Window(val pkg: String, val displayId: Int, val active: Boolean, val focused: Boolean = false)

    /** The windows that belong to [displayId]; the main display is 0. */
    fun windowsOf(displayId: Int, windows: List<Window>, mainDisplay: Int = 0): List<Window> =
        windows.filter { it.displayId == displayId || (displayId == mainDisplay && it.displayId == mainDisplay) }

    /**
     * The app in front on [displayId]: the last active window there, or the topmost when none is marked active
     * (a captured list is bottom-to-top, so the last one is what the owner sees).
     */
    fun appInFront(displayId: Int, windows: List<Window>, mainDisplay: Int = 0): String? {
        val here = windowsOf(displayId, windows, mainDisplay)
        if (here.isEmpty()) return null
        return here.lastOrNull { it.active }?.pkg ?: here.last().pkg
    }
}
