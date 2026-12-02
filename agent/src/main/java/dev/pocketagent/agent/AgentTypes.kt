package dev.pocketagent.agent

/** UI row model; mirrors appui's prototype types without depending on Compose. */
sealed interface Row {
    val id: Long

    /**
     * AUDIT-H: a bubble may answer another message. [quote] is saved and restored with the conversation.
     *
     * Reactions were removed on tt's call (2026-11-18): Muse's emoji row implies a model that can react back, which
     * this app does not have. A history written while they existed still has the key; it is ignored on read.
     */
    data class User(
        override val id: Long, val text: String, val at: Long = System.currentTimeMillis(),
        /** The id and the first line of the message this one quotes, if any. */
        val quote: Quote? = null,
        val photos: List<OutgoingAttachment> = emptyList(),
    ) : Row
    data class Assistant(override val id: Long, val text: String, val quote: Quote? = null) : Row
    /**
     * What the model thought before answering (THINK). Inserted when a send starts with an empty
     * [text]; [text] grows while the answer streams and stops at [MAX_THOUGHT] bytes. A non-null
     * [endedAt] means the thinking is over ("thought for N seconds").
     */
    data class Thought(
        override val id: Long,
        val text: String,
        val startedAt: Long,
        val endedAt: Long? = null,
    ) : Row {
        companion object {
            /** 8 KB: past this only the beginning is kept, ending with an ellipsis. */
            const val MAX_THOUGHT = 8 * 1024
            const val ELLIPSIS = "…"

            /** Trims [text] to the cap: the one UTF-8-aware implementation, shared with the buffer. */
            fun capped(text: String): String = ThoughtText.cap(text)
        }
    }

    data class Task(
        override val id: Long,
        val title: String,
        val app: String,
        val pkg: String,
        val steps: List<Step>,
        val upcoming: List<String>,
        val state: TaskState,
        val startedAt: Long,
        val endedAt: Long? = null,
        /**
         * Why the task ended, in the owner's terms, when the card must lead with it.
         *
         * A failed run's first line is the reason, not the app's name repeated: "the model service
         * rejected the key" is what they need to read, and it used to be only a chat line below a card
         * that said "Settings, not finished".
         */
        val reason: String? = null,
        /** Where to go to fix [reason], when the app has a page for it. */
        val suggestion: ModelSuggestion? = null,
        val planSteps: List<String> = emptyList(),
        val activity: List<TaskActivity> = emptyList(),
    ) : Row
}

sealed interface TaskActivity {
    val id: Long
    data class Reasoning(val thought: Row.Thought) : TaskActivity {
        override val id: Long get() = thought.id
    }
    data class Tool(override val id: Long, val name: String, val state: ToolActivityState) : TaskActivity
}

enum class ToolActivityState { Running, Completed, Refused, Uncertain, Refresh, NeedsOwner, Ended }

internal fun List<TaskActivity>.finishActivity(at: Long): List<TaskActivity> = mapNotNull { event ->
    when (event) {
        is TaskActivity.Reasoning -> if (event.thought.text.isBlank()) null
            else event.copy(thought = event.thought.copy(endedAt = event.thought.endedAt ?: at))
        is TaskActivity.Tool -> if (event.state == ToolActivityState.Running) event.copy(state = ToolActivityState.Ended) else event
    }
}

/** A reply's pointer back at what it answers. [excerpt] is kept so it can be shown without the original. */
data class Quote(val id: Long, val excerpt: String)

enum class StepState { Done, Current, Waiting, Failed }

/**
 * Where a step came from (tt 2026-11-18): [Normal] is a planned step or one the loop appended after acting;
 * [Inserted] is one the loop added mid-task to deal with something in the way (an ad, a pop-up), shown as such.
 */
enum class StepKind { Normal, Inserted }
data class Step(val text: String, val state: StepState, val kind: StepKind = StepKind.Normal)

/** Where a task runs (tt 2026-11-18): the owner picks one in Settings and may override it per task. */
enum class RunMode {
    /** On the hidden display when the app allows it, otherwise on the owner's screen after saying so. */
    Auto,
    /** Never takes the owner's screen: an app that refuses the hidden display fails and is handed back. */
    VirtualOnly,
    /** On the owner's own screen (hands-off), every step visible there. */
    Foreground,
}

/** What to do when OEM launch prompts/singleTask land a newly launched target app on the main display. */
enum class MainDisplayFallbackPolicy {
    /** Automatically move the newly launched app back to the virtual display and bring Miodo back to front (default). */
    PullBackToVirtual,
    /** Automatically continue the task on the foreground main display instead of pulling it back. */
    ContinueInForeground,
}

/** A point on the agent's screen as fractions of its width and height (0..1). */
data class Tap(val x: Float, val y: Float)

/**
 * One picture of the screen the agent is working on, for the floating live window, the approval card and the
 * result card. [seq] grows with every new picture; [tap] is the last tap the agent made before this picture.
 */
/**
 * The agent's screen as smooth video (tt 2026-11-18: 60 fps by default, 30/60/90/120 in Settings). The UI hands it
 * a Surface to draw on; [LiveFrame] stays the per-step still (tap ring, approval and result pictures).
 */
interface LiveStream {
    val width: Int
    val height: Int
    fun attach(surface: android.view.Surface)
    fun detach(surface: android.view.Surface)
    /** The owner's frame rate; the device side caps it at what the display and encoder can do. */
    fun setFps(fps: Int)
}

data class LiveFrame(val image: android.graphics.Bitmap, val seq: Long, val displayId: Int, val tap: Tap? = null)

enum class TaskState { Running, NeedsYou, YourTurn, Done, Failed, Stopped }

sealed interface Waiting {
    /**
     * A send waiting for a human. [requestId] identifies *this* request, not its text: two sends to the
     * same person with the same body are still two decisions, and a confirmation given for one must
     * never be applied to the other.
     */
    data class Approve(
        val app: String,
        val to: String,
        val body: String,
        val requestId: Long = IDS.incrementAndGet(),
        /** The screen at the moment the approval was asked for: what exactly is being approved. */
        val frame: LiveFrame? = null,
        /** False for a sensitive tap that sends nothing: the card names [action], the control, instead of a message. */
        val send: Boolean = true,
        val action: String = "",
    ) : Waiting

    /** Process-local ids for pending approvals; unique per request for the life of the process. */
    private companion object {
        val IDS = java.util.concurrent.atomic.AtomicLong(0)
    }
    data object Handoff : Waiting
}

enum class Mood { Ready, Thinking, Working, Waiting, Done, Tripped }

/** One app on the cross-app confirmation card, in the plan's own order. */
data class CrossAppApp(val title: String, val pkg: String)

/**
 * M07b: the owner's confirmation to use more than one app in this run.
 *
 * A separate card from a send approval: approving it says "these apps may be opened", never "send this message".
 * One [requestId] is valid for one answer; the UI passes the exact id it rendered.
 */
data class CrossAppPrompt(
    val requestId: String,
    val runId: String,
    val epoch: Long,
    /** Plan order: the plan's own app first, then each subtask's, deduplicated by pkg. */
    val apps: List<CrossAppApp>,
    val state: State = State.AwaitingOwner,
) {
    sealed interface State {
        data object AwaitingOwner : State
        data class Approved(val approvedPkgs: Set<String>) : State
        data object Denied : State
        /** The run ended before the owner answered; the id can never be used. */
        data object Cancelled : State
    }
}

/** The owner's answer to a cross-app card: a stale id changed nothing. */
enum class CrossAppAnswer { Approved, Denied, Stale }

data class AgentUiState(
    val rows: List<Row> = emptyList(),
    val mood: Mood = Mood.Ready,
    val thinking: Boolean = false,
    val waiting: Waiting? = null,
    /**
     * M02: the live run's phase and wait reason, or null when no run is publishing.
     *
     * A single value rather than a field on the task row: the card must be updated every second, and copying the
     * whole rows list for a line that changes independently is the kind of churn a running task should not pay.
     * Only the current run may set it (EngineSession guards the run id); it is cleared when the run ends or is
     * stopped, so a stale phase never outlives its task.
     */
    val progress: dev.pocketagent.agent.display.RunProgress? = null,
    /** M07b: the independent cross-app confirmation card, or null. */
    val crossApp: CrossAppPrompt? = null,
    val ownerCompletedTaskId: Long? = null,
    val memoryUndoRowId: Long? = null,
    /**
     * The id to pass to [AgentSession.undoMemory], for the undo offer that is showing.
     *
     * Its own id since review 8: the receipt is a [SessionNotice] now, so it must not depend on a chat row's id.
     * (Equal to [memoryUndoRowId] while both exist; that field goes with the Chat.kt change.)
     */
    val memoryUndoReceiptId: Long? = null,
) {
    val started: Boolean get() = rows.isNotEmpty()
    val busy: Boolean
        get() = thinking || waiting != null ||
            // M07b: the cross-app confirmation is a wait on the owner; the task is not complete without an answer,
            // so a new send must not clear the field under the card.
            crossApp?.state == CrossAppPrompt.State.AwaitingOwner ||
            // NeedsYou without a waiting card is a handoff the owner has dismissed: the engine is done, the field is free.
            (rows.lastOrNull { it is Row.Task } as? Row.Task)?.state == TaskState.Running
}

/** One planned task, produced by the planner and executed by M0-C. */
data class AgentPlan(
    val title: String,
    val app: String,
    val pkg: String,
    val to: String,
    val body: String,
    val steps: List<String>,
    /**
     * W1f: when the owner asked for this *later*, the schedule the planner read out of their sentence.
     *
     * Null is the ordinary case — run it now. A non-null value means the session saves a plan instead of starting
     * a task, so the two outcomes can never both appear for one send (see `EngineSession.sendInternal`).
     *
     * Default null keeps every existing construction site (the demo plan, the debug `--es planPkg` plan, every
     * test fake) valid without pretending to schedule anything.
     */
    val schedule: dev.pocketagent.agent.scheduling.ScheduleRequest? = null,
    /**
     * W5a: the apps this task walks, in order, when it needs more than one.
     *
     * Empty is the ordinary single-app plan, and every existing construction site keeps its behaviour exactly:
     * the loop only looks at this list when it is non-empty, and the session only asks the owner to confirm when
     * it has at least two entries.
     */
    val subtasks: List<Subtask> = emptyList(),
    /**
     * M04: when the sentence was a request about Miodo's *own* settings, that request instead of a task.
     *
     * Non-null means the two other shapes this send could have taken — a schedule to save, a task to run — do not
     * happen at all: the session applies the request and answers, without resolving a package, building a
     * display or creating a task row. Every existing construction site keeps working because null is the default.
     */
    val settings: dev.pocketagent.agent.settings.SettingsRequest? = null,
    /**
     * M10a: an everyday answer — `{"reply":"…"}` — shown as one assistant line. No task, no display, no settings.
     *
     * The three alternatives ([reply], [clarify], [settings]) are mutually exclusive in a parsed plan; a task is
     * the shape that has none of them.
     */
    val reply: String? = null,
    /**
     * M10a: a question the planner cannot answer without one more detail — `{"clarify":"…"}`. Shown as one
     * assistant line; asking is the honest outcome when guessing would spend a run on the wrong screen.
     */
    val clarify: String? = null,
) {
    /**
     * Whether this plan sends something to a recipient.
     *
     * The plan says so, not the model's mood: a recipient exists only when the task is a send, and the parse
     * layer leaves [to] empty for every other task. The announcement and the approval card both read this, so
     * an app task can never be described as "sending this message to …" — which is what a model's invented
     * recipient (`"Wi-Fi settings screen showing the currently connected network"`) produced.
     */
    val sendsMessage: Boolean get() = to.isNotBlank()
}

interface Planner {
    /**
     * Whether this planner is the production LLM pre-planner that Mika single-entry mode
     * bypasses so user turns go straight into [com.wangzan101.mika.core.agent.AgentLoop]
     * without an extra planning round-trip. Test fakes and [FixedPlanner] keep `false`.
     */
    val bypassForSingleEntryMika: Boolean get() = false

    /** Blocking; called on an IO dispatcher. May throw PlannerUnavailable. */
    fun plan(userText: String, context: PlanContext): AgentPlan
}

/**
 * Where a plan is made. [reasoning] receives the model's reasoning pieces as they arrive (THINK);
 * the default ignores them, so every existing caller keeps working.
 */
data class PlanContext(
    val defaultPkg: String = "dev.pocketagent.m0target",
    val defaultApp: String = "M0 Inbox",
    /** The demo recipient. Unused by production code: the plan names it, the model is never told a default. */
    val defaultTo: String = "",
    /** App UI language: the reasoning must be written in it (spec: say so explicitly). */
    val language: String = "zh",
    /**
     * The bundled guide that matches the owner's request, already rendered, or null when none does.
     *
     * A string rather than the store: the planner must not know how knowledge is loaded (assets, disk, a test
     * triple), and rendering it before the call is what keeps the prompt prefix identical across turns.
     *
     * Deliberately *not* last: `reasoning` is passed as a trailing lambda at several call sites, and a new
     * parameter after it would silently capture those lambdas.
     */
    val knowledge: String? = null,
    /**
     * W4a: the memories to put in this plan, already rendered and capped by `MemoryContext`.
     *
     * A string for the same reason as [knowledge]: the planner must not know how memories are stored or selected,
     * and rendering before the call keeps the prompt prefix byte-identical across the turns of one conversation
     * (which is what a provider's context cache hits on).
     *
     * Empty (the default) produces no block at all rather than a blank line — see `ModelPrompts.memoryBlock`.
     */
    val memory: String? = null,
    /**
     * G3a: earlier turns of this conversation, already rendered by `ConversationHistory.block`, or null when this
     * is the first sentence.
     *
     * A string for the same reason as [knowledge] and [memory]: the planner must not know what a row is, and the
     * session decides what may be replayed (owner sentences and final replies only — never steps, screen text or
     * an approval payload). It travels in the context message, not the system prefix, so the cacheable prefix
     * stays byte-identical.
     */
    val history: String? = null,
    /**
     * G6: the app that is still open on the agent's own screen, as "Name = package", or null.
     *
     * tt 11-23: a follow-up sentence asked where, because the plan had no idea the previous task left an app open
     * on that screen. This is that fact, and nothing else: the screen's *content* is still read by the loop.
     */
    val openOnAgentScreen: String? = null,
    val attachments: List<OutgoingAttachment> = emptyList(),
    val modelTrace: ModelTrace? = null,
    /**
     * The exact model snapshot the session used to judge attachments, when it has one.
     *
     * The planner must dispatch this same object rather than resolving a second snapshot: a settings edit between
     * the gate and the request could otherwise judge one main model and send to another (review R6 P1-3). Null for
     * callers with no session; the planner then resolves its own.
     */
    val modelSnapshot: dev.pocketagent.model.ModelRunSnapshot? = null,
    /**
     * C1: the visible answer text this request has produced **so far** — a snapshot, not a piece.
     *
     * The plan request answers in one JSON document, so the answer the owner reads is a field of a document that is
     * still arriving. The planner hands each snapshot here as it grows ([dev.pocketagent.agent.PartialPlanReply] is
     * what turns the partial document into that text), and the session puts it on screen at once; the default ignores
     * it, so every existing caller and test keeps working unchanged. An empty string means "this was not an answer".
     *
     * Deliberately **before** [reasoning]: that one is passed as a trailing lambda at several call sites, and a new
     * parameter after it would silently capture those lambdas.
     */
    /**
     * The user message this plan belongs to, issued once by the session before the first request.
     *
     * A planning call may fail over several times and a task may follow it; every row they write carries this id so
     * "requests today" counts one message once, while [dev.pocketagent.agent.usage.UsageWho.attemptId] still keeps
     * each attempt distinct. Null for a caller with no session (a test, the eval).
     *
     * Deliberately before the two callbacks: they are passed as trailing lambdas at several call sites, and a
     * parameter after them would capture those lambdas (a bug a compile is kind enough to show, but at every caller).
     */
    val requestId: String? = null,
    /** User-visible planning progress from the explicit top-level thought field; a complete snapshot. */
    val thought: (String) -> Unit = {},
    val reply: (String) -> Unit = {},
    /** Raw provider reasoning for diagnostics; it can contain naming/routing metadata. */
    val reasoning: (String) -> Unit = {},
)

class PlannerUnavailable(message: String) : Exception(message)

/**
 * The image-bearing request had no usable model that can see images.
 *
 * Distinct from a provider's 400 saying it cannot read the image: here nothing was sent to a text-only model. The
 * session maps it to the existing "the current model cannot read image attachments" outcome.
 */
class ImageAttachmentsUnsupported : Exception("no selected model can read image attachments")
