package dev.pocketagent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** UI-facing session. The app reads [state]; approvals remain in M0-C. */
interface AgentSession {
    val state: StateFlow<AgentUiState>
    val rows get() = state.value.rows
    val mood get() = state.value.mood
    val thinking get() = state.value.thinking
    val waiting get() = state.value.waiting
    val started get() = state.value.started
    val busy get() = state.value.busy

    fun say(text: String)
    fun answer(text: String, reply: String)
    fun send(text: String)
    /** Send with a one-task choice of how it runs (long press on Send); sessions without VD runs ignore it. */
    fun send(text: String, options: RunOptions) = send(text)
    fun stop()
    fun allow()
    fun deny()
    /** The owner read the handoff card: drop the card, keep the task marked as needing them (the engine already ended). */
    fun dismissHandoff()
    fun reset()

    /**
     * Shows a saved conversation again. Returns false when this session must not be replaced right
     * now (a task is running): the caller keeps the current conversation and tells the owner.
     * A restored conversation is history only — nothing in it is running.
     */
    fun restore(rows: List<Row>): Boolean

    /** Attaches [quote] to the newest row of this kind (the message just sent). */
    fun quoteLast(quote: Quote)


    fun close()

    /** The agent's screen while a task runs, then its last picture; null when there is nothing to show. */
    val liveFrame: StateFlow<LiveFrame?> get() = NO_FRAME
    /** Smooth video of the agent's screen while a task runs there; null when there is none (main-screen runs). */
    val liveStream: StateFlow<LiveStream?> get() = NO_STREAM

    /** The owner takes over: the task's app moves to the owner's screen and the agent waits. */
    fun takeOver() {}
}

private val NO_FRAME: StateFlow<LiveFrame?> = MutableStateFlow<LiveFrame?>(null).asStateFlow()
private val NO_STREAM: StateFlow<LiveStream?> = MutableStateFlow<LiveStream?>(null).asStateFlow()
