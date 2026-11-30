package dev.pocketagent.agent

import dev.pocketagent.llm.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLogicTest {
    @Test fun runIdFilter() {
        assertTrue(AgentLogic.acceptsRun("r1", "r1"))
        assertFalse(AgentLogic.acceptsRun("r1", "r2"))
        assertFalse(AgentLogic.acceptsRun(null, "r2"))
        assertFalse(AgentLogic.acceptsRun("r1", ""))
    }

    @Test fun busySendRejected() {
        assertTrue(AgentLogic.rejectsSend(AgentUiState(thinking = true)))
        assertTrue(AgentLogic.rejectsSend(AgentUiState(waiting = Waiting.Approve("a", "b", "c"))))
        assertFalse(AgentLogic.rejectsSend(AgentUiState()))
    }

    /**
     * The wording itself no longer lives here: the decision is a key, and the sentence comes from the app's
     * resources (M1-i18n). What this pins is that the right *key* is chosen — a wrong key is a wrong message
     * in every language at once.
     */
    @Test fun terminalWording() {
        assertEquals(TerminalMessage.Key(TextKey.TerminalStoppedNotDispatched), AgentLogic.terminalMessage("STOPPED", "NOT_DISPATCHED", ""))
        assertEquals(TerminalMessage.Key(TextKey.TerminalStoppedUnknown), AgentLogic.terminalMessage("STOPPED", "UNKNOWN", ""))
        assertTrue(AgentLogic.acceptsRun("r1", "r1"))
        assertEquals(TerminalMessage.Key(TextKey.TerminalNeedsYouNotDispatched), AgentLogic.terminalMessage("NEEDS_OWNER", "NOT_DISPATCHED", "no_secure_lock"))
        assertEquals(TerminalMessage.Key(TextKey.TerminalNeedsYouUnknown), AgentLogic.terminalMessage("NEEDS_OWNER", "UNKNOWN", ""))
        // A failed engine run whose dispatch status is unknown: the owner is told to check, not told "failed
        // to send" — only an explicit NOT_DISPATCHED proves the message never left.
        assertEquals(TerminalMessage.Key(TextKey.TerminalFailed), AgentLogic.terminalMessage("FAILED", "NOT_DISPATCHED", ""))
        assertEquals(TerminalMessage.Key(TextKey.TerminalUnknown), AgentLogic.terminalMessage("FAILED", "UNKNOWN", ""))
        assertEquals(TerminalMessage.Key(TextKey.TerminalUnknown), AgentLogic.terminalMessage("", "", ""))
        assertEquals(TerminalMessage.Key(TextKey.TerminalSent), AgentLogic.terminalMessage("COMPLETED", "", ""))
        assertEquals(TaskState.Failed, AgentLogic.terminalState("NEEDS_OWNER", "NOT_DISPATCHED", "body_equals_hint"))
        assertEquals(TerminalMessage.Key(TextKey.TerminalBodyEqualsHint), AgentLogic.terminalMessage("NEEDS_OWNER", "NOT_DISPATCHED", "body_equals_hint"))
    }

    @Test fun failedDoesNotMarkAllDone() {
        val states = AgentLogic.steps(listOf("a", "b", "c", "d"), TaskState.Failed, 2, false, 1)
        assertEquals(StepState.Done, states[0].state)
        assertEquals(StepState.Failed, states[1].state)
    }

    @Test fun runServiceStopsOnAnyFlowEndOfTheActiveRun() {
        // agent-flow is only sent when a plan ends; IDLE is what a cancelled approval ends in (seen on 5560).
        assertTrue(AgentLogic.shouldStopRunService("r1", "r1"))
        assertFalse(AgentLogic.shouldStopRunService("r1", "r2"))
        assertFalse(AgentLogic.shouldStopRunService(null, "r1"))
        assertFalse(AgentLogic.shouldStopRunService("r1", ""))
    }

    @Test fun startupTimeoutAndTerminalState() {
        assertFalse(AgentLogic.startTimedOut(true, 10_000))
        assertFalse(AgentLogic.startTimedOut(false, 5_999))
        assertTrue(AgentLogic.startTimedOut(false, 6_000))
        assertFalse(AgentLogic.receiptMayApply(null, "r", false))
        assertFalse(AgentLogic.receiptMayApply("r", "r", true))
        assertTrue(AgentLogic.receiptMayApply("r", "r", false))
        assertEquals(TaskState.Done, AgentLogic.terminalState("COMPLETED"))
        assertEquals(TaskState.Stopped, AgentLogic.terminalState("STOPPED"))
        assertEquals(TaskState.Stopped, AgentLogic.terminalState("IDLE", "NOT_DISPATCHED", "auth_cancel"))
        assertEquals(TaskState.Stopped, AgentLogic.terminalState("EXPIRED", "NOT_DISPATCHED", "approval_expired"))
        assertEquals(TaskState.Failed, AgentLogic.terminalState("IDLE", "NOT_DISPATCHED", "auth_fail"))
        assertEquals(TaskState.NeedsYou, AgentLogic.terminalState("NEEDS_OWNER"))
        assertEquals(TaskState.NeedsYou, AgentLogic.terminalState("NEEDS_OWNER", "NOT_DISPATCHED", "no_secure_lock"))
        assertEquals(TaskState.Failed, AgentLogic.terminalState("SOMETHING"))
    }

    @Test fun plannerFailureClassesAndPackage() {
        // S4 moved this rule: any app the owner names is plannable, an empty package is not.
        assertTrue(AgentLogic.supportsPackage("com.example.other"))
        assertFalse(AgentLogic.supportsPackage(""))
        assertTrue(AgentLogic.supportsPackage("dev.pocketagent.m0target"))
        assertEquals(PlannerFailureKind.UNCONFIGURED, AgentLogic.plannerFailureKind(PlannerUnavailable("LLM not configured")))
        assertEquals(PlannerFailureKind.NETWORK, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Timeout()))
        assertEquals(PlannerFailureKind.NETWORK, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Truncated("eof")))
        assertEquals(PlannerFailureKind.NETWORK, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Tls("cert")))
        assertEquals(PlannerFailureKind.AUTH, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(401, "", 1)))
        assertEquals(PlannerFailureKind.PARSE, AgentLogic.plannerFailureKind(PlannerUnavailable("bad json")))
    }

    @Test fun unsupportedPackageMessageUsesLocalizedResources() {
        val zh = java.io.File("src/main/res/values/strings.xml").readText()
        val en = java.io.File("src/main/res/values-en/strings.xml").readText()
        val keys = listOf(
            "agent_unsupported_pkg", "agent_busy",
            "agent_planner_unconfigured", "agent_planner_network",
            "agent_planner_auth", "agent_planner_parse",
        )
        for (key in keys) {
            assertTrue("zh missing $key", zh.contains("name=\"$key\""))
            assertTrue("en missing $key", en.contains("name=\"$key\""))
        }
        assertTrue(zh.contains("暂时只能"))
        assertTrue(en.contains("not supported"))
        assertFalse(zh == en)
    }

    @Test fun plannerValidation() {
        val ctx = PlanContext()
        assertThrows(PlannerUnavailable::class.java) {
            PlannerJson.parse("{}", StopReason.ToolUse, ctx)
        }
        assertThrows(PlannerUnavailable::class.java) {
            PlannerJson.parse("{}", StopReason.EndTurn, ctx)
        }
        assertThrows(PlannerUnavailable::class.java) {
            PlannerJson.parse("{\"title\":\"t\",\"app\":\"a\",\"pkg\":\"p\",\"to\":\"x\",\"body\":\"b\"}", StopReason.EndTurn, ctx)
        }
        val plan = PlannerJson.parse(
            "{\"title\":\"t\",\"app\":\"a\",\"pkg\":\"p\",\"to\":\"x\",\"body\":\"b\",\"steps\":[\"s1\"]}",
            StopReason.EndTurn, ctx,
        )
        assertEquals("b", plan.body)
    }

    @Test fun historyNeverReplacesARunningTask() {
        // B9: a live task blocks opening history, whether it is thinking, waiting or executing.
        assertTrue(AgentLogic.mayRestoreHistory(AgentUiState(), null))
        assertFalse(AgentLogic.mayRestoreHistory(AgentUiState(thinking = true), null))
        assertFalse(AgentLogic.mayRestoreHistory(AgentUiState(waiting = Waiting.Approve("a", "b", "c")), null))
        assertFalse(AgentLogic.mayRestoreHistory(AgentUiState(), "run-1"))
        val running = AgentUiState(rows = listOf(Row.Task(1, "t", "a", "p", listOf(Step("s", StepState.Current)), emptyList(), TaskState.Running, 0L)))
        assertFalse(AgentLogic.mayRestoreHistory(running, null))
    }

    @Test fun aSavedRunningTaskIsShownAsStopped() {
        // The app died mid-task; history must not claim it is still running (it would look live forever).
        assertEquals(TaskState.Stopped, AgentLogic.historyTaskState(TaskState.Running))
        assertEquals(TaskState.Done, AgentLogic.historyTaskState(TaskState.Done))
        assertEquals(TaskState.NeedsYou, AgentLogic.historyTaskState(TaskState.NeedsYou))
        assertEquals(TaskState.Failed, AgentLogic.historyTaskState(TaskState.Failed))
    }

    // ---- M1-REAL: the card must not show a step twice ----

    private fun step(text: String, state: StepState = StepState.Done) = Step(text, state)

    @Test
    fun aStepInBothThePositionedListAndTheTailIsTheDuplicateTheDeviceShowed() {
        // The real 6+5 card: the plan's six steps were rendered, and all six were also handed to `upcoming`.
        val steps = listOf(step("打开 M0 Inbox"), step("填写正文", StepState.Current))
        assertFalse("a label in both places is a repeat", AgentLogic.stepListIsSane(steps, listOf("打开 M0 Inbox", "填写正文")))
    }

    @Test
    fun aCleanSplitIsSane() {
        val steps = listOf(step("打开 M0 Inbox", StepState.Current))
        assertTrue(AgentLogic.stepListIsSane(steps, listOf("填写正文", "发送")))
        assertTrue("nothing left to do is also fine", AgentLogic.stepListIsSane(steps, emptyList()))
    }

    @Test
    fun aRepeatInsideOneListIsCaughtToo() {
        assertFalse("the same step twice in `steps`", AgentLogic.stepListIsSane(listOf(step("发送"), step("发送", StepState.Current)), emptyList()))
        assertFalse("the same step twice in `upcoming`", AgentLogic.stepListIsSane(listOf(step("打开")), listOf("发送", "发送")))
    }

    @Test
    fun moreThanOneCurrentStepIsNotSane() {
        val steps = listOf(step("a", StepState.Current), step("b", StepState.Current))
        assertFalse(AgentLogic.stepListIsSane(steps, emptyList()))
    }

    @Test
    fun noStepsAtAllIsNotACard() {
        assertFalse(AgentLogic.stepListIsSane(emptyList(), listOf("only a tail")))
    }
}
