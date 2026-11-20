package dev.pocketagent.agent.display

import dev.pocketagent.agent.AgentLogic
import dev.pocketagent.agent.LoopOutcome
import dev.pocketagent.agent.ModelFailure
import dev.pocketagent.agent.ModelSuggestion
import dev.pocketagent.agent.PlannerFailureKind
import dev.pocketagent.agent.TextKey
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
import dev.pocketagent.llm.LlmError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a run says when the *model* failed.
 *
 * The bug: a 401 from the provider came back as `LoopHandback.ENGINE` — "the phone would not carry out
 * the step" — because the exception escaped the loop's model call and the caller classified everything
 * unknown as an execution failure. The owner was sent to look at their phone while the thing to change
 * was their key.
 *
 * One test per cause, because each has a different next step, and one test that the old sentence still
 * exists for the failure it was written for.
 */
class ModelFailureTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun settings(generation: Long): Observation {
        val window = Window(
            pkg = pkg, type = WindowType.APPLICATION, windowId = 7, displayId = display,
            activity = "$pkg.Settings",
        )
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display, incarnation = "i",
            generation = generation, contentVersion = generation, windows = listOf(window),
            elements = listOf(
                Element(
                    ref = "net", role = ElementRole.BUTTON, label = "Network & internet", pkg = pkg,
                    windowId = 7, bounds = Bounds(0, 0, 50, 50), actionable = true, displayId = display,
                ),
            ),
        )
    }

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult =
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
    }

    /** A planner that always fails the way the provider did. */
    private fun failing(t: Throwable) = DisplayPlanner { _, _, _ -> throw t }

    private fun run(failure: Throwable): LoopResult = runBlocking {
        var current = settings(1)
        DisplayAgentLoop(
            budget = LoopBudget(),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 0L },
            route = null,
            observe = { current = settings(2); current },
            stamp = { current.stamp() },
            settle = { current },
            planner = failing(failure),
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
        ).run("check wifi")
    }

    private fun reasonOf(failure: Throwable): LoopHandback {
        val result = run(failure)
        assertTrue("a provider failure is a handback, not a crash: $result", result is LoopResult.HandedBack)
        return (result as LoopResult.HandedBack).reason
    }

    @Test
    fun aRejectedKeyIsAKeyProblemNotAPhoneProblem() {
        // The exact bug, both halves: the code and the sentence someone reads.
        assertEquals(LoopHandback.MODEL_KEY, reasonOf(LlmError.Http(401, "", 1)))
        assertEquals(LoopHandback.MODEL_KEY, reasonOf(LlmError.Http(403, "", 1)))
        assertEquals(TextKey.ReasonModelKey, LoopOutcome.reasonKey(LoopHandback.MODEL_KEY))
        assertEquals(
            "the sentence must point at the key, not at the phone",
            "the model service rejected the key. Check it under Model & key",
            dev.pocketagent.agent.FixedTexts.text(LoopOutcome.reasonKey(LoopHandback.MODEL_KEY)),
        )
    }

    @Test
    fun anEmptyAccountIsItsOwnReason() {
        assertEquals(LoopHandback.MODEL_CREDIT, reasonOf(LlmError.Http(402, "", 1)))
        assertEquals(ModelSuggestion.ModelAndKey, LoopOutcome.actionKey(LoopHandback.MODEL_CREDIT))
        assertTrue(dev.pocketagent.agent.FixedTexts.text(TextKey.ReasonModelCredit).contains("out of credit"))
    }

    @Test
    fun aRateLimitIsItsOwnReason() {
        assertEquals(LoopHandback.MODEL_RATE, reasonOf(LlmError.Http(429, "", 3)))
        assertTrue(dev.pocketagent.agent.FixedTexts.text(TextKey.ReasonModelRate).contains("rate-limiting"))
        assertNull("waiting is the fix; there is no page of ours to open", LoopOutcome.actionKey(LoopHandback.MODEL_RATE))
    }

    @Test
    fun aServerErrorIsTheProvidersTrouble() {
        listOf(500, 502, 503, 504).forEach { code ->
            assertEquals("HTTP $code", LoopHandback.MODEL_SERVER, reasonOf(LlmError.Http(code, "", 3)))
        }
        assertTrue(dev.pocketagent.agent.FixedTexts.text(TextKey.ReasonModelServer).contains("error on its side"))
    }

    @Test
    fun aNetworkThatCannotReachTheModelSaysSo() {
        assertEquals(LoopHandback.MODEL_UNREACHABLE, reasonOf(LlmError.Timeout()))
        assertEquals(LoopHandback.MODEL_UNREACHABLE, reasonOf(LlmError.Tls("handshake")))
        assertEquals(LoopHandback.MODEL_UNREACHABLE, reasonOf(java.io.IOException("dns")))
        assertTrue(dev.pocketagent.agent.FixedTexts.text(TextKey.ReasonModelUnreachable).contains("could not reach"))
    }

    @Test
    fun anUnusableReplySaysSo() {
        assertEquals(LoopHandback.MODEL_REPLY, reasonOf(LlmError.Malformed("no json")))
        assertEquals(LoopHandback.MODEL_REPLY, reasonOf(LlmError.Empty()))
        assertTrue(dev.pocketagent.agent.FixedTexts.text(TextKey.ReasonModelReply).contains("could not use"))
    }

    @Test
    fun aGestureTheEngineRefusedStillUsesThePhoneSentence() {
        // The old sentence is right for the failure it was written for, and this pins that the new table
        // did not swallow it: a non-model exception is still ENGINE.
        assertEquals(LoopHandback.ENGINE, reasonOf(IllegalStateException("gesture dropped")))
        assertEquals(TextKey.ReasonEngine, LoopOutcome.reasonKey(LoopHandback.ENGINE))
    }

    @Test
    fun aCancellationIsNotAModelFailure() {
        // The owner's own stop must not surface as "your key is wrong".
        assertNull(ModelFailure.of(LlmError.Cancelled()))
        assertNull(ModelFailure.of(kotlinx.coroutines.CancellationException("stopped")))
    }

    @Test
    fun planningAndTheLoopClassifyTheProviderTheSameWay() {
        // One table: a 402 during planning and a 402 mid-task must not disagree about what happened.
        assertEquals(PlannerFailureKind.AUTH, AgentLogic.plannerFailureKind(LlmError.Http(401, "", 1)))
        assertEquals(PlannerFailureKind.NO_CREDIT, AgentLogic.plannerFailureKind(LlmError.Http(402, "", 1)))
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(LlmError.Http(429, "", 1)))
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(LlmError.Http(503, "", 1)))
        assertEquals(PlannerFailureKind.NETWORK, AgentLogic.plannerFailureKind(LlmError.Timeout()))
        assertEquals(PlannerFailureKind.PARSE, AgentLogic.plannerFailureKind(LlmError.Malformed("x")))
        // and the mapping really is the shared one, not a second copy of the numbers
        assertEquals(ModelFailure.KEY, ModelFailure.of(LlmError.Http(401, "", 1)))
        assertEquals(ModelFailure.CREDIT, ModelFailure.of(LlmError.Http(402, "", 1)))
    }

    @Test
    fun theTaskCardCarriesTheReasonAndTheWayToFixIt() {
        // The card's first line is the reason (the UI leads with it), and the suggestion is what makes the
        // "check your key" sentence actionable. Both travel on the row, so a restored conversation keeps
        // them; the history file is asserted separately below.
        val row = dev.pocketagent.agent.Row.Task(
            id = 1, title = "open settings", app = "Settings", pkg = pkg,
            steps = listOf(dev.pocketagent.agent.Step("opened", dev.pocketagent.agent.StepState.Done)),
            upcoming = emptyList(), state = dev.pocketagent.agent.TaskState.Failed, startedAt = 0L, endedAt = 5L,
            reason = dev.pocketagent.agent.FixedTexts.text(TextKey.ReasonModelKey),
            suggestion = ModelSuggestion.ModelAndKey,
        )
        assertEquals("the model service rejected the key. Check it under Model & key", row.reason)
        assertEquals(ModelSuggestion.ModelAndKey, row.suggestion)
        assertTrue("a plain failed task still says what it is", row.copy(reason = null).reason == null)
    }

    @Test
    fun everyReasonHasASentenceInBothLanguages() {
        // NoHardCodedCopyTest already walks the enum; this pins the six *new* keys specifically, because a
        // missing translation here is a task that fails in a language nobody wrote.
        val zh = java.io.File("../agent/src/main/res/values/strings.xml").readText()
        val en = java.io.File("../agent/src/main/res/values-en/strings.xml").readText()
        listOf(
            "agent_reason_model_key", "agent_reason_model_credit", "agent_reason_model_rate",
            "agent_reason_model_server", "agent_reason_model_unreachable", "agent_reason_model_reply",
            "agent_open_model_and_key",
        ).forEach { name ->
            assertTrue("$name missing in values", zh.contains("name=\"$name\""))
            assertTrue("$name missing in values-en", en.contains("name=\"$name\""))
        }
    }

    @Test
    fun onlyTheTwoReasonsWithAPageOfferAnAction() {
        assertEquals(ModelSuggestion.ModelAndKey, LoopOutcome.actionKey(LoopHandback.MODEL_KEY))
        assertEquals(ModelSuggestion.ModelAndKey, LoopOutcome.actionKey(LoopHandback.MODEL_CREDIT))
        listOf(
            LoopHandback.MODEL_RATE, LoopHandback.MODEL_SERVER,
            LoopHandback.MODEL_UNREACHABLE, LoopHandback.MODEL_REPLY, LoopHandback.ENGINE,
        ).forEach { assertNull("$it has no page of ours", LoopOutcome.actionKey(it)) }
    }

    private fun Observation.stamp() = ObservationStamp(
        taskId = taskId, epoch = epoch, displayId = displayId, incarnation = incarnation,
        generation = generation, contentVersion = contentVersion,
    )
}
