package dev.pocketagent.appui.proto

import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Scripted stand-in for the engine, for the gallery and screenshots (`--ez fake true`). Same state path as EngineSession. */
data class Script(
    val ask: String, val plan: String, val title: String, val steps: List<String>, val app: String, val pkg: String,
    val to: String, val body: String, val done: String, val denied: String, val handoff: String,
    /** What the scripted model "thinks" before answering; the gallery shows a real thought row. */
    val reasoning: String = "",
    /** A step the agent adds on its own mid-task (an ad in the way); empty means none. */
    val detour: String = "",
) {
    companion object {
        val zh = Script("用微信告诉妈妈我今晚晚点回家", "好的，我打开微信，把这条消息发给「妈妈」。", "给妈妈发微信",
            listOf("打开微信", "找到「妈妈」", "输入消息", "发送"), "微信", "com.tencent.mm", "妈妈", "我今晚晚点回家，不用等我吃饭～", "已经发给妈妈了。", "好，这条消息没有发出去。", "这一步要你自己来：我没法确定消息有没有发出去，去微信看一眼吧。",
            reasoning = "用户想用微信告诉妈妈今晚晚点回家。我先打开微信，找到和妈妈的聊天，把这句话输入进去再发送。发送前需要用户确认。", detour = "关掉弹出的广告")
        val en = Script("Tell Mom on WeChat I'll be home late tonight", "Sure. I'll open WeChat and send this to “Mom”.", "Message Mom on WeChat",
            listOf("Open WeChat", "Find “Mom”", "Type the message", "Send"), "WeChat", "com.tencent.mm", "Mom", "I'll be home late tonight, don't wait for me for dinner~", "Sent to Mom.", "OK, that message was not sent.", "This one's yours: I can't tell whether it went out, so take a look in WeChat.",
            reasoning = "The user wants to tell Mom on WeChat that they will be home late. I will open WeChat, find the chat with Mom, type the sentence and send it. Sending needs the owner's approval.", detour = "Close a pop-up ad")
        fun forLanguage(lang: String) = if (lang.startsWith("zh")) zh else en
    }
}

class FakeSession(
    private val sc: Script = Script.zh, private val clock: () -> Long = System::currentTimeMillis,
    /** Runs a step later (the app passes the main looper); null keeps the reasoning for the end, as in JVM tests. */
    private val later: ((delayMs: Long, step: () -> Unit) -> Unit)? = null,
    /** Draw gallery pictures for the live window (needs Android graphics; JVM tests leave it off). */
    private val frames: Boolean = false,
) : AgentSession {
    private val mutable = MutableStateFlow(AgentUiState())
    override val state: StateFlow<AgentUiState> = mutable.asStateFlow()
    private val live = MutableStateFlow<dev.pocketagent.agent.LiveFrame?>(null)
    override val liveFrame: StateFlow<dev.pocketagent.agent.LiveFrame?> = live.asStateFlow()
    private var frameSeq = 0L
    private val video = if (frames) FakeStream() else null
    private val streaming = MutableStateFlow<dev.pocketagent.agent.LiveStream?>(null)
    override val liveStream: StateFlow<dev.pocketagent.agent.LiveStream?> = streaming.asStateFlow()
    /** Whether the scripted ad has shown up, which inserts the detour step (tt 2026-11-18: steps are dynamic). */
    private var detour = false

    private fun frame(step: Int): dev.pocketagent.agent.LiveFrame? {
        if (!frames) return null
        val (image, tap) = FakeFrames.at(step, sc)
        video?.picture = image
        streaming.value = video
        return dev.pocketagent.agent.LiveFrame(image, ++frameSeq, displayId = 7, tap = tap).also { live.value = it }
    }

    private fun planned(): List<Pair<String, dev.pocketagent.agent.StepKind>> {
        val base = sc.steps.map { it to dev.pocketagent.agent.StepKind.Normal }
        return if (detour && sc.detour.isNotEmpty()) base.take(2) + (sc.detour to dev.pocketagent.agent.StepKind.Inserted) + base.drop(2) else base
    }
    private var seq = 0L
    private var stage = 0
    private var startedAt = 0L

    private fun add(vararg rows: Row) = mutable.update { it.copy(rows = it.rows + rows) }

    /** A line from the assistant on its own, e.g. its first question on first launch. */
    override fun say(text: String) = add(Row.Assistant(++seq, text))
    /** The owner's reply answered at once, without starting a task. */
    override fun answer(text: String, reply: String) = add(Row.User(++seq, text), Row.Assistant(++seq, reply))
    override fun send(text: String) {
        add(Row.User(++seq, text))
        // THINK: the gallery gets a real thought row, written in the script's language, so
        // `--ez fake true` shows exactly what a reasoning model produces (empty when the script has none).
        thoughtId = ++seq
        add(Row.Thought(thoughtId, "", clock()))
        stage = 1
        mutable.update { it.copy(thinking = true, mood = Mood.Thinking) }
        streamReasoning(thoughtId)
    }

    /** Like a reasoning model: the script's reasoning arrives a few characters at a time while the row is live. */
    private fun streamReasoning(id: Long) {
        val text = sc.reasoning.ifEmpty { return }
        val post = later ?: return
        fun tick(n: Int) {
            if (thoughtId != id || stage != 1) return
            mutable.update { ui -> ui.copy(rows = ui.rows.map { if (it is Row.Thought && it.id == id && it.endedAt == null) it.copy(text = text.take(n)) else it }) }
            if (n < text.length) post(60) { tick((n + 3).coerceAtMost(text.length)) }
        }
        post(400) { tick(3.coerceAtMost(text.length)) }
    }

    private var thoughtId = 0L

    /**
     * Ends the live thought row (once) and forgets its id.
     *
     * [text] is what the row says when this call ends it; `null` keeps what is already shown — Stop must not
     * reveal reasoning the gallery had not displayed yet, exactly as the real session keeps what arrived.
     * Only a *live* row is finalized: row ids are local to a conversation and are handed out again after a
     * reset, so an id left over from an ended send would otherwise rewrite an unrelated historical row.
     */
    private fun finishThought(text: String? = sc.reasoning) {
        val id = thoughtId
        thoughtId = 0L
        if (id == 0L) return
        val endedAt = clock()
        mutable.update { ui ->
            ui.copy(rows = ui.rows.map {
                if (it is Row.Thought && it.id == id && it.endedAt == null) {
                    it.copy(text = text ?: it.text, endedAt = endedAt)
                } else {
                    it
                }
            })
        }
    }

    /** Advance the scripted flow by one visible state (gallery button / screenshots). */
    fun next() {
        when (stage) {
            0 -> send(sc.ask)
            1 -> { finishThought(); add(Row.Assistant(++seq, sc.plan)); startedAt = clock(); task(0, TaskState.Running); frame(0); mutable.update { it.copy(thinking = false, mood = Mood.Working) }; stage = 2 }
            2 -> { task(1, TaskState.Running); frame(1); stage = 3 }
            // An ad gets in the way: the card grows a detour step of its own.
            3 -> { detour = sc.detour.isNotEmpty(); task(2, TaskState.Running); frame(2); stage = 4 }
            4 -> { task(planned().size - 2, TaskState.Running); frame(3); stage = 5 }
            5 -> { val at = planned().size - 1; task(at, TaskState.NeedsYou, waitingAt = at); val shot = frame(4); mutable.update { it.copy(waiting = Waiting.Approve(sc.app, sc.to, sc.body, frame = shot), mood = Mood.Waiting) }; stage = 6 }
            6 -> allow()
            else -> reset()
        }
    }

    override fun allow() {
        if (state.value.waiting !is Waiting.Approve) return
        task(planned().size, TaskState.Done); frame(5); add(Row.Assistant(++seq, sc.done)); mutable.update { it.copy(waiting = null, mood = Mood.Done) }; stage = 7
    }
    override fun deny() { task(planned().size - 1, TaskState.Stopped); add(Row.Assistant(++seq, sc.denied)); mutable.update { it.copy(waiting = null, mood = Mood.Ready) }; stage = 7 }
    override fun stop() {
        // Nothing revealed that was not already on screen (the real session keeps what arrived, not the script).
        finishThought(text = null)
        (state.value.rows.lastOrNull { it is Row.Task } as? Row.Task)?.let { t -> task(t.steps.count { it.state == StepState.Done }, TaskState.Stopped) }
        mutable.update { it.copy(thinking = false, waiting = null, mood = Mood.Ready) }; stage = 7
    }
    override fun reset() {
        // The conversation is dropped wholesale: nothing to write back into it, only the handle to forget.
        finishThought(text = null)
        mutable.value = AgentUiState()
        live.value = null
        streaming.value = null
        detour = false
        stage = 0
    }
    override fun quoteLast(quote: dev.pocketagent.agent.Quote) {
        mutable.update { it.copy(rows = dev.pocketagent.agent.quoteLastUser(it.rows, quote)) }
    }


    override fun close() {}
    override fun dismissHandoff() { if (state.value.waiting == Waiting.Handoff) mutable.update { it.copy(waiting = null, mood = Mood.Ready) } }
    /** Gallery: the engine hands the task back at the current step. */
    fun handoff() {
        // `--es step 1 --ez handoff true` sends and hands over without a next(): the row would stay live.
        finishThought()
        val done = (state.value.rows.lastOrNull { it is Row.Task } as? Row.Task)?.steps?.count { it.state == StepState.Done } ?: 0
        task(done, TaskState.NeedsYou, waitingAt = done); add(Row.Assistant(++seq, sc.handoff))
        val now = clock()
        mutable.update { ui -> ui.copy(rows = ui.rows.map { if (it is Row.Task) it.copy(endedAt = now, upcoming = emptyList()) else it }) }
        mutable.update { it.copy(thinking = false, waiting = Waiting.Handoff, mood = Mood.Waiting) }; stage = 7
    }
    /** Puts back a conversation picked from the drawer (finished; nothing is running in it). */
    override fun restore(saved: List<Row>): Boolean {
        if (state.value.busy) return false
        // History: nothing is live and the text obeys the same cap, whatever carried the rows here (a chat
        // kept while its thought was still running comes straight from memory, never through the codec).
        // No `thoughtId` reset here: every way a thought can end (finish, stop, reset, handoff) already
        // clears it, and a second clear would hide a path that forgot to.
        val rows = dev.pocketagent.agent.ThoughtRows.normalizedForRestore(saved)
        mutable.value = AgentUiState(rows = rows)
        seq = rows.maxOfOrNull { it.id } ?: 0L
        live.value = null
        streaming.value = null
        stage = 7
        return true
    }

    private fun task(done: Int, state: TaskState, waitingAt: Int = -1) {
        val over = state == TaskState.Done || state == TaskState.Stopped || state == TaskState.Failed
        val all = planned()
        val shown = all.take(if (over) maxOf(done, 1) else done + 1).mapIndexed { i, (s, kind) ->
            Step(s, when { i < done -> StepState.Done; i == waitingAt -> StepState.Waiting; else -> StepState.Current }, kind)
        }
        val t = Row.Task(-1, sc.title, sc.app, sc.pkg, shown, if (over) emptyList() else all.drop(shown.size).map { it.first }, state, startedAt, if (over) clock() else null)
        mutable.update { ui ->
            val i = ui.rows.indexOfFirst { it is Row.Task }
            ui.copy(rows = if (i >= 0) ui.rows.toMutableList().also { it[i] = t.copy(id = ui.rows[i].id) } else ui.rows + t.copy(id = ++seq))
        }
    }
}
