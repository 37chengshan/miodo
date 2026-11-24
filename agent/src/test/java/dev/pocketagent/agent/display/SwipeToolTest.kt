package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 §2: swiping, in the two shapes the model needs.
 *
 * `scroll(ref)` drives a container's ACTION_SCROLL_FORWARD, which a page's own `RecyclerView` may ignore — measured
 * on the settings list and on 淘宝's feed. A horizontal page (a story, a carousel) has no scroll action at all. Mika
 * solves both with a direction-based `scroll` plus a start/end `swipe` (uistate/tools/ScrollTools.kt, Apache-2.0,
 * 6408516c), and PhoneGo with relative start/end points (core/agent.py:127-129, MIT).
 *
 * The rule this file pins is the one that keeps a gesture safe: a swipe is a **coordinate** gesture, so it is judged
 * as TAP_XY at its start point — the element under the finger is what the gate classifies, and nothing the model wrote
 * can claim the gesture was aimed at something else.
 */
class SwipeToolTest {

    private val pkg = "com.android.settings"
    private val listRow = Element(
        "row-1", ElementRole.LIST_ITEM, "Wi-Fi", pkg = pkg, windowId = 7,
        bounds = Bounds(0, 100, 1000, 200), displayId = 4,
    )
    private val observation = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 3, contentVersion = 7, incarnation = "lease-a",
        displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = listOf(listRow),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<dev.pocketagent.contracts.ActionRequest>()
        override fun submit(request: dev.pocketagent.contracts.ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "swiped"))
        }
    }

    private fun view() = checkNotNull(DisplayPlanningView.from(observation, 4, pkg))

    @Test
    fun aDirectionalSwipeBecomesACoordinateGestureOnTheObservedScreen() = runBlocking {
        val v = view()
        val gate = Gate()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.Swipe(SwipeDirection.DOWN) }, gate)

        val result = step.run("go further down", v, "step-1", 2_000, latestStamp = { v.stamp })

        val request = gate.submissions.single()
        val params = request.params as ActionParams.Swipe
        // What lies further down comes up, so the finger goes from the bottom of the observed box towards its top: the two
        // points are the view's own geometry, not numbers the model wrote.
        assertTrue("the finger travels upwards: $params", params.toY < params.fromY)
        assertEquals(params.fromX, params.toX)
        assertEquals(4, request.target.displayId)
        assertEquals(pkg, request.target.pkg)
        assertTrue("a swipe names no element", request.target.ref.isEmpty())
        assertTrue(result is DisplayStepResult.Submitted)
    }

    @Test
    fun everyDirectionMeansWhereTheWantedContentIs() {
        // The tool says "down = further down the page"; the finger went down too, back towards the top (5560).
        val v = view()
        fun path(d: SwipeDirection) = checkNotNull(v.swipePath(d))
        assertTrue(path(SwipeDirection.DOWN).let { it.toY < it.fromY })
        assertTrue(path(SwipeDirection.UP).let { it.toY > it.fromY })
        assertTrue(path(SwipeDirection.RIGHT).let { it.toX < it.fromX })
        assertTrue(path(SwipeDirection.LEFT).let { it.toX > it.fromX })
    }

    @Test
    fun aPageOfRowsIsSwipedAcrossThePageNotAcrossOneRow() {
        val rows = (0 until 10).map {
            listRow.copy(ref = "row-$it", label = "Row $it", bounds = Bounds(0, 100 + it * 200, 1000, 280 + it * 200))
        }
        val v = checkNotNull(DisplayPlanningView.from(observation.copy(elements = rows), 4, pkg))
        val path = checkNotNull(v.swipePath(SwipeDirection.DOWN))
        assertTrue("about half the page: $path", path.fromY - path.toY > 900)
    }

    @Test
    fun allFourDirectionsAreOffered() {
        val spec = ModelDisplayPlanner.TOOLS.single { it.name == "swipe" }

        listOf("up", "down", "left", "right").forEach {
            assertTrue("$it must be in the enum: " + spec.parametersJsonSchema, spec.parametersJsonSchema.contains("\"$it\""))
        }
    }

    @Test
    fun anUnknownDirectionIsRefusedRatherThanAGuess() = runBlocking {
        // "diagonal" is not a gesture this vocabulary has. Acting on the nearest one would move the screen somewhere
        // the model did not ask for.
        val planner = plannerSaying("""{"direction":"diagonal"}""")
        assertEquals(DisplayTool.Malformed("swipe"), planner.next("go down", emptyList(), emptyList()))
    }

    @Test
    fun theSwipeToolIsNotAReplacementForScrollingAContainer() {
        // Both exist on purpose: `scroll` is the accessibility action (precise, no coordinates) and `swipe` is the
        // gesture for when an app ignores it. A single tool that guessed would hide which one ran.
        val names = ModelDisplayPlanner.TOOLS.map { it.name }
        assertTrue(names.contains("scroll"))
        assertTrue(names.contains("swipe"))
    }

    @Test
    fun aSwipeOnTheLastTurnIsRefused() = runBlocking {
        val v = view()
        val gate = Gate()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.Swipe(SwipeDirection.DOWN) }, gate)

        val result = step.run(
            "go up", v, "step-1", 2_000, latestStamp = { v.stamp },
            context = TurnContext(turn = 11, maxTurns = 12),
        )

        assertEquals(DisplayStepResult.FinalTurnRefused, result)
        assertTrue(gate.submissions.isEmpty())
    }

    /** One turn that calls `swipe` with [arguments]; the parse verdict is what this reads. */
    private fun plannerSaying(arguments: String): ModelDisplayPlanner {
        val turn = dev.pocketagent.llm.Turn(
            null, null, listOf(dev.pocketagent.llm.ToolCall("c1", "swipe", arguments)),
            dev.pocketagent.llm.StopReason.ToolUse, dev.pocketagent.llm.Usage(1, 1, 0, 0), 1,
        )
        val client = object : dev.pocketagent.llm.ChatClient {
            override fun start(request: dev.pocketagent.llm.ChatRequest) = object : dev.pocketagent.llm.PendingTurn {
                override fun await() = turn
                override fun cancel() {}
            }
        }
        return ModelDisplayPlanner(client, "m", "zh")
    }
}
