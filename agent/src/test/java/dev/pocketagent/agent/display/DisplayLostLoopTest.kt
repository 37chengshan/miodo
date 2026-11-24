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
 * b16: a display the platform removed is not a screen that went unreadable.
 *
 * The device run had four eight-second empty reads, then a NO_VIEW card saying it could not read Clock while the
 * phone was on Settings. The display had been removed when wireless debugging was turned off. The loop now ends at
 * once, without spending the blind allowance and without a vision pass, and the session asks the owner instead.
 */
class DisplayLostLoopTest {

    private val pkg = "com.android.settings"
    private val display = 9

    private fun readable(gen: Long) = Observation(
        taskId = "t", epoch = 1, capturedAt = gen * 100, displayId = display,
        incarnation = "lease", generation = gen, contentVersion = gen,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            Element(
                ref = "n$gen", role = ElementRole.BUTTON, label = "Network & internet", pkg = pkg,
                windowId = 7, bounds = Bounds(0, 0, 50, 50), actionable = true, displayId = display,
            ),
        ),
    )

    /** The display is gone: the backend answers empty immediately, which is what the device saw. */
    private fun gone(gen: Long) = Observation(
        taskId = "t", epoch = 1, capturedAt = gen * 100, displayId = display,
        incarnation = "lease", generation = gen, contentVersion = gen,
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
        displayStillExists: () -> Boolean,
        gate: Gate = Gate(),
        time: LongArray = longArrayOf(0L),
        perReadMs: Long = 100L,
    ): DisplayAgentLoop {
        var index = 0
        var current = screens.first()
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 12, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = time[0] },
            route = null,
            observe = { current = screens.getOrElse(index++) { screens.last() }; current },
            stamp = { current.stamp() },
            settle = { time[0] += perReadMs; screens.last() },
            planner = DisplayPlanner { _, nodes, _ -> DisplayTool.Done("ok") },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
            displayExists = displayStillExists,
        )
    }

    @Test
    fun aDisplayThatIsGoneEndsTheRunOnTheFirstRead() {
        // Four reads of an empty screen used to be four eight-second waits; now the first one ends it.
        val gate = Gate()
        val time = longArrayOf(0L)
        val result = runBlocking {
            loop(listOf(gone(1), gone(2), gone(3)), displayStillExists = { false }, gate = gate, time = time).run("x")
        }

        assertEquals(
            LoopHandback.DISPLAY_LOST,
            (result as LoopResult.HandedBack).reason,
        )
        assertEquals("no action was attempted", 0, gate.submissions.size)
        assertTrue("and it did not wait a blind budget: ${time[0]}ms", time[0] < 1_000)
    }

    @Test
    fun aDisplayThatStillExistsWithNoWindowKeepsTheOldWaitingRule() {
        // The false-positive guard: an empty read with the display present is a cold start, not a loss.
        val time = longArrayOf(0L)
        val screens = List(6) { gone(it.toLong() + 1) } + readable(7)
        val result = runBlocking {
            loop(screens, displayStillExists = { true }, time = time).run("x")
        }

        assertTrue("the run did not end as a loss: $result", result !is LoopResult.HandedBack ||
            (result as LoopResult.HandedBack).reason != LoopHandback.DISPLAY_LOST)
    }

    @Test
    fun aRunThatNeverLosesItsDisplayIsUnaffected() {
        val gate = Gate()
        val result = runBlocking {
            loop(listOf(readable(1)), displayStillExists = { true }, gate = gate).run("x")
        }
        assertTrue("the loop acted on a readable screen: $result", gate.submissions.isNotEmpty() || result !is LoopResult.HandedBack)
    }
}
