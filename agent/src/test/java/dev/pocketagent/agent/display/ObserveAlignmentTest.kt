/*
 * F2, the agent's half of the alignment: the row the model reads, and the record that says which stage produced it.
 *
 * The two failures these tests exist for (loop/evidence/2026-11-27-jd-m6mini):
 *
 *  1. the prompt gave the model `- (not actionable) other: 搜索栏` with no way to tell that the search *input* was the
 *     unnamed clickable row below it — the model answered "the search bar has no ref, so I can't tap it";
 *  2. nothing in the logs could say which stage dropped the rest, because the raw tree, the filtered table and the
 *     prompt were never written down together.
 */
package dev.pocketagent.agent.display

import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.m0c.ObserveTrace
import dev.pocketagent.m0c.TraceCapture
import dev.pocketagent.m0c.TraceNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ObserveAlignmentTest {

    @get:Rule
    val temp = TemporaryFolder()

    /**
     * One raw node as the *service* wrote it.
     *
     * [outcome] is the wire word (`kept:<ref>:<reason>` / `dropped:<reason>`), not the collector's enum: the enum is
     * internal to `m0c-lib`, and the agent only ever sees the file's own vocabulary. Building the line the way the
     * service does is also what makes this test a check on the hand-over type rather than on a duplicate of it.
     */
    private fun node(
        path: String,
        outcome: String,
        label: String? = null,
        description: String? = null,
        clickable: Boolean = false,
    ) = TraceNode(
        path = path,
        depth = 3,
        childCount = 0,
        role = "other",
        pkg = "com.jingdong.app.mall",
        viewId = null,
        text = label,
        description = description,
        hint = null,
        visible = true,
        bounds = "0,297,1260,418",
        clickable = clickable,
        scrollable = false,
        outcome = outcome,
    )

    private fun capture(windowId: Int = 42, pkg: String = "com.jingdong.app.mall") = TraceCapture(
        displayId = 4,
        windowId = windowId,
        pkg = pkg,
        windowSource = "windowsOnAllDisplays",
        captureNote = "ok",
        windowInventory = listOf("w42:com.jingdong.app.mall"),
        nodes = listOf(
            node("0.3.0", "dropped:no_label_not_actionable", description = "搜索栏"),
            node("0.3.0.0.0.0.1.1", "kept:path:42:0.3.0.0.0.0.1.1:anonymous_interactive", label = "可口可乐330ml24瓶", clickable = true),
        ),
        elements = listOf(
            Element(
                ref = "path:42:0.3.0.0.0.0.1.1",
                role = ElementRole.OTHER,
                label = "可口可乐330ml24瓶",
                pkg = pkg,
                windowId = windowId,
                bounds = Bounds(161, 297, 588, 418),
                actionable = true,
                displayId = 4,
            ),
        ),
        truncated = false,
    )

    private fun observation() = Observation(
        taskId = "task",
        epoch = 3,
        capturedAt = 1_700_000_000_000L,
        generation = 7,
        contentVersion = 7,
        incarnation = "lease",
        displayId = 4,
        windows = listOf(Window("com.jingdong.app.mall", WindowType.APPLICATION, windowId = 42, displayId = 4)),
        elements = capture().elements,
    )

    // ---------------------------------------------------------------- the prompt's row

    @Test
    fun aSearchFieldSaysSoOnItsRow() {
        val node = PlanningNode(
            ref = "n0-a",
            role = ElementRole.EDIT_TEXT,
            label = "搜索商品",
            searchField = true,
        )
        val row = ModelPrompts.rowOf(node)
        assertEquals("- [n0-a] edit_text: 搜索商品 ${ModelPrompts.SEARCH_FIELD_MARK.trim()}", row)
    }

    @Test
    fun anOrdinaryRowIsUnchanged() {
        val node = PlanningNode(ref = "n0-a", role = ElementRole.BUTTON, label = "搜索")
        assertEquals("- [n0-a] button: 搜索", ModelPrompts.rowOf(node))
    }

    @Test
    fun theMarkIsExplainedOnlyWhenARowCarriesIt() {
        val withoutSearch = ModelPrompts.displayLoopScreen(
            listOf(PlanningNode("n0-a", ElementRole.BUTTON, "搜索")),
        )
        assertFalse("a page with no search box gets no rule about one", withoutSearch.contains("search box"))

        val withSearch = ModelPrompts.displayLoopScreen(
            listOf(
                PlanningNode("n0-a", ElementRole.BUTTON, "搜索"),
                PlanningNode("n0-b", ElementRole.EDIT_TEXT, "搜索商品", searchField = true),
            ),
        )
        assertTrue("the mark travels on the row", withSearch.contains(ModelPrompts.SEARCH_FIELD_MARK.trim()))
        assertTrue("and is explained once", withSearch.contains("is a search box"))
    }

    @Test
    fun aNotActionableRowThatIsASearchFieldStillSaysIt() {
        // A search field that cannot be tapped (a disabled search bar) is still worth naming: the model must not think
        // the absence of a ref means the page has no search box at all.
        val node = PlanningNode(ref = null, role = ElementRole.EDIT_TEXT, label = null, searchField = true)
        assertEquals("- (not actionable) edit_text: ${ModelPrompts.SEARCH_FIELD_MARK.trim()}", ModelPrompts.rowOf(node))
    }

    // ---------------------------------------------------------------- the three-stage record

    @Test
    fun theRecordJoinsThisObservationsRawTreeAndPrompt() {
        val file = File(temp.root, "observe-trace.jsonl")
        val writer = ObserveTraceWriter(
            trace = ObserveTrace(file),
            runId = "run-1",
            takeCaptures = { listOf(capture()) },
            lease = { "lease-1" },
        )
        val nodes = capture().elements.map { PlanningNode("n0-a", it.role, it.label) }
        writer.write(
            observation = observation(),
            prompt = nodes.joinToString("\n") { ModelPrompts.rowOf(it) },
            filtered = nodes.map { ModelPrompts.rowOf(it) },
        )
        val line = file.readLines().single()
        assertTrue("the raw stage has the dropped label with its reason", line.contains("dropped:no_label_not_actionable"))
        assertTrue("the filtered stage is the same rendering the prompt got", line.contains("\"filtered\":[\"- [n0-a] other: 可口可乐330ml24瓶\"]"))
        assertTrue("the prompt stage is verbatim", line.contains("\"prompt\":\"- [n0-a] other: 可口可乐330ml24瓶\""))
        assertTrue("identity: display, lease, window, stamp", line.contains("\"displayId\":4") && line.contains("\"leaseId\":\"lease-1\"") &&
            line.contains("\"windowId\":42") && line.contains("\"generation\":7"))
    }

    @Test
    fun aPopupHasItsOwnRecordUnderItsOwnWindow() {
        val file = File(temp.root, "observe-trace.jsonl")
        // The read saw two windows; the observation names only the app's, because the popup is system UI. Both records
        // are written, so "was the node in the popup instead" is answerable afterwards.
        val writer = ObserveTraceWriter(
            trace = ObserveTrace(file),
            runId = "run-1",
            takeCaptures = { listOf(capture(windowId = 51, pkg = "com.android.systemui"), capture()) },
            lease = { "lease-1" },
        )
        writer.write(observation = observation(), prompt = "- [n0-a] other: 可口可乐330ml24瓶", filtered = listOf("- [n0-a] other: 可口可乐330ml24瓶"))
        val records = file.readLines()
        assertEquals("one line per window of the read", 2, records.size)
        assertTrue("the observation's own window comes first", records[0].contains("\"windowId\":42"))
        assertTrue("the popup is recorded too", records[1].contains("\"windowId\":51") && records[1].contains("com.android.systemui"))
    }

    @Test
    fun noCaptureMeansNoRecordAndNoThrow() {
        val file = File(temp.root, "observe-trace.jsonl")
        val writer = ObserveTraceWriter(
            trace = ObserveTrace(file),
            runId = "run-1",
            takeCaptures = { emptyList() },
        )
        writer.write(observation = observation(), prompt = "x", filtered = listOf("x"))
        assertFalse("nothing was captured, so there is nothing to align", file.exists())
    }

    @Test
    fun aThrowingCaptureTakerDoesNotFailTheRun() {
        val file = File(temp.root, "observe-trace.jsonl")
        val writer = ObserveTraceWriter(
            trace = ObserveTrace(file),
            runId = "run-1",
            takeCaptures = { error("the service is gone") },
        )
        writer.write(observation = observation(), prompt = "x", filtered = listOf("x"))
        assertFalse("a diagnostic never throws into a run", file.exists())
    }

    @Test
    fun aReleaseBuildWritesNothing() {
        val file = File(temp.root, "observe-trace.jsonl")
        val writer = ObserveTraceWriter(trace = ObserveTrace(null), runId = "run-1", takeCaptures = { listOf(capture()) })
        writer.write(observation = observation(), prompt = "x", filtered = listOf("x"))
        assertFalse(file.exists())
    }

    @Test
    fun theObservationStampIdentifiesTheScreen() {
        // The record carries the observation's own identity, so a record can never be read as belonging to a later
        // screen with the same display: the lease, generation and content version are on the same line.
        val stamp: ObservationStamp = observation().stamp()
        assertEquals(4, stamp.displayId)
        assertEquals(7L, stamp.generation)
        assertEquals("lease", stamp.incarnation)
    }
}
