package dev.pocketagent.appui.proto

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** UI model for the prototype. M1 replaces FakeSession with the real engine; the UI only reads these types. */
sealed interface Row {
    val id: Long
    data class User(override val id: Long, val text: String, val at: Long = System.currentTimeMillis(), val pics: List<androidx.compose.ui.graphics.ImageBitmap> = emptyList()) : Row
    data class Assistant(override val id: Long, val text: String) : Row
    data class Task(override val id: Long, val title: String, val app: String, val pkg: String, val steps: List<Step>, val upcoming: List<String>, val state: TaskState, val startedAt: Long, val endedAt: Long? = null) : Row
}
enum class StepState { Done, Current, Waiting, Failed }
data class Step(val text: String, val state: StepState)
/** Ported from iOS TaskCardState: blue while it has the phone, amber while it waits for you, a result row once over. */
enum class TaskState { Running, NeedsYou, YourTurn, Done, Failed, Stopped }

sealed interface Waiting {
    data class Approve(val app: String, val to: String, val body: String) : Waiting
    data object Handoff : Waiting
}

enum class Mood { Ready, Thinking, Working, Waiting, Done, Tripped }

data class Script(val ask: String, val plan: String, val title: String, val steps: List<String>, val app: String, val pkg: String, val to: String, val body: String, val done: String, val denied: String) {
    companion object {
        val zh = Script("用微信告诉妈妈我今晚晚点回家", "好的，我打开微信，把这条消息发给「妈妈」。", "给妈妈发微信",
            listOf("打开微信", "找到「妈妈」", "输入消息", "发送"), "微信", "com.tencent.mm", "妈妈", "我今晚晚点回家，不用等我吃饭～", "已经发给妈妈了。", "好，这条消息没有发出去。")
        val en = Script("Tell Mom on WeChat I'll be home late tonight", "Sure. I'll open WeChat and send this to “Mom”.", "Message Mom on WeChat",
            listOf("Open WeChat", "Find “Mom”", "Type the message", "Send"), "WeChat", "com.tencent.mm", "Mom", "I'll be home late tonight, don't wait for me for dinner~", "Sent to Mom.", "OK, that message was not sent.")
        fun forLanguage(lang: String) = if (lang.startsWith("zh")) zh else en
    }
}

class FakeSession(private val sc: Script = Script.zh, private val clock: () -> Long = System::currentTimeMillis) {
    val rows = mutableStateListOf<Row>()
    var waiting by mutableStateOf<Waiting?>(null); private set
    var thinking by mutableStateOf(false); private set
    var mood by mutableStateOf(Mood.Ready); private set
    val started get() = rows.isNotEmpty()
    val busy get() = thinking || waiting != null || (rows.lastOrNull { it is Row.Task } as? Row.Task)?.state.let { it == TaskState.Running || it == TaskState.NeedsYou || it == TaskState.YourTurn }
    private var seq = 0L
    private var stage = 0
    private var startedAt = 0L

    /** A line from the assistant on its own, e.g. its first question on first launch. */
    fun say(text: String) { rows.add(Row.Assistant(++seq, text)) }
    /** The owner's reply answered at once, without starting a task. */
    fun answer(text: String, reply: String) { rows.add(Row.User(++seq, text)); rows.add(Row.Assistant(++seq, reply)) }
    fun send(text: String, pics: List<androidx.compose.ui.graphics.ImageBitmap> = emptyList()) { rows.add(Row.User(++seq, text, pics = pics)); stage = 1; thinking = true; mood = Mood.Thinking }

    /** Advance the scripted flow by one visible state (gallery button / screenshots). */
    fun next() {
        when (stage) {
            0 -> send(sc.ask)
            1 -> { thinking = false; rows.add(Row.Assistant(++seq, sc.plan)); startedAt = clock(); task(0, TaskState.Running); mood = Mood.Working; stage = 2 }
            2 -> { task(1, TaskState.Running); stage = 3 }
            3 -> { task(2, TaskState.Running); stage = 4 }
            4 -> { task(3, TaskState.NeedsYou, waitingAt = 3); waiting = Waiting.Approve(sc.app, sc.to, sc.body); mood = Mood.Waiting; stage = 5 }
            5 -> allow()
            else -> reset()
        }
    }

    fun allow() { if (waiting !is Waiting.Approve) return; waiting = null; task(4, TaskState.Done); rows.add(Row.Assistant(++seq, sc.done)); mood = Mood.Done; stage = 6 }
    fun deny() { waiting = null; task(3, TaskState.Stopped); rows.add(Row.Assistant(++seq, sc.denied)); mood = Mood.Ready; stage = 6 }
    fun stop() { thinking = false; waiting = null; (rows.lastOrNull { it is Row.Task } as? Row.Task)?.let { t -> task(t.steps.count { it.state == StepState.Done }, TaskState.Stopped) }; mood = Mood.Ready; stage = 6 }
    fun reset() { rows.clear(); waiting = null; thinking = false; mood = Mood.Ready; stage = 0 }
    /** Puts back a conversation picked from the drawer (finished; nothing is running in it). */
    fun restore(saved: List<Row>) { reset(); rows.addAll(saved); seq = saved.maxOfOrNull { it.id } ?: 0L; stage = 6 }

    private fun task(done: Int, state: TaskState, waitingAt: Int = -1) {
        val over = state == TaskState.Done || state == TaskState.Stopped || state == TaskState.Failed
        val shown = sc.steps.take(if (over) maxOf(done, 1) else done + 1).mapIndexed { i, s ->
            Step(s, when { i < done -> StepState.Done; i == waitingAt -> StepState.Waiting; else -> StepState.Current })
        }
        val t = Row.Task(-1, sc.title, sc.app, sc.pkg, shown, if (over) emptyList() else sc.steps.drop(shown.size), state, startedAt, if (over) clock() else null)
        val i = rows.indexOfFirst { it is Row.Task }
        if (i >= 0) rows[i] = t.copy(id = rows[i].id) else rows.add(t.copy(id = ++seq))
    }
}
