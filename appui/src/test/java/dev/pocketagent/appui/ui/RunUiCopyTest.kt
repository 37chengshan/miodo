package dev.pocketagent.appui.ui

import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.TaskRunCard
import dev.pocketagent.agent.runui.RunApproval
import dev.pocketagent.agent.runui.RunQuestion
import dev.pocketagent.agent.runui.TaskRunPhase

import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.appui.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4 / UI01: what the card and the ask card are allowed to say, asserted without Compose.
 *
 * The rules here are the ones a screenshot cannot check and a slow CI box must not decide: which phase a run is in,
 * which line a tool call gets, and whether a question is still open. The layout itself is exercised by the existing
 * Robolectric gate tests.
 */
class RunUiCopyTest {

    private fun task(state: TaskState = TaskState.Running) = Row.Task(
        id = 7, title = "京东查价格", app = "京东", pkg = "com.jingdong.app.mall",
        steps = listOf(Step("打开", StepState.Done)), upcoming = emptyList(),
        state = state, startedAt = 1_000,
    )

    private fun card(
        phase: TaskRunPhase,
        result: RunResult? = null,
        approval: RunApproval? = null,
    ) = TaskRunCard(
        runId = "run-1", taskRowId = 7, title = "京东查价格", app = "京东",
        plan = listOf("打开京东", "搜索"), stepStates = listOf(StepUiState.Done, StepUiState.Current),
        thoughts = emptyList(), tools = emptyList(), phase = phase, approval = approval,
        result = result, startedAtMs = 1_000, seq = 9,
    )

    // ---- the phase decides the card's colour, not the row's own state -------------------------

    @Test
    fun anApprovalWaitsEvenWhileTheLoopIsWorking() {
        val projected = card(
            TaskRunPhase.Takeover,
            approval = RunApproval(1, "发送消息", "微信", "张伟", "把这段话发出去", null, 1_100),
        )
        assertEquals(
            "an approval is a wait, not a running task",
            TaskState.NeedsYou,
            projectedState(task(TaskState.Running), projected),
        )
    }

    @Test
    fun aQuestionIsYourTurn() {
        assertEquals(TaskState.YourTurn, projectedState(task(), card(TaskRunPhase.Question)))
    }

    @Test
    fun aResultOverridesAStaleRow() {
        assertEquals(TaskState.Done, projectedState(task(TaskState.Running), card(TaskRunPhase.Result, RunResult.Done)))
        assertEquals(TaskState.Failed, projectedState(task(TaskState.Running), card(TaskRunPhase.Result, RunResult.Failed)))
        assertEquals(TaskState.Stopped, projectedState(task(TaskState.Running), card(TaskRunPhase.Result, RunResult.Stopped)))
    }

    @Test
    fun withNoProjectionTheRowIsUnchanged() {
        // The gate tests and any build without a producer must be byte-for-byte the old card.
        for (state in TaskState.entries) {
            assertEquals(state, projectedState(task(state), null))
        }
    }

    // ---- a tool call's line describes its outcome --------------------------------------------

    @Test
    fun eachOutcomeHasItsOwnSentence() {
        val lines = ToolOutcome.entries.map { toolLine(it) }.toSet()
        assertEquals("every outcome needs its own line", ToolOutcome.entries.size, lines.size)
        assertTrue(lines.contains(R.string.run_ui_tool_committed))
        assertTrue(lines.contains(R.string.run_ui_tool_uncertain))
        assertTrue(lines.contains(R.string.run_ui_tool_refused))
        assertEquals(R.string.run_ui_tool_refresh_screen, toolLine(ToolOutcome.RefreshScreen))
        assertEquals(R.string.run_ui_tool_target_missing, toolLine(ToolOutcome.TargetMissing))
        assertEquals(R.string.run_ui_tool_failed, toolLine(ToolOutcome.Failed))
    }

    // ---- the plan is drawn from the projection, in order -------------------------------------

    @Test
    fun thePlanComesFirstAndKeepsItsOrder() {
        val projected = card(TaskRunPhase.Working)
        assertEquals("the plan leads the card", listOf("打开京东", "搜索"), projected.plan)
        assertEquals(StepState.Done, projected.stepStates[0].toStepState())
        assertEquals(StepState.Current, projected.stepStates[1].toStepState())
    }

    @Test
    fun pendingStepsAreNotShownAsDone() {
        assertEquals(StepState.Waiting, StepUiState.Pending.toStepState())
        assertFalse(
            "a pending step must never render as done",
            StepUiState.Pending.toStepState() == StepState.Done,
        )
    }

    // ---- an open question and a closed one ---------------------------------------------------

    @Test
    fun aQuestionWithNoDeadlineStaysAnswerable() {
        val projected = card(TaskRunPhase.Question).copy(
            question = RunQuestion(5, "用哪个账号？", listOf("工作号", "私人号"), 42, "用哪个账号？", null, 1_100),
        )
        assertTrue(TaskRunProjection.answerable(projected, 5, nowMs = Long.MAX_VALUE))
    }

    @Test
    fun aClosedQuestionIsNotAnswerableEvenWithTheRightId() {
        val projected = card(TaskRunPhase.Question).copy(
            question = RunQuestion(5, "用哪个账号？", listOf("工作号"), 42, "用哪个账号？", 2_000, 1_100),
        )
        assertTrue(TaskRunProjection.answerable(projected, 5, 1_999))
        assertFalse("after its deadline a tap must do nothing", TaskRunProjection.answerable(projected, 5, 2_000))
    }
}
