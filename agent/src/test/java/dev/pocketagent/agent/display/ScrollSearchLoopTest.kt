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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c14: `scroll_to` really scrolls until it sees the thing — inside **one** model turn.
 *
 * The measured problem: the tool's description promised "scroll until it is visible, reading after every swipe", and
 * the implementation swiped **once** and returned, ignoring `max_swipes`. Every swipe therefore cost a model call
 * (about eight seconds each), and a search that did not find anything was still recorded as a completed step.
 *
 * The shape now is [ScreenSearch.scrollTo]'s own: read → found? → swipe → settle → read, bounded by `max_swipes` and by
 * the screen no longer moving. Each swipe still goes through the same submitter (and so the same gate), each iteration
 * still runs the device gate and Stop, and a popup or a package change ends the search and hands the turn back.
 */
@org.junit.Ignore(
    "c14 (the next batch): the read-swipe-settle-read loop inside one model turn is not implemented yet. " +
        "These are the acceptance tests for it, written from the spec's C14 section so the work starts red. " +
        "They are ignored rather than deleted so the next batch cannot quietly ship without them.",
)
class ScrollSearchLoopTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun element(ref: String, label: String, role: ElementRole = ElementRole.LIST_ITEM) = Element(
        ref = ref, role = role, label = label, pkg = pkg, windowId = 7,
        bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = display,
    )

    /** One screen: a scrollable container and whatever rows it shows. */
    private fun screen(generation: Long, labels: List<String>, pkgOverride: String? = null) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = generation, contentVersion = generation,
        incarnation = "lease", displayId = display,
        windows = listOf(Window(pkgOverride ?: pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            // The container: scrollable, and the biggest thing on the screen.
            Element(
                "list", ElementRole.OTHER, null, pkg = pkgOverride ?: pkg, windowId = 7,
                bounds = Bounds(0, 0, 1000, 2000), actionable = true, displayId = display, scrollable = true,
            ),
        ) + labels.mapIndexed { i, label -> element("r$i", label) },
    )

    private fun Observation.stamp() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        var state: TaskState = TaskState.COMPLETED

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(state, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    private fun search(
        frames: List<Observation>,
        maxSwipes: Int = 6,
        direction: ScrollDirection = ScrollDirection.FORWARD,
        answer: DisplayTool = DisplayTool.ScrollTo("Needle", maxSwipes, direction),
        gate: Gate = Gate(),
    ): SearchRun {
        var capture = 0
        var current = frames.first()
        var answered = false
        var plannerCalls = 0
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                plannerCalls++
                if (answered) return DisplayTool.Done("finished")
                answered = true
                return answer
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 10, maxDurationMs = 600_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = { current = frames.getOrElse(capture++) { frames.last() }; current },
            stamp = { current.stamp() },
            settle = { current = frames.getOrElse(capture++) { frames.last() }; current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        return SearchRun(loop, gate) { plannerCalls }
    }

    private class SearchRun(
        val loop: DisplayAgentLoop,
        val gate: Gate,
        val plannerCalls: () -> Int,
    )

    // ---- 1. it keeps swiping until the text appears, in one model turn -----------------------------------

    @Test
    fun itScrollsUntilTheTextAppearsWithoutAskingTheModelAgain() = kotlinx.coroutines.runBlocking {
        // Three screens: the needle is on the third. The model is asked exactly once, and the loop swipes twice.
        val frames = listOf(
            screen(1, listOf("Alpha", "Beta")),
            screen(2, listOf("Gamma", "Delta")),
            screen(3, listOf("Epsilon", "Needle")),
        )
        val run = search(frames)

        val result = run.loop.run("find the needle")

        assertEquals("one model call, not one per swipe", 2, run.plannerCalls())
        assertEquals("two swipes", 2, run.gate.submissions.size)
        assertTrue("each swipe is a scroll in the asked direction",
            run.gate.submissions.all { (it.params as? ActionParams.Scroll)?.direction == "forward" })
        // Found: the run goes on, and the step is recorded — the only case that earns a completed step.
        assertTrue("it does not hand back: $result", result !is LoopResult.HandedBack)
    }

    @Test
    fun itStopsWhenTheScreenStopsMovingAndSaysItReachedTheEnd() = kotlinx.coroutines.runBlocking {
        // The needle never appears and the screen repeats: that is the end of the list, and more swipes are pointless.
        val frames = listOf(
            screen(1, listOf("Alpha")),
            screen(2, listOf("Beta")),
            screen(3, listOf("Beta")),
            screen(4, listOf("Beta")),
        )
        val run = search(frames, maxSwipes = 12)

        val result = run.loop.run("find the needle")

        assertTrue("it stops well short of max_swipes", run.gate.submissions.size < 12)
        // The model is told, so the next turn differs from this one.
        assertTrue("the run goes on with an answer to the model", result !is LoopResult.HandedBack)
    }

    @Test
    fun itStopsAtMaxSwipes() = kotlinx.coroutines.runBlocking {
        // A list that keeps producing new rows forever: bounded by the tool's own max_swipes.
        val frames = (1..20L).map { screen(it, listOf("row$it")) }
        val run = search(frames, maxSwipes = 3)

        run.loop.run("find the needle")

        assertEquals("exactly the budget", 3, run.gate.submissions.size)
    }

    @Test
    fun aBackwardSearchScrollsBackward() = kotlinx.coroutines.runBlocking {
        val frames = (1..6L).map { screen(it, listOf("row$it")) }
        val run = search(frames, maxSwipes = 2, direction = ScrollDirection.BACKWARD)

        run.loop.run("look up")

        assertTrue(run.gate.submissions.isNotEmpty())
        assertTrue(
            "the direction reaches the gate: ${run.gate.submissions.map { it.params }}",
            run.gate.submissions.all { (it.params as? ActionParams.Scroll)?.direction == "backward" },
        )
    }

    // ---- 2. every swipe still goes through the gate ------------------------------------------------------

    @Test
    fun aRefusedSwipeStopsTheSearchInsteadOfRetrying() = kotlinx.coroutines.runBlocking {
        // The gate refuses the scroll (a torn-down display, a stale node). Retrying it blindly would be the "keep
        // swiping a screen nothing will move" loop; the search stops and hands the turn back.
        val gate = Gate().apply { state = TaskState.HANDOFF }
        val frames = (1..8L).map { screen(it, listOf("row$it")) }
        val run = search(frames, gate = gate)

        run.loop.run("find the needle")

        assertEquals("one attempt, then stop", 1, gate.submissions.size)
    }

    // ---- 3. a package change ends the search ------------------------------------------------------------

    @Test
    fun aDifferentAppInFrontEndsTheSearchRatherThanScrollingIt() = kotlinx.coroutines.runBlocking {
        // Mid-search the front becomes another app. Scrolling it would move a screen this task may not touch; the
        // loop's own refusal (OTHER_APP_IN_FRONT) is what must happen, not more swipes.
        val frames = listOf(
            screen(1, listOf("Alpha")),
            screen(2, listOf("Beta")),
            screen(3, listOf("Foreign"), pkgOverride = "com.example.other"),
            screen(4, listOf("Foreign"), pkgOverride = "com.example.other"),
        )
        val run = search(frames, maxSwipes = 8)

        val result = run.loop.run("find the needle")

        assertEquals("it stops at the change, not at the budget: ${run.gate.submissions.size}",
            1, run.gate.submissions.size)
        assertEquals(
            "and the run reports the other app, not a failed search",
            LoopHandback.OTHER_APP_IN_FRONT,
            (result as LoopResult.HandedBack).reason,
        )
    }
}
