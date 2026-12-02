package dev.pocketagent.appui.voice

import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.voice.ConvState

/**
 * The two state machines this controller joins, and the mapping between them.
 *
 * Everything here is a **pure function of its arguments**: no clock, no coroutine, no Android type.
 */
object CallMapping {

    /** What a new assistant line means for the speaker. */
    sealed interface NewLine {
        data object None : NewLine
        data class Speak(val text: String) : NewLine
    }

    fun newAssistantLine(rows: List<Row>, byId: Long): NewLine {
        val fresh = rows.asSequence()
            .filterIsInstance<Row.Assistant>()
            .filter { it.id > byId }
            .maxByOrNull { it.id }
        return if (fresh == null || fresh.text.isBlank()) NewLine.None else NewLine.Speak(fresh.text)
    }

    fun highestId(rows: List<Row>): Long = rows.maxOfOrNull { it.id } ?: 0L

    fun approvePrompt(approve: Waiting.Approve): String =
        if (approve.send) "我要给${approve.to}发：${approve.body}。说「确认发送」或者点按钮。"
        else "我要在${approve.app}里点「${approve.action.ifBlank { "这个按钮" }}」，这一步不发消息。说「确认」或者点按钮。"

    fun terminalLine(task: Row.Task): String? = when (task.state) {
        TaskState.Done -> task.app.ifBlank { null }?.let { "${it}里的事做完了。" } ?: "做完了。"
        TaskState.Failed -> task.reason?.takeIf { it.isNotBlank() } ?: "这次没做成。"
        TaskState.Stopped -> "已经停下了。"
        TaskState.NeedsYou -> "这一步需要你来完成。"
        TaskState.Running, TaskState.YourTurn -> null
    }

    fun ui(
        conv: ConvState,
        agent: AgentUiState,
        windowOpen: Boolean = false,
        muted: Boolean = false,
        liveHeard: String = "",
        dismissedTaskId: Long = 0L,
    ): CallUi {
        if (muted) return CallUi.Listening(heard = "")
        val approve = agent.waiting as? Waiting.Approve
        if (approve != null) return CallUi.Confirm(approve, windowOpen)
        val task = agent.rows.lastOrNull { it is Row.Task } as? Row.Task
        // Keep the playback controls reachable until the reply has finished speaking.
        if (conv !is ConvState.Speaking && task != null && task.id > dismissedTaskId) {
            terminalLine(task)?.let { line ->
                return if (task.state == TaskState.Failed) CallUi.Problem(line, retry = true) else CallUi.Finished(line)
            }
        }
        return when (conv) {
            is ConvState.Listening -> CallUi.Listening(heard = liveHeard)
            ConvState.Recognizing -> CallUi.Thinking
            ConvState.Thinking -> CallUi.Thinking
            is ConvState.Speaking -> CallUi.Speaking(conv.line)
            is ConvState.AwaitingConfirm -> {
                val waiting = approve ?: agent.lastApprove()
                if (waiting != null) CallUi.Confirm(waiting, windowOpen = true) else CallUi.Thinking
            }
            ConvState.Ended -> CallUi.Finished("对话已结束。")
        }
    }

    private fun AgentUiState.lastApprove(): Waiting.Approve? =
        (waiting as? Waiting.Approve)

    fun listens(ui: CallUi, muted: Boolean): Boolean = when {
        muted -> false
        ui is CallUi.Verifying -> false
        ui is CallUi.Finished -> false
        ui is CallUi.Problem -> false
        else -> true
    }
}

class SpokenLines {

    private var highest = 0L

    fun adopt(rows: List<Row>) {
        highest = maxOf(highest, CallMapping.highestId(rows))
    }

    fun next(rows: List<Row>): String? {
        val fresh = CallMapping.newAssistantLine(rows, highest)
        highest = maxOf(highest, CallMapping.highestId(rows))
        return (fresh as? CallMapping.NewLine.Speak)?.text
    }
}
