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
 * That is deliberate — the panel's behaviour is the part a reviewer needs to check without running a
 * phone, and a mapping that reads flows internally can only be tested by replaying a whole session.
 *
 * The two sources are independent and neither is authoritative:
 * - [ConvState] knows what the microphone and the speaker are doing (it is *about the body*);
 * - [AgentUiState] knows what the task is doing (it is *about the work*).
 *
 * The panel shows both, so each mapping answers one question: what should the cat look and sound like
 * right now, given these two?
 */
object CallMapping {

    /** What a new assistant line means for the speaker. */
    sealed interface NewLine {
        /** Nothing new to say. */
        data object None : NewLine

        /** A line appeared that the cat has not said yet: speak exactly this. */
        data class Speak(val text: String) : NewLine
    }

    /**
     * The assistant line that appeared since [byId], or [NewLine.None].
     *
     * "New" is decided by row id, not by list length or text. Restoring a conversation or switching to
     * another one replaces the whole list, so a position-based rule would re-read history aloud — the
     * one failure that makes a voice UI unbearable. [byId] is the highest id already spoken; a line with
     * an id at or below it is history.
     */
    fun newAssistantLine(rows: List<Row>, byId: Long): NewLine {
        val fresh = rows.asSequence()
            .filterIsInstance<Row.Assistant>()
            .filter { it.id > byId }
            .maxByOrNull { it.id }
        return if (fresh == null || fresh.text.isBlank()) NewLine.None else NewLine.Speak(fresh.text)
    }

    /** The highest row id in [rows] — what [newAssistantLine] should be told next time. */
    fun highestId(rows: List<Row>): Long = rows.maxOfOrNull { it.id } ?: 0L

    /**
     * The prompt read out when a send is waiting.
     *
     * It names the recipient and the body verbatim: the whole point of a spoken approval is that the
     * owner hears what will be sent, not a summary of it. The body is read as-is (not truncated here),
     * because truncating the sentence someone is agreeing to is worse than a long sentence.
     */
    fun approvePrompt(approve: Waiting.Approve): String =
        if (approve.send) "我要给${approve.to}发：${approve.body}。说「确认发送」或者点按钮。"
        // 11-22: a sensitive tap that sends nothing; "确认" is one of the accepted phrases.
        else "我要在${approve.app}里点「${approve.action.ifBlank { "这个按钮" }}」，这一步不发消息。说「确认」或者点按钮。"

    /** The line spoken when a task reaches a terminal state, or null while it is still running. */
    fun terminalLine(task: Row.Task): String? = when (task.state) {
        // Not every task is a send (reading the Wi-Fi name, a tap that is not Send): the line says the task is done
        // and where, and the cat's own reply carries what came of it. "已经发给…了" was said after any task.
        TaskState.Done -> task.app.ifBlank { null }?.let { "${it}里的事做完了。" } ?: "做完了。"
        TaskState.Failed -> task.reason?.takeIf { it.isNotBlank() } ?: "这次没做成。"
        TaskState.Stopped -> "已经停下了。"
        // NeedsYou is the handoff card: the engine ended and a person has to finish it.
        TaskState.NeedsYou -> "这一步需要你来完成。"
        TaskState.Running, TaskState.YourTurn -> null
    }

    /**
     * What the panel should show, given the body and the work.
     *
     * Precedence, and why each step is above the next:
     * 1. a waiting approval — an unanswered question outranks anything the cat is saying;
     * 2. a finished task — the result must be seen even if the speaker is still on its last word;
     * 3. the conversation's own state — listening, thinking, speaking, confirming.
     *
     * [windowOpen] is passed in rather than derived, because "the prompt finished playing" is a fact
     * about the speaker, not about the agent.
     */
    fun ui(
        conv: ConvState,
        agent: AgentUiState,
        windowOpen: Boolean = false,
        muted: Boolean = false,
    ): CallUi {
        if (muted) return CallUi.Listening(heard = "")
        val approve = agent.waiting as? Waiting.Approve
        if (approve != null) return CallUi.Confirm(approve, windowOpen)
        val task = agent.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (task != null) {
            terminalLine(task)?.let { line ->
                return if (task.state == TaskState.Failed) CallUi.Problem(line, retry = true) else CallUi.Finished(line)
            }
        }
        return when (conv) {
            is ConvState.Listening -> CallUi.Listening()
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

    /** The most recent approval still on screen, for a window whose prompt outlived the card. */
    private fun AgentUiState.lastApprove(): Waiting.Approve? =
        (waiting as? Waiting.Approve)

    /**
     * Whether the microphone should be delivering frames.
     *
     * Closed while the system unlock is up: the approval is being confirmed by a human on screen, and
     * audio captured then could be mistaken for another spoken command. Closed while muted, by
     * definition; open otherwise, including while the cat speaks (the barge-in needs the frames).
     */
    fun listens(ui: CallUi, muted: Boolean): Boolean = when {
        muted -> false
        ui is CallUi.Verifying -> false
        ui is CallUi.Finished -> false
        ui is CallUi.Problem -> false
        else -> true
    }
}

/**
 * Tracks which assistant line has already been spoken, so a conversation restore does not read history.
 *
 * A separate object rather than a field on the controller: the rule is "ids already spoken", it is
 * trivially testable, and keeping it out of the controller makes the controller's job (coroutines and
 * lifecycle) readable on its own.
 */
class SpokenLines {

    private var highest = 0L

    /** Rows seen for the first time on a *restore*: their lines are history and must stay silent. */
    fun adopt(rows: List<Row>) {
        highest = maxOf(highest, CallMapping.highestId(rows))
    }

    /** Returns the line to speak, and remembers it; null when there is nothing new. */
    fun next(rows: List<Row>): String? {
        val fresh = CallMapping.newAssistantLine(rows, highest)
        highest = maxOf(highest, CallMapping.highestId(rows))
        return (fresh as? CallMapping.NewLine.Speak)?.text
    }
}
