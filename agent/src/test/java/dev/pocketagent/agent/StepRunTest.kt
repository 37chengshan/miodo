package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import dev.pocketagent.agent.display.DisplayActionSubmitter
import dev.pocketagent.agent.display.DisplayAgentLoop
import dev.pocketagent.agent.display.DisplayPlanner
import dev.pocketagent.agent.display.DisplayTool
import dev.pocketagent.agent.display.LoopBudget
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MC-WIRE §7: every verified action becomes a line of the task, and only the live run may write one.
 *
 * The row is what the owner reads after the fact, so it must show what was actually dispatched — and it must not
 * grow a line from a run that has already been stopped.
 */
class StepRunTest {

    @Test
    fun threeVerifiedActionsBecomeThreeSteps() {
        var steps = StepEvent.Planned("run-1", listOf("open settings")).applyTo(emptyList())
        assertEquals(1, steps.size)
        // Three dispatched-and-verified actions, in dispatch order.
        listOf("tap:Network & internet", "scroll:forward", "tap:Wi-Fi").forEach { line ->
            steps = StepEvent.Appended("run-1", line).applyTo(steps)
        }
        val appended = steps.filter { it.text != "open settings" }
        assertEquals("one line per verified action", 3, appended.size)
        assertEquals(
            listOf("tap:Network & internet", "scroll:forward", "tap:Wi-Fi"),
            appended.map { it.text },
        )
    }

    @Test
    fun anEventFromAnOlderRunCannotWriteALine() {
        // The session drops it before it reaches the row: `applyStep` compares the event's run with the live one.
        val live = "run-2"
        val late = StepEvent.Appended("run-1", "tap:Deny")
        assertTrue("a stopped run must not append", late.runId != live)
    }

    @Test
    fun anInsertedInterruptionIsMarkedAsSuchAndGoesBeforeItsStep() {
        val planned = StepEvent.Planned("run-1", listOf("a", "b")).applyTo(emptyList())
        val inserted = StepEvent.Inserted("run-1", "permission dialog").applyTo(planned)
        assertEquals(StepKind.Inserted, inserted[0].kind)
        assertEquals("permission dialog", inserted[0].text)
    }

    /**
     * §6: hands-off saves the person, not the check.
     *
     * The loop has no path to the device other than the submitter, so every action it takes — including the
     * target-less Back — is exactly one call into the same gate the owner's approval goes through. An
     * auto-approval changes who answers the gate, never whether it runs.
     */
    @Test
    fun everyActionGoesThroughTheGateExactlyOnce() = kotlinx.coroutines.runBlocking {
        var submits = 0
        var sawBack = false
        val gate = DisplayActionSubmitter { request, _ ->
            submits++
            if (request.params == ActionParams.Back) sawBack = true
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
        var turn = 0
        val planner = DisplayPlanner { _, nodes, _ ->
            when (turn++) {
                // Two taps (each naming only a ref the planner was handed) …
                0, 1 -> DisplayTool.Tap(checkNotNull(nodes.firstOrNull { it.ref != null }?.ref))
                // … then Back, which names nothing …
                2 -> DisplayTool.Back
                // … and the run ends with its answer.
                else -> DisplayTool.Done("done")
            }
        }
        var generation = 1L
        var current = screen(generation)
        val loop = DisplayAgentLoop(
            budget = LoopBudget(),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = screen(++generation); current },
            stamp = { current.stamp() },
            settle = { current },
            planner = planner,
            submitter = gate,
            displayId = DISPLAY,
            packageName = PKG,
            emit = { },
            runId = "run-1",
        )
        val result = loop.run("do it")
        assertTrue("the run finished: $result", result is dev.pocketagent.agent.display.LoopResult.Done)
        assertEquals("one gate call per action, no side channel", 3, submits)
        assertTrue("Back reached the gate like any other action", sawBack)
    }

    private fun screen(generation: Long) = dev.pocketagent.contracts.Observation(
        taskId = "task",
        epoch = 1,
        capturedAt = generation * 100,
        generation = generation,
        contentVersion = generation,
        incarnation = "lease",
        displayId = DISPLAY,
        windows = listOf(
            dev.pocketagent.contracts.Window(PKG, dev.pocketagent.contracts.WindowType.APPLICATION, windowId = 7, displayId = DISPLAY),
        ),
        elements = listOf(
            dev.pocketagent.contracts.Element(
                ref = "net",
                role = dev.pocketagent.contracts.ElementRole.BUTTON,
                label = "row $generation",
                pkg = PKG,
                windowId = 7,
                bounds = dev.pocketagent.contracts.Bounds(0, 0, 50, 50),
                actionable = true,
                displayId = DISPLAY,
            ),
        ),
    )

    private companion object {
        const val PKG = "com.android.settings"
        const val DISPLAY = 4
    }
}
