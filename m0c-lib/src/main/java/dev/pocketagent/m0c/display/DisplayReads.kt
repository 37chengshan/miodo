package dev.pocketagent.m0c.display

/**
 * b16: how an observation read treats a display that the platform no longer has.
 *
 * The device run spent four eight-second waits reading a display that had been removed when wireless debugging was
 * turned off. The distinction this makes is the whole fix — and it is a distinction, not a new timer:
 *
 *  - **The display is gone** ([ReadAction.ReturnEmpty]): there is nothing to wait for. The caller gets an empty
 *    observation at once, and the loop ends with `DISPLAY_LOST` instead of spending its blind allowance.
 *  - **The display exists but has no window yet** ([ReadAction.KeepWaiting]): a cold start, a transition, a page
 *    being rebuilt. This is the case the old eight-second rule existed for, and it is unchanged to the millisecond.
 */
object DisplayReads {

    /**
     * When a real application window is already on the display with 0 accessibility elements (e.g. WeChat on a
     * virtual display), wait only a brief layout window on the first read before handing off to OCR fallback, and
     * short-circuit almost immediately on subsequent reads for that same package.
     */
    const val EMPTY_TREE_FIRST_WAIT_MS: Long = 700L
    const val EMPTY_TREE_KNOWN_WAIT_MS: Long = 100L

    /** What one read should do when it has an empty capture. */
    enum class ReadAction {
        /** Answer empty now; waiting cannot help. */
        ReturnEmpty,

        /** Ask again after the usual pause, until the existing ceiling. */
        KeepWaiting,
    }

    /**
     * Maximum time to wait for accessibility nodes when a real app window is already present on the display with
     * `elements.isEmpty()`. Unlike a genuinely empty display (cold start / transition, which keeps [fullCeilingMs]),
     * a self-drawn app window like WeChat will stay at 0 elements for the whole 8 s ceiling on every single step.
     */
    fun emptyTreeCeilingMs(knownEmptyPkg: Boolean, fullCeilingMs: Long): Long =
        minOf(fullCeilingMs, if (knownEmptyPkg) EMPTY_TREE_KNOWN_WAIT_MS else EMPTY_TREE_FIRST_WAIT_MS)

    /**
     * The action for an empty capture.
     *
     * [displayExists] is the platform's answer (`DisplayManager.getDisplay(id) != null`), never the lease book: a
     * display removed by the system never unregisters its lease, which is why the old test could not see it.
     */
    fun onEmptyCapture(
        displayExists: Boolean,
        elapsedMs: Long,
        ceilingMs: Long,
        /**
         * A content window was on the display but the service was not handed its root.
         *
         * Waiting is for a window that has not been drawn yet. A window the platform withheld is already drawn;
         * another read returns the same withheld root, so the cause must go back to the loop now.
         */
        rootMissing: Boolean = false,
    ): ReadAction = when {
        !displayExists -> ReadAction.ReturnEmpty
        rootMissing -> ReadAction.ReturnEmpty
        elapsedMs >= ceilingMs -> ReadAction.ReturnEmpty
        else -> ReadAction.KeepWaiting
    }

    /**
     * Whether this empty read is the one worth a log line.
     *
     * Once per gone display, not once per read: the device log had four identical lines and no way to see they were
     * one fact.
     */
    fun shouldLogGone(alreadyLogged: Boolean, displayExists: Boolean): Boolean = !displayExists && !alreadyLogged
}
