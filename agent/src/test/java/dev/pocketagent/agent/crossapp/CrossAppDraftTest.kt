package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.SlotShape
import dev.pocketagent.agent.SlotNeed
import dev.pocketagent.agent.Subtask
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M07b oracle: the fill step's draft carries the slot provenance, so the M08 guard sees a screen-sourced body.
 */
class CrossAppDraftTest {

    private val pkgB = "dev.pocket.b"

    private fun plan() = AgentPlan(
        title = "t", app = "B", pkg = pkgB, to = "Alice", body = "", steps = emptyList(),
        subtasks = listOf(
            Subtask("read", "A", "dev.pocket.a", produces = SlotName("body")),
            Subtask("write", "B", pkgB, needs = listOf(SlotNeed(SlotName("body"), SlotShape.TEXT))),
        ),
    )

    private fun input(subtask: Subtask, slots: Map<String, String>, screen: Observation = filled("hello")) =
        StagedCrossAppRun.StepInput(
            subtask = subtask,
            pkg = pkgB,
            slots = slots,
            missingSlots = emptySet(),
            screen = screen,
        )

    /** The filled screen: an input box holding [body]. */
    private fun filled(body: String) = Observation(
        taskId = "task",
        epoch = 1L,
        capturedAt = 0L,
        generation = 1L,
        displayId = 4,
        windows = listOf(Window(pkgB, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = listOf(
            Element(
                ref = "input",
                role = ElementRole.EDIT_TEXT,
                value = body,
                pkg = pkgB,
                windowId = 7,
                bounds = Bounds(0, 0, 500, 100),
                displayId = 4,
            ),
        ),
    )

    @Test
    fun aCompositionFromAStoppedOrEarlierRunIsDropped() {
        // 11-22 (OCR): a fill stage can finish its blocking read after Stop cleared the book.
        val draft = ComposedDraft("Alice", "hello", setOf(dev.pocketagent.agent.SlotName("body")))
        val book = SendDraftBook()
        book.begin("run-1")
        book.compose(draft, "run-1")
        assertEquals(draft, book.composition())
        book.clear()
        book.compose(draft, "run-1")
        assertEquals("after a stop the late write is dropped", null, book.composition())
        book.begin("run-2")
        book.compose(draft, "run-1")
        assertEquals("and the next run never sees it", null, book.composition())
        book.compose(draft.copy(body = "hi"), "run-2")
        assertEquals("hi", book.composition()?.body)
    }

    @Test
    fun fillStepDraftIsMarkedScreenSourced() {
        val write = plan().subtasks[1]
        val draft = CrossAppDrafts.composed(plan(), input(write, mapOf("body" to "hello")), filled("hello"))
        assertTrue("the fill step leaves a draft", draft != null)
        assertEquals("Alice", draft!!.recipient)
        assertEquals("hello", draft.body)
        assertTrue("the used slot marks it as screen-sourced", draft.screenSourced)

        val book = SendDraftBook()
        book.compose(draft)
        val approved = book.approve(
            runId = "run-1", approvalId = "a1", epoch = 1L, pkg = pkgB,
            recipientRef = "input", recipient = "Alice", body = "hello",
        )
        assertTrue("the approved body keeps the mark", approved.screenSourced)
    }

    @Test
    fun aDraftWithAChangedSlotOrAnObscuredFrontDoesNotPass() {
        val p = plan()
        val input = input(p.subtasks[1], mapOf("body" to "hello"))
        assertNull(CrossAppDrafts.composed(p, input, filled("hell0")))
        val obscured = filled("hello").copy(windows = listOf(Window("dev.pocket.other", WindowType.APPLICATION, windowId = 7)))
        assertNull(CrossAppDrafts.composed(p, input, obscured))
    }

    @Test
    fun readStepProducesNoDraftAndAnUnmarkedBodyStaysUnmarked() {
        val read = plan().subtasks[0]
        assertNull("a read step's answer is evidence, not a draft", CrossAppDrafts.composed(plan(), input(read, emptyMap()), filled("hello")))

        val unmarked = CrossAppDrafts.composed(plan(), input(plan().subtasks[1], emptyMap()), filled("hello"))
        assertTrue(unmarked != null)
        assertFalse("no slot means an ordinary typed body", unmarked!!.screenSourced)
        val book = SendDraftBook()
        book.compose(unmarked)
        assertFalse(
            "and the guard does not treat it as screen-sourced",
            book.approve("run-1", null, 1L, pkgB, null, "Alice", "hello").screenSourced,
        )
        // A changed body after composing loses the mark, even when slots were used.
        val changed = CrossAppDrafts.composed(plan(), input(plan().subtasks[1], mapOf("body" to "hello")), filled("hello"))
        book.compose(changed!!)
        assertFalse(
            "the card's body is the one that was composed",
            book.approve("run-1", null, 1L, pkgB, null, "Alice", "hello there").screenSourced,
        )
    }
}
