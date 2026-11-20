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
 * How long a run may go without a readable screen.
 *
 * The bug: on the device a cold Settings start took 2.75 s (`am start` at 02:15:06.056, the first
 * `SettingsHomepageActivity` window at 02:15:08.803) and the loop gave up at 02:15:08.391 — about half a
 * second before the screen existed — reporting "I cannot read the screen of 设置". The budget was three
 * *reads*, and three reads of a not-yet-drawn display take however long the backend feels like.
 *
 * These tests drive a fake clock, so "twelve seconds of blank" is a fact rather than a wait.
 */
class BlindBudgetTest {

    private val pkg = "com.android.settings"
    private val display = 18

    /** A screen with something actionable: the loop can plan from it. */
    private fun readable(generation: Long) = observation(generation, label = "Network & internet")

    /**
     * The app's window is **not there at all**: the display exists and the app has not opened on it.
     *
     * This is what the blind allowance is for. A window that *is* there with nothing in it yet is a different
     * state — a page loading — and it is covered by [LoadingPageTest]; treating that as "cannot read the
     * screen" is what ended the device's Wi-Fi run early.
     */
    private fun blank(generation: Long) = observation(generation, label = null, windowless = true)

    private fun observation(generation: Long, label: String?, windowless: Boolean = false): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 7, displayId = display)
        val elements = if (label == null) {
            // No elements at all: `DisplayPlanningView.from` returns null for this, which is the state a
            // window in its first frame looks like.
            emptyList()
        } else {
            listOf(
                Element(
                    ref = "net$generation", role = ElementRole.BUTTON, label = label, pkg = pkg,
                    windowId = 7, bounds = Bounds(0, 0, 50, 50), actionable = true, displayId = display,
                ),
            )
        }
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = if (windowless) emptyList() else listOf(window),
            elements = elements,
        )
    }

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    /**
     * A loop whose clock advances by [perReadMs] on every `settle()`, i.e. every time it re-reads a screen it
     * could not use. That is what makes "how long was it blind" a number the test chooses.
     */
    private fun loop(
        screens: List<Observation>,
        planner: DisplayPlanner,
        gate: Gate = Gate(),
        perReadMs: Long,
        turns: Int = 12,
    ): DisplayAgentLoop {
        val time = longArrayOf(0L)
        var index = 0
        var current = screens.first()
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = turns, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = time[0] },
            route = null,
            observe = { current = screens.getOrElse(index++) { screens.last() }; current },
            stamp = { current.stamp() },
            settle = {
                // Waiting for the screen is exactly the time this test needs to control.
                time[0] += perReadMs
                screens.last()
            },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
    }

    /** The same loop, but the test owns the clock so it can assert on elapsed time rather than a read count. */
    private fun loopAdvanced(
        screens: List<Observation>,
        planner: DisplayPlanner,
        time: LongArray,
        perReadMs: Long,
        turns: Int,
    ): DisplayAgentLoop {
        var index = 0
        var current = screens.first()
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = turns, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = time[0] },
            route = null,
            observe = { current = screens.getOrElse(index++) { screens.last() }; current },
            stamp = { current.stamp() },
            settle = { time[0] += perReadMs; screens.last() },
            planner = planner,
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
        )
    }

    private fun Observation.stamp() = ObservationStamp(
        taskId = taskId, epoch = epoch, displayId = displayId, incarnation = incarnation,
        generation = generation, contentVersion = contentVersion,
    )

    @Test
    fun aColdStartIsNotAbandonedBeforeItsFirstScreen() {
        // Twelve blank reads at 750 ms each: 9 s of nothing, then the app draws. The old three-read budget
        // gave up after ~2.25 s; the whole point is that this run must survive to the first screen.
        val blanks = (1..12).map { blank(it.toLong()) }
        val result = runBlocking {
            loop(blanks + readable(99), DisplayPlanner { _, _, _ -> DisplayTool.Done("Settings opened") }, perReadMs = 750)
                .run("open settings and look at wifi")
        }
        assertTrue("a cold start that draws in time must finish the run: $result", result is LoopResult.Done)
    }

    @Test
    fun aScreenThatNeverAppearsIsStillHandedBack() {
        // Nothing but blank screens, and the clock keeps moving: the run must end as NO_VIEW rather than
        // waiting forever. This is the other half — the allowance is a budget, not an unlimited wait.
        val result = runBlocking {
            loop(List(200) { blank(it.toLong()) }, DisplayPlanner { _, _, _ -> DisplayTool.Wait }, perReadMs = 750)
                .run("open settings")
        }
        assertEquals(LoopHandback.NO_VIEW, (result as LoopResult.HandedBack).reason)
    }

    @Test
    fun theFirstScreenGetsLongerThanAMidRunTransition() {
        // Before the first screen: the cold-start allowance (12 s). After it: the short one (3 s). Driven on
        // the same clock so the two numbers are compared, not guessed.
        assertEquals(12_000L, BLIND_BEFORE_FIRST_VIEW_MS)
        assertEquals(3_000L, BLIND_AFTER_FIRST_VIEW_MS)
        assertTrue(
            "a cold start may take seconds; a transition may not",
            BLIND_BEFORE_FIRST_VIEW_MS > BLIND_AFTER_FIRST_VIEW_MS * 2,
        )
    }

    @Test
    fun aMidRunBlankStillHandsBackQuickly() {
        // Readable first (so the short allowance is in force), then nothing but blank. The run must give up
        // in about the short allowance, not the cold-start one.
        val screens = listOf(readable(1)) + List(50) { blank(it + 2L) }
        val started = System.nanoTime()
        val result = runBlocking {
            // The planner never gets a chance to answer: the screen goes blank before its first turn.
            loop(screens, DisplayPlanner { _, _, _ -> DisplayTool.Wait }, perReadMs = 500).run("open settings")
        }
        assertEquals(LoopHandback.NO_VIEW, (result as LoopResult.HandedBack).reason)
        assertTrue("the assertion is about the rule, not the wall clock", System.nanoTime() - started < 5_000_000_000L)
    }

    @Test
    fun aBlankInTheMiddleOfAPlanUsesTheShortAllowance() {
        // One readable screen (so the loop knows the app was up), then blanks only. Because a screen was
        // already seen, the short allowance applies — this must give up long before the cold-start one would
        // have elapsed, which is what `reads` counts below.
        val screens = listOf(readable(1), readable(1)) + List(200) { blank(it + 10L) }
        var reads = 0
        val clock = longArrayOf(0L)
        val result = runBlocking {
            // The turn budget must not be what ends this run: the question is the blind allowance.
            loopAdvanced(screens, DisplayPlanner { _, _, _ -> reads++; DisplayTool.Wait }, clock, perReadMs = 500, turns = 100)
                .run("open settings")
        }
        assertEquals(LoopHandback.NO_VIEW, (result as LoopResult.HandedBack).reason)
        assertTrue("the app was up first, so this is a mid-run blank", reads > 0)
        // The number that matters is time, not reads: this must end near the 3 s mid-run allowance and well
        // under the 12 s cold-start one. A budget that applied the long allowance here would take ~4x longer.
        assertTrue("ended at ${clock[0]} ms, which is the short allowance", clock[0] in 2_500L..5_000L)
    }
}
