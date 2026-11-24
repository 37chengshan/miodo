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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 a21 item 2: a wrong ref twice must not read as "the screen never changed".
 *
 * `InvalidRef` means the model named something the screen does not have. Nothing was dispatched, so the screen is
 * exactly where it was — which is why the same-screen read count keeps rising — and after two of those the loop
 * returned STRANDED before the mechanical budget (three on one screen) could ever say what actually happened. The
 * owner then read "the screen stopped changing" about a screen that was fine and a model that was naming refs.
 */
class InvalidRefStrandedTest {

    private val pkg = "com.example.shop"
    private val display = 6

    private fun screen(generation: Long) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
        incarnation = "lease", generation = generation, contentVersion = generation,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            Element(
                ref = "row$generation", role = ElementRole.BUTTON, label = "Open", pkg = pkg,
                windowId = 7, bounds = Bounds(0, 0, 50, 50), actionable = true, displayId = display,
            ),
        ),
    )

    private class Gate : DisplayActionSubmitter {
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp) =
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
    }

    @Test
    fun twoWrongRefsOnAWorkingScreenEndAsTheMechanicalBudgetNotAScreenStall() {
        var reads = 0
        var current = screen(1)
        val result = runBlocking {
            DisplayAgentLoop(
                budget = LoopBudget(maxTurns = 12, maxDurationMs = 600_000),
                clock = object : Clock { override fun now(): Long = 0L },
                route = null,
                observe = { reads++; current = screen(reads.toLong()); current },
                stamp = { current.stamp() },
                settle = { current },
                // Every turn names a ref the screen does not offer.
                planner = DisplayPlanner { _, _, _ -> DisplayTool.Tap("not-on-this-screen") },
                submitter = Gate(),
                displayId = display,
                packageName = pkg,
                emit = { },
                blankFrame = { false },
            ).run("open it")
        }
        assertTrue("the run ends, and says the phone could not carry out the step: $result", result is LoopResult.HandedBack)
        val ended = result as LoopResult.HandedBack
        assertEquals(
            "the mechanical budget names the real cause; STRANDED would blame the screen",
            LoopHandback.STUCK_MECHANICAL,
            ended.reason,
        )
    }
}
