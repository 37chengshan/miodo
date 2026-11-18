package dev.pocketagent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** In-memory session for previews/tests; no Android, no engine. */
class FakeAgentSession(
    private val script: AgentPlan = AgentPlan(
        "给测试收件人发消息", "M0 Inbox", "dev.pocketagent.m0target", "测试收件人",
        "你好，这是一条测试消息", listOf("打开 M0 Inbox", "填写正文", "发送"),
    ),
    private val clock: () -> Long = System::currentTimeMillis,
) : AgentSession {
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

    override fun say(text: String) = add(Row.Assistant(++seq, text))
    override fun answer(text: String, reply: String) { add(Row.User(++seq, text)); add(Row.Assistant(++seq, reply)) }

    override fun send(text: String) {
        add(Row.User(++seq, text))
        mutable.update { it.copy(thinking = true, mood = Mood.Thinking) }
        stage = 1
    }

    /** Test/preview equivalent of the old FakeSession.next(). */
    fun next() {
        when (stage) {
            0 -> send("给测试收件人发消息")
            1 -> {
                mutable.update { it.copy(thinking = false, mood = Mood.Working) }
                add(Row.Assistant(++seq, "好的，我来发这条消息。"))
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
        add(Row.Assistant(++seq, "已经发给${script.to}了。"))
        stage = 5
    }

    override fun deny() {
        replaceTask(TaskState.Stopped, script.steps.mapIndexed { i, s -> Step(s, if (i < 2) StepState.Done else StepState.Failed) }, null, ended = true)
        add(Row.Assistant(++seq, "好，这条消息没有发出去。"))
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
        mutable.value = AgentUiState(rows = rows)
        seq = rows.maxOfOrNull { it.id } ?: 0L
        stage = 6
        return true
    }

    override fun reset() { mutable.value = AgentUiState(); seq = 0; stage = 0 }
    override fun dismissHandoff() { if (state.value.waiting == Waiting.Handoff) mutable.update { it.copy(waiting = null, mood = Mood.Ready) } }
    override fun quoteLast(quote: dev.pocketagent.agent.Quote) {
        mutable.update { it.copy(rows = quoteLastUser(it.rows, quote)) }
    }

    override fun react(id: Long, emoji: String?) { mutable.update { it.copy(rows = reactOn(it.rows, id, emoji)) } }

    override fun close() = Unit
}
