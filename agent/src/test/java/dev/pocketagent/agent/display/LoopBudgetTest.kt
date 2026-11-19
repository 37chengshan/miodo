package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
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
 * VD-MC-WIRE §5: waiting for the owner is not the agent spending the run's budget.
 *
 * A turn that needs approval blocks inside `submit` for as long as the owner takes (up to the approval TTL). If
 * that wait counted against the loop's 90 seconds, a correct task would be handed back as `TIME` purely because
 * a person read the card before tapping Allow.
 */
class LoopBudgetTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun observation(generation: Long, label: String = "Network & internet") = Observation(
        taskId = "task",
        epoch = 1,
        capturedAt = generation * 100,
        generation = generation,
        contentVersion = generation,
        incarnation = "lease",
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            Element(
                ref = "net",
                role = ElementRole.BUTTON,
                label = label,
                pkg = pkg,
                windowId = 7,
                bounds = Bounds(0, 0, 50, 50),
                actionable = true,
                displayId = display,
            ),
        ),
    )

    /** A clock the test advances explicitly, so a 25-second wait costs no wall time. */
    private class MutableClock(var value: Long = 0L) : dev.pocketagent.contracts.Clock {
        override fun now(): Long = value
        fun advance(ms: Long) { value += ms }
    }

    @Test
    fun approvalsThatAddUpPastTheWallClockDoNotEndTheRunWithTime() = kotlinx.coroutines.runBlocking {
        // Four approvals at 25 s each is 100 s of a person reading a card — more than the whole 90 s budget.
        // None of that time is the agent working, so the run must still finish with its answer; only the
        // agent's own time counts. Without the pause this ends as HandedBack(TIME) on the fifth turn.
        val clock = MutableClock()
        var index = 0
        var current = observation(1, "step 0")

        val gate = DisplayActionSubmitter { _: ActionRequest, _: ObservationStamp ->
            clock.advance(25_000)
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
        var turn = 0
        val planner = DisplayPlanner { _, nodes, _ ->
            if (turn++ < 4) {
                DisplayTool.Tap(checkNotNull(nodes.first { it.ref != null }.ref))
            } else {
                DisplayTool.Done("wifi is home")
            }
        }

        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxDurationMs = 90_000L),
            clock = clock,
            route = null,
            observe = {
                // A new screen each turn: the loop must not read progress as "nothing moved".
                current = observation((index + 1).toLong(), "step ${index++}")
                current
            },
            stamp = { current.stamp() },
            settle = { current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )

        val result = loop.run("which wifi")
        assertTrue("100 s of approval wait is not the agent's time: $result", result is LoopResult.Done)
        assertEquals("wifi is home", (result as LoopResult.Done).answer)
    }

    @Test
    fun aSlowActionStillCountsAgainstTheBudget() = kotlinx.coroutines.runBlocking {
        // The pause is around the gate's *wait for a person*, not around every action: an action that itself
        // takes longer than the budget must still end the run, or a hung device would loop forever.
        val clock = MutableClock()
        val observations = listOf(observation(1), observation(2))
        var index = 0
        var current = observations.first()
        val gate = DisplayActionSubmitter { _: ActionRequest, _: ObservationStamp ->
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
        val planner = DisplayPlanner { _, nodes, _ ->
            // The screen never settles and each turn burns the budget; the run must give up.
            clock.advance(40_000)
            DisplayTool.Tap(checkNotNull(nodes.first { it.ref != null }.ref))
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxDurationMs = 90_000L),
            clock = clock,
            route = null,
            observe = {
                current = observations.getOrElse(index++) { observation((index + 1).toLong()) }
                current
            },
            stamp = { current.stamp() },
            settle = { observations.last() },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        val result = loop.run("which wifi")
        assertTrue("a run that keeps spending must end: $result", result is LoopResult.HandedBack)
    }

    @Test
    fun theModelSeesWhatItAlreadyDid() = kotlinx.coroutines.runBlocking {
        // FIX1 P1-4: without the done list every turn looks like the first, so the model types the same query
        // again. The list it receives must be the verified lines from earlier turns.
        val clock = MutableClock()
        // A distinct screen per capture, so an action's effect is visible as a change.
        val frames = (1..12).map { observation(it.toLong(), "step $it") }
        var index = 0
        var current = frames.first()
        // The screen only moves when an action's effect is applied (settle), never between the plan and the
        // submit — which is exactly the property the step's stamp comparison is there to check.
        fun advance() { index = (index + 1).coerceAtMost(frames.lastIndex); current = frames[index] }
        val gate = DisplayActionSubmitter { _: ActionRequest, _: ObservationStamp ->
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
        val seen = mutableListOf<List<String>>()
        val emitted = mutableListOf<dev.pocketagent.agent.StepEvent>()
        var turn = 0
        val planner = DisplayPlanner { _, nodes, done ->
            seen += done
            if (turn++ < 2) {
                DisplayTool.Tap(checkNotNull(nodes.first { it.ref != null }.ref))
            } else {
                DisplayTool.Done("done")
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(),
            clock = clock,
            route = null,
            observe = { current },
            stamp = { current.stamp() },
            // Applying the action's effect: same frame for the plan/submit window, new frame afterwards.
            settle = { advance(); current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { emitted += it },
            runId = "run-1",
        )
        val outcome = loop.run("do it")

        assertTrue("the first turn has no history: ${seen.firstOrNull()}", seen.first().isEmpty())
        assertTrue(
            "the second turn is told what the first did: $seen",
            seen.getOrNull(1)?.isNotEmpty() == true,
        )
        assertTrue(
            "and the history grows: $seen",
            seen.getOrNull(2) != null && seen[2].size > seen[1].size,
        )
    }

    @Test
    fun theScreenIsShownAfterTheDoneList() {
        val nodes = listOf(PlanningNode("n0", ElementRole.BUTTON, "Row"))
        val prompt = dev.pocketagent.agent.ModelPrompts.displayLoopScreen(nodes, listOf("tap:Row"))
        assertTrue("the history comes first", prompt.indexOf("Already done") < prompt.indexOf("[n0]"))
        assertTrue("and the screen follows it", prompt.contains("[n0]"))
        assertTrue("each done line is numbered", prompt.contains("1. tap:Row"))
    }
}
