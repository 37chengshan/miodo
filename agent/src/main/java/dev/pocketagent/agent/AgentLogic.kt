package dev.pocketagent.agent

/** Pure state/event decisions shared by EngineSession and unit tests. */
object AgentLogic {
    fun acceptsRun(activeRunId: String?, incomingRunId: String): Boolean =
        activeRunId != null && incomingRunId.isNotBlank() && incomingRunId == activeRunId

    fun rejectsSend(state: AgentUiState): Boolean = state.busy

    fun startTimedOut(accepted: Boolean, elapsedMs: Long): Boolean = !accepted && elapsedMs >= 6_000

    /** A delayed receipt is only relevant while its own run is still active. */
    fun receiptMayApply(activeRunId: String?, runId: String, accepted: Boolean): Boolean =
        !accepted && activeRunId != null && activeRunId == runId

    fun terminalState(engineState: String, status: String = "", reason: String = ""): TaskState {
        if (reason == "body_equals_hint" && status == "NOT_DISPATCHED") return TaskState.Failed
        return when (engineState) {
        "COMPLETED" -> TaskState.Done
        "STOPPED" -> TaskState.Stopped
        "NEEDS_OWNER", "HANDOFF" -> TaskState.NeedsYou
        else -> TaskState.Failed
        }
    }

    fun terminalMessage(engineState: String, status: String, reason: String): String = when {
        reason == "body_equals_hint" && status == "NOT_DISPATCHED" ->
            "正文与输入框提示相同，无法安全区分提示和真实内容，已拒绝发送。"
        engineState == "COMPLETED" -> "已发送。"
        engineState == "STOPPED" && status == "NOT_DISPATCHED" -> "已停止，这条消息没有发出去。"
        engineState == "STOPPED" -> "已停止；是否已经发出需要人工确认。"
        (engineState == "NEEDS_OWNER" || engineState == "HANDOFF") && status == "NOT_DISPATCHED" ->
            "这条消息没有发出去。"
        engineState == "NEEDS_OWNER" || engineState == "HANDOFF" -> "需要人工确认这条消息是否已经发出。"
        status == "NOT_DISPATCHED" -> "任务失败，这条消息没有发出去。"
        else -> "任务状态未知，请人工确认这条消息是否已经发出。"
    }

    /** Any terminal agent-flow ends the run; the engine plan is already over. */
    fun shouldStopRunService(engineState: String, activeRunId: String?, incomingRunId: String): Boolean =
        activeRunId != null && incomingRunId == activeRunId && when (engineState) {
            "COMPLETED", "STOPPED", "NEEDS_OWNER", "HANDOFF", "FAILED" -> true
            else -> false
        }

    fun steps(planSteps: List<String>, state: TaskState, current: Int, waiting: Boolean, doneCount: Int): List<Step> {
        val done = when {
            state == TaskState.Done -> planSteps.size
            state == TaskState.Failed || state == TaskState.Stopped -> doneCount.coerceAtMost(planSteps.size)
            else -> current.coerceIn(0, planSteps.size - 1)
        }
        val visible = if (state == TaskState.Done) planSteps.size else (done + 1).coerceAtMost(planSteps.size)
        return planSteps.take(visible).mapIndexed { i, text ->
            Step(text, when {
                i < done -> StepState.Done
                waiting && i == done -> StepState.Waiting
                state == TaskState.Failed && i == done -> StepState.Failed
                else -> StepState.Current
            })
        }
    }
}
