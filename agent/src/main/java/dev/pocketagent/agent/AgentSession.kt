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

    /**
     * M07b: the owner approved the exact app list on the cross-app card.
     *
     * [requestId] is the one the card was drawn with; any other id, an id already answered, or one from a finished
     * run returns [CrossAppAnswer.Stale] and changes nothing. Defaults keep every old fake valid.
     */
    fun approveCrossApp(requestId: String): CrossAppAnswer = CrossAppAnswer.Stale

    /** M07b: the owner refused the card. Same id rules as [approveCrossApp]. */
    fun denyCrossApp(requestId: String): CrossAppAnswer = CrossAppAnswer.Stale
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

    /**
     * C5 "ask again from this message": sends one earlier message of the owner's again, as a new send.
     *
     * Deliberately *not* a branch and not a truncation: the conversation keeps every row it has, and the sentence goes
     * out at the end of the list — which is what keeps the earlier answer above it readable, and what makes the result
     * look exactly like a message the owner typed again. The attachments it was sent with are re-sent with it.
     *
     * Contained: one call either sends the sentence and returns [RetryFrom.Asked], or sends nothing and returns
     * [RetryFrom.Refused] with the reason to show. Calling it while a task runs is the ordinary refusal — it never
     * queues, because the owner asked *this* message to go now, not after the run they were looking at.
     *
     * The default refuses: a session that does not own its send path (the fake, a preview) has no history to ask again.
     */
    fun retryFrom(userRowId: Long): RetryFrom = RetryFrom.Refused(RetryRefusal.NotAnOwnerMessage)

    fun close()

    /** The agent's screen while a task runs, then its last picture; null when there is nothing to show. */
    val liveFrame: StateFlow<LiveFrame?> get() = NO_FRAME
    /** Smooth video of the agent's screen while a task runs there; null when there is none (main-screen runs). */
    val liveStream: StateFlow<LiveStream?> get() = NO_STREAM

    /**
     * G6: the agent's screen outliving its task, with the app the task left open on it; null when nothing lingers.
     *
     * The floating window should stay up while this is non-null, even with no task Running/NeedsYou: the screen is
     * still holding an app the owner can ask about: a follow-up sentence about that app needs no "open it first".
     * [AgentScreen] is the whole contract — package, label, display id — and [closeScreen] is the owner's own switch.
     */
    val agentScreen: StateFlow<AgentScreen?> get() = NO_AGENT_SCREEN

    /**
     * Lets go of the agent's screen now.
     *
     * True when a kept screen was released; false when nothing was lingering (a run may be driving it). The idle
     * timeout does the same thing after ten minutes, so this call is for the owner who wants it gone immediately.
     */
    fun closeScreen(): Boolean = false

    // ---- waiting for the owner (W2a) ----

    /**
     * Why the run in flight is waiting for the owner, and what they can do about it; null when nothing is waiting.
     *
     * This is the whole UI contract for W2a: when it is non-null, the run is **frozen inside the same task** — its
     * budget is paused, its screen is kept and its verified steps are not lost — and the card/overlay offers
     * [WaitingForOwner.actions]. A session that cannot wait (the gallery, test fakes) keeps null forever.
     */
    val waitingForOwner: StateFlow<WaitingForOwner?> get() = NO_WAITING

    /**
     * "I'll take it": moves the task's app onto the owner's own screen so they can sign in, solve a captcha or read
     * a code. False when there is nothing to take, or the move was refused — in which case the app stays where it
     * was and the owner is told to use the live view ([WaitingForOwner.detail] explains which).
     */
    fun takeOver(): Boolean = false

    /** The owner did it: the agent re-reads the screen and carries on with the same task. */
    fun ownerHandled() {}

    /** The owner finished the whole task by hand: the run verifies and ends without acting again. */
    fun ownerFinished() {}

    /** The owner is not going to deal with it: the run continues as if the obstacle were gone. */
    fun ownerSkipped() {}

    /** The owner's answer to a question the run asked. */
    fun answerOwner(text: String) {}
    fun answerOwner(waitKey: Int, text: String) {
        if (waitingForOwner.value?.waitKey == waitKey) answerOwner(text)
    }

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

    /** Restores the memory offered by this receipt, while its token is valid. */
    suspend fun undoMemory(receiptId: Long): Boolean = false

    // ---- scheduled and conditional tasks ----

    /**
     * The plans page's data and operations; null in a session that does not schedule (the gallery, test fakes).
     *
     * The UI reads [ScheduledTasks.plans] (every plan plus the window ledger, so a plan's last result can be
     * shown) and [ScheduledTasks.upcomingTimes] for the editor's "next three runs" preview.
     */
    val scheduled: ScheduledTasks? get() = null

    // ---- the screen contract (ENGINE-1124 §1) ----

    /**
     * The mode, whether a hidden screen is available, and where the current task is actually drawing.
     *
     * The UI draws its mode badge and its "why is this on my screen" line from this alone; a session that never
     * touches a display keeps the default, where `actual` is [ScreenActual.None].
     */
    val screenStatus: StateFlow<ScreenStatus> get() = UNKNOWN_SCREEN

    /**
     * The current task's degrade, or null.
     *
     * Non-null with [DegradeNotice.asksMain] means the run is **frozen** on that question: Auto could not make a
     * hidden screen and will not touch the owner's display until [answerDegrade]. Non-null without it is the
     * explanation of a refusal that already happened.
     */
    val degrade: StateFlow<DegradeNotice?> get() = NO_DEGRADE

    /**
     * The owner's answer to [degrade]: may this task run on their own screen?
     *
     * No-op when nothing is asking. `false` ends the run (it does not fall back silently), `true` moves it to the
     * main display and clears the notice.
     */
    fun answerDegrade(allowMain: Boolean) {}

    // ---- what the app itself says (ENGINE-1124 hard rule) ----

    /**
     * Everything the app has to tell the owner **as itself**: a command that never arrived, a mute that failed, a
     * planner that could not be asked, a schedule that did not save.
     *
     * Never conversation. The hard rule (tt 11-23) is that an assistant row carries only text the model wrote, and
     * these are exactly the lines that used to violate it. The UI may group by [SessionNotice.kind] or just show
     * [SessionNotice.text].
     */
    val notices: StateFlow<List<SessionNotice>> get() = NO_NOTICES

    /** The owner has read one; it disappears. Unknown ids are ignored. */
    fun dismissNotice(id: Long) {}

    /** Opens a local review of an unconfirmed send, without asking a model or replaying an action. */
    fun reviewUnconfirmedSends() {}

    /**
     * F10: structured network stall / reconnect status for the active model call, or null when healthy/idle.
     * Emitted once a request waits past the slow threshold or enters half-open recovery retries.
     */
    val stallState: StateFlow<NetworkStallState?> get() = NO_STALL_STATE

    /**
     * F13: injects a mid-run user steer message into the active Mika loop without interrupting committed
     * DispatchGate actions. Returns true when accepted by the active run's inbox.
     */
    fun steer(text: String): Boolean = false

    /**
     * F13: resumes a recorded/interrupted run by [runId] from its saved checkpoint/RunRecordStore.
     * Returns true when a resumable run was found and dispatched.
     */
    fun resumeRun(runId: String): Boolean = false

    /**
     * U25 (12-02): whether [runId] has a checkpoint that can be continued. The card offers its continue action only
     * then; without one (a missing app, a run that never started) the only honest next step is starting over.
     */
    fun canResumeRun(runId: String): Boolean = false
}

/** F10: phase of a slow/reconnecting LLM network stream. */
enum class NetworkStallPhase {
    WaitingFirstByte,
    Stalled,
    Reconnecting,
}

/** F10: UI-consumable network stall indicator for `ConversationList` / `TaskStatusLine`. */
data class NetworkStallState(
    val phase: NetworkStallPhase,
    val waitedSeconds: Int,
    val retryCount: Int = 0,
    val detail: String? = null,
)

private val NO_QUEUE: StateFlow<List<QueuedFollowUp>> = MutableStateFlow(emptyList<QueuedFollowUp>()).asStateFlow()
/** The pre-task status: the preference, whatever the device can do, and nothing drawing. */
private val UNKNOWN_SCREEN: StateFlow<ScreenStatus> =
    MutableStateFlow(ScreenStatus(RunMode.Auto, ScreenReadiness.Ready, ScreenActual.None)).asStateFlow()
private val NO_DEGRADE: StateFlow<DegradeNotice?> = MutableStateFlow<DegradeNotice?>(null).asStateFlow()
private val NO_NOTICES: StateFlow<List<SessionNotice>> = MutableStateFlow(emptyList<SessionNotice>()).asStateFlow()
private val NO_AGENT_SCREEN: StateFlow<AgentScreen?> = MutableStateFlow<AgentScreen?>(null).asStateFlow()
private val NO_STALL_STATE: StateFlow<NetworkStallState?> = MutableStateFlow<NetworkStallState?>(null).asStateFlow()

/**
 * G6: the agent's own screen after the task that used it ended.
 *
 * [displayId] is the virtual display's id and [label]/[pkg] are the app still in front of it. A UI that shows the
 * live window only while a task is Running should also show it while this is non-null.
 */
data class AgentScreen(val displayId: Int, val pkg: String, val label: String)
private val NO_WAITING: StateFlow<WaitingForOwner?> = MutableStateFlow<WaitingForOwner?>(null).asStateFlow()
private val NO_FRAME: StateFlow<LiveFrame?> = MutableStateFlow<LiveFrame?>(null).asStateFlow()
private val NO_STREAM: StateFlow<LiveStream?> = MutableStateFlow<LiveStream?>(null).asStateFlow()
