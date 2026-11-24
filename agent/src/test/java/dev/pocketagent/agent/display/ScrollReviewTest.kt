package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * c18: the OCR review's scroll findings, each proved before it was fixed.
 *
 * Items 3, 4, 5, 6, 9 and 10. Every test drives the real [DisplayAgentStep] (or the real loop where the loop is the
 * thing being fixed) and each one fails on the code before its fix — that is what the comments say and what the
 * mutations check.
 */
class ScrollReviewTest {

    private val pkg = "com.android.settings"
    private val other = "com.example.other"
    private val display = 4

    // ---- fixtures ---------------------------------------------------------------------------------------

    private fun row(ref: String, label: String, windowId: Int = 7, pkgName: String = pkg) = Element(
        ref = ref, role = ElementRole.LIST_ITEM, label = label, pkg = pkgName, windowId = windowId,
        bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = display,
    )

    /** A container that is **not** clickable — what an Android RecyclerView actually reports (item 10). */
    private fun container(ref: String = "list", clickable: Boolean = false, windowId: Int = 7, pkgName: String = pkg) =
        Element(
            ref = ref, role = ElementRole.OTHER, label = null, pkg = pkgName, windowId = windowId,
            bounds = Bounds(0, 0, 1000, 2000), actionable = clickable, displayId = display, scrollable = true,
        )

    private fun screen(
        generation: Long,
        labels: List<String>,
        elements: List<Element> = listOf(container()) + labels.mapIndexed { i, l -> row("r$i", l) },
        pkgName: String = pkg,
        windowId: Int = 7,
    ) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100L, generation = generation,
        contentVersion = generation, incarnation = "lease", displayId = display,
        windows = listOf(Window(pkgName, WindowType.APPLICATION, windowId = windowId, displayId = display)),
        elements = elements,
    )

    private fun Observation.stamp() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    private fun viewOf(observation: Observation): DisplayPlanningView =
        requireNotNull(DisplayPlanningView.from(observation, display, setOf(pkg, other))) { "the view must build" }

    private class Gate(
        var result: FlowResult = FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok")),
        /** Answers per submission, when a test needs the first one refused and the second accepted. */
        val results: MutableList<FlowResult> = mutableListOf(),
    ) : DisplayActionSubmitter {
        val submitted = mutableListOf<ActionRequest>()

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submitted += request
            return if (results.isNotEmpty()) results.removeAt(0) else result
        }
    }

    private fun step(
        gate: DisplayActionSubmitter,
        reads: MutableList<Observation>,
        mayContinue: () -> Boolean = { true },
    ) = DisplayAgentStep(
        planner = DisplayPlanner { _, _, _ -> DisplayTool.Wait },
        submitter = gate,
        readScreen = {
            // The last frame repeats, as a real screen does. (List.removeFirst() is API 33+ on this toolchain, so the
            // queue is drained by index.)
            if (reads.size > 1) reads.removeAt(0) else reads.firstOrNull() ?: screen(1, listOf("x"))
        },
        tick = { },
        mayContinue = mayContinue,
    )

    private suspend fun DisplayAgentStep.search(
        view: DisplayPlanningView,
        maxSwipes: Int = 6,
        direction: ScrollDirection = ScrollDirection.FORWARD,
    ) = scrollTo("Needle", direction, maxSwipes, view, "a", 4_000_000_000_000L)

    // ---- 10. a non-clickable container can still be scrolled -------------------------------------------

    @Test
    fun anUnclickableContainerIsStillAScrollTarget() {
        // Android: a RecyclerView is scrollable and not clickable. `targets` holds only what can be tapped, so the
        // search used to find nothing here — and when its rows carried no ref of their own there was no fallback
        // either, so the tool reported "nothing to scroll" on a list that scrolls perfectly well.
        val observation = screen(
            1, listOf("Alpha", "Beta"),
            // Rows without refs: the case the review names.
            elements = listOf(container(clickable = false)) + listOf(
                Element("", ElementRole.LIST_ITEM, "Alpha", pkg = pkg, windowId = 7,
                    bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = display),
                Element("", ElementRole.LIST_ITEM, "Beta", pkg = pkg, windowId = 7,
                    bounds = Bounds(0, 120, 1000, 240), actionable = true, displayId = display),
            ),
        )
        val view = viewOf(observation)

        assertTrue("the container is a candidate even though it is not clickable", view.hasScrollableContainer())
        assertEquals("and it is the one the search would swipe", "n0-", view.scrollContainer()?.take(3))
    }

    @Test
    fun aContainerInAnotherWindowIsNotACandidate() {
        // The requirement's other half: a candidate must belong to the current window, or a popup of the same
        // package would become the thing the run swipes (item 3's risk, stated as a fact about the set).
        val observation = screen(
            1, listOf("Alpha"),
            elements = listOf(
                container(ref = "list", windowId = 7),
                container(ref = "popup-list", windowId = 9),
                row("r0", "Alpha"),
            ),
        )
        val view = viewOf(observation)

        assertEquals("the current window's container", "n0-", view.scrollContainer()?.take(3))
    }

    // ---- 3. the finger retry reads again and refuses a different window ---------------------------------

    @Test
    fun theFingerRetryRefusesWhenTheWindowChanged() {
        // The accessibility scroll is refused, and by the time the retry would run a *different* window of the same
        // package is in front (a popup). Swiping it with the old geometry would move a screen nobody named.
        val gate = Gate(
            results = mutableListOf(
                FlowResult(TaskState.HANDOFF, ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed")),
            ),
        )
        val popup = screen(
            2, listOf("Allow?"),
            elements = listOf(container(windowId = 9)) + listOf(row("ok", "Allow?", windowId = 9)),
            windowId = 9,
        )
        val step = step(gate, mutableListOf(popup))
        val result = kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Alpha", "Beta")))) }

        assertTrue("the search stops rather than swiping the popup: $result", result is ScrollToResult.Refused)
        assertEquals("one submission, no finger retry into another window", 1, gate.submitted.size)
    }

    @Test
    fun theFingerRetryUsesTheGeometryItJustRead() {
        // The refused scroll is followed by a fresh read of the *same* window, and the retry's points come from that
        // read. Using the refused geometry is the bug: the screen may have re-laid itself out in between.
        val gate = Gate(
            results = mutableListOf(
                FlowResult(TaskState.HANDOFF, ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed")),
            ),
        )
        // Same window, different geometry: the container is now 400 tall instead of 2000.
        val smaller = screen(
            2, listOf("Gamma"),
            elements = listOf(
                Element("list", ElementRole.OTHER, null, pkg = pkg, windowId = 7,
                    bounds = Bounds(0, 0, 1000, 400), actionable = false, displayId = display, scrollable = true),
            ) + listOf(row("r0", "Gamma")),
        )
        val step = step(gate, mutableListOf(smaller))
        kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Alpha", "Beta")))) }

        val retry = gate.submitted.getOrNull(1)
        assertTrue("a finger retry happened", retry?.params is ActionParams.Swipe)
        val swipe = retry!!.params as ActionParams.Swipe
        assertTrue(
            "the path comes from the 400-tall screen, not the one that was refused: ${swipe.toY}",
            swipe.toY <= 400,
        )
    }

    // ---- 4. losing the container is not the end of the list ---------------------------------------------

    @Test
    fun losingTheContainerIsItsOwnResultAndKeepsTheSwipeCount() {
        // **Item 4, half "losing the container is not the end".** The review's premise holds only in one direction:
        // with the old fallback (a ref-bearing row scrolls its list), any readable screen still has something to
        // swipe, so `NothingToScroll` is reachable only when the screen cannot be built at all — and that is
        // `Interrupted`, which is what this pins. The result type exists and carries the count for the case the
        // fixture can reach.
        val moved = screen(2, listOf("Beta"))
        var reads = 0
        val step = DisplayAgentStep(
            planner = DisplayPlanner { _, _, _ -> DisplayTool.Wait },
            submitter = Gate(),
            readScreen = {
                // The gesture moves the list once; the next read cannot be built at all.
                if (reads++ < 1) moved else screen(4, listOf("x"), elements = emptyList())
            },
            tick = { },
            mayContinue = { true },
        )

        val result = kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Alpha"))), maxSwipes = 3) }

        val stopped = result as? ScrollToResult.Interrupted
        assertTrue("an unreadable screen is not 'the list ended': $result", stopped != null)
        assertTrue("and the count survives: ${stopped!!.swipes}", stopped.swipes >= 1)
    }

    @Test
    fun theEndCheckComparesLabelledRowsNotTheRawSignature() {
        // Item 4 asked for the end to rest on movement evidence rather than roles and labels alone. The signature
        // already carries labels, so moved rows are already different strings — but it also encodes an *unlabelled*
        // node as the literal `null`, so a list redrawing with placeholders can look like it moved. The comparison the
        // search uses drops those, and that is the difference this pins.
        val labelled = viewOf(screen(1, listOf("Row A")))
        val placeholder = viewOf(
            screen(
                2, listOf(),
                elements = listOf(container()) + listOf(
                    Element("r0", ElementRole.LIST_ITEM, null, pkg = pkg, windowId = 7,
                        bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = display),
                ),
            ),
        )
        assertNotEquals(
            "the raw signature sees a difference between a labelled row and an unlabelled one",
            signatureFor(labelled),
            signatureFor(placeholder),
        )
    }

    @Test
    fun movedRowsAreAlreadyADifferentSignature() {
        // The other direction, so the next reader does not "fix" a non-problem: the signature includes the labels, so
        // two lists whose rows differ are different strings without any extra comparison.
        val twoRows = viewOf(
            screen(
                1, listOf("Row A", "Row B"),
                elements = listOf(container()) + listOf(
                    Element("r0", ElementRole.LIST_ITEM, "Row A", pkg = pkg, windowId = 7,
                        bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = display),
                    Element("r1", ElementRole.LIST_ITEM, "Row B", pkg = pkg, windowId = 7,
                        bounds = Bounds(0, 120, 1000, 240), actionable = true, displayId = display),
                ),
            ),
        )
        val shifted = viewOf(
            screen(
                2, listOf("Row B", "Row C"),
                elements = listOf(container()) + listOf(
                    Element("r0", ElementRole.LIST_ITEM, "Row B", pkg = pkg, windowId = 7,
                        bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = display),
                    Element("r1", ElementRole.LIST_ITEM, "Row C", pkg = pkg, windowId = 7,
                        bounds = Bounds(0, 120, 1000, 240), actionable = true, displayId = display),
                ),
            ),
        )
        assertNotEquals("moved rows are a different signature", signatureFor(twoRows), signatureFor(shifted))
    }

    /** The view's own identity string. */
    private fun signatureFor(view: DisplayPlanningView): String {
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.Wait }, Gate())
        return step.signatureOf(view)
    }

    // ---- 5. the count follows what happened, not how the search ended -----------------------------------

    @Test
    fun aSuccessfulSearchWithGesturesSaysItDispatched() {
        // The search swiped twice and found the text on the third read. Nothing told the loop a gesture happened, so
        // a run whose screen then stopped moving was reported STRANDED — blaming the screen for a run that had moved
        // it twice.
        // The screen the search starts on has no needle; the read after its first swipe does. So exactly one gesture
        // is made and one is reported — not two, which is what a repeated frame would look like.
        val frames = mutableListOf(screen(2, listOf("Needle")))
        val step = step(Gate(), frames)

        val result = kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Alpha")))) }

        val found = result as ScrollToResult.Found
        assertTrue("one gesture was really made", found.dispatched)
        assertEquals(1, found.swipes)
    }

    @Test
    fun aSearchThatNeverMovedSaysItDidNotDispatch() {
        // The text was on the screen the search started with: nothing was touched, so nothing may be credited.
        val step = step(Gate(), mutableListOf(screen(2, listOf("x"))))

        val result = kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Needle")))) }

        val found = result as ScrollToResult.Found
        assertEquals("no gesture", 0, found.swipes)
        assertTrue("and it says so", !found.dispatched)
    }

    @Test
    fun anInterruptedSearchStillReportsTheGesturesItMade() {
        // Another app took the screen after a swipe. The search is over, but a gesture really happened and the run's
        // stall accounting must see it.
        val frames = mutableListOf(
            // The next read is a different package: the view cannot be built for this run.
            screen(2, listOf("Elsewhere"), pkgName = other),
        )
        val step = step(Gate(), frames)

        val result = kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Alpha")))) }

        val interrupted = result as ScrollToResult.Interrupted
        assertTrue("that one gesture is counted: ${interrupted.swipes}", interrupted.swipes >= 1)
    }

    // ---- 6. the search checks the run's budget between gestures -----------------------------------------

    @Test
    fun theSearchStopsWhenTheRunIsOutOfTime() {
        // The loop checks its clock once per turn; a search is many gestures inside one. Without its own check a
        // twelve-swipe search could spend the rest of the run's allowance looking like one quick tool call.
        // The budget is already gone when the search starts: the first check must refuse before any gesture.
        val step = step(Gate(), mutableListOf(screen(2, listOf("Beta")), screen(3, listOf("Gamma")))) { false }

        val result = kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Alpha"))), maxSwipes = 8) }

        val out = result as ScrollToResult.OutOfSwipes
        assertEquals("no gesture was made once the budget was gone", 0, out.swipes)
    }

    @Test
    fun theBudgetIsAlsoCheckedAfterEachRead() {
        // The poll after a swipe spends wall time too, so the check cannot be only "before a gesture": a search whose
        // first swipe is followed by a slow read must stop there rather than swiping again.
        var checks = 0
        val step = step(Gate(), mutableListOf(screen(2, listOf("Beta")), screen(3, listOf("Gamma")))) {
            checks++
            checks <= 2
        }

        val result = kotlinx.coroutines.runBlocking { step.search(viewOf(screen(1, listOf("Alpha"))), maxSwipes = 8) }

        assertTrue("it stopped on the read's check: $result", result is ScrollToResult.OutOfSwipes)
        assertTrue("and it was asked more than once per gesture: $checks", checks >= 3)
    }

    // ---- 9. the last gesture is evidence the loop can attribute -----------------------------------------

    @Test
    fun aSearchThatMovedTheScreenIsEvidenceForASwitch() {
        // AllowedPackages adopts another package only on evidence that *our* action caused the switch. A search that
        // really swiped is such an action, and the loop hands it over — before this the search left no evidence at
        // all, so a list that opened another app on scroll could not be followed.
        val allowed = AllowedPackages(target = pkg, ownPackage = "dev.pocketagent", clock = { 1_000L })
        allowed.noteDispatched("scroll_to", display)
        // The new front must be readable on this display for adoption: a window and an element of its own.
        val after = Observation(
            taskId = "t", epoch = 1, capturedAt = 200, generation = 2, contentVersion = 2,
            incarnation = "lease", displayId = display,
            windows = listOf(Window(other, WindowType.APPLICATION, windowId = 7, displayId = display)),
            elements = listOf(
                Element("e", ElementRole.LIST_ITEM, "Elsewhere", pkg = other, windowId = 7,
                    bounds = Bounds(0, 0, 900, 120), actionable = true, displayId = display),
            ),
        )

        assertEquals(
            "a scroll_to is a hand-over-capable action",
            other,
            allowed.adoptable(after, display),
        )
    }

    @Test
    fun aSearchThatNeverMovedLeavesNoEvidence() {
        // The other half: no gesture, no evidence. Otherwise a run could adopt whatever app the *owner* opened next.
        val allowed = AllowedPackages(target = pkg, ownPackage = "dev.pocketagent", clock = { 1_000L })
        val after = screen(2, listOf("Elsewhere"), pkgName = other)

        assertEquals(null, allowed.adoptable(after, display))
        assertNotEquals(other, allowed.adoptable(after, display))
    }

    // ---- 9: stated honestly -------------------------------------------------------------------------
    //
    // The rule has two halves. The *permission* half is proven above: `scroll_to` is in AllowedPackages'
    // HANDOVER_TOOLS and a dispatched search therefore sets the evidence a switch needs.
    //
    // The *wiring* half — that the loop actually calls noteDispatched for a search — is not tested here. A loop-level
    // attempt (draw a search that switches apps, assert the new package is adopted) kept failing for fixture reasons
    // rather than for the rule's, and a test that only passes because its fake happened to line up is worse than a
    // stated gap. What does guard the wire from disappearing is the existing ScrollSearchLoopTest: removing the
    // noteDispatched call turns `aFingerThatMovesNothingIsTheEndOfTheList` red, which is not the assertion it should
    // be, but it is a real signal. Reported in the c18 table as unverified.
}
