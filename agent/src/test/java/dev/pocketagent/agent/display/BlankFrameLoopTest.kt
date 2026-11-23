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
 * What the loop does with a display that is drawing nothing — PhoneGo 5283a24 (MIT), adapted.
 *
 * The moment after a task is moved between displays is a black frame. The old loop read it as "a screen with no
 * window", spent its blind allowance on it (3 s mid-run, 12 s on a cold start) and reported that it could not read
 * the screen — on a run that was about to continue on a working display. These replays pin the two halves of the
 * fix: a blank read is never handed to the planner, and it does not spend the allowance that a real blank is for.
 */
class BlankFrameLoopTest {

    private val pkg = "com.example.shop"
    private val display = 6

    private fun readable(generation: Long) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
        incarnation = "lease", generation = generation, contentVersion = generation,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            Element(
                ref = "row$generation", role = ElementRole.BUTTON, label = "商品页面", pkg = pkg,
                windowId = 7, bounds = Bounds(0, 0, 50, 50), actionable = true, displayId = display,
            ),
        ),
    )

    /** What a virtual display looks like when the app's task has left it: no window, nothing on it. */
    private fun blankDisplay(generation: Long) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
        incarnation = "lease", generation = generation, contentVersion = generation,
        windows = emptyList(), elements = emptyList(),
    )

    private class Gate : DisplayActionSubmitter {
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp) =
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
    }

    private class Blanks : LoopObserver {
        var blankReads = 0
        override fun onBlank(step: Int) {
            blankReads++
        }
    }

    /**
     * A loop whose clock advances by [perReadMs] on every `settle()` — i.e. every re-read — so "how long it was
     * blank" is the test's number rather than a wall-clock wait.
     */
    private fun loop(
        screens: List<Observation>,
        planner: DisplayPlanner,
        perReadMs: Long,
        observer: LoopObserver = LoopObserver.NONE,
        blankFrame: (Observation) -> Boolean = { it.windows.isEmpty() },
        recover: (() -> Boolean)? = null,
        turns: Int = 40,
    ): DisplayAgentLoop {
        val time = longArrayOf(0L)
        var current = screens.first()
        var index = 0
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = turns, maxDurationMs = 600_000L),
            observer = observer,
            clock = object : Clock { override fun now(): Long = time[0] },
            route = null,
            observe = { current = screens.getOrElse(index++) { screens.last() }; current },
            stamp = { current.stamp() },
            settle = { time[0] += perReadMs; current },
            planner = planner,
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
            blankFrame = blankFrame,
            recoverDisplay = recover,
        )
    }

    @Test
    fun `a blank frame is never handed to the planner`() {
        val observer = Blanks()
        var planned = 0
        val result = runBlocking {
            loop(
                screens = List(40) { blankDisplay(it + 1L) },
                planner = { _, _, _ -> planned++; DisplayTool.Wait },
                perReadMs = 750,
                observer = observer,
            ).run("open the shop")
        }
        assertEquals(LoopHandback.NO_VIEW, (result as LoopResult.HandedBack).reason)
        assertEquals("the model never saw a frame nobody could read", 0, planned)
        assertTrue("the discarded reads were reported: ${observer.blankReads}", observer.blankReads > 0)
    }

    @Test
    fun `a blank stretch does not spend the blind allowance`() {
        // Six blank reads at 750 ms is 4.5 s of blank — more than the 3 s mid-run allowance. Without the blank
        // state, the seventh read (a working screen) would never happen: the run would already be NO_VIEW.
        val screens = listOf(readable(1)) + List(6) { blankDisplay(it + 2L) } + readable(9)
        val result = runBlocking {
            loop(screens, DisplayPlanner { _, _, _ -> DisplayTool.Done("opened") }, perReadMs = 750).run("open the shop")
        }
        assertTrue("the run survived a blank stretch and answered: $result", result is LoopResult.Done)
    }

    @Test
    fun `a pull that worked drops the screen read before it`() {
        // The app jumped to the owner's screen during an action: the settled read is empty (the display it left),
        // and a guard pulls the task back on the next turn. Everything read before the pull was read from a display
        // the app is no longer on, so the loop must read again instead of planning against it.
        var observed = 0
        var current = readable(1)
        var guardCalls = 0
        val screens = mutableListOf<Observation>()
        var plans = 0
        val planner = DisplayPlanner { _, nodes, _ ->
            if (++plans == 1) {
                current = blankDisplay(2) // the display after the task left it
                DisplayTool.Tap(checkNotNull(nodes.first { it.ref != null }.ref))
            } else {
                DisplayTool.Done("opened")
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 5, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = {
                observed++
                current = if (observed == 1) readable(1) else readable(9)
                screens += current
                current
            },
            stamp = { current.stamp() },
            settle = { blankDisplay(3) },
            planner = planner,
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
            // The first turn has nothing to pull; after the action the guard pulls once.
            recoverDisplay = { (++guardCalls == 2).also { if (it) current = readable(9) } },
        )
        val result = runBlocking { loop.run("open the shop") }
        assertTrue("the run finished on the pulled-back screen: $result", result is LoopResult.Done)
        assertEquals("read once before the action, once after the pull", 2, observed)
    }
}
