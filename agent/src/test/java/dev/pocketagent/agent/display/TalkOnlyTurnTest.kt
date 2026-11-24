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
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * c15: a model that talks instead of acting is the *model's* failure, never the screen's.
 *
 * Measured on 5560: a turn arrived with words and no tool call, the loop reminded it once, then treated the next one
 * as `Wait`; the run then spent its turns re-reading one unchanged screen and ended STRANDED — "the screen stopped
 * changing" — for a screen that was fine and a model that never acted.
 *
 * Real loop, real [ModelDisplayPlanner], scripted [ChatClient]: what is asserted is what the phone-side loop does
 * with an actual provider reply.
 */
class TalkOnlyTurnTest {

    private val pkg = "com.android.settings"
    private val display = 4

    /** Answers a scripted list of provider replies and records every request. */
    private class Scripted(private val turns: List<Turn>) : ChatClient {
        val requests = mutableListOf<ChatRequest>()
        private var index = 0

        override fun start(request: ChatRequest): PendingTurn {
            requests += request
            val turn = turns.getOrElse(index++) { turns.last() }
            return object : PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() {}
            }
        }
    }

    private var turnNumber = 0

    private fun talked(text: String) = Turn(
        text, null, emptyList(), StopReason.EndTurn, Usage(1, 1, 0, 0), turnNumber++,
    )

    private fun acted(name: String, args: String) = Turn(
        null, null, listOf(ToolCall("c$turnNumber", name, args)), StopReason.ToolUse,
        Usage(1, 1, 0, 0), turnNumber++,
    )

    /**
     * One screen. [label] is what the page *says*: the identical-screen count is on the content, not on the
     * generation, so a test that needs the page to move changes this.
     */
    private fun screen(generation: Long, label: String) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = generation, contentVersion = generation,
        incarnation = "lease", displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            Element("row", ElementRole.BUTTON, label, pkg = pkg, windowId = 7,
                bounds = Bounds(0, 0, 1000, 200), actionable = true, displayId = display),
        ),
    )

    private fun Observation.stampOf() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()

        /** What an action does to the screen, so the next read can see its effect. */
        var onDispatch: (() -> Unit)? = null

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            onDispatch?.invoke()
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    private class Run(
        val result: LoopResult,
        val gate: Gate,
        val client: Scripted,
        val prompts: List<String>,
    )

    private fun run(
        turns: List<Turn>,
        maxTurns: Int = 12,
        language: String = "en",
        /** Replaces the provider's answer with one that names a ref this view really offers. */
        actOnFirstRef: Boolean = false,
        /** A page that paints while the loop waits: the ordinary case a wait is for. */
        screenChangesOnWait: Boolean = false,
    ): Run {
        val client = Scripted(turns)
        val real = ModelDisplayPlanner(client = client, model = "m", language = language)
        // The view's refs are minted per read, so a scripted turn cannot name one in advance. This wrapper lets a test
        // say "tap whatever is offered", which is the only way a script can produce a real action.
        val planner = object : DisplayPlanner {
            override suspend fun next(
                userText: String,
                nodes: List<PlanningNode>,
                done: List<String>,
            ): DisplayTool {
                val tool = real.next(userText, nodes, done)
                if (!actOnFirstRef || tool is DisplayTool.NoAction || tool is DisplayTool.Done) return tool
                val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return tool
                return DisplayTool.Tap(ref)
            }
        }
        val gate = Gate()
        var generation = 1L
        var label = "Internet"
        gate.onDispatch = { label = "Internet on" }
        var observation = screen(generation++, label)
        var waits = 0
        val emitted = mutableListOf<String>()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = maxTurns, maxDurationMs = 600_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = { observation = screen(generation++, label); observation },
            stamp = { observation.stampOf() },
            settle = {
                // A page that changes while being waited on. Only the fake for the wait test needs this: without it
                // two identical looks are correctly judged a stall, which is a different rule.
                if (screenChangesOnWait) {
                    waits++
                    label = "loading $waits"
                }
                observation = screen(generation++, label)
                observation
            },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { event ->
                if (event is dev.pocketagent.agent.StepEvent.Appended) emitted += event.text
            },
        )
        val result = kotlinx.coroutines.runBlocking { loop.run("turn the wifi on") }
        val prompts = client.requests.map(::userTextOf)
        return Run(result, gate, client, prompts)
    }

    private fun userTextOf(request: ChatRequest): String = request.messages
        .filterIsInstance<Message.User>()
        .flatMap { message -> message.parts.filterIsInstance<Part.Text>().map { it.text } }
        .joinToString("\n")

    // ---- 1. talking forever ends as "the model gave no action", never STRANDED --------------------------

    @Test
    fun aModelThatOnlyTalksEndsAsAModelFailureNotAsAStrandedScreen() {
        // The 5560 run: talking turns, one reminder, then GiveUp → Wait. The loop re-read the same screen and ended
        // STRANDED, which tells the owner their phone is stuck. Nothing was wrong with the phone.
        val run = run(List(12) { talked("I will tap the Internet row.") }, maxTurns = 12)

        assertEquals(
            "the run must end as the model's failure: ${run.result}",
            LoopHandback.MODEL_NO_ACTION,
            (run.result as? LoopResult.HandedBack)?.reason,
        )
        assertTrue("and nothing may be dispatched: ${run.gate.submissions}", run.gate.submissions.isEmpty())
    }

    @Test
    fun aBriefTalkThatBecomesAnActionKeepsRunning() {
        // A run must not be ended for one slip: the reminder does its job and the model acts.
        val run = run(
            listOf(talked("Let me tap that row."), acted("tap", "{}"), acted("done", """{"answer":"wifi is on"}""")),
            actOnFirstRef = true,
        )

        assertTrue("the action was dispatched: ${run.gate.submissions}", run.gate.submissions.isNotEmpty())
        assertTrue("and the run answered: ${run.result}", run.result is LoopResult.Done)
    }

    // ---- 2. the reminder reaches the next request, once -------------------------------------------------

    @Test
    fun theReminderIsInTheNextRequestAndBounded() {
        val run = run(List(12) { talked("I will tap the Internet row.") }, maxTurns = 8)

        val reminded = run.prompts.count { it.contains("did not call a tool", ignoreCase = true) }
        assertEquals("told a bounded number of times", ReplyFallback.MAX_REMINDERS, reminded)
        assertEquals("and the turn after the last one ends it", ReplyFallback.MAX_REMINDERS + 1, run.prompts.size)
    }

    // ---- 3. talking turns do not accumulate into a STRANDED verdict -------------------------------------

    @Test
    fun talkingTurnsDoNotAccumulateIntoAStrandedVerdict() {
        // The screen is identical every read. Three *real* looks would be a stall; talking turns are not looks at
        // all, and must not add up to one.
        val run = run(List(12) { talked("One moment, I am reading the page.") }, maxTurns = 12)

        assertTrue(
            "never the screen's fault: ${run.result}",
            (run.result as? LoopResult.HandedBack)?.reason != LoopHandback.STRANDED,
        )
    }

    // ---- 4. ordinary prose is never the task's answer ---------------------------------------------------

    @Test
    fun aTalkingTurnIsNeverDeliveredAsTheAnswer() {
        // "The Wi-Fi is now on. All done!" is prose. The only path to Done is the `done` tool.
        val run = run(List(12) { talked("The Wi-Fi is now on. All done!") }, maxTurns = 12)

        assertTrue("not answered from prose: ${run.result}", run.result !is LoopResult.Done)
        assertTrue("not answered from prose: ${run.result}", run.result !is LoopResult.Ask)
        assertTrue("and no action is recorded for words", run.gate.submissions.isEmpty())
    }

    // ---- 5. the wait tool's semantics are untouched -----------------------------------------------------

    @Test
    fun theWaitToolStillWaitsRatherThanEndingTheRun() {
        // `wait` is the model asking for time, which is a real call and not talking. What this pins is only that:
        // the run is not ended as MODEL_NO_ACTION. (Two waits on a page that never moves *are* a stall, and that rule
        // is untouched and asserted on its own — so the page here moves, as a loading page would.)
        val run = run(
            listOf(acted("wait", "{}"), acted("wait", "{}"), acted("done", """{"answer":"nothing to do"}""")),
            screenChangesOnWait = true,
        )

        assertTrue(
            "a real call is never mistaken for talking: ${run.result}",
            (run.result as? LoopResult.HandedBack)?.reason != LoopHandback.MODEL_NO_ACTION,
        )
        assertTrue("and the run finished on its own terms: ${run.result}", run.result is LoopResult.Done)
    }

    // ---- 6. a talking model does not burn the whole budget ----------------------------------------------

    @Test
    fun anEndlessTalkerStopsWellShortOfTheTurnBudget() {
        // The budget is 30 calls here; a talking model must be ended by its own bound, not by spending all 30.
        val run = run(List(30) { talked("Thinking about it.") }, maxTurns = 30)

        assertTrue(
            "ended by the talk bound, not by the budget: ${run.client.requests.size} calls",
            run.client.requests.size < 30,
        )
        assertEquals(LoopHandback.MODEL_NO_ACTION, (run.result as LoopResult.HandedBack).reason)
    }

    @Test
    fun aTalkingTurnBetweenRealLooksIsNotALook() {
        // wait, talk, then the answer, on one unmoving screen: three reads, but only one was the model asking for time.
        val run = run(
            listOf(acted("wait", "{}"), talked("It is still loading."), acted("done", """{"answer":"off"}""")),
        )
        assertEquals(LoopResult.Done("off"), run.result)
    }

    @Test
    fun anActionClearsTheReminders() {
        val run = run(
            listOf(
                // A well-formed call: `tap {}` with no ref is now a *malformed* call (a21 item 7), which deliberately
                // does not clear the reminder — this case is about an action doing it.
                talked("a"), talked("b"), acted("tap", """{"ref":"n0-1"}"""), talked("c"), talked("d"),
                acted("done", """{"answer":"on"}"""),
            ),
            actOnFirstRef = true,
        )
        assertEquals(LoopResult.Done("on"), run.result)
    }

    @Test
    fun theEndingCarriesNoScreenText() {
        val run = run(List(6) { talked("I will tap it.") })
        assertEquals(LoopResult.HandedBack(LoopHandback.MODEL_NO_ACTION), run.result)
    }
}
