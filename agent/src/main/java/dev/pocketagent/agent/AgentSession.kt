package dev.pocketagent.agent

import kotlinx.coroutines.flow.StateFlow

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

    /**
     * AUDIT-H #1: the owner's reaction on one bubble. [emoji] replaces whatever was there; the same emoji again
     * takes it off. Purely local — no engine, no model — but it is part of the conversation, so implementations
     * must keep it in [state] where the history can save it.
     */
    fun react(id: Long, emoji: String?)

    /** Attaches [quote] to the newest row of this kind (the message just sent). */
    fun quoteLast(quote: Quote)


    fun close()
}
