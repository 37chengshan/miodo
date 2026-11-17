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

    @Test fun terminalWording() {
        assertEquals("已停止，这条消息没有发出去。", AgentLogic.terminalMessage("STOPPED", "NOT_DISPATCHED", ""))
        assertTrue(AgentLogic.terminalMessage("NEEDS_OWNER", "UNKNOWN", "").contains("人工确认"))
        assertTrue(AgentLogic.terminalMessage("STOPPED", "UNKNOWN", "").contains("人工确认"))
        assertEquals("已停止，这条消息没有发出去。", AgentLogic.terminalMessage("STOPPED", "NOT_DISPATCHED", ""))
        assertTrue(AgentLogic.acceptsRun("r1", "r1"))
        assertEquals("这条消息没有发出去。", AgentLogic.terminalMessage("NEEDS_OWNER", "NOT_DISPATCHED", "no_secure_lock"))
        assertEquals(TaskState.Failed, AgentLogic.terminalState("NEEDS_OWNER", "NOT_DISPATCHED", "body_equals_hint"))
        assertTrue(AgentLogic.terminalMessage("FAILED", "UNKNOWN", "").contains("人工确认"))
        assertTrue(AgentLogic.terminalMessage("NEEDS_OWNER", "NOT_DISPATCHED", "body_equals_hint").contains("拒绝"))
    }

    @Test fun failedDoesNotMarkAllDone() {
        val states = AgentLogic.steps(listOf("a", "b", "c", "d"), TaskState.Failed, 2, false, 1)
        assertEquals(StepState.Done, states[0].state)
        assertEquals(StepState.Failed, states[1].state)
    }

    @Test fun runServiceStopsOnlyForTerminalFlow() {
        for (state in listOf("COMPLETED", "STOPPED", "NEEDS_OWNER", "HANDOFF", "FAILED")) {
            assertTrue(state, AgentLogic.shouldStopRunService(state, "r1", "r1"))
        }
        assertTrue(AgentLogic.shouldStopRunService("NEEDS_OWNER", "r1", "r1"))
        assertFalse(AgentLogic.shouldStopRunService("RUNNING", "r1", "r1"))
        assertFalse(AgentLogic.shouldStopRunService("COMPLETED", "r1", "r2"))
        assertFalse(AgentLogic.shouldStopRunService("COMPLETED", null, "r1"))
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
        assertEquals(TaskState.NeedsYou, AgentLogic.terminalState("NEEDS_OWNER"))
        assertEquals(TaskState.NeedsYou, AgentLogic.terminalState("NEEDS_OWNER", "NOT_DISPATCHED", "no_secure_lock"))
        assertEquals(TaskState.Failed, AgentLogic.terminalState("SOMETHING"))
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
}
