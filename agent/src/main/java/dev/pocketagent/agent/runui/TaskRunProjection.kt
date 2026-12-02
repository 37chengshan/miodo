package dev.pocketagent.agent.runui

/**
 * F4: the event a run publishes, as the task card and the ask card consume it.
 *
 * This is the seam F5 fills from Mika's `RunEvent` / `TaskProgress`; see `loop/specs/F4-EVENTS.md` for the mapping
 * table. It is deliberately *not* Mika's types: the UI must not need to know which loop produced a run, and a fake
 * adapter has to be able to make a card without one.
 *
 * Every event carries [runId], because the card's whole point is that one run's events are one timeline: two runs in
 * the same conversation must never interleave their steps, and a late event from a finished run must be dropped
 * rather than appended to whatever is on screen now. [seq] is the run's own ordering, monotonically increasing; the
 * projection uses it to ignore an event that arrives out of order after a reconnect.
 */
sealed interface RunUiEvent {
    val runId: String
    val seq: Long
    val atMs: Long

    /**
     * The run started, with the plan it will follow.
     *
     * [plan] is the *resolved* goal's steps, which is why the card leads with them: the device defect in JD01 was a
     * run whose steps had been dropped before the loop saw them, and the card is where that is visible.
     */
    data class Started(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val title: String,
        val app: String,
        val plan: List<String>,
        /** Which conversation row this run belongs to, so a card is only drawn on its own task. */
        val taskRowId: Long,
    ) : RunUiEvent

    /**
     * One step of the plan advanced.
     *
     * [index] is the plan step, not a tool call: the plan and the tool calls are two lists the card shows stacked,
     * and conflating them is what makes a step look done when a tool merely ran.
     */
    data class Step(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val index: Int,
        val state: StepUiState,
    ) : RunUiEvent

    /** The model's reasoning, streamed. [text] is the whole thought so far, not a delta, so a dropped piece self-heals. */
    data class Thought(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val text: String,
        val done: Boolean = false,
    ) : RunUiEvent

    /**
     * One tool call and its outcome.
     *
     * [callId] is the provider's id, which is what pairs a result with its call — an error must be shown on the call
     * that caused it, never as a free-floating line above the task. [outcome] is the three-way answer the plan asks
     * for: the action really happened, it still needs checking, or it was refused.
     */
    data class ToolCall(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val callId: String,
        val name: String,
        val summary: String,
        val outcome: ToolOutcome,
    ) : RunUiEvent

    /**
     * The model asked the owner something.
     *
     * [requestId] binds the answer: a choice or typed reply carries it back, and an answer for a different request
     * (or for one that has since expired) must do nothing. [options] is the model's own list (2–8), shown as pills
     * directly under the question bubble; an empty list is a free-text question.
     *
     * [askerRowId] is the assistant row the question will appear as, so the UI can attach the pills to the bubble
     * instead of drawing a second copy of the words. [modelWords] is what that row must equal — the guard against
     * attaching pills to a different message that happens to be nearby.
     */
    data class Question(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val requestId: Int,
        val prompt: String,
        val options: List<String>,
        val askerRowId: Long,
        val modelWords: String,
        /** Null means the question waits until answered. */
        val expiresAtMs: Long? = null,
    ) : RunUiEvent

    /**
     * The run needs a decision before it continues (an approval), which is a different thing from a question.
     *
     * [requestId] binds the decision the same way. [expiresAtMs] is what the countdown shows; an expired card must
     * refuse the tap rather than send it late.
     */
    data class Approval(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val requestId: Int,
        val action: String,
        val app: String,
        val target: String?,
        val effect: String?,
        val expiresAtMs: Long? = null,
    ) : RunUiEvent

    /** The run is held by something outside anyone's control (a lock, a missing pairing): [why] says which. */
    data class Held(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val why: String,
        val resumable: Boolean,
    ) : RunUiEvent

    /** The run is over. [answer] is the model's own words for a done run; [reason] is why for the others. */
    data class Ended(
        override val runId: String,
        override val seq: Long,
        override val atMs: Long,
        val result: RunResult,
        val reason: String? = null,
        val answer: String? = null,
    ) : RunUiEvent
}

enum class StepUiState { Pending, Current, Done, Failed }

/** The three-way answer a tool call deserves, from the plan's wording. */
enum class ToolOutcome {
    /** The action happened and was observed to happen. */
    Committed,

    /** Sent, but the app has not confirmed it: must not be shown as done. */
    Uncertain,

    /** Refused before anything was sent: zero input. */
    Refused,

    RefreshScreen,
    TargetMissing,
    Failed,

    /** Still running. */
    Running,
}

enum class RunResult { Done, Failed, Stopped }

/** One task card as the projection sees it: the plan, the thoughts, the tool calls and the phase. */
data class TaskRunCard(
    val runId: String,
    val taskRowId: Long,
    val title: String,
    val app: String,
    val plan: List<String>,
    val stepStates: List<StepUiState>,
    val thoughts: List<RunThought>,
    val tools: List<RunTool>,
    val phase: TaskRunPhase,
    val approval: RunApproval? = null,
    val question: RunQuestion? = null,
    val held: RunHeld? = null,
    val result: RunResult? = null,
    val reason: String? = null,
    val answer: String? = null,
    val endedAtMs: Long? = null,
    val startedAtMs: Long,
    /** The newest event sequence folded in; a later event must be greater. */
    val seq: Long,
) {
    /** Whether the card is still moving, which is what the ticking clock and the animations key on. */
    val active: Boolean get() = phase == TaskRunPhase.Working || phase == TaskRunPhase.Question
}

/** [endMs]: when the producer closed the thought (its turn's reply), so its length is known; null for an open one. */
data class RunThought(val atMs: Long, val text: String, val done: Boolean, val endMs: Long? = null)

data class RunTool(
    val callId: String,
    val name: String,
    val summary: String,
    val outcome: ToolOutcome,
    val atMs: Long,
)

data class RunApproval(
    val requestId: Int,
    val action: String,
    val app: String,
    val target: String?,
    val effect: String?,
    val expiresAtMs: Long?,
    val atMs: Long,
)

data class RunQuestion(
    val requestId: Int,
    val prompt: String,
    val options: List<String>,
    val askerRowId: Long,
    val modelWords: String,
    val expiresAtMs: Long?,
    val atMs: Long,
)

data class RunHeld(val why: String, val resumable: Boolean, val atMs: Long)

/**
 * Mika's card states, which is the vocabulary the plan asks for: `working`, `question`, `takeover`, `held`, `result`.
 * `question` and `takeover` are separate because they want different cards — a question is answered in words, a
 * takeover is a human using the phone — and one state for both is how the app ends up offering a text box for a
 * captcha.
 */
enum class TaskRunPhase { Working, Question, Takeover, Held, Result }

/**
 * F4: the pure fold from [RunUiEvent] to [TaskRunCard]. No Compose, no clock, no coroutines, so the card's rules can be
 * asserted directly and F5 has exactly one thing to feed.
 *
 * Rules this exists to guarantee, each of which was a defect somewhere upstream:
 *
 *  - **One timeline per run.** Events from another run are ignored (the conversation may show several tasks), and an
 *    event whose [RunUiEvent.seq] is not newer than what the card already folded is dropped, so a reconnect cannot
 *    rewind a step or duplicate a tool call.
 *  - **The plan is first and stays.** It is set once by [RunUiEvent.Started] and never rebuilt from steps, so a card
 *    cannot end up showing "step 3" with no plan above it.
 *  - **A tool result lands on its call.** Results are keyed by `callId`; an outcome for an unknown call is dropped
 *    rather than appended, which is what keeps a refusal from floating free above the task.
 *  - **Phase is derived, never set from prose.** A question is a question because the event said so, not because the
 *    model's text contains a "?".
 */
object RunUi {

    /** Folds [event] into [current], or starts a card from [RunUiEvent.Started]. */
    fun fold(current: TaskRunCard?, event: RunUiEvent): TaskRunCard? = when (event) {
        is RunUiEvent.Started -> {
            // A later Started for the same run (a re-attach) keeps what was already shown: the plan is the same and
            // the steps came after it.
            if (current != null && current.runId == event.runId) current.copy(seq = event.seq, startedAtMs = event.atMs)
            else TaskRunCard(
                runId = event.runId,
                taskRowId = event.taskRowId,
                title = event.title,
                app = event.app,
                plan = event.plan,
                stepStates = event.plan.map { StepUiState.Pending },
                thoughts = emptyList(),
                tools = emptyList(),
                phase = TaskRunPhase.Working,
                startedAtMs = event.atMs,
                seq = event.seq,
            )
        }
        else -> current?.takeIf { it.runId == event.runId && event.seq > it.seq }?.let { foldInto(it, event) }
    }

    private fun foldInto(card: TaskRunCard, event: RunUiEvent): TaskRunCard = when (event) {
        is RunUiEvent.Started -> card.copy(seq = event.seq)
        is RunUiEvent.Step -> card.copy(
            stepStates = card.stepStates.toMutableList().also { states ->
                // An index outside the plan is a producer bug; dropping it beats inventing a step the plan never had.
                if (event.index in states.indices) states[event.index] = event.state
            },
            seq = event.seq,
        )
        is RunUiEvent.Thought -> {
            // The producer sends the whole thought so far; the list holds one open thought at a time, appended to
            // when a new one starts. A done thought stays readable after the run moves on.
            val open = card.thoughts.lastOrNull()?.takeIf { !it.done }
            val end = event.atMs.takeIf { event.done }
            val thoughts = if (open == null) card.thoughts + RunThought(event.atMs, event.text, event.done, end)
            else card.thoughts.dropLast(1) + RunThought(open.atMs, event.text, event.done, end)
            card.copy(thoughts = thoughts, seq = event.seq)
        }
        is RunUiEvent.ToolCall -> {
            val existing = card.tools.indexOfFirst { it.callId == event.callId }
            val entry = RunTool(event.callId, event.name, event.summary, event.outcome, event.atMs)
            when {
                existing >= 0 -> card.copy(
                    tools = card.tools.toMutableList().also { it[existing] = entry },
                    seq = event.seq,
                )
                // Only a *running* call opens a slot. An outcome for a call this card never saw announced is a
                // producer bug (a replayed event from an earlier run, or a result whose call was dropped); appending
                // it would show a refusal that belongs to nothing, which is exactly the free-floating line above the
                // task the plan forbids.
                event.outcome == ToolOutcome.Running -> card.copy(tools = card.tools + entry, seq = event.seq)
                else -> card
            }
        }
        is RunUiEvent.Question -> card.copy(
            phase = TaskRunPhase.Question,
            question = RunQuestion(
                event.requestId, event.prompt, event.options, event.askerRowId, event.modelWords,
                event.expiresAtMs, event.atMs,
            ),
            approval = null,
            seq = event.seq,
        )
        is RunUiEvent.Approval -> card.copy(
            // An approval is a *takeover* in Mika's vocabulary: a person must act, and the card says so instead of
            // showing a running clock.
            phase = TaskRunPhase.Takeover,
            approval = RunApproval(
                event.requestId, event.action, event.app, event.target, event.effect, event.expiresAtMs, event.atMs,
            ),
            question = null,
            seq = event.seq,
        )
        is RunUiEvent.Held -> card.copy(
            phase = TaskRunPhase.Held,
            held = RunHeld(event.why, event.resumable, event.atMs),
            seq = event.seq,
        )
        is RunUiEvent.Ended -> card.copy(
            phase = TaskRunPhase.Result,
            result = event.result,
            reason = event.reason,
            answer = event.answer,
            endedAtMs = event.atMs,
            // A finished run cannot still be waiting for anyone.
            approval = null,
            question = null,
            held = null,
            seq = event.seq,
        )
    }

    /** Whether [requestId] is still the answerable question on [card] at [nowMs]. An expired or replaced one is not. */
    fun answerable(card: TaskRunCard?, requestId: Int, nowMs: Long): Boolean {
        val q = card?.question ?: return false
        if (q.requestId != requestId) return false
        if (card.phase != TaskRunPhase.Question) return false
        return q.expiresAtMs == null || nowMs < q.expiresAtMs
    }

    /** Whether [requestId] is still the decidable approval on [card] at [nowMs]. */
    fun decidable(card: TaskRunCard?, requestId: Int, nowMs: Long): Boolean {
        val a = card?.approval ?: return false
        if (a.requestId != requestId) return false
        if (card.phase != TaskRunPhase.Takeover) return false
        return a.expiresAtMs == null || nowMs < a.expiresAtMs
    }
}

/** What the card asks the run to do. Every command names the request it answers, so a stale tap cannot act. */
sealed interface TaskRunCommand {
    /** Answer the question [key]: the owner typed [text], or picked one of the model's options verbatim. */
    data class Answer(val key: RunRequestKey, val text: String) : TaskRunCommand

    /** Decide the approval [key] one way. [allow] false is a refusal, which must reach the run as one. */
    data class Decide(val key: RunRequestKey, val allow: Boolean) : TaskRunCommand

    /** Cancel the run, from either card. */
    data class Cancel(val runId: String) : TaskRunCommand
}

/** Which request of which run a command is for. Both halves matter: request ids restart per run. */
data class RunRequestKey(val runId: String, val requestId: Int)

/**
 * F4: the run projections on screen, and the one place a card's command is accepted or refused.
 *
 * The rules that live here rather than in the composables:
 *
 *  - **A command is accepted once.** Answering a question twice (a tap and a fast double-tap, or the pill and the
 *    field) must not send twice, so the request is retired the moment it is accepted.
 *  - **Expired and replaced requests do nothing.** [RunUi.answerable] decides against the injected
 *    [clock]; a late tap after the deadline returns false and the UI shows "this question is closed" instead of
 *    silently doing nothing.
 *  - **A command for a run that is not the current one is refused.** Two runs in one conversation must not consume
 *    each other's answers.
 *
 * It holds the cards for the whole conversation, keyed by task row, because that is what the list draws; [state] is
 * what the UI collects. Feeds are F5's job; this class needs only [publish].
 */
class TaskRunLedger(
    /** Wall clock, injected so an expiry test does not wait. */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Where an accepted command goes; F5 turns it into the run's own answer call. */
    private val dispatch: (TaskRunCommand) -> Boolean = { false },
) {
    private val cards = LinkedHashMap<Long, TaskRunCard>()
    private val answered = HashSet<RunRequestKey>()
    private val _state = kotlinx.coroutines.flow.MutableStateFlow<Map<Long, TaskRunCard>>(emptyMap())

    /** The cards the conversation draws, as a flow, so a composable can collect them. */
    val state: kotlinx.coroutines.flow.StateFlow<Map<Long, TaskRunCard>> = _state

    /** The clock this ledger judges expiry against, for a card that has to draw a countdown. */
    fun clockMs(): Long = clock()

    /** The cards the conversation draws, newest event last. */
    fun cards(): Map<Long, TaskRunCard> = LinkedHashMap(cards)

    /** The card for one task row, or null when the row has no projected run. */
    fun card(taskRowId: Long): TaskRunCard? = cards[taskRowId]

    /** Folds one producer event; returns the card it now belongs to, or null when the event was dropped. */
    fun publish(event: RunUiEvent): TaskRunCard? {
        val row = when (event) {
            is RunUiEvent.Started -> event.taskRowId
            else -> cards.entries.firstOrNull { it.value.runId == event.runId }?.key ?: return null
        }
        val next = RunUi.fold(cards[row], event) ?: return null
        cards[row] = next
        _state.value = LinkedHashMap(cards)
        return next
    }

    /**
     * Accepts a card command, or refuses it. [now] defaults to the injected clock so a caller inside a composition
     * can pass a snapshot it already read.
     */
    fun respond(command: TaskRunCommand, now: Long = clock()): Boolean {
        when (command) {
            is TaskRunCommand.Answer -> {
                val card = cards.entries.firstOrNull { it.value.runId == command.key.runId }?.value ?: return false
                if (!RunUi.answerable(card, command.key.requestId, now)) return false
                if (!answered.add(command.key)) return false
                if (!dispatch(command)) {
                    // Nothing was sent, so the question is still answerable: a failed hand-off must not burn it.
                    answered.remove(command.key)
                    return false
                }
                return true
            }
            is TaskRunCommand.Decide -> {
                val card = cards.entries.firstOrNull { it.value.runId == command.key.runId }?.value ?: return false
                if (!RunUi.decidable(card, command.key.requestId, now)) return false
                if (!answered.add(command.key)) return false
                if (!dispatch(command)) {
                    answered.remove(command.key)
                    return false
                }
                return true
            }
            is TaskRunCommand.Cancel -> return dispatch(command)
        }
    }

    /** Drops a run's card, e.g. when its row is gone from the conversation. */
    fun forget(runId: String) {
        cards.entries.removeAll { it.value.runId == runId }
        answered.removeAll { it.runId == runId }
        _state.value = LinkedHashMap(cards)
    }
}
