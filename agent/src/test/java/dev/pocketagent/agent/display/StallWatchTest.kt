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
 * A run that keeps doing the same thing on the same screen is stuck, and the run should say so first.
 *
 * Our old rule counted *identical screens* only (three in a row → STRANDED), which misses the two ways a model
 * actually gets stuck: pressing the same button on a page that never changes, and alternating between two calls
 * on a page that never changes. Poki's StallWatch counts all three and ends the run; the owner's preference here
 * is one change of approach first, then hand it back — a model given "this is not working" very often finds the
 * way out, and ending the run on the first sign takes that away.
 *
 * Waiting is not a stall: `ask_user` and a plain `wait` are the loop being patient, and counting them would
 * punish exactly the behaviour we want.
 */
class StallWatchTest {

    private val pkg = "com.android.settings"
    private val display = 42

    // ---- the three patterns, as the watch sees them --------------------------------------------------------

    @Test
    fun `the same call on the same screen six times is a stall`() {
        // Poki: stallSteps = 6.
        val watch = StallWatch()
        var verdict: StallVerdict = StallVerdict.Continue
        repeat(6) { verdict = watch.record(call = "tap n0-1", screen = "settings/home") }
        assertEquals(StallVerdict.Stalled(StallKind.SAME_CALL), verdict)
    }

    @Test
    fun `the same screen across four alternating calls is a stall`() {
        // Poki: stallPairs = 4, and it looks at pairs — a,b,a,b counts as alternating, a,b,a does not.
        val watch = StallWatch()
        val calls = listOf("tap n0-1", "tap n0-2", "tap n0-1", "tap n0-2", "tap n0-1", "tap n0-2", "tap n0-1", "tap n0-2")
        var verdict: StallVerdict = StallVerdict.Continue
        calls.forEach { verdict = watch.record(call = it, screen = "settings/home") }
        assertEquals(StallVerdict.Stalled(StallKind.ALTERNATING), verdict)
    }

    @Test
    fun `a screen that keeps changing is never a stall`() {
        val watch = StallWatch()
        var verdict: StallVerdict = StallVerdict.Continue
        repeat(12) { i -> verdict = watch.record(call = "tap n0-1", screen = "settings/page$i") }
        assertEquals(StallVerdict.Continue, verdict)
    }

    @Test
    fun `waiting is not a stall`() {
        // A page that is loading while the loop waits is the loop working, not hanging.
        val watch = StallWatch()
        var verdict: StallVerdict = StallVerdict.Continue
        repeat(12) { verdict = watch.record(call = "wait", screen = "settings/loading") }
        assertEquals(StallVerdict.Continue, verdict)
    }

    @Test
    fun `a different call on a different screen clears the record`() {
        val watch = StallWatch()
        repeat(5) { watch.record(call = "tap n0-1", screen = "settings/home") }
        watch.record(call = "tap n0-2", screen = "settings/wifi")
        var verdict: StallVerdict = StallVerdict.Continue
        repeat(3) { verdict = watch.record(call = "tap n0-2", screen = "settings/wifi") }
        assertEquals("three of a new pair is not yet six", StallVerdict.Continue, verdict)
    }

    @Test
    fun `a planned switch clears the record so a launch cannot become a stall`() {
        // W5A: the loop opened another app deliberately. The reads a launch takes are the *same call on the same
        // screen* until the new app paints, so without clearing, a legitimate switch would be counted as the model
        // pressing the same thing on a frozen page — and the run would end STALLED, mid-way through the very thing
        // it was asked to do. The loop calls reset() on ScreenChange.Planned; this pins what that buys.
        val watch = StallWatch()
        repeat(5) { watch.record(call = "tap n0-1", screen = "settings/home") }
        watch.reset()
        var verdict: StallVerdict = StallVerdict.Continue
        repeat(5) { verdict = watch.record(call = "tap n0-1", screen = "settings/home") }
        assertEquals("the counter started over at the switch", StallVerdict.Continue, verdict)
        // And the sixth read after it is still a stall: reset() postpones the verdict, it does not disable it.
        assertEquals(StallVerdict.Stalled(StallKind.SAME_CALL), watch.record(call = "tap n0-1", screen = "settings/home"))
    }

    @Test
    fun `a blank screen is not a stall, however often it repeats`() {
        // PhoneGo 5283a24 (MIT): a display drawing nothing (the moment after a task was moved) is not a screen the
        // model failed to change. Counting it would end a run that was about to continue on a working screen.
        val watch = StallWatch()
        var verdict: StallVerdict = StallVerdict.Continue
        repeat(12) { verdict = watch.record(call = "tap n0-1", screen = "blank", blank = true) }
        assertEquals(StallVerdict.Continue, verdict)

        // It also clears what came before: a blank screen interrupts the pattern rather than extending it.
        repeat(5) { watch.record(call = "tap n0-1", screen = "settings/home") }
        watch.record(call = "tap n0-1", screen = "blank", blank = true)
        var after: StallVerdict = StallVerdict.Continue
        repeat(5) { after = watch.record(call = "tap n0-1", screen = "settings/home") }
        assertEquals("the five before the blank screen do not count after it", StallVerdict.Continue, after)
    }

    // ---- what the loop does about it ------------------------------------------------------------------------

    @Test
    fun `a stall is met with one change of approach, and only then handback`() {
        // The owner's rule. First time: tell the model to do something else. Second time: stop.
        val watch = StallWatch()
        repeat(6) { watch.record(call = "tap n0-1", screen = "settings/home") }
        assertEquals(StallVerdict.Stalled(StallKind.SAME_CALL), watch.record(call = "tap n0-1", screen = "settings/home").let { it })
        // The watch itself only reports; the "once" lives here, so it can be tested without a loop.
        val policy = StallPolicy()
        assertEquals(StallAction.NUDGE, policy.onStall(StallKind.SAME_CALL))
        assertEquals(StallAction.GIVE_UP, policy.onStall(StallKind.SAME_CALL))
    }

    @Test
    fun `the loop nudges once and then hands the run back with the reason named`() {
        val watchScreen = { gen: Long -> screen(gen, "row") }
        val gate = Gate()
        var index = 0
        var current = watchScreen(1)
        val prompts = mutableListOf<String>()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 40, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = watchScreen(1); current },
            stamp = { current.stamp() },
            settle = { current },
            planner = object : DisplayPlanner, TurnAwarePlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
                    DisplayTool.Back
                override suspend fun next(
                    userText: String,
                    nodes: List<PlanningNode>,
                    done: List<String>,
                    context: TurnContext,
                ) = DisplayTool.Back
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
        )
        val result = runBlocking { loop.run("x") }
        assertTrue("a run that never leaves one screen and presses back forever must stop", result is LoopResult.HandedBack)
        val handed = result as LoopResult.HandedBack
        assertEquals(LoopHandback.STALLED, handed.reason)
        // It pressed back more than once (the nudge), but not forty times (the budget).
        assertTrue("the nudge gave it another go: ${gate.submissions.size}", gate.submissions.size in 2..12)
    }

    // ---- fixtures ------------------------------------------------------------------------------------------

    private fun screen(generation: Long, vararg labels: String): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 910, displayId = display)
        val elements = labels.mapIndexed { i, label ->
            Element(
                ref = "r$i-$generation", role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 910,
                bounds = Bounds(0, i * 80, 600, i * 80 + 60), actionable = true, displayId = display,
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
