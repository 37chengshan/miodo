package dev.pocketagent.agent.display

import dev.pocketagent.agent.StepEvent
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
import dev.pocketagent.obstacle.HumanReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A run that needs the owner **waits for them inside the same run**.
 *
 * This is the W2a rule taken from PhoneGo's `_ask`/`hand_over` (MIT) and Mika's `WaitingTakeover` (Apache-2.0): the
 * old behaviour ended the run at `ask_user`, so the answer arrived as a brand-new send — a new screen read, a new
 * plan, the previous work gone. What these tests pin is that the run keeps its screen and its verified steps, and
 * that the wait costs the run **no budget**, because a person finding a code takes as long as they take.
 */
class LoopWaitsForOwnerTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun element(ref: String, label: String) = Element(
        ref = ref,
        role = ElementRole.BUTTON,
        label = label,
        pkg = pkg,
        windowId = 7,
        bounds = Bounds(0, 0, 50, 50),
        actionable = true,
        displayId = display,
    )

    private fun settings(generation: Long = 1L, aboutLabel: String = "About phone") = Observation(
        taskId = "task",
        epoch = 1,
        capturedAt = generation * 100,
        generation = generation,
        contentVersion = generation,
        incarnation = "lease",
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(element("net", "Network & internet"), element("about", aboutLabel)),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    /** A wait that answers from a script and, like a real person, takes wall time while it runs. */
    private class ScriptedWait(
        private val answers: List<OwnerAnswer?>,
        private val clock: AdvancingClock? = null,
    ) : WaitForOwner {
        val asked = mutableListOf<Pair<HumanReason?, String?>>()
        var waited = 0L
        private var index = 0

        override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer? {
            asked += reason to question
            waited += WALL
            // The wall clock moves while the owner is away: the loop must pause, not ignore it.
            clock?.advance(WALL)
            return answers.getOrElse(index++) { null }
        }

        companion object {
            /** The wall time one wait "takes"; the budget must not see it. */
            const val WALL = 30_000L
        }
    }

    private class AdvancingClock(private var value: Long = 0L) : Clock {
        override fun now(): Long = value
        fun advance(by: Long) {
            value += by
        }
    }

    private fun loop(
        planner: DisplayPlanner,
        gate: Gate,
        wait: WaitForOwner?,
        clock: Clock,
        budget: LoopBudget = LoopBudget(),
        meter: BudgetMeter? = null,
    ): DisplayAgentLoop {
        val observation = settings()
        return DisplayAgentLoop(
            observe = { observation },
            stamp = { observation.stamp() },
            settle = { observation },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            budget = budget,
            budgetMeter = meter,
            clock = clock,
            waitForOwner = wait,
            waitTimeoutMs = 60_000,
        )
    }

    @Test
    fun anAskedQuestionIsAnsweredInsideTheRunAndTheRunGoesOn() = kotlinx.coroutines.runBlocking {
        // The model asks; the owner answers "the work account"; the model then finishes with that answer. All of it
        // is one run: the planner sees the question's answer on its next turn.
        val gate = Gate()
        val wait = ScriptedWait(listOf(OwnerAnswer.Said("the work account")))
        val turns = mutableListOf<String>()
        val planner = DisplayPlanner { userText, _, _ ->
            turns += userText
            if ("the work account" in userText) DisplayTool.Done("sent from the work account") else DisplayTool.AskUser("which account?")
        }
        val clock = AdvancingClock()
        val budget = LoopBudget(maxTurns = 2)
        val meter = BudgetMeter(budget, clock)
        val result = loop(planner, gate, wait, clock, budget, meter = meter).run("send the message")

        assertEquals(LoopResult.Done("sent from the work account"), result)
        assertEquals(listOf(null to "which account?"), wait.asked)
        assertEquals("question and final answer are two planning turns", 2, meter.turns())
        assertTrue("the answer reached the model as context", turns.last().contains("the work account"))
        assertEquals("nothing was tapped", 0, gate.submissions.size)
    }

    @Test
    fun aLastTurnQuestionIsAnsweredAndTheRunCanStillActOnIt() = kotlinx.coroutines.runBlocking {
        // 5f9282f0 review P1-2: the reply must reach the run that asked, and the run must be able to use it.
        val gate = Gate()
        val clock = AdvancingClock()
        val wait = ScriptedWait(listOf(OwnerAnswer.Said("option A")))
        val seen = mutableListOf<String>()
        val planner = DisplayPlanner { userText, nodes, _ ->
            seen += userText
            when (seen.size) {
                1 -> DisplayTool.AskUser("which option?")
                2 -> DisplayTool.Tap(nodes.first { it.ref != null }.ref!!)
                else -> DisplayTool.Done("picked option A")
            }
        }
        val result = loop(planner, gate, wait, clock, LoopBudget(maxTurns = 1)).run("compare options")

        assertEquals(LoopResult.Done("picked option A"), result)
        assertEquals(listOf(null to "which option?"), wait.asked)
        assertTrue("the answer reached the model", seen[1].contains("option A"))
        assertEquals("it could still act", 1, gate.submissions.size)
    }

    @Test
    fun theLastTurnGraceIsGivenOnce() = kotlinx.coroutines.runBlocking {
        val gate = Gate()
        val wait = ScriptedWait(List(20) { OwnerAnswer.Said("not sure") })
        var calls = 0
        // A different question each time: the same call on the same screen is the stall watch's to end.
        val planner = DisplayPlanner { _, _, _ ->
            calls++
            DisplayTool.AskUser("which option, take $calls?")
        }
        // An unchanging page is STRANDED's business, not this test's.
        val budget = LoopBudget(maxTurns = 1, maxIdenticalObservations = 100)
        val result = loop(planner, gate, wait, AdvancingClock(), budget).run("compare options")

        assertEquals(LoopResult.Ask("which option, take ${1 + LoopBudget.ANSWER_GRACE_TURNS}?"), result)
        assertEquals(1 + LoopBudget.ANSWER_GRACE_TURNS, calls)
        assertEquals("the question past the grace is not collected", LoopBudget.ANSWER_GRACE_TURNS, wait.asked.size)
        assertTrue(gate.submissions.isEmpty())
    }

    @Test
    fun theGraceIsTheTasksAndTheNextSegmentInheritsIt() = kotlinx.coroutines.runBlocking {
        // 05caeebb review P2-2: the grace lives on the task's meter, so a segment that takes over can use it, and the
        // task never gets a second one.
        val clock = AdvancingClock()
        val meter = BudgetMeter(LoopBudget(maxTurns = 1), clock)
        var first = 0
        val asksThenStops = DisplayPlanner { _, _, _ ->
            first++
            if (first == 1) DisplayTool.AskUser("which account?") else DisplayTool.Done("handing over")
        }
        loop(asksThenStops, Gate(), ScriptedWait(listOf(OwnerAnswer.Said("work"))), clock, meter.limit, meter = meter)
            .run("send it")
        assertTrue(meter.graceGranted)
        assertEquals(LoopBudget.ANSWER_GRACE_TURNS - 1, meter.turnsLeft())

        val next = meter.budgetForNextSegment()
        assertEquals(LoopBudget.ANSWER_GRACE_TURNS - 1, next.maxTurns)
        val wait = ScriptedWait(List(10) { OwnerAnswer.Said("again") })
        var calls = 0
        val asks = DisplayPlanner { _, _, _ ->
            calls++
            DisplayTool.AskUser("which chat, take $calls?")
        }
        val result = loop(asks, Gate(), wait, clock, next.copy(maxIdenticalObservations = 100), meter = meter).run("send it")
        assertEquals(LoopResult.Ask("which chat, take ${next.maxTurns}?"), result)
        assertEquals("no second grace", next.maxTurns - 1, wait.asked.size)
    }

    @Test
    fun twoSatisfiedWaitsOnAStillPageDoNotStrandTheRun() = kotlinx.coroutines.runBlocking {
        // 05caeebb review P2-4: a wait_until that found its text is not a look that failed to change the screen.
        var calls = 0
        val planner = DisplayPlanner { _, _, _ ->
            calls++
            if (calls <= 2) DisplayTool.WaitUntil("About phone") else DisplayTool.Done("it is there")
        }
        val result = loop(planner, Gate(), null, AdvancingClock()).run("check about phone")
        assertEquals(LoopResult.Done("it is there"), result)
    }

    @Test
    fun aVerificationHandledOnTheLastTurnLetsTheModelFinish() = kotlinx.coroutines.runBlocking {
        val wait = ScriptedWait(listOf(OwnerAnswer.Handled))
        var calls = 0
        val planner = DisplayPlanner { _, _, _ ->
            calls++
            if (calls == 1) DisplayTool.AskUser("verification needed", HumanReason.CAPTCHA) else DisplayTool.Done("status ok")
        }
        val result = loop(planner, Gate(), wait, AdvancingClock(), LoopBudget(maxTurns = 1)).run("check status")

        assertEquals(LoopResult.Done("status ok"), result)
    }

    @Test
    fun ownerCanFinishAVerificationOnTheLastTurn() = kotlinx.coroutines.runBlocking {
        val clock = AdvancingClock()
        val budget = LoopBudget(maxTurns = 1)
        val meter = BudgetMeter(budget, clock)
        val gate = Gate()
        val wait = ScriptedWait(listOf(OwnerAnswer.FinishedMyself), clock)
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.AskUser("verification needed", HumanReason.CAPTCHA) }

        val result = loop(planner, gate, wait, clock, budget, meter = meter).run("check status")

        assertTrue(result is LoopResult.Done && result.ownerFinished)
        assertEquals(listOf(HumanReason.CAPTCHA to "verification needed"), wait.asked)
        assertEquals(1, meter.turns())
        assertEquals(0L, meter.elapsedMs())
        assertTrue(gate.submissions.isEmpty())
    }

    @Test
    fun aDrawnCaptchaIsHandedOverAsACaptchaAndTheTaskContinues() = kotlinx.coroutines.runBlocking {
        // PhoneGo c7c121c: a slider in a WebView has no tree text, so only the model can see it. need_verification
        // reaches the owner as a captcha hand-over (the card offers "I'll take it"), and once they have solved it
        // the same run reads the screen again and goes on.
        val gate = Gate()
        val wait = ScriptedWait(listOf(OwnerAnswer.Handled))
        var asked = false
        val planner = DisplayPlanner { _, _, _ ->
            if (!asked) { asked = true; DisplayTool.AskUser("drag the slider", HumanReason.CAPTCHA) } else DisplayTool.Done("found it")
        }
        val result = loop(planner, gate, wait, AdvancingClock()).run("find the price")
        assertEquals(LoopResult.Done("found it"), result)
        assertEquals(listOf(HumanReason.CAPTCHA to "drag the slider"), wait.asked)
    }

    @Test
    fun waitingCostsTheRunNoBudget() = kotlinx.coroutines.runBlocking {
        // The budget is wall time, so a person taking half a minute must not count against it — otherwise a 60 s
        // budget ends a task the owner was actively helping with.
        val gate = Gate()
        val clock = AdvancingClock()
        // One wait of five minutes against a one-minute budget: the wall clock moves by far more than the run may
        // spend, and the run must still finish because none of that time was the agent working.
        val wait = ScriptedWait(listOf(OwnerAnswer.Handled, OwnerAnswer.Handled, OwnerAnswer.Handled), clock)
        val budget = LoopBudget(maxTurns = 6, maxDurationMs = 60_000, maxIdenticalObservations = 9)
        var asked = 0
        val planner = DisplayPlanner { _, _, _ ->
            asked++
            if (asked <= 3) DisplayTool.AskUser("which account?") else DisplayTool.Done("ok")
        }
        val result = loop(planner, gate, wait, clock, budget).run("do the thing")

        assertEquals(LoopResult.Done("ok"), result)
        assertTrue(
            "the waits really exceeded the budget in wall time (${clock.now()}ms)",
            clock.now() > budget.maxDurationMs,
        )
    }

    @Test
    fun withoutAWaitPortTheOldBehaviourIsKept() = kotlinx.coroutines.runBlocking {
        // Every existing replay and test builds a loop without a port; that must keep ending at Ask.
        val gate = Gate()
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.AskUser("which account?") }
        val result = loop(planner, gate, null, AdvancingClock()).run("x")
        assertEquals(LoopResult.Ask("which account?"), result)
    }

    @Test
    fun aWaitThatTimesOutHandsTheRunBackInsteadOfHanging() = kotlinx.coroutines.runBlocking {
        val gate = Gate()
        val wait = ScriptedWait(listOf(null))
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.AskUser("which account?") }
        val result = loop(planner, gate, wait, AdvancingClock()).run("x")
        assertEquals("nobody answered: the owner still has the question", LoopResult.Ask("which account?"), result)
    }

    @Test
    fun finishedMyselfEndsTheRunWithoutTouchingTheScreen() = kotlinx.coroutines.runBlocking {
        val gate = Gate()
        val wait = ScriptedWait(listOf(OwnerAnswer.FinishedMyself))
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.AskUser("please sign in") }
        val result = loop(planner, gate, wait, AdvancingClock()).run("order the thing")

        assertTrue("the result records the owner's completion", result is LoopResult.Done && result.ownerFinished)
        // The model is asked exactly once: the owner's "I did it" is not another turn, and nothing is tapped.
        assertEquals(0, gate.submissions.size)
    }

    @Test
    fun anEngineRefusalWaitsInsteadOfEnding() = kotlinx.coroutines.runBlocking {
        // The gate says NEEDS_OWNER (a captcha blocked a tap). Old behaviour: hand back at once. New: wait, then let
        // the model read the screen again — the owner was told to solve it, and the run is where they come back to.
        val gate = object : DisplayActionSubmitter {
            val submissions = mutableListOf<ActionRequest>()
            override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
                submissions += request
                return if (submissions.size == 1) {
                    FlowResult(TaskState.NEEDS_OWNER, ActionResult(ActionStatus.NOT_DISPATCHED, "captcha"))
                } else {
                    FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
                }
            }
        }
        val wait = ScriptedWait(listOf(OwnerAnswer.Handled))
        var turn = 0
        val planner = DisplayPlanner { _, nodes, _ ->
            turn++
            // Two taps: the refused one and the one that succeeds after the owner solved the captcha.
            if (turn <= 2) DisplayTool.Tap(nodes.first { it.ref != null }.ref!!) else DisplayTool.Done("done after the captcha")
        }
        // The screen visibly changes between turns (the caption the owner's action produced): the identical-screen
        // rule is about a screen that stopped changing, and this test wants the turns after the owner's answer.
        //
        // `observe` advances to the next screen and `stamp` peeks the *same* one — the two must agree, or every step
        // sees a stale plan and returns Refresh forever (which is a spin, not a turn).
        val screens = (1..8).map { settings(generation = it.toLong(), aboutLabel = "About phone $it") }
        var current = screens.first()
        var index = 0
        val loop = DisplayAgentLoop(
            observe = {
                current = screens.getOrElse(index++) { screens.last() }
                current
            },
            stamp = { current.stamp() },
            settle = { current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            budget = LoopBudget(maxTurns = 3),
            clock = AdvancingClock(),
            waitForOwner = wait,
        )
        val result = loop.run("verify the account")

        assertEquals(LoopResult.Done("done after the captcha"), result)
        assertEquals("the refusal asked the owner about a captcha", listOf(HumanReason.CAPTCHA to null), wait.asked)
        assertEquals("the retried tap is a second, real submission", 2, gate.submissions.size)
    }

    @Test
    fun aRealHandOffStillEndsTheRun() = kotlinx.coroutines.runBlocking {
        // A phone with no screen lock cannot be checked by a person either. Waiting would freeze a run nobody can
        // resolve, so this stays a handback with its own reason.
        val gate = object : DisplayActionSubmitter {
            override fun submit(request: ActionRequest, plannedAt: ObservationStamp) =
                FlowResult(TaskState.NEEDS_OWNER, ActionResult(ActionStatus.NOT_DISPATCHED, "no_secure_lock"))
        }
        val wait = ScriptedWait(listOf(OwnerAnswer.Handled))
        val planner = DisplayPlanner { _, nodes, _ -> DisplayTool.Tap(nodes.first { it.ref != null }.ref!!) }
        val loop = DisplayAgentLoop(
            observe = { settings() },
            stamp = { settings().stamp() },
            settle = { settings() },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            clock = AdvancingClock(),
            waitForOwner = wait,
        )
        val result = loop.run("pay")

        assertTrue(result is LoopResult.HandedBack)
        assertEquals(LoopHandback.NO_LOCK, (result as LoopResult.HandedBack).reason)
        assertTrue("nothing was waited on", wait.asked.isEmpty())
    }
}

/** Keeps the import of StepEvent honest: the loop's emit is typed and the tests above rely on that shape. */
private val UNUSED: (StepEvent) -> Unit = { }
