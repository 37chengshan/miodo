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

    /** One node as this decision needs it: its scrollability, its ancestry and its size. */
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
    ) {
        val area: Long get() = width.toLong() * height.toLong()
    }

    /** What to scroll, or why nothing can be. */
    sealed interface Choice {
        /** The node to scroll, and how it was reached (for the log and the tests). */
        data class Scroll(val id: String, val how: How) : Choice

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
        if (named.visible && named.scrollable) return Choice.Scroll(named.id, Choice.How.NAMED)
        // The nearest ancestor that can scroll: a text field inside a scrolling form is the ordinary case.
        named.ancestors.firstOrNull { it.visible && it.scrollable }?.let {
            return Choice.Scroll(it.id, Choice.How.ANCESTOR)
        }
        // Nothing above the named node can scroll — the bar at the top of Settings is exactly this. The page still
        // scrolls, so fall back to its largest scrollable container, which is the list the user would drag.
        val largest = window.filter { it.visible && it.scrollable && it.area > 0 }
            .maxByOrNull { it.area }
            ?: return Choice.Nothing
        // The node the model named is itself in the window; if it is the largest scrollable one, the first rule would
        // have caught it. Reaching here with the same id would mean the two disagree, and returning it again is the
        // honest answer (it is scrollable, it is the biggest).
        return Choice.Scroll(largest.id, Choice.How.LARGEST_CONTAINER)
    }
}
