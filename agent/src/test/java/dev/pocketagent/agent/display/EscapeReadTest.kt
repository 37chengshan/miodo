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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 §1 review: after a successful pull-back the loop must read the screen the app is *now* on.
 *
 * The severe finding: `DisplayRun` reported a verified move as `Fine`, and the loop only dropped its pending
 * observation on `PullBack`, so the next plan was built from the observation taken before the move — the display the
 * app had left. A tap planned against that screen lands on the wrong page.
 *
 * These tests drive the loop itself (not the watcher), because that is where the reuse happened.
 */
class EscapeReadTest {

    private val pkg = "com.taobao.taobao"
    private val display = 5

    /** Two different pages of the same app, so "which observation was planned against" is observable. */
    private fun page(generation: Long, label: String): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 900, displayId = display)
        val element = Element(
            ref = "r$generation", role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 900,
            bounds = Bounds(0, 0, 400, 120), actionable = true, displayId = display,
        )
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = listOf(window), elements = listOf(element),
        )
    }

    private class Gate : DisplayActionSubmitter {
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp) =
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
    }

    private fun Observation.stamp() = ObservationStamp(
        taskId = taskId, epoch = epoch, displayId = displayId, incarnation = incarnation,
        generation = generation, contentVersion = contentVersion,
    )

    @Test
    fun aVerifiedPullBackIsNotTheScreenTheRunKeeps() {
        // The escape verdict sequence a real run produces: escaped -> moved. The loop must re-read, and the plan it
        // asks for must be built on the observation taken AFTER the move.
        val stale = page(1, "feed")
        val fresh = page(2, "detail")
        var plannedLabels = mutableListOf<String>()
        var verdicts = ArrayDeque(
            listOf(
                EscapedApp.Verdict.Moved(taskId = 41),
                EscapedApp.Verdict.Fine,
            ),
        )
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { if (verdicts.isEmpty()) fresh else stale },
            stamp = { (if (verdicts.isEmpty()) fresh else stale).stamp() },
            settle = { fresh },
            planner = DisplayPlanner { _, nodes, _ ->
                plannedLabels += nodes.joinToString { it.label.orEmpty() }
                DisplayTool.Done("ok")
            },
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
            watchForEscape = {
                verdicts.removeFirstOrNull() ?: EscapedApp.Verdict.Fine
            },
        )
        kotlinx.coroutines.runBlocking { loop.run("open the item") }
        assertEquals("the plan was asked once", 1, plannedLabels.size)
        assertEquals(
            "and it saw the screen after the move, not the one the app left",
            "detail",
            plannedLabels.single(),
        )
    }

    @Test
    fun aFailedMoveIsNotReadAsAWorkingScreen() {
        // The move did not land. Reading the display now would show an empty screen and the run would plan against
        // nothing; the loop must skip that turn and let the next judgement spend the remaining attempt.
        var judgements = 0
        // At each read, how many escape judgements had already run. A read taken while the move had failed would be
        // the first read after judgement 1; a read taken after the loop skipped that turn is after judgement 2.
        val judgementAtRead = mutableListOf<Int>()
        var verdicts = ArrayDeque(
            listOf(
                EscapedApp.Verdict.PullBack(taskId = 41, attempt = 1),
                EscapedApp.Verdict.Fine,
            ),
        )
        val page = page(1, "feed")
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { judgementAtRead += judgements; page },
            stamp = { page.stamp() },
            settle = { page },
            planner = DisplayPlanner { _, _, _ -> DisplayTool.Done("ok") },
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
            watchForEscape = {
                judgements++
                verdicts.removeFirstOrNull() ?: EscapedApp.Verdict.Fine
            },
        )
        kotlinx.coroutines.runBlocking { loop.run("open the item") }
        assertEquals(
            "the display is read once, and only after a judgement that did not need a move",
            listOf(2),
            judgementAtRead,
        )
    }

    @Test
    fun theThreeVerdictsAreDistinguishable() {
        // A regression guard for the split itself: `Moved` must never be equal to `Fine`, or a caller that checks
        // one for the other silently reintroduces the stale read.
        assertNotEquals(
            "a verified move is not the same verdict as nothing happened",
            EscapedApp.Verdict.Fine as Any,
            EscapedApp.Verdict.Moved(41) as Any,
        )
        assertTrue(EscapedApp.Verdict.Moved(41) != EscapedApp.Verdict.PullBack(41, 1))
    }
}
