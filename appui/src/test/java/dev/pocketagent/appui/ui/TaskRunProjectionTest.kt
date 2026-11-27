package dev.pocketagent.appui.ui

import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.TaskRunPhase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4: the task card's timeline, as a pure fold.
 *
 * The plan asks for one card per run, plan first, then a collapsible thought stream, then every tool call with what
 * it really did — committed, still to be checked, or refused. Those are asserted here rather than through Compose,
 * because they are rules about *what the owner is told*, and a rendering test would pin the layout instead.
 */
class TaskRunProjectionTest {

    private fun started(seq: Long = 1, plan: List<String> = listOf("打开京东", "搜索 m6mini", "查看价格")) =
        RunUiEvent.Started("run-1", seq, 1_000, "京东查 m6mini 价格", "京东", plan, taskRowId = 7)

    @Test
    fun thePlanIsFirstAndCarriesItsOwnStepStates() {
        val card = TaskRunProjection.fold(null, started())!!
        assertEquals(listOf("打开京东", "搜索 m6mini", "查看价格"), card.plan)
        assertEquals(List(3) { StepUiState.Pending }, card.stepStates)
        assertEquals(TaskRunPhase.Working, card.phase)
        assertEquals(7, card.taskRowId)

        val advanced = TaskRunProjection.fold(card, RunUiEvent.Step("run-1", 2, 1_200, index = 0, StepUiState.Done))!!
        assertEquals(listOf(StepUiState.Done, StepUiState.Pending, StepUiState.Pending), advanced.stepStates)
        assertEquals("the plan itself never changes when a step advances", card.plan, advanced.plan)
    }

    @Test
    fun anIndexOutsideThePlanIsDroppedRatherThanInventingAStep() {
        val card = TaskRunProjection.fold(null, started())!!
        val after = TaskRunProjection.fold(card, RunUiEvent.Step("run-1", 2, 1_200, index = 9, StepUiState.Done))!!
        assertEquals("no step may appear that the plan did not name", 3, after.stepStates.size)
        assertEquals(List(3) { StepUiState.Pending }, after.stepStates)
    }

    @Test
    fun aThoughtStreamsInPlaceAndClosesWhenDone() {
        var card = TaskRunProjection.fold(null, started())!!
        card = TaskRunProjection.fold(card, RunUiEvent.Thought("run-1", 2, 1_100, "正在找搜索框"))!!
        card = TaskRunProjection.fold(card, RunUiEvent.Thought("run-1", 3, 1_200, "正在找搜索框，它没有 ref"))!!
        assertEquals("one open thought grows, it does not stack", 1, card.thoughts.size)
        assertEquals("正在找搜索框，它没有 ref", card.thoughts.single().text)
        card = TaskRunProjection.fold(card, RunUiEvent.Thought("run-1", 4, 1_300, "正在找搜索框，它没有 ref", done = true))!!
        assertTrue(card.thoughts.single().done)

        // The next thought is a new one, and the closed one stays readable.
        card = TaskRunProjection.fold(card, RunUiEvent.Thought("run-1", 5, 1_400, "改用搜索按钮"))!!
        assertEquals(2, card.thoughts.size)
        assertFalse(card.thoughts.last().done)
    }

    @Test
    fun aToolOutcomeLandsOnItsOwnCallNotBesideIt() {
        var card = TaskRunProjection.fold(null, started())!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.ToolCall("run-1", 2L, 1_100, "call_1", "phone_observe", "读屏", ToolOutcome.Running),
        )!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.ToolCall("run-1", 3L, 1_200, "call_1", "phone_observe", "读到 23 个元素", ToolOutcome.Committed),
        )!!
        assertEquals("a result updates its call, it does not append a second one", 1, card.tools.size)
        assertEquals(ToolOutcome.Committed, card.tools.single().outcome)
        assertEquals("读到 23 个元素", card.tools.single().summary)

        // A result for a call this run never made is dropped: that is how a refusal stops floating free above the task.
        val stray = TaskRunProjection.fold(
            card,
            RunUiEvent.ToolCall("run-1", 4L, 1_300, "call_unknown", "swipe", "参数错误", ToolOutcome.Refused),
        )!!
        assertEquals("an outcome for an unknown call must not appear", 1, stray.tools.size)
    }

    @Test
    fun theThreeOutcomesStayDistinct() {
        var card = TaskRunProjection.fold(null, started())!!
        listOf(
            Triple("c1", ToolOutcome.Committed, "已提交"),
            Triple("c2", ToolOutcome.Uncertain, "已发出，待核对"),
            Triple("c3", ToolOutcome.Refused, "被拒绝，零提交"),
        ).forEachIndexed { i, (id, outcome, summary) ->
            // The producer announces the call before its outcome, which is the order the card relies on.
            card = TaskRunProjection.fold(card, RunUiEvent.ToolCall("run-1", 2L + i * 2, 1_100L + i * 2, id, "tap", "执行中", ToolOutcome.Running))!!
            card = TaskRunProjection.fold(card, RunUiEvent.ToolCall("run-1", 3L + i * 2, 1_101L + i * 2, id, "tap", summary, outcome))!!
        }
        assertEquals(
            listOf(ToolOutcome.Committed, ToolOutcome.Uncertain, ToolOutcome.Refused),
            card.tools.map { it.outcome },
        )
    }

    @Test
    fun aQuestionIsItsOwnPhaseAndReplacesAnyApproval() {
        var card = TaskRunProjection.fold(null, started())!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Approval("run-1", 2, 1_100, 11, "发送消息", "微信", "张伟", "把这段话发出去", null),
        )!!
        assertEquals(TaskRunPhase.Takeover, card.phase)
        assertNotNull(card.approval)

        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Question("run-1", 3, 1_200, 12, "用哪个账号？", listOf("工作号", "私人号"), 42, "用哪个账号？"),
        )!!
        assertEquals("a question is not a takeover", TaskRunPhase.Question, card.phase)
        assertNull("the approval card is gone", card.approval)
        assertEquals(listOf("工作号", "私人号"), card.question!!.options)
    }

    @Test
    fun anEndedRunIsAResultAndWaitsForNobody() {
        var card = TaskRunProjection.fold(null, started())!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Approval("run-1", 2, 1_100, 11, "发送消息", "微信", null, null, null),
        )!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Ended("run-1", 3, 5_000, RunResult.Done, answer = "价格是 ¥4499"),
        )!!
        assertEquals(TaskRunPhase.Result, card.phase)
        assertEquals(RunResult.Done, card.result)
        assertEquals("价格是 ¥4499", card.answer)
        assertNull("a finished run cannot still be waiting for approval", card.approval)
        assertEquals(5_000L, card.endedAtMs)
        assertFalse(card.active)
    }

    // ---- one timeline per run ----------------------------------------------------------------

    @Test
    fun anEventFromAnotherRunIsIgnored() {
        val card = TaskRunProjection.fold(null, started())!!
        val other = TaskRunProjection.fold(card, RunUiEvent.Step("run-2", 2, 1_200, 0, StepUiState.Done))
        assertNull("a different run's step must not land on this card", other)
    }

    @Test
    fun anOlderSequenceIsDroppedSoAReconnectCannotRewind() {
        var card = TaskRunProjection.fold(null, started(seq = 10))!!
        card = TaskRunProjection.fold(card, RunUiEvent.Step("run-1", 20, 2_000, 0, StepUiState.Done))!!
        val rewound = TaskRunProjection.fold(card, RunUiEvent.Step("run-1", 15, 1_500, 0, StepUiState.Pending))
        assertNull("an out-of-order event must not undo a step", rewound)
        assertEquals(listOf(StepUiState.Done, StepUiState.Pending, StepUiState.Pending), card.stepStates)
    }

    // ---- expiry, which is what makes a late tap harmless -------------------------------------

    @Test
    fun anExpiredQuestionIsNotAnswerable() {
        var card = TaskRunProjection.fold(null, started())!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Question("run-1", 2, 1_000, 5, "选哪个？", listOf("A", "B"), 42, "选哪个？", expiresAtMs = 4_000),
        )!!
        assertTrue(TaskRunProjection.answerable(card, 5, nowMs = 3_999))
        assertFalse("at the deadline the window is closed", TaskRunProjection.answerable(card, 5, nowMs = 4_000))
        assertFalse(TaskRunProjection.answerable(card, 6, nowMs = 1_000))
        assertTrue("no deadline means it waits", TaskRunProjection.answerable(
            card.copy(question = card.question!!.copy(expiresAtMs = null)), 5, nowMs = 99_999_999,
        ))
    }

    @Test
    fun aQuestionForANonQuestionPhaseIsNotAnswerable() {
        // The run moved on to an approval: the old question's id must not still send an answer.
        var card = TaskRunProjection.fold(null, started())!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Question("run-1", 2, 1_000, 5, "选哪个？", listOf("A", "B"), 42, "选哪个？"),
        )!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Approval("run-1", 3, 1_100, 6, "发送", "微信", null, null, null),
        )!!
        assertFalse(TaskRunProjection.answerable(card, 5, nowMs = 1_200))
    }

    @Test
    fun anExpiredApprovalIsNotDecidable() {
        var card = TaskRunProjection.fold(null, started())!!
        card = TaskRunProjection.fold(
            card,
            RunUiEvent.Approval("run-1", 2, 1_000, 9, "支付", "京东", "Mac mini", "¥4499", expiresAtMs = 70_000),
        )!!
        assertTrue(TaskRunProjection.decidable(card, 9, nowMs = 69_999))
        assertFalse("an expired approval must refuse the tap, not send it late",
            TaskRunProjection.decidable(card, 9, nowMs = 70_000))
    }
}
