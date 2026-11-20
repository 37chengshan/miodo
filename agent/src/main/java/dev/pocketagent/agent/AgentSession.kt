package dev.pocketagent.agent

import dev.pocketagent.agent.queue.QueuedFollowUp
import dev.pocketagent.agent.trigger.ScheduledTasks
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

    /**
     * A send with the run's options (the owner may pick a run mode for this one task, by long-pressing send).
     *
     * The default ignores [options] so every existing session and test fake stays valid; implementations that
     * run a task **freeze** the resolved mode when the task starts, and never re-read it afterwards.
     */
    fun send(text: String, options: RunOptions) = send(text)

    /**
     * One [StepEvent] from the agent loop (S4), written into the running task's row.
     *
     * The loop reports what it did; the row is the only place the owner sees it. Kept on the session rather
     * than on the row so every event goes through one place — the task's own step list is never rewritten by a
     * second writer.
     *
     * Default is a no-op: a session that does not run a loop (the gallery, previews, and the many test fakes
     * that only need `send`) must not be forced to pretend it does.
     */
    fun applyStep(event: StepEvent) {}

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

    // ---- the queue of tasks waiting behind the running one ----

    /**
     * Lines the owner sent while a task was running, in order, plus lines a scheduled task could not start.
     *
     * This is the whole UI contract for the queue: render [QueuedFollowUp.text] newest-last, hide anything with
     * [QueuedFollowUp.claimed], and offer [cancelQueued] on the rest. A session that has no queue (the scripted
     * gallery, test fakes) keeps the empty default.
     */
    val queued: StateFlow<List<QueuedFollowUp>> get() = NO_QUEUE

    /** Cancels a line that has not started yet. False when it already started (the owner stops that run instead). */
    fun cancelQueued(id: String): Boolean = false

    /** Drops every waiting line for this conversation. */
    fun clearQueue() {}

    // ---- scheduled and conditional tasks ----

    /**
     * The plans page's data and operations; null in a session that does not schedule (the gallery, test fakes).
     *
     * The UI reads [ScheduledTasks.plans] (every plan plus the window ledger, so a plan's last result can be
     * shown) and [ScheduledTasks.upcomingTimes] for the editor's "next three runs" preview.
     */
    val scheduled: ScheduledTasks? get() = null
}

private val NO_QUEUE: StateFlow<List<QueuedFollowUp>> = MutableStateFlow(emptyList<QueuedFollowUp>()).asStateFlow()
private val NO_FRAME: StateFlow<LiveFrame?> = MutableStateFlow<LiveFrame?>(null).asStateFlow()
private val NO_STREAM: StateFlow<LiveStream?> = MutableStateFlow<LiveStream?>(null).asStateFlow()
