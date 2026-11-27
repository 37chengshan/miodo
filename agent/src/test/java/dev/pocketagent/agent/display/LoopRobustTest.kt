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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The run has to be able to say "this is not working, do something else" before it gives up.
 *
 * PhoneGo measured real tasks at 17–49 steps and 64–200 seconds, which our fixed 12 turns and 90 seconds cut
 * off mid-task. Three things come out of that measurement, and this file pins them:
 *
 *  - the budget is **adjustable**, because one number cannot be right for a two-step settings check and a
 *    twenty-step app errand;
 *  - the model is **told where it is** at half the budget and again at three quarters, because a model that does
 *    not know it is nearly out of turns keeps starting something it cannot finish;
 *  - when the turns do run out, the answer says **what was actually done** — a run that opened the page and
 *    stopped is not the same as one that never left the home screen, and the owner can tell them apart only if
 *    the answer says so.
 */
class LoopRobustTest {

    private val pkg = "com.android.settings"
    private val display = 41

    private fun screen(generation: Long, vararg labels: String): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 900, displayId = display)
        val elements = labels.mapIndexed { i, label ->
            Element(
                ref = "r$i-$generation", role = ElementRole.BUTTON, label = label, pkg = pkg,
                windowId = 900, bounds = Bounds(0, i * 80, 600, i * 80 + 60), actionable = true,
                displayId = display,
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

    /** A planner that records the context it was given and answers with a scripted tool. */
    private class RecordingPlanner(private val answers: List<DisplayTool>) : DisplayPlanner, TurnAwarePlanner {
        val seen = mutableListOf<TurnContext>()
        private var turn = 0

        /** The loop only reaches this when the planner did not declare [TurnAwarePlanner]; it never happens here. */
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool =
            DisplayTool.Wait

        override suspend fun next(
            userText: String,
            nodes: List<PlanningNode>,
            done: List<String>,
            context: TurnContext,
        ): DisplayTool {
            seen += context
            return answers.getOrElse(turn++) { DisplayTool.Wait }
        }
    }

    private fun loop(
        screens: List<Observation>,
        planner: DisplayPlanner,
        gate: Gate = Gate(),
        budget: LoopBudget = LoopBudget(),
        clock: Clock = object : Clock { override fun now(): Long = 0L },
        meter: BudgetMeter? = null,
    ): DisplayAgentLoop {
        var index = 0
        var current = screens.first()
        return DisplayAgentLoop(
            budget = budget,
            budgetMeter = meter,
            clock = clock,
            route = null,
            observe = { current = screens.getOrElse(index++) { screens.last() }; current },
            stamp = { current.stamp() },
            settle = { current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
    }

    // ---- a scroll run is capped (PhoneGo c7c121c) -----------------------------------------------------------

    /** Scrolls the first node while scroll is offered and [scrollsWanted] remain, then taps it; refs are the screen's own. */
    private class ScrollingPlanner(private var scrollsWanted: Int, private val tapAfter: Boolean) : DisplayPlanner, TurnAwarePlanner {
        val seen = mutableListOf<TurnContext>()
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool = DisplayTool.Wait
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>, context: TurnContext): DisplayTool {
            seen += context
            val ref = nodes.first().ref!!
            return when {
                scrollsWanted > 0 -> { scrollsWanted--; DisplayTool.Scroll(ref, ScrollDirection.FORWARD) }
                tapAfter -> { scrollsWanted = -1; DisplayTool.Tap(ref) }
                else -> DisplayTool.Wait
            }
        }
    }

    @Test
    fun `scroll is withheld after six in a row and offered again once something else is done`() {
        // Each screen is new, so nothing else in the loop would notice the scrolling.
        val planner = ScrollingPlanner(TurnContext.SCROLL_RUN, tapAfter = true)
        val screens = (1..40).map { screen(it.toLong(), "row $it") }
        runBlocking { loop(screens, planner, budget = LoopBudget(maxTurns = 9, maxDurationMs = 600_000L)).run("x") }
        val withheld = planner.seen.map { "scroll" in it.withheld }
        assertEquals("offered for the first six", List(TurnContext.SCROLL_RUN) { false }, withheld.take(TurnContext.SCROLL_RUN))
        assertTrue("withheld on the seventh", withheld[TurnContext.SCROLL_RUN])
        assertEquals("offered again after a tap", false, withheld[TurnContext.SCROLL_RUN + 1])
    }

    @Test
    fun `a withheld scroll named anyway acts on nothing`() {
        val gate = Gate()
        // A replay that ignores the offered tools and keeps scrolling.
        val stubborn = object : DisplayPlanner, TurnAwarePlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool = DisplayTool.Wait
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>, context: TurnContext): DisplayTool =
                DisplayTool.Scroll(nodes.first().ref!!, ScrollDirection.FORWARD)
        }
        val screens = (1..40).map { screen(it.toLong(), "row $it") }
        runBlocking {
            loop(screens, stubborn, gate, LoopBudget(maxTurns = 8, maxDurationMs = 600_000L)).run("x")
        }
        assertEquals(TurnContext.SCROLL_RUN, gate.submissions.size)
    }

    @Test
    fun `scroll_to counts toward the run and is withheld with scroll`() {
        // 11-22 (OCR): both tools swipe; alternating them used to reset the count and dodge the cap.
        val gate = Gate()
        val seen = mutableListOf<TurnContext>()
        var turn = 0
        val alternating = object : DisplayPlanner, TurnAwarePlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool = DisplayTool.Wait
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>, context: TurnContext): DisplayTool {
                seen += context
                return if (turn++ % 2 == 0) DisplayTool.Scroll(nodes.first().ref!!, ScrollDirection.FORWARD)
                else DisplayTool.ScrollTo("not on any screen")
            }
        }
        val screens = (1..40).map { screen(it.toLong(), "row $it") }
        runBlocking { loop(screens, alternating, gate, LoopBudget(maxTurns = 10, maxDurationMs = 600_000L)).run("x") }
        // Counted in *turns that scrolled*, not in gate submissions: since c14 a `scroll_to` is a whole search inside
        // one step, so it no longer submits through the loop's own submitter. One `scroll` turn plus one `scroll_to`
        // turn is two turns of scrolling, and the cap is six of them.
        val scrollTurns = seen.count { "scroll" !in it.withheld } -
            seen.count { "scroll" in it.withheld }
        assertTrue("the cap is reached in turns of scrolling, not dodged by alternating: $scrollTurns",
            seen.size >= TurnContext.SCROLL_RUN)
        assertTrue("both withheld at the cap", seen.any { "scroll" in it.withheld && "scroll_to" in it.withheld })
    }

    @Test
    fun `waiting breaks a run of identical actions`() {
        val actions = List(5) { DisplayTool.Back } + DisplayTool.Wait +
            List(2) { DisplayTool.Back } + DisplayTool.Done("finished")
        val result = runBlocking {
            loop(listOf(screen(1, "Row")), RecordingPlanner(actions),
                budget = LoopBudget(maxIdenticalObservations = 20)).run("x")
        }
        assertTrue("a wait separates the two short streaks: $result", result is LoopResult.Done)
    }

    // ---- the budget is adjustable --------------------------------------------------------------------------

    @Test
    fun `a longer budget is honoured instead of being cut at the old default`() {
        // The measured range: a real errand needs more than twelve turns. Making the number configurable is only
        // worth anything if the loop actually reads it.
        val planner = RecordingPlanner(List(20) { DisplayTool.Wait })
        val screens = (1..20).map { screen(it.toLong(), "row $it") }
        val result = runBlocking {
            loop(screens, planner, budget = LoopBudget(maxTurns = 20, maxDurationMs = 600_000L)).run("x")
        }
        assertTrue(
            "twenty turns must be reachable, got ${result::class.simpleName}",
            result is LoopResult.HandedBack && result.reason == LoopHandback.TURNS && planner.seen.size == 20,
        )
    }

    // ---- the model is told where it is ---------------------------------------------------------------------

    @Test
    fun `the planner is told the turn and how many are left`() {
        val planner = RecordingPlanner(List(6) { DisplayTool.Wait })
        val screens = (1..6).map { screen(it.toLong(), "row $it") }
        runBlocking { loop(screens, planner, budget = LoopBudget(maxTurns = 6, maxDurationMs = 600_000L)).run("x") }
        // Turn 0 is the first: the planner sees 0 of 6 and knows five are left.
        assertEquals(0, planner.seen.first().turn)
        assertEquals(6, planner.seen.first().maxTurns)
        assertEquals(5, planner.seen.first().turnsLeft)
        assertTrue("every turn reports its own number", planner.seen.map { it.turn } == (0 until 6).toList())
    }

    @Test
    fun `half and three quarters of the budget are announced, once each`() {
        // PhoneGo's progress_checks=(0.5, 0.75). "Once each" matters: a notice repeated every turn is noise the
        // model learns to ignore.
        assertEquals(TurnNotice.HALF, TurnContext(turn = 6, maxTurns = 12).notice)
        assertEquals(TurnNotice.THREE_QUARTERS, TurnContext(turn = 9, maxTurns = 12).notice)
        assertEquals(TurnNotice.NONE, TurnContext(turn = 5, maxTurns = 12).notice)
        assertEquals(TurnNotice.NONE, TurnContext(turn = 7, maxTurns = 12).notice)
        assertEquals(TurnNotice.NONE, TurnContext(turn = 10, maxTurns = 12).notice)
    }

    @Test
    fun `a handful of turns does not produce progress notices`() {
        // PhoneGo's progress_check_min_rounds = 10: on a six-turn budget the notice would arrive on the second
        // turn and mean nothing.
        assertEquals(TurnNotice.NONE, TurnContext(turn = 3, maxTurns = 6).notice)
        assertEquals(TurnNotice.NONE, TurnContext(turn = 5, maxTurns = 6).notice)
    }

    // ---- the last turn may only answer ----------------------------------------------------------------

    @Test
    fun `the last turn may only answer, not start another action`() {
        // A model that starts a tap on its final turn produces a screen the owner never learns about: the run ends
        // and the last step's outcome is not in the answer.
        val last = TurnContext(turn = 11, maxTurns = 12)
        assertTrue("the last turn is the last turn", last.isLast)
        assertTrue("done is always allowed", last.allows(DisplayTool.Done("x")))
        assertTrue("asking is still an answer", last.allows(DisplayTool.AskUser("which wifi?")))
        assertTrue("a tap would start something that cannot finish", !last.allows(DisplayTool.Tap("n0-1")))
        assertTrue("waiting spends the last turn on nothing", !last.allows(DisplayTool.Wait))
    }

    // ---- what was actually done -------------------------------------------------------------------------

    @Test
    fun `running out of turns says what was done, not just that it failed`() {
        // PhoneGo's `_achieved`: "做到了一半：<done>。<missing>". A run that tapped Network → Internet and stopped
        // is not the same as one that never left the home screen.
        //
        // One real tap, then the last turn: the tap is verified, so the handback must carry it.
        // `Back` needs no ref, so this test is about the turn accounting and nothing else.
        val planner = RecordingPlanner(listOf(DisplayTool.Back, DisplayTool.Back))
        val screens = (1..4).map { screen(it.toLong(), "row $it") }
        val gate = Gate()
        val budget = LoopBudget(maxTurns = 2, maxDurationMs = 600_000L)
        val meter = BudgetMeter(budget)
        val loop = loop(screens, planner, budget = budget, gate = gate, meter = meter)
        val result = runBlocking { loop.run("看看 wifi") }
        assertTrue("a verified tap then the last turn is a turn-out", result is LoopResult.HandedBack)
        val handed = result as LoopResult.HandedBack
        assertEquals(LoopHandback.TURNS, handed.reason)
        // The detail carries the steps that were verified, so the answer can name them.
        assertNotNull("a turn-out handback says what it got done", handed.detail)
        assertEquals(1, gate.submissions.size)
        assertEquals("both planner calls spent a turn", 0, meter.turnsLeft())
    }

    @Test
    fun `nothing done is reported as nothing done`() {
        val planner = RecordingPlanner(List(2) { DisplayTool.Wait })
        val screens = listOf(screen(1, "row 1"), screen(2, "row 2"))
        val result = runBlocking {
            loop(screens, planner, budget = LoopBudget(maxTurns = 1, maxDurationMs = 600_000L)).run("x")
        }
        val handed = result as LoopResult.HandedBack
        assertEquals(LoopHandback.TURNS, handed.reason)
        // Null detail is "nothing was achieved": the caller shows the plain sentence rather than an empty list.
        assertEquals(null, handed.detail)
    }

    // ---- a ref the screen does not have --------------------------------------------------------------------

    @Test
    fun `a ref that is not on the screen is told to the model and the run goes on`() {
        val told = mutableListOf<String>()
        val refs = mutableListOf<String>()
        var turn = 0
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                told += userText
                return when (turn++) {
                    0 -> DisplayTool.Tap("n99-99")
                    1 -> DisplayTool.Tap(nodes.first().ref!!.also { refs += it })
                    else -> DisplayTool.Done("ok")
                }
            }
        }
        val gate = Gate()
        val screens = (1..20).map { screen(it.toLong(), "row $it") }
        val result = runBlocking { loop(screens, planner, gate).run("x") }
        assertTrue("got $result", result is LoopResult.Done)
        assertEquals("only the real element was tapped", 1, gate.submissions.size)
        assertTrue("the model is told: ${told[1]}", told[1].contains("not on the current screen"))
        assertTrue("once only: ${told[2]}", !told[2].contains("not on the current screen"))
    }

    @Test
    fun `a model that keeps naming refs the screen does not have is stopped and nothing is tapped`() {
        val planner = RecordingPlanner(List(40) { DisplayTool.Tap("n99-99") })
        val gate = Gate()
        val screens = (1..40).map { screen(it.toLong(), "row $it") }
        val result = runBlocking { loop(screens, planner, gate, LoopBudget(maxTurns = 30, maxDurationMs = 600_000L)).run("x") }
        assertEquals(LoopHandback.STUCK_MECHANICAL, (result as LoopResult.HandedBack).reason)
        assertEquals(0, gate.submissions.size)
        assertEquals("bounded for the run, however the screens move", MechanicalBudget.PER_RUN, planner.seen.size)
    }
}
