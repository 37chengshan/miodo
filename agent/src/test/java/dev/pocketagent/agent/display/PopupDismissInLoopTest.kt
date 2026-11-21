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
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ad that stands between the run and its screen is closed by the loop, through the gate.
 *
 * `PopupDismiss` already decided what may be tapped (Poki's constants and rules, ported in W1c) but nothing called
 * it: the decision sat there while every run that met a "跳过广告" button handed back to the owner. Two things
 * have to be true of the wiring:
 *
 *  - the tap goes through the same gate as any other action, as `TAP`/`CLICK` on a ref the view named. The
 *    component only *chooses*; it never dispatches.
 *  - it costs a step and is bounded per step and per run, so a screen that keeps producing popups becomes a
 *    handback rather than a loop.
 */
class PopupDismissInLoopTest {

    private val pkg = "com.example.app"
    private val display = 44

    @Test
    fun `a lone skip button is tapped before the model is asked`() {
        // The screen: an ad with one 跳过 button and the app's own content. The model must never see it.
        val observations = listOf(
            adScreen(1, "跳过", "购买会员"),
            contentScreen(2),
            contentScreen(3),
        )
        var index = 0
        var current = observations.first()
        val gate = Gate()
        var plannerCalls = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 6, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = observations.getOrElse(index++) { observations.last() }; current },
            stamp = { current.stamp() },
            settle = { current },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                    plannerCalls++
                    return DisplayTool.Done("done")
                }
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        runBlocking { loop.run("看看会员") }
        assertTrue("the popup was closed through the gate", gate.submissions.isNotEmpty())
        val first = gate.submissions.first()
        // It is a real tap on a named element, not a coordinate the component invented.
        assertTrue("a tap by ref: ${first.params}", first.params is ActionParams.Tap)
        assertTrue("and it was the skip button", first.target.ref.isNotBlank())
        assertEquals("the model was asked about the content, not the ad", 1, plannerCalls)
    }

    @Test
    fun `the step the owner reads is built from the copy table, not from an English literal`() {
        // The loop has no business holding user-facing sentences: the card is in the owner's language and the loop
        // only knows which *key* it means.
        val observations = listOf(adScreen(1, "跳过", "购买会员"), contentScreen(2))
        var index = 0
        var current = observations.first()
        val events = mutableListOf<dev.pocketagent.agent.StepEvent>()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = observations.getOrElse(index++) { observations.last() }; current },
            stamp = { current.stamp() },
            settle = { current },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
                    DisplayTool.Done("ok")
            },
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { events += it },
        )
        runBlocking { loop.run("x") }
        val inserted = events.filterIsInstance<dev.pocketagent.agent.StepEvent.Inserted>().first()
        // The key and its argument travel together; the sentence itself is the session's job.
        assertEquals(dev.pocketagent.agent.TextKey.PopupClosed, inserted.key)
        assertEquals("跳过", inserted.keyArg)
    }

    @Test
    fun `two cancel buttons are left alone`() {
        // "两個取消" is a question whose answer we do not know; a coin flip is worse than handing back.
        val observations = listOf(
            ambiguousScreen(1, "取消", "取消"),
            contentScreen(2),
        )
        var index = 0
        var current = observations.first()
        val gate = Gate()
        var plannerCalls = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = observations.getOrElse(index++) { observations.last() }; current },
            stamp = { current.stamp() },
            settle = { current },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                    plannerCalls++
                    return DisplayTool.Done("could not tell which")
                }
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        runBlocking { loop.run("x") }
        assertEquals("nothing was tapped", 0, gate.submissions.size)
        assertEquals("the model was asked", 1, plannerCalls)
    }

    @Test
    fun `a dismiss button that names a real action is never tapped`() {
        // 取消订单 is an action a person must take, not a popup to clear.
        val observations = listOf(
            adScreen(1, "取消订单", "确认购买"),
            contentScreen(2),
        )
        var index = 0
        var current = observations.first()
        val gate = Gate()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = observations.getOrElse(index++) { observations.last() }; current },
            stamp = { current.stamp() },
            settle = { current },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
                    DisplayTool.Done("stopped")
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        runBlocking { loop.run("x") }
        assertEquals("an order cancellation is not a popup", 0, gate.submissions.size)
    }

    // ---- fixtures ------------------------------------------------------------------------------------------

    private fun adScreen(generation: Long, vararg labels: String) = screen(generation, *labels)

    private fun ambiguousScreen(generation: Long, vararg labels: String) = screen(generation, *labels)

    private fun contentScreen(generation: Long) = screen(generation, "Home", "Settings")

    private fun screen(generation: Long, vararg labels: String): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 930, displayId = display)
        val elements = labels.mapIndexed { i, label ->
            Element(
                ref = "r$i-$generation", role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 930,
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

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }
}
