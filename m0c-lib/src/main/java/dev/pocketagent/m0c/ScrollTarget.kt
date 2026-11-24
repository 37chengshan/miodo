package dev.pocketagent.m0c

/*
 * TOOLS-1124 c11 requirement 3: scrolling a node that cannot scroll.
 *
 * Measured on 5560: the model scrolled `com.android.settings:id/search_action_bar` — a bar, not a list — the platform
 * answered `scroll_failed`, and the loop turned that into a card for the owner. The model picked a node it could see
 * and the node was the wrong one; the fix has to be "scroll the thing that can scroll", not "ask a person".
 *
 * The decision is a pure function over a small description of the tree, so it is testable without a device:
 *  - the named node, if it can scroll;
 *  - else the nearest ancestor that can;
 *  - else the largest scrollable container in the window;
 *  - else [Choice.Nothing], which the device layer reports as `nothing_to_scroll` — a code the model can act on
 *    (`swipe` instead) rather than a failure.
 *
 * **The chosen node still goes through the gate.** This only decides *which* node to prepare; the request's target,
 * its digests and its sensitivity are re-derived from the chosen element by the caller, and the loop will not act on
 * anything the gate did not admit.
 */
object ScrollTarget {

    /** The platform action for a request's direction. Every scroll went forward until 2026-11-23, "backward" too. */
    fun actionFor(direction: String): Int =
        if (direction == "backward") android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        else android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD

    /**
     * One node as this decision needs it: its scrollability, its ancestry, its size — and **which window it is in**.
     *
     * [windowId] and [pkg] are not decoration (c12 S1/S2). Without them the "largest container in the window"
     * fallback searched every application window on the display, so on a split screen, in picture-in-picture, or under
     * a dialog it could pick a scrollable container belonging to **another app** and scroll that. They also make the
     * node's identity unambiguous: two `RecyclerView`s in one app share a class name, so an id built from
     * "viewId or className plus windowId" collides, and a lookup by that string can return the wrong node. The
     * decision returns a [Choice] naming *the instance it was given*, not a string to be resolved again.
     */
    data class Node(
        val id: String,
        /** Whether the platform says this node accepts ACTION_SCROLL_FORWARD. */
        val scrollable: Boolean,
        /** False when the node is not visible or not on screen: it cannot be scrolled either. */
        val visible: Boolean = true,
        val width: Int = 0,
        val height: Int = 0,
        /** The ancestor chain, nearest first. Only nodes that can still be scrolled are candidates from here. */
        val ancestors: List<Node> = emptyList(),
        /** The window this node lives in. The largest-container fallback never crosses it. */
        val windowId: Int = 0,
        /** The app that owns that window. A different package is a different app, whatever the display. */
        val pkg: String = "",
    ) {
        val area: Long get() = width.toLong() * height.toLong()

        /** Whether [other] is in the same app window as this node: same package, same window id. */
        fun sameWindowAs(other: Node): Boolean =
            windowId != 0 && windowId == other.windowId && pkg.isNotEmpty() && pkg == other.pkg
    }

    /** What to scroll, or why nothing can be. */
    sealed interface Choice {
        /**
         * The node to scroll, identified **by position, not by name** (c13b R3).
         *
         * [index] is the position of the chosen node in the list the caller passed: the named node's ancestor chain
         * for [How.ANCESTOR], or the caller's `window` list for [How.LARGEST_CONTAINER]. The caller takes the handle
         * at that index.
         *
         * This is the fix for S2's bug, and it is not cosmetic. An id like "viewId or className#windowId" is not
         * unique — two same-class recyclers in one window share it — so resolving the choice by string could pick the
         * *other* one, and the first version of this code did exactly that. An index cannot collide.
         *
         * [id] stays for the log and for readable test assertions; nothing resolves it.
         */
        data class Scroll(val id: String, val how: How, val index: Int) : Choice

        /** Nothing in this window can scroll: the model should swipe, or stop. */
        data object Nothing : Choice

        enum class How { NAMED, ANCESTOR, LARGEST_CONTAINER }
    }

    /**
     * The node to scroll for [named], given every other node of the same window in [window].
     *
     * [window] is what the device layer already has in hand for this display: it is used only for the
     * largest-container fallback. An empty [window] still allows the first two rules.
     */
    fun choose(named: Node, window: List<Node>): Choice {
        // NAMED: the node itself, so index 0 — there is only one caller handle for it.
        if (named.visible && named.scrollable) return Choice.Scroll(named.id, Choice.How.NAMED, 0)
        // The nearest ancestor that can scroll: a text field inside a scrolling form is the ordinary case. The index is
        // the ancestor's position in `named.ancestors`, so the caller takes that handle and cannot be fooled by two
        // ancestors that happen to share an id.
        val ancestorIndex = named.ancestors.indexOfFirst { it.visible && it.scrollable }
        if (ancestorIndex >= 0) {
            return Choice.Scroll(named.ancestors[ancestorIndex].id, Choice.How.ANCESTOR, ancestorIndex)
        }
        // Nothing above the named node can scroll — the bar at the top of Settings is exactly this. The page still
        // scrolls, so fall back to its largest scrollable container, which is the list the user would drag.
        //
        // **Scoped to the node's own window and package** (c12 S1). A display can hold several application windows —
        // split screen, picture-in-picture, a dialog's own window — and the largest scrollable thing on the display may
        // belong to another app. Scrolling that would move a screen this task may not touch at all, so a named node
        // without a usable window identity gets no fallback: the first two rules are all it has.
        // The index is the position in the caller's `window` list, not in `scoped`: the caller indexes the list it
        // passed, so a filtered view's position would point at the wrong entry.
        val candidateIndices = window.indices.filter { i ->
            val node = window[i]
            (named.windowId == 0 || named.pkg.isEmpty() || node.sameWindowAs(named)) &&
                node.visible && node.scrollable && node.area > 0
        }
        if (named.windowId == 0 || named.pkg.isEmpty()) return Choice.Nothing
        val largestIndex = candidateIndices.maxByOrNull { window[it].area } ?: return Choice.Nothing
        return Choice.Scroll(window[largestIndex].id, Choice.How.LARGEST_CONTAINER, largestIndex)
    }
}
