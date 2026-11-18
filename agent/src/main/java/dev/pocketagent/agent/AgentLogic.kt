package dev.pocketagent.agent

/** Pure state/event decisions shared by EngineSession and unit tests. */
enum class PlannerFailureKind { UNCONFIGURED, NETWORK, AUTH, RATE_LIMITED, PARSE }

object AgentLogic {
    fun supportsPackage(pkg: String): Boolean = pkg == "dev.pocketagent.m0target"

    /**
     * The bundled M0 Inbox lives in our own APK, so a plan that names the standalone
     * test app must target our package when the inbox activity is present in-process.
     */
    fun resolvePackage(planned: String, ownPackage: String, bundledInbox: Boolean): String =
        if (bundledInbox && planned == "dev.pocketagent.m0target") ownPackage else planned

    fun plannerFailureKind(t: Throwable): PlannerFailureKind = when (t) {
        is dev.pocketagent.llm.LlmError.Http -> when (t.code) {
            401, 403 -> PlannerFailureKind.AUTH
            429, 500, 502, 503, 504 -> PlannerFailureKind.RATE_LIMITED
            else -> PlannerFailureKind.PARSE
        }
        is java.io.IOException -> PlannerFailureKind.NETWORK
        is dev.pocketagent.llm.LlmError.Timeout,
        is dev.pocketagent.llm.LlmError.Truncated,
        is dev.pocketagent.llm.LlmError.Tls,
        -> PlannerFailureKind.NETWORK
        is PlannerUnavailable ->
            if (t.message?.contains("configured") == true) PlannerFailureKind.UNCONFIGURED else PlannerFailureKind.PARSE
        else -> PlannerFailureKind.PARSE
    }

    fun acceptsRun(activeRunId: String?, incomingRunId: String): Boolean =
        activeRunId != null && incomingRunId.isNotBlank() && incomingRunId == activeRunId

    fun rejectsSend(state: AgentUiState): Boolean = state.busy

    /** Engine-absent failure: end the live task row so `busy` clears and the next send is allowed. */
    fun engineAbsentState(state: AgentUiState, now: Long): AgentUiState = state.copy(
        rows = state.rows.map { row ->
            if (row is Row.Task && row.state !in setOf(TaskState.Done, TaskState.Stopped, TaskState.Failed)) {
                row.copy(state = TaskState.Failed, endedAt = row.endedAt ?: now)
            } else {
                row
            }
        },
        thinking = false,
        waiting = null,
        mood = Mood.Tripped,
    )

    fun startTimedOut(accepted: Boolean, elapsedMs: Long): Boolean = !accepted && elapsedMs >= 6_000

    /** A delayed receipt is only relevant while its own run is still active. */
    fun receiptMayApply(activeRunId: String?, runId: String, accepted: Boolean): Boolean =
        !accepted && activeRunId != null && activeRunId == runId

    fun terminalState(engineState: String, status: String = "", reason: String = ""): TaskState {
        if (reason == "body_equals_hint" && status == "NOT_DISPATCHED") return TaskState.Failed
        if (status == "NOT_DISPATCHED" && (reason == "auth_cancel" || reason == "denied")) {
            return TaskState.Stopped
        }
        return when (engineState) {
        "COMPLETED" -> TaskState.Done
        "STOPPED" -> TaskState.Stopped
        "NEEDS_OWNER", "HANDOFF" -> TaskState.NeedsYou
        else -> TaskState.Failed
        }
    }

    fun terminalMessage(engineState: String, status: String, reason: String): String = when {
        backgroundLaunchBlocked(reason) && status == "NOT_DISPATCHED" -> "LAUNCH_BLOCKED"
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

    /**
     * Opening history must not disturb a live task (B9): the session refuses while anything is
     * running or waiting, and the UI then asks the owner instead of resetting it.
     */
    fun mayRestoreHistory(state: AgentUiState, activeRunId: String?): Boolean = !state.busy && activeRunId == null

    /** A task saved as Running ended when the app did; history never shows it as still going. */
    fun historyTaskState(state: TaskState): TaskState = if (state == TaskState.Running) TaskState.Stopped else state

    /** Any terminal agent-flow ends the run; the engine plan is already over. */
    /** Every agent-flow is the engine's last word on a run (its plan has ended, whatever the state — IDLE after a cancelled approval too). */
    fun shouldStopRunService(activeRunId: String?, incomingRunId: String): Boolean =
        activeRunId != null && incomingRunId == activeRunId

    /** True when every visible task step is unique and only the active one is Current. */
    fun stepListIsSane(steps: List<Step>, upcoming: List<String>): Boolean =
        steps.isNotEmpty() && steps.size + upcoming.size <= steps.size + upcoming.size &&
            steps.count { it.state == StepState.Current } <= 1

    /** The engine could not open the target because the OS blocked a background launch. */
    fun backgroundLaunchBlocked(reason: String?): Boolean =
        reason == "target_unobservable" || reason == "foreground_launch_blocked"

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
