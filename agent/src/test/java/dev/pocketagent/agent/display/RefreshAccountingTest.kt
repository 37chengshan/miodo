package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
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
 * A read the model never saw is not a screen the model failed to change.
 *
 * The device evidence (5560, 11-21 03:06): Settings had been open for a second, the screen held 58 rows on every
 * read, and the loop read it four times ~100 ms apart before handing back **STRANDED** — with the model never
 * called once. The stamp peek was null on every turn (the main-display backend did not implement it, fixed in
 * 019c1a4), so every step came back `Refresh`; the identical-screen counter could not tell that from a page that
 * would not move, and reported the second as the first.
 *
 * Two properties are pinned here, and they pull in opposite directions:
 *
 *  - a `Refresh` must not spend the allowance that means "the model has had its chances" — otherwise a broken
 *    peek, or a screen that moves while the model is planning, ends a run that was never asked about anything;
 *  - the loop must still be **bounded** when nothing it reads is usable — otherwise the same broken peek spends
 *    the whole 90-second budget re-reading one screen.
 *
 * The third pin is that fixing the first one did not make "the screen stopped changing" more expensive: three
 * identical reads still cost two model calls, exactly as before.
 */
class RefreshAccountingTest {

    private val pkg = "com.android.settings"
    private val display = 41

    /** The Settings page from the device log: the same rows every read, a new generation per capture. */
    private fun settings(generation: Long = 1L, wifiLabel: String = "Internet") = Observation(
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
                label = "Network & internet",
                pkg = pkg,
                windowId = 7,
                bounds = Bounds(0, 0, 50, 50),
                actionable = true,
                displayId = display,
            ),
            Element(
                ref = "wifi",
                role = ElementRole.BUTTON,
                label = wifiLabel,
                pkg = pkg,
                windowId = 7,
                bounds = Bounds(0, 50, 50, 100),
                actionable = true,
                displayId = display,
            ),
        ),
    )

    /** Counts the model calls; a run here must never submit, so a submission is a failed assertion. */
    private class CountingPlanner : DisplayPlanner {
        var calls = 0
        var submissions = 0

        override suspend fun next(
            userText: String,
            nodes: List<PlanningNode>,
            done: List<String>,
        ): DisplayTool {
            calls++
            return DisplayTool.Wait
        }
    }

    private class NoSubmitter : DisplayActionSubmitter {
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            throw AssertionError("nothing is actionable here; the loop must not submit: ${request.actionId}")
        }
    }

    /**
     * [peek] is scripted against the number of reads so far, because that is what the real backend does: the stamp
     * answers for the last capture it made, and a backend that cannot answer returns null on every call.
     */
    private fun loop(
        budget: LoopBudget,
        planner: DisplayPlanner,
        peek: (reads: Int) -> ObservationStamp?,
        frame: (read: Int) -> Observation = { read -> settings(read.toLong()) },
    ): Pair<DisplayAgentLoop, () -> Int> {
        var read = 0
        var current = settings(1)
        val loop = DisplayAgentLoop(
            budget = budget,
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = 0L
            },
            route = null,
            observe = {
                // The last frame repeats, like a screen that stopped moving: only the generation advances.
                read++
                current = frame(read)
                current
            },
            stamp = { peek(read) },
            settle = { current },
            planner = planner,
            submitter = NoSubmitter(),
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        return loop to { read }
    }

    @Test
    fun `a stale read does not spend the models identical screen allowance`() = runBlocking {
        // The peek cannot answer for the first two reads — the device's null stamp — and answers afterwards. Under
        // the old accounting those two reads counted as screens the model had failed to change, and the third read
        // (still never planned against) was STRANDED: the model was never called at all.
        val planner = CountingPlanner()
        val (loop, reads) = loop(
            budget = LoopBudget(),
            planner = planner,
            peek = { read -> if (read <= 2) null else settings(read.toLong()).stamp() },
        )

        val result = loop.run("Open Settings and tell me which Wi-Fi I am connected to")

        assertEquals(LoopHandback.STRANDED, (result as LoopResult.HandedBack).reason)
        assertEquals("the model must get its full three looks at the screen", 2, planner.calls)
        assertEquals("two stale reads, then three looks", 5, reads())
    }

    @Test(timeout = 5_000)
    fun `a peek that never answers ends the run instead of spinning to the wall clock budget`() = runBlocking {
        // No read is ever plannable, so nothing the model saw can accumulate: the only bound left is the refresh
        // budget. The identical rule is pushed out of reach to prove the refresh budget is what ends this — with a
        // frozen clock the old loop would re-read forever.
        val planner = CountingPlanner()
        val budget = LoopBudget(maxIdenticalObservations = 50)
        val (loop, reads) = loop(budget = budget, planner = planner, peek = { null })

        val result = loop.run("Open Settings and tell me which Wi-Fi I am connected to")

        assertEquals(LoopHandback.STRANDED, (result as LoopResult.HandedBack).reason)
        assertEquals("no usable read means no model call", 0, planner.calls)
        assertEquals("one read per refresh, then the bound", budget.maxRefreshes, reads())
    }

    @Test
    fun `three looks at one screen still cost two model calls`() = runBlocking {
        // The rule that was already there, unchanged by the accounting fix: the model sees the same screen twice,
        // and the third read is compared *before* it is planned, so it is not paid for. A change that made this
        // three calls would be a silent cost increase on every run that ends STRANDED.
        val planner = CountingPlanner()
        val (loop, reads) = loop(
            budget = LoopBudget(),
            planner = planner,
            peek = { read -> settings(read.toLong()).stamp() },
        )

        val result = loop.run("wait")

        assertEquals(LoopHandback.STRANDED, (result as LoopResult.HandedBack).reason)
        assertEquals(2, planner.calls)
        assertEquals(3, reads())
        assertTrue("nothing was submitted", planner.submissions == 0)
    }

    @Test
    fun `a screen that changed between looks is never a repeat`() = runBlocking {
        // The model walked to another page: every read is different. An equality bug that counted any read-after-
        // the-first as a repeat would declare this run STRANDED on a screen that was moving, which is the same
        // false verdict as the device's null peek, just with a different trigger.
        val planner = CountingPlanner()
        val budget = LoopBudget(maxTurns = 3)
        val (loop, reads) = loop(
            budget = budget,
            planner = planner,
            peek = { read -> settings(read.toLong()).stamp() },
            frame = { read -> settings(read.toLong(), wifiLabel = "Network $read") },
        )

        val result = loop.run("wait")

        assertEquals(LoopHandback.TURNS, (result as LoopResult.HandedBack).reason)
        assertEquals("one call per turn, no early verdict", 3, planner.calls)
        assertEquals(3, reads())
    }

    @Test
    fun aReadDiscardedAfterPlanningStillCostsATurn() = runBlocking {
        val planner = CountingPlanner()
        val (loop, reads) = loop(
            budget = LoopBudget(maxTurns = 2, maxRefreshes = 5),
            planner = planner,
            // Before planning the read is current; after planning the visible content has changed.
            peek = { read -> settings(if (planner.calls == read) 100L else read.toLong()).stamp() },
        )

        val result = loop.run("wait")
        assertEquals(LoopHandback.TURNS, (result as LoopResult.HandedBack).reason)
        assertEquals(2, planner.calls)
        assertEquals(2, reads())
    }

    /**
     * The line that would have ended the device investigation in one glance.
     *
     * `peek=null` says the backend could not answer, `peek=<another stamp>` says the screen moved. Without it the
     * only evidence was a STRANDED 0.4 s after Settings opened, which points at the page instead of the peek.
     */
    @Test
    fun `a null peek writes one line saying the backend could not answer`() = runBlocking {
        val view = checkNotNull(DisplayPlanningView.from(settings(), display, pkg))
        val lines = mutableListOf<String>()
        DisplayPlanningView.logger = { if (it.startsWith("step-refresh")) lines += it }
        try {
            val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.Wait }, NoSubmitter())

            val result = step.run("wait", view, "step-1", 2_000, latestStamp = { null })

            assertEquals(DisplayStepResult.Refresh, result)
            assertEquals(1, lines.size)
            assertTrue("the line must name both stamps: ${lines.single()}", lines.single().startsWith("step-refresh before planning"))
            assertTrue("…and that the peek had nothing: ${lines.single()}", lines.single().contains("peek=null"))
            assertTrue("…and which screen it was about: ${lines.single()}", lines.single().contains("view="))
        } finally {
            DisplayPlanningView.logger = { }
        }
    }

    @Test
    fun `a screen that moved while the model thought is reported as that, not as a stale view`() = runBlocking {
        val view = checkNotNull(DisplayPlanningView.from(settings(), display, pkg))
        val lines = mutableListOf<String>()
        DisplayPlanningView.logger = { if (it.startsWith("step-refresh")) lines += it }
        var peeked = 0
        try {
            // The first check matches (the view is current); the second one finds a newer capture.
            val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.Wait }, NoSubmitter())

            val result = step.run(
                "wait",
                view,
                "step-1",
                2_000,
                latestStamp = { if (++peeked == 1) view.stamp else settings(9).stamp() },
            )

            assertEquals(DisplayStepResult.Refresh, result)
            assertEquals(1, lines.size)
            assertTrue("which check saw the move: ${lines.single()}", lines.single().startsWith("step-refresh after planning"))
            assertTrue("a moved screen is not a null peek: ${lines.single()}", !lines.single().contains("peek=null"))
        } finally {
            DisplayPlanningView.logger = { }
        }
    }

    /** A matching stamp is the normal path: no line per turn, or the log becomes the noise it is meant to explain. */
    @Test
    fun `a current view writes nothing`() = runBlocking {
        val view = checkNotNull(DisplayPlanningView.from(settings(), display, pkg))
        val lines = mutableListOf<String>()
        DisplayPlanningView.logger = { if (it.startsWith("step-refresh")) lines += it }
        try {
            val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.Wait }, NoSubmitter())

            step.run("wait", view, "step-1", 2_000, latestStamp = { view.stamp })

            assertEquals(emptyList<String>(), lines)
        } finally {
            DisplayPlanningView.logger = { }
        }
    }
}
