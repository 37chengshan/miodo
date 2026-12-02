package dev.pocketagent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** In-memory session for previews/tests; no Android, no engine. */
class FakeAgentSession(
    /** The scripted plan; by default the demo one, written in the language [texts] speaks. */
    script: AgentPlan? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val texts: Texts = FixedTexts,
) : AgentSession {
    private val script: AgentPlan = script ?: DemoTexts.plan(texts)
    private val mutable = MutableStateFlow(AgentUiState())
    override val state: StateFlow<AgentUiState> = mutable.asStateFlow()
    private var seq = 0L
    private var stage = 0

    private fun add(row: Row) = mutable.update { it.copy(rows = it.rows + row) }
    private fun replaceTask(state: TaskState, steps: List<Step>, waiting: Waiting? = null, ended: Boolean = false) =
        mutable.update { ui ->
            val old = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
            if (old == null) ui else {
                val row = old.copy(
                    steps = steps, state = state,
                    upcoming = if (ended) emptyList() else script.steps.drop(steps.size),
                    endedAt = if (ended) clock() else null,
                )
                ui.copy(rows = ui.rows.map { if (it.id == old.id) row else it }, waiting = waiting, mood = when {
                    waiting != null -> Mood.Waiting
                    state == TaskState.Done -> Mood.Done
                    state == TaskState.Running -> Mood.Working
                    else -> Mood.Ready
                })
            }
        }

    override fun send(text: String) {
        add(Row.User(++seq, text))
        mutable.update { it.copy(thinking = true, mood = Mood.Thinking) }
        stage = 1
    }

    /** Test/preview equivalent of the old FakeSession.next(). */
    fun next() {
        when (stage) {
            0 -> send(texts.text(TextKey.DemoTitle))
            1 -> {
                mutable.update { it.copy(thinking = false, mood = Mood.Working) }
                add(Row.Assistant(++seq, texts.text(TextKey.DemoWorking)))
                add(Row.Task(++seq, script.title, script.app, script.pkg, listOf(Step(script.steps[0], StepState.Current)),
                    script.steps.drop(1), TaskState.Running, clock()))
                stage = 2
            }
            2 -> { replaceTask(TaskState.Running, listOf(Step(script.steps[0], StepState.Done), Step(script.steps[1], StepState.Done), Step(script.steps[2], StepState.Current))); stage = 3 }
            3 -> { replaceTask(TaskState.NeedsYou, script.steps.mapIndexed { i, s -> Step(s, if (i == 2) StepState.Waiting else StepState.Done) },
                Waiting.Approve(script.app, script.to, script.body)); stage = 4 }
            else -> allow()
        }
    }

    override fun allow() {
        if (waiting !is Waiting.Approve) return
        replaceTask(TaskState.Done, script.steps.map { Step(it, StepState.Done) }, null, ended = true)
        add(Row.Assistant(++seq, texts.text(TextKey.DemoApproved, script.to)))
        stage = 5
    }

    override fun deny() {
        replaceTask(TaskState.Stopped, script.steps.mapIndexed { i, s -> Step(s, if (i < 2) StepState.Done else StepState.Failed) }, null, ended = true)
        add(Row.Assistant(++seq, texts.text(TextKey.DemoDenied)))
        stage = 5
    }

    override fun stop() {
        mutable.update { it.copy(thinking = false, waiting = null, mood = Mood.Ready) }
        (state.value.rows.lastOrNull { it is Row.Task } as? Row.Task)?.let { t ->
            replaceTask(TaskState.Stopped, t.steps, null, ended = true)
        }
    }

    override fun restore(rows: List<Row>): Boolean {
        if (state.value.busy) return false
        // History: nothing is live and the text obeys the same cap, whatever carried the rows here.
        val restored = ThoughtRows.normalizedForRestore(rows)
        mutable.value = AgentUiState(rows = restored)
        seq = restored.maxOfOrNull { it.id } ?: 0L
        stage = 6
        return true
    }

    override fun reset() { mutable.value = AgentUiState(); seq = 0; stage = 0 }
    override fun dismissHandoff() { if (state.value.waiting == Waiting.Handoff) mutable.update { it.copy(waiting = null, mood = Mood.Ready) } }
    override fun quoteLast(quote: dev.pocketagent.agent.Quote) {
        mutable.update { it.copy(rows = quoteLastUser(it.rows, quote)) }
    }

    /**
     * C5 in the demo and previews: the same sentence a second time, by the same rules the real session uses.
     *
     * The script is not involved on purpose — a preview has no model, and answering again is exactly the script's
     * "you said this" plus a waiting turn, which is what the gallery shows.
     */
    override fun retryFrom(userRowId: Long): RetryFrom = when (val plan = RetryFromRules.plan(userRowId, state.value)) {
        is RetryFromPlan.Ask -> {
            // The rows keep everything: the retry is an ordinary send of the same words.
            send(plan.row.text)
            RetryFrom.Asked
        }
        is RetryFromPlan.Refused -> RetryFrom.Refused(plan.reason)
    }


    override fun close() = Unit

    // ---- the screen contract (ENGINE-1124 §1) ----
    private val screen = MutableStateFlow(ScreenStatus())
    private val degraded = MutableStateFlow<DegradeNotice?>(null)
    private val mutableStallState = MutableStateFlow<NetworkStallState?>(null)
    val steeredMessages = mutableListOf<String>()
    val resumedRunIds = mutableListOf<String>()

    override val screenStatus: kotlinx.coroutines.flow.StateFlow<ScreenStatus> = screen.asStateFlow()
    override val degrade: kotlinx.coroutines.flow.StateFlow<DegradeNotice?> = degraded.asStateFlow()
    override val stallState: StateFlow<NetworkStallState?> = mutableStallState.asStateFlow()

    override fun steer(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || !state.value.busy) return false
        steeredMessages += trimmed
        add(Row.User(++seq, trimmed))
        return true
    }

    override fun resumeRun(runId: String): Boolean {
        if (runId.isBlank() || state.value.busy) return false
        resumedRunIds += runId
        return true
    }

    override fun canResumeRun(runId: String): Boolean = runId.isNotBlank()

    /** Mirrors the production shape: a no ends the task, a yes records that it draws on the main screen. */
    override fun answerDegrade(allowMain: Boolean) {
        val notice = degraded.value ?: return
        degraded.value = null
        if (allowMain) {
            screen.value = screen.value.copy(actual = ScreenActual.Main)
        } else {
            replaceTask(TaskState.Stopped, emptyList(), null, ended = true)
        }
    }

    /** Drives the contract from a test or a preview: what the session would publish. */
    fun publishScreen(status: ScreenStatus) { screen.value = status }
    fun publishDegrade(notice: DegradeNotice?) { degraded.value = notice }
    fun publishStallState(stall: NetworkStallState?) { mutableStallState.value = stall }
}
