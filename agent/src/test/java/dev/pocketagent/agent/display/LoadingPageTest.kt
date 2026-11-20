package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A page that is there but has nothing to act on yet is not a missing screen.
 *
 * The device run: a tap on **Internet** opened `NetworkProviderSettings`, the backend read it as three nodes,
 * `DisplayPlanningView.from` returned null (nothing actionable among them), the loop counted that as a blind
 * read, and the run ended with "I cannot read the screen of 设置" while the Wi-Fi list was filling in. Three
 * nodes is not "no screen".
 *
 * The two failures are separated now: [DisplayPlanningView.Companion.Refusal.NO_SCREEN] spends the blind allowance,
 * [DisplayPlanningView.Companion.Refusal.NOTHING_ACTIONABLE] waits on its own, longer, allowance — and only one of them
 * means the owner's app could not be read.
 */
class LoadingPageTest {

    private val pkg = "com.android.settings"
    private val display = 29

    /** A settings page whose window exists and is drawn, with [labels] as its visible rows. */
    private fun page(generation: Long, vararg labels: String): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display)
        val elements = labels.mapIndexed { i, label ->
            Element(
                ref = "r$i-$generation", role = ElementRole.BUTTON, label = label, pkg = pkg,
                windowId = 770, bounds = Bounds(0, i * 50, 100, i * 50 + 40), actionable = true,
                displayId = display,
            )
        }
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = listOf(window), elements = elements,
        )
    }

    /** A page whose window exists but whose nodes are all invisible: drawn, but nothing usable. */
    private fun drawnButEmpty(generation: Long): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display)
        val element = Element(
            ref = "spinner", role = ElementRole.OTHER, label = null, pkg = pkg, windowId = 770,
            bounds = Bounds(0, 0, 10, 10), visible = false, actionable = false, displayId = display,
        )
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = listOf(window), elements = listOf(element),
        )
    }

    /** No window at all: the app is gone from this display. */
    private fun gone(generation: Long): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
        incarnation = "lease", generation = generation, contentVersion = generation,
        windows = emptyList(), elements = emptyList(),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    private fun loop(
        screens: List<Observation>,
        planner: DisplayPlanner,
        gate: Gate = Gate(),
        perReadMs: Long = 500,
        turns: Int = 40,
    ): DisplayAgentLoop {
        val time = longArrayOf(0L)
        var index = 0
        var current = screens.first()
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = turns, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = time[0] },
            route = null,
            observe = { current = screens.getOrElse(index++) { screens.last() }; current },
            stamp = { current.stamp() },
            settle = { time[0] += perReadMs; screens.last() },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
    }

    private fun Observation.stamp() = ObservationStamp(
        taskId = taskId, epoch = epoch, displayId = displayId, incarnation = incarnation,
        generation = generation, contentVersion = contentVersion,
    )

    @Test
    fun theRefusalSaysWhichFailureItIs() {
        // The distinction the whole fix rests on, asserted directly.
        assertNull(DisplayPlanningView.from(drawnButEmpty(1), display, pkg))
        assertEquals(DisplayPlanningView.Companion.Refusal.NOTHING_ACTIONABLE, DisplayPlanningView.refusal())
        assertNull(DisplayPlanningView.from(gone(1), display, pkg))
        assertEquals(DisplayPlanningView.Companion.Refusal.NO_SCREEN, DisplayPlanningView.refusal())
        // And a readable page refuses nothing at all.
        assertTrue(DisplayPlanningView.from(page(1, "Internet", "Wi-Fi"), display, pkg) != null)
        assertNull(DisplayPlanningView.refusal())
    }

    @Test
    fun aPageStillLoadingIsNotReportedAsUnreadable() {
        // Ten reads of a page with nothing actionable (5 s at 500 ms), and the list arrives on the eleventh.
        // The old rule spent the blind allowance on these and reported NO_VIEW; the page was there the whole
        // time.
        val loading = (1..10).map { drawnButEmpty(it.toLong()) }
        val gate = Gate()
        val result = runBlocking {
            // One turn: as soon as the list is readable, read it and answer. Whether the *page* loaded is the
            // subject; whether the tap then landed is somebody else's test.
            loop(loading + page(99, "Home Wi-Fi", "Office Wi-Fi"), DisplayPlanner { _, nodes, _ ->
                if (nodes.any { it.label == "Home Wi-Fi" }) DisplayTool.Done("Home Wi-Fi") else DisplayTool.Wait
            }, gate).run("which wifi")
        }
        assertEquals(
            "the run survives the load and answers from the loaded list",
            LoopResult.Done("Home Wi-Fi"),
            result,
        )
    }

    @Test
    fun aLoadingPageIsNotDeclaredStranded() {
        // The other half of the device bug: an identical-looking page usually means "the screen stopped
        // changing", but a list still filling in looks identical *because* it is loading. Ten identical empty
        // reads would have tripped the three-identical rule and reported STRANDED — a different sentence for
        // the same wrong conclusion.
        // 10 s of loading (20 reads at 500 ms), which is past the 3 s mid-run blind budget and inside the
        // 12 s cold-start one — the window where the old rule reported a missing screen.
        // If a loading page were treated as an unreadable screen, the run would hand back NO_VIEW before the
        // list ever arrived — that is exactly the device bug.
        val loading = (1..20).map { drawnButEmpty(it.toLong()) }
        val result = runBlocking {
            loop(loading + page(99, "Home Wi-Fi"), DisplayPlanner { _, nodes, _ ->
                if (nodes.any { it.label == "Home Wi-Fi" }) DisplayTool.Done("Home Wi-Fi") else DisplayTool.Wait
            }).run("which wifi")
        }
        assertEquals(
            "a page that loads for 10 s is still a page, not a missing screen",
            LoopResult.Done("Home Wi-Fi"),
            result,
        )
    }

    @Test
    fun aPageThatNeverGainsANodeIsStillHandedBack() {
        // "Wait" is not "wait forever": a page stuck with nothing actionable ends as NO_VIEW on its own
        // allowance, which is longer than the blind one but still bounded.
        val result = runBlocking {
            loop(List(200) { drawnButEmpty(it.toLong()) }, DisplayPlanner { _, _, _ -> DisplayTool.Wait })
                .run("which wifi")
        }
        assertEquals(LoopHandback.NO_VIEW, (result as LoopResult.HandedBack).reason)
    }

    @Test
    fun anAppThatLeftTheDisplayStillSpendsTheShortBlindAllowance() {
        // The other side: no window at all is a real NO_SCREEN, so it must end on the *short* allowance rather
        // than the longer page-loading one. Thirty reads at 200 ms is 6 s, which is already past the 3 s blind
        // rule for a run that has seen a screen.
        val screens = listOf(page(1, "Network & internet")) + List(60) { gone(it + 2L) }
        var reads = 0
        val result = runBlocking {
            loop(screens, DisplayPlanner { _, _, _ -> reads++; DisplayTool.Wait }, perReadMs = 200)
                .run("which wifi")
        }
        assertEquals(LoopHandback.NO_VIEW, (result as LoopResult.HandedBack).reason)
        assertTrue("ended on the blind rule, not the longer loading one: $reads reads", reads < 25)
    }

    @Test
    fun anEmptyPageGetsLongerThanTheBlindAllowance() {
        // The numbers themselves: a page-loading wait must outlast a blind one, or the device's three-node
        // moment would still end the run before the list arrived.
        assertTrue(
            "a page that is there may take longer than a screen that is not: $EMPTY_PAGE_MS vs $BLIND_AFTER_FIRST_VIEW_MS",
            EMPTY_PAGE_MS > BLIND_AFTER_FIRST_VIEW_MS,
        )
    }
}
