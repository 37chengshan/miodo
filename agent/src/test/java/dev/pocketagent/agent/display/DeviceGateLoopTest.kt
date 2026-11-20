package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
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
import dev.pocketagent.agent.stamp
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1d: the loop's half of the locked-phone rule.
 *
 * Three properties, each one a way a task used to go wrong on a phone that locked itself mid-run:
 *
 *  - a locked phone ends the run with [LoopHandback.LOCKED] instead of spending turns against a screen whose taps
 *    are dropped;
 *  - waiting for the unlock is **not** charged to the run's budget — the ninety seconds are for working;
 *  - after a wait, the screen is read again rather than acted on, because the observation in hand was captured
 *    on the other side of the unlock.
 */
class DeviceGateLoopTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun snapshot(generation: Long, label: String = "Internet") = Observation(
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

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    /** The clock the loop reads; a fake gate moves it while it "waits". */
    private class Time {
        var now = 0L
    }

    @Test
    fun aPhoneThatStaysLockedEndsTheRunAsLockedRatherThanSpendingTurns() = kotlinx.coroutines.runBlocking {
        // Five hundred seconds of budget, and a gate that never unlocks: the point is that the loop gives up at
        // once with the right reason, not that it waits out the budget.
        val time = Time()
        val gate = Gate()
        var asked = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 10, maxDurationMs = 500_000L, maxIdenticalObservations = 100),
            clock = object : Clock {
                override fun now(): Long = time.now
            },
            observe = { snapshot(1) },
            stamp = { snapshot(1).stamp() },
            settle = { snapshot(2) },
            planner = DisplayPlanner { _, _, _ -> DisplayTool.Tap("net") },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            deviceGate = DeviceGateHook {
                asked++
                DeviceGateAnswer.Blocked
            },
        )
        val result = loop.run("check wifi")

        assertEquals(LoopHandback.LOCKED, (result as LoopResult.HandedBack).reason)
        assertTrue("nothing may be tapped on a locked phone", gate.submissions.isEmpty())
        assertEquals("asked once, then handed back", 1, asked)
    }

    /**
     * The reason the gate is asked *before* the model and not after: a turn is money. Waiting for an unlock must
     * not spend one.
     */
    @Test
    fun theWaitIsNotChargedToTheRunAndTheScreenIsReadAgainAfterIt() = kotlinx.coroutines.runBlocking {
        val time = Time()
        val gate = Gate()
        var planCalls = 0
        var observations = 0
        var answers = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 3, maxDurationMs = 90_000L, maxIdenticalObservations = 100),
            clock = object : Clock {
                override fun now(): Long = time.now
            },
            observe = { observations++; snapshot(observations.toLong()) },
            // The backend's peek: what a fresh capture of this display would be stamped with right now.
            stamp = { snapshot(observations.toLong()).stamp() },
            settle = { snapshot(observations.toLong() + 1L) },
            planner = DisplayPlanner { _, nodes, _ ->
                planCalls++
                if (planCalls == 1) {
                    // A ref is minted per view, so the only nameable node is the one this view offered.
                    DisplayTool.Tap(checkNotNull(nodes.firstOrNull()?.ref))
                } else {
                    DisplayTool.Done("wifi is on")
                }
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            deviceGate = DeviceGateHook {
                answers++
                if (answers == 2) {
                    // Two minutes of waiting for the owner to pick the phone up. On the run's clock this would
                    // be past its 90-second budget; paused, it costs nothing.
                    time.now += 120_000L
                    DeviceGateAnswer.Waited
                } else {
                    DeviceGateAnswer.Ready
                }
            },
        )
        val result = loop.run("check wifi")

        assertTrue("the run survives a two-minute unlock wait, got $result", result is LoopResult.Done)
        assertEquals("wifi is on", (result as LoopResult.Done).answer)
        // One observation for the first turn, one more because the wait invalidated it, and the settle reads.
        assertTrue("the screen is read again after the unlock (reads=${observations}, plans=${planCalls})", observations >= 2)
        assertEquals("the tap happened once", 1, gate.submissions.size)
    }

    @Test
    fun aRunWithoutADeviceLayerBehavesExactlyAsBefore() = kotlinx.coroutines.runBlocking {
        val gate = Gate()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 3, maxDurationMs = 90_000L, maxIdenticalObservations = 100),
            observe = { snapshot(1) },
            stamp = { snapshot(1).stamp() },
            settle = { snapshot(2) },
            planner = DisplayPlanner { _, _, _ -> DisplayTool.Done("done") },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
        )
        assertEquals("done", (loop.run("anything") as LoopResult.Done).answer)
    }

    @Test
    fun theGateIsAskedBeforeTheScreenIsReadOnTheFirstTurnToo() = kotlinx.coroutines.runBlocking {
        // A phone that was already locked when the send arrived must not even read the screen: reading is allowed,
        // but planning against it is not, and the check happens before the first model call.
        val gate = Gate()
        var planned = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 3, maxDurationMs = 90_000L, maxIdenticalObservations = 100),
            observe = { snapshot(1) },
            stamp = { snapshot(1).stamp() },
            settle = { snapshot(2) },
            planner = DisplayPlanner { _, _, _ -> planned++; DisplayTool.Tap("net") },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            deviceGate = DeviceGateHook { DeviceGateAnswer.Blocked },
        )
        val result = loop.run("check wifi")
        assertEquals(LoopHandback.LOCKED, (result as LoopResult.HandedBack).reason)
        assertEquals("no model call was spent", 0, planned)
    }
}
