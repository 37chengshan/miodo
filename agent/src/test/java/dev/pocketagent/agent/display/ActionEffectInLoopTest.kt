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
import dev.pocketagent.engine.ActionEffect
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An action that "succeeded" and moved nothing has to be told to the model.
 *
 * An action is fire-and-forget: the tap is delivered, the engine reports success, and the next turn is planned
 * against a screen that may not have moved — because the tap missed, a dialog swallowed it, or the app ignored
 * it. Without that sentence the model repeats itself, which is exactly what the stall watch then has to stop.
 * `ActionEffect.judge` already decides this from two trees (Mika's `InterfaceDiff`); nothing called it.
 */
class ActionEffectInLoopTest {

    private val pkg = "com.example.app"
    private val display = 45

    @Test
    fun `an action that changed nothing is reported to the model`() {
        // The screen is identical before and after the tap: the model must be told, not left to guess.
        val unchanged = listOf(screen(1, "Home", "Settings"), screen(2, "Home", "Settings"), screen(3, "Home", "Settings"))
        var index = 0
        var current = unchanged.first()
        val prompts = mutableListOf<String>()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 5, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = unchanged.getOrElse(index++) { unchanged.last() }; current },
            stamp = { current.stamp() },
            settle = { current },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                    prompts += userText
                    return DisplayTool.Back
                }
            },
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        runBlocking { loop.run("x") }
        // By the second turn the model has been told the action had no effect.
        assertTrue(
            "the model is told its action moved nothing: $prompts",
            prompts.drop(1).any { it.contains("no effect", ignoreCase = true) || it.contains("没有变化") },
        )
    }

    @Test
    fun `an action that changed the screen is not reported as a problem`() {
        val moving = listOf(
            screen(1, "Home", "Settings"),
            screen(2, "Home", "Settings", "Wi-Fi", "Bluetooth", "Display"),
            screen(3, "Home", "Settings", "Wi-Fi", "Bluetooth", "Display"),
        )
        var index = 0
        var current = moving.first()
        val prompts = mutableListOf<String>()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = moving.getOrElse(index++) { moving.last() }; current },
            stamp = { current.stamp() },
            settle = { current },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                    prompts += userText
                    return DisplayTool.Done("ok")
                }
            },
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        runBlocking { loop.run("x") }
        assertTrue(
            "no false alarm when the screen moved: $prompts",
            prompts.drop(1).none { it.contains("no effect", ignoreCase = true) },
        )
    }

    @Test
    fun `a screen that changes only after settling is not called no_effect`() {
        // The reviewer's finding: judging before `settle()` reads the tree of a page mid-transition, so on a
        // device a perfectly good tap looks like no change and the model is told "do something different" every
        // turn. The loop's own settle is what "the screen stopped changing" means; the verdict has to come after
        // it, not before.
        val before = screen(1, "Home", "Settings")
        val afterSettle = screen(2, "Home", "Settings", "Wi-Fi", "Bluetooth", "Display")
        var index = 0
        var current = before
        val prompts = mutableListOf<String>()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            // Observation stays on the old tree until settle has run, exactly as a transition does.
            observe = { current },
            stamp = { current.stamp() },
            settle = {
                index++
                current = afterSettle
                current
            },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                    prompts += userText
                    // One action, then answer: the question here is what the verdict says about *that* action,
                    // not what a second action with nothing left to change would say.
                    return if (prompts.size == 1) DisplayTool.Back else DisplayTool.Done("ok")
                }
            },
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        runBlocking { loop.run("x") }
        assertTrue(
            "a page that moved after settling is not a no-effect: $prompts",
            prompts.drop(1).none { it.contains("no effect", ignoreCase = true) },
        )
    }

    @Test
    fun `the judge is what decides, and it calls an identical tree no_effect`() {
        // The wiring must not reimplement the rule: Mika's thresholds are the point of the port.
        val node = ActionEffect.Node(
            role = "BUTTON", label = "Home",
            bounds = ActionEffect.Bounds(0, 0, 100, 50),
        )
        assertEquals(ActionEffect.Kind.NoEffect, ActionEffect.judge(listOf(node), listOf(node)))
    }

    @Test
    fun settledButUnconfirmedSendEndsBeforeThePlannerCanRetry() =
        assertSendEndsAfterOneAttempt(TaskState.COMPLETED, ActionStatus.COMPLETED)

    @Test
    fun uncertainDispatchEndsBeforeItCanWaitForOwnerAndRetry() =
        assertSendEndsAfterOneAttempt(TaskState.NEEDS_OWNER, ActionStatus.UNKNOWN)

    private fun assertSendEndsAfterOneAttempt(state: TaskState, status: ActionStatus) {
        val before = screen(1, "Send")
        val gate = Gate(FlowResult(state, ActionResult(status, "fixture")))
        var plans = 0
        var settlements = 0
        val handback = LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { before },
            stamp = { before.stamp() },
            settle = { before },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                    plans++
                    return DisplayTool.Tap(checkNotNull(nodes.single().ref))
                }
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = {},
            sendOutcome = { _, _, result ->
                assertEquals(status == ActionStatus.COMPLETED, result != null)
                settlements++
                handback
            },
        )
        assertEquals(handback, runBlocking { loop.run("send draft") })
        assertEquals(1, settlements)
        assertEquals(1, plans)
        assertEquals(1, gate.submissions.size)
    }

    // ---- fixtures ------------------------------------------------------------------------------------------

    private fun screen(generation: Long, vararg labels: String): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 940, displayId = display)
        val elements = labels.mapIndexed { i, label ->
            Element(
                ref = "r$i-$generation", role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 940,
                bounds = Bounds(0, i * 100, 900, i * 100 + 90), actionable = true, displayId = display,
            )
        }
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = listOf(window), elements = elements,
        )
    }

    private fun Observation.stamp() = ObservationStamp(
        taskId = taskId, epoch = epoch, displayId = displayId, incarnation = incarnation,
        generation = generation, contentVersion = contentVersion,
    )

    private class Gate(
        private val result: FlowResult = FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok")),
    ) : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return result
        }
    }
}
