package dev.pocketagent.m0c

import dev.pocketagent.m0c.ScrollTarget.Choice
import dev.pocketagent.m0c.ScrollTarget.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c11 requirement 3: scroll the thing that can scroll.
 *
 * The measured failure (5560) is one line of log — `rule=scroll_failed targetRef=…:id/search_action_bar` — and this
 * file is the replacement rule. It is pure so the choice can be pinned without a device; the device layer only turns
 * the chosen id into a node and hands it back through the gate.
 */
class ScrollTargetTest {

    private fun node(
        id: String,
        scrollable: Boolean = false,
        visible: Boolean = true,
        w: Int = 0,
        h: Int = 0,
        ancestors: List<Node> = emptyList(),
        windowId: Int = 7,
        pkg: String = "com.android.settings",
    ) = Node(id, scrollable, visible, w, h, ancestors, windowId, pkg)

    @Test
    fun aScrollableNodeIsUsedAsNamed() {
        val searchBar = node("search_action_bar", scrollable = true)

        assertEquals(Choice.Scroll("search_action_bar", Choice.How.NAMED, 0), ScrollTarget.choose(searchBar, emptyList()))
    }

    @Test
    fun aBarThatCannotScrollGetsItsScrollingAncestor() {
        // The 5560 case: the bar itself cannot scroll, and the list it sits in can.
        val list = node("list", scrollable = true, w = 1000, h = 2000)
        val searchBar = node("search_action_bar", ancestors = listOf(list))

        assertEquals(Choice.Scroll("list", Choice.How.ANCESTOR, 0), ScrollTarget.choose(searchBar, listOf(list, searchBar)))
    }

    @Test
    fun theNearestScrollableAncestorWins() {
        // Two levels can scroll; the one directly above the named node is what a finger inside it would move.
        val outer = node("outer", scrollable = true, w = 1000, h = 2000)
        val inner = node("inner", scrollable = true, w = 500, h = 500, ancestors = listOf(outer))
        val cell = node("cell", ancestors = listOf(inner, outer))

        assertEquals(Choice.Scroll("inner", Choice.How.ANCESTOR, 0), ScrollTarget.choose(cell, listOf(outer, inner, cell)))
    }

    @Test
    fun noAncestorFallsBackToTheLargestContainerInTheWindow() {
        // The bar has no scrollable ancestor (it is outside the list in the tree), but the page's list is right there.
        val list = node("list", scrollable = true, w = 1000, h = 2000)
        val searchBar = node("search_action_bar")

        assertEquals(
            Choice.Scroll("list", Choice.How.LARGEST_CONTAINER, 0),
            ScrollTarget.choose(searchBar, listOf(list, searchBar)),
        )
    }

    @Test
    fun twoAncestorsSharingAnIdAreToldApartByPosition() {
        // c13b R3: an id is not unique. The first (unscrollable) ancestor and the second (scrollable) one share
        // "RecyclerView#7", so a lookup by id would pick the wrong one — the index they were offered at cannot.
        val outerId = "androidx.recyclerview.widget.RecyclerView#7"
        val scrolling = node(outerId, scrollable = true, w = 1000, h = 2000)
        val notScrolling = node(outerId, scrollable = false, w = 1000, h = 2000)
        val named = node("bar", ancestors = listOf(notScrolling, scrolling))

        val choice = ScrollTarget.choose(named, listOf(notScrolling, scrolling, named)) as Choice.Scroll

        assertEquals("the second ancestor is the scrollable one", 1, choice.index)
        assertEquals(Choice.How.ANCESTOR, choice.how)
    }

    @Test
    fun twoRecyclersSharingAnIdAreToldApartByPosition() {
        // The same collision in the window list: the first is small, the second is the big one, both named
        // "RecyclerView#7". The chosen index must be the *second*, and it must index the caller's own list.
        val shared = "androidx.recyclerview.widget.RecyclerView#7"
        val small = node(shared, scrollable = true, w = 100, h = 100)
        val big = node(shared, scrollable = true, w = 1000, h = 2000)
        val bar = node("bar")

        val choice = ScrollTarget.choose(bar, listOf(small, big, bar)) as Choice.Scroll

        assertEquals("the big one is second in the caller's list", 1, choice.index)
        assertEquals(Choice.How.LARGEST_CONTAINER, choice.how)
    }

    @Test
    fun theLargestContainerIsChosenNotTheFirst() {
        val small = node("small", scrollable = true, w = 100, h = 100)
        val big = node("big", scrollable = true, w = 1000, h = 2000)
        val bar = node("bar")

        assertEquals(Choice.Scroll("big", Choice.How.LARGEST_CONTAINER, 1), ScrollTarget.choose(bar, listOf(small, big)))
    }

    @Test
    fun nothingScrollableIsSaidPlainly() {
        // `nothing_to_scroll` is a code the model can act on ("swipe instead"), unlike scroll_failed which looked like
        // a failure the user had to fix.
        assertEquals(Choice.Nothing, ScrollTarget.choose(node("bar"), listOf(node("label", w = 100, h = 20))))
    }

    @Test
    fun anInvisibleAncestorIsNotUsed() {
        // A collapsed section cannot scroll: choosing it would fail exactly like the node the model named.
        val hidden = node("hidden", scrollable = true, visible = false, w = 1000, h = 2000)
        val bar = node("bar", ancestors = listOf(hidden))

        assertEquals(Choice.Nothing, ScrollTarget.choose(bar, listOf(hidden)))
    }

    @Test
    fun aZeroSizedScrollableNodeIsNotAUsefulFallback() {
        // A scrollable with no area cannot be dragged; preferring it would waste the turn.
        val zero = node("zero", scrollable = true, w = 0, h = 0)
        val bar = node("bar")

        assertEquals(Choice.Nothing, ScrollTarget.choose(bar, listOf(zero)))
    }

    @Test
    fun anInvisibleNamedNodeStillGetsTheAncestor() {
        // The model named something that scrolled away. Its parent list is still the right thing to move.
        val list = node("list", scrollable = true, w = 1000, h = 2000)
        val gone = node("gone", visible = false, ancestors = listOf(list))

        assertEquals(Choice.Scroll("list", Choice.How.ANCESTOR, 0), ScrollTarget.choose(gone, listOf(list)))
    }

    // ---- c12 S1: the fallback never crosses into another app's window -------------------------------------

    @Test
    fun theLargestFallbackStaysInTheNamedNodesOwnWindow() {
        // Split screen: two application windows on one display, and the other app's list is bigger. Scrolling it would
        // move a screen this task may not touch at all.
        val theirs = node("their-list", scrollable = true, w = 2000, h = 4000, windowId = 11, pkg = "com.other.app")
        val bar = node("bar", windowId = 7, pkg = "com.android.settings")

        assertEquals(
            "the larger container in another window must not be chosen",
            Choice.Nothing,
            ScrollTarget.choose(bar, listOf(theirs, bar)),
        )
    }

    @Test
    fun aSameWindowSamePackageContainerIsStillFound() {
        val ours = node("our-list", scrollable = true, w = 1000, h = 2000, windowId = 7, pkg = "com.android.settings")
        val bar = node("bar", windowId = 7, pkg = "com.android.settings")

        assertEquals(
            Choice.Scroll("our-list", Choice.How.LARGEST_CONTAINER, 0),
            ScrollTarget.choose(bar, listOf(ours, bar)),
        )
    }

    @Test
    fun aDifferentPackageInTheSameWindowIdIsStillRefused() {
        // Window ids are per-display counters; a rebuilt window can reuse a number. The package is the other half of
        // the identity, so both must match.
        val impostor = node("list", scrollable = true, w = 1000, h = 2000, windowId = 7, pkg = "com.other.app")
        val bar = node("bar", windowId = 7, pkg = "com.android.settings")

        assertEquals(Choice.Nothing, ScrollTarget.choose(bar, listOf(impostor, bar)))
    }

    @Test
    fun aNamedNodeWithNoWindowIdentityGetsNoFallback() {
        // c12 S1's last clause, literally: no window id means the ancestor chain is all it has.
        val list = node("list", scrollable = true, w = 1000, h = 2000, windowId = 0, pkg = "")
        val bar = node("bar", windowId = 0, pkg = "")

        assertEquals(Choice.Nothing, ScrollTarget.choose(bar, listOf(list, bar)))
    }

    @Test
    fun everyChoiceNamesANodeThatWasActuallyOffered() {
        // The invariant the gate depends on: the id returned is one the window described, never an invented one.
        val window = listOf(
            node("a", scrollable = true, w = 10, h = 10),
            node("b", scrollable = true, w = 20, h = 20),
            node("c"),
        )
        val choice = ScrollTarget.choose(node("c"), window)

        assertTrue("chosen ${(choice as Choice.Scroll).id}", window.any { it.id == choice.id })
    }

    @Test
    fun backwardGoesBack() {
        assertEquals(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, ScrollTarget.actionFor("backward"))
        assertEquals(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, ScrollTarget.actionFor("forward"))
    }
}
