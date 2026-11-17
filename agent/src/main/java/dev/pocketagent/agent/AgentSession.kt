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
    fun close()
}
