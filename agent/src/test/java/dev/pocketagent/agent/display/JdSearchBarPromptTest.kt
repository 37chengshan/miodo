/*
 * TREE01 + OBS01, end to end: the JD screen as the tree really was, through the planner's own table, into the exact
 * text the model is given.
 *
 * The unit test in `m0c-lib` proves the collector keeps the search input and the search button. That is not the
 * acceptance condition by itself: the failure the model reported was *"the search bar has no ref, so I can't tap it"*,
 * so what has to be proven is the last mile — that `DisplayPlanningView.from` mints a ref for those elements and that
 * the prompt shows it, next to the non-actionable label that used to be the only row.
 */
package dev.pocketagent.agent.display

import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JdSearchBarPromptTest {

    private val pkg = "com.jingdong.app.mall"
    private val display = 4
    private val window = 42

    /**
     * The elements `ElementCollect` produces for the search bar, which is what `M0cService.observe` hands to the loop.
     *
     * Copied from the real dump (loop/evidence/2026-11-27-jd-m6mini): the label is not clickable, the input area is an
     * unnamed clickable view group labelled by its child's suggestion, and the search button is its own button.
     */
    private fun elements(): List<Element> = listOf(
        Element(
            ref = "com.jingdong.app.mall:id/bjg",
            role = ElementRole.OTHER,
            label = "搜索栏",
            pkg = pkg,
            windowId = window,
            bounds = Bounds(0, 297, 1260, 418),
            actionable = false,
            displayId = display,
        ),
        Element(
            // No platform id and no name of its own: a path ref, because that is this project's identity.
            ref = "path:42:0.3.0.0.0.0.1.1",
            role = ElementRole.OTHER,
            label = "可口可乐330ml24瓶",
            pkg = pkg,
            windowId = window,
            bounds = Bounds(161, 297, 588, 418),
            actionable = true,
            displayId = display,
            hint = null,
        ),
        Element(
            ref = "path:42:0.3.0.0.0.0.1.3.0",
            role = ElementRole.BUTTON,
            label = "搜索",
            pkg = pkg,
            windowId = window,
            bounds = Bounds(1018, 310, 1220, 404),
            actionable = true,
            displayId = display,
        ),
        Element(
            ref = "path:42:0.3.0.0.0.0.1.0",
            role = ElementRole.BUTTON,
            label = "扫啊扫",
            pkg = pkg,
            windowId = window,
            bounds = Bounds(34, 297, 155, 418),
            actionable = true,
            displayId = display,
        ),
    )

    private fun observation(elements: List<Element> = elements()) = Observation(
        taskId = "task",
        epoch = 3,
        capturedAt = 1_700_000_000_000L,
        generation = 7,
        contentVersion = 7,
        incarnation = "lease",
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = window, displayId = display)),
        elements = elements,
    )

    private fun view(): DisplayPlanningView =
        DisplayPlanningView.from(observation(), display, setOf(pkg))
            ?: error("the JD page must produce a planning view")

    /**
     * The prompt for [view].
     *
     * A view is minted once per call: `DisplayPlanningView.from` stamps each ref with a fresh turn id, so comparing a
     * ref read from one call with text rendered from another would compare two different (both correct) names.
     */
    private fun prompt(view: DisplayPlanningView = view()): String = ModelPrompts.displayLoopScreen(view.nodes)

    @Test
    fun theSearchInputsRowCarriesARefInThePromptTable() {
        val view = view()
        val input = view.nodes.single { it.label == "可口可乐330ml24瓶" }
        assertNotNull("TREE01: the search input area has a ref", input.ref)
        assertTrue("and the prompt prints it", prompt(view).contains("- [${input.ref}] other: 可口可乐330ml24瓶"))
    }

    @Test
    fun theSearchButtonsRowCarriesARefInThePromptTable() {
        val view = view()
        val button = view.nodes.single { it.label == "搜索" }
        assertNotNull("TREE01: the search button has a ref", button.ref)
        assertTrue("and the prompt prints it", prompt(view).contains("- [${button.ref}] button: 搜索"))
    }

    @Test
    fun theScanEntryIsNotNullEither() {
        val view = view()
        val scan = view.nodes.single { it.label == "扫啊扫" }
        assertNotNull("the JD scan entry the model needed is a target", scan.ref)
    }

    @Test
    fun everyRefInThePromptBelongsToThisWindow() {
        val view = view()
        val refs = Regex("""- \[(n\d+-[0-9a-f-]+)]""").findAll(prompt(view)).map { it.groupValues[1] }.toList()
        assertEquals("the three actionable rows are offered, and the label is not", 3, refs.size)
        refs.forEach { ref ->
            val target = view.target(ref)
            assertNotNull("a printed ref resolves to a target", target)
            assertEquals("and that target is of the app's window", window, target!!.windowId)
            assertEquals("on this display", display, target.displayId)
            assertEquals("of this package", pkg, target.pkg)
        }
    }

    @Test
    fun theNotActionableLabelCannotBeTappedAndSaysSo() {
        val table = prompt()
        val labelRow = table.lines().single { it.contains("搜索栏") }
        assertTrue("OBS01: the label is still readable, so the model can see it", labelRow.isNotBlank())
        assertTrue("and it is not a target", labelRow.startsWith("- (not actionable)"))
        assertFalse("no ref is invented for it", labelRow.contains("[n"))
    }

    @Test
    fun aSearchFieldIsMarkedForTheModel() {
        // The same page with a real search input (the app's own field rather than the suggestion container).
        val withField = observation(
            elements = listOf(
                Element(
                    ref = "path:42:0.9",
                    role = ElementRole.EDIT_TEXT,
                    label = "搜索商品",
                    pkg = pkg,
                    windowId = window,
                    bounds = Bounds(0, 297, 900, 418),
                    actionable = true,
                    displayId = display,
                    searchField = true,
                ),
            ),
        )
        val view = DisplayPlanningView.from(withField, display, setOf(pkg))!!
        val table = ModelPrompts.displayLoopScreen(view.nodes)
        assertTrue("the row says which row a query belongs in", table.contains("[search field]"))
        assertTrue("and the rule is explained once", table.contains("is a search box"))
    }

    @Test
    fun theFilteredStageIsExactlyThePromptRows() {
        // OBS01's alignment, on the agent side: the trace's `filtered` and the prompt are the same rendering, so a
        // reader comparing them cannot find a row that only one of them has.
        val view = view()
        val filtered = view.nodes.map { ModelPrompts.rowOf(it) }
        val table = prompt(view)
        filtered.forEach { row ->
            assertTrue("every filtered row is in the prompt verbatim: $row", table.contains(row))
        }
        assertEquals("and there is no extra row", filtered.size, table.lines().count { it.startsWith("- ") })
    }

    @Test
    fun anActionableRowWithNoLabelAtAllStillGetsARef() {
        // The degenerate JD case: an interactive node whose children carry nothing either (an icon-only button, a
        // container whose subtree was not read). Mika keeps it in the table, and the prompt must offer its ref: that is
        // exactly the row the model needed and could not name.
        val unnamed = observation(
            elements = listOf(
                Element(
                    ref = "path:42:0.3.0.0.0.0.1.1",
                    role = ElementRole.OTHER,
                    label = null,
                    pkg = pkg,
                    windowId = window,
                    bounds = Bounds(161, 297, 588, 418),
                    actionable = true,
                    displayId = display,
                ),
            ),
        )
        val view = DisplayPlanningView.from(unnamed, display, setOf(pkg))!!
        val node = view.nodes.single()
        assertNotNull("an unnamed interactive node is still a target", node.ref)
        assertEquals("- [${node.ref}] other:", ModelPrompts.rowOf(node))
    }

    @Test
    fun theSameRowTwiceInTheObservationGetsNoRef() {
        // A screen that names one element twice (two window snapshots, a duplicated node) cannot be acted on through
        // that name: the ref is withheld, and the row is still readable.
        val duplicated = elements() + elements()[1].copy()
        val view = DisplayPlanningView.from(observation(duplicated), display, setOf(pkg))!!
        val input = view.nodes.first { it.label == "可口可乐330ml24瓶" }
        assertEquals("an ambiguous ref is no ref", null, input.ref)
        assertTrue("but the row is still there", ModelPrompts.rowOf(input).contains("可口可乐330ml24瓶"))
    }
}
