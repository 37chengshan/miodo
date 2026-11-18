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

/**
 * AUDIT-H #1: put [emoji] on row [id], or take it off when it is the same one. A reaction never changes the
 * words, so it cannot disturb a running task; the row is replaced (not mutated) because the state is a value.
 */
fun reactOn(rows: List<Row>, id: Long, emoji: String?): List<Row> = rows.map { row ->
    when {
        row.id != id -> row
        row is Row.User -> if (row.reaction == emoji) Row.User(row.id, row.text, row.at, null, row.quote) else Row.User(row.id, row.text, row.at, emoji, row.quote)
        row is Row.Assistant -> if (row.reaction == emoji) Row.Assistant(row.id, row.text, null, row.quote) else Row.Assistant(row.id, row.text, emoji, row.quote)
        else -> row
    }
}

/** Rows with [row]'s id replaced by [row]; an id that is not there leaves the list as it was. */
fun withRow(rows: List<Row>, row: Row): List<Row> = rows.map { if (it.id == row.id) row else it }

/** Rows with the newest [Row.User] carrying [quote]; the page calls this right after a send. */
fun quoteLastUser(rows: List<Row>, quote: Quote): List<Row> {
    val i = rows.indexOfLast { it is Row.User }
    if (i < 0) return rows
    val r = rows[i] as Row.User
    return rows.toMutableList().also { it[i] = Row.User(r.id, r.text, r.at, r.reaction, quote) }
}
