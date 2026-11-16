package dev.pocketagent.appui.proto

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** UI model for the prototype. M1 replaces FakeSession with the real engine; the UI only reads these types. */
sealed interface Row {
    val id: Long
    data class User(override val id: Long, val text: String) : Row
    data class Assistant(override val id: Long, val text: String) : Row
    data class Task(override val id: Long, val title: String, val steps: List<Step>, val phase: TaskPhase) : Row
}
data class Step(val text: String, val done: Boolean)
enum class TaskPhase { Running, WaitingYou, Done, Failed, Stopped }

sealed interface Waiting {
    data class Approve(val app: String, val to: String, val body: String) : Waiting
    data object Handoff : Waiting
    data object Preparing : Waiting
}

enum class Mood { Idle, Thinking, Working, Waiting, Success, Fail }

/** Deterministic script so every visual state can be reached from the gallery button. */
/** Sample content per language so screenshots in each locale read naturally (content, not UI chrome). */
data class Script(val ask: String, val plan: String, val title: String, val steps: List<String>, val app: String, val to: String, val body: String, val done: String, val denied: String) {
    companion object {
        val zh = Script("给妈妈发微信说我今晚晚点回家", "好的，我来打开微信，给「妈妈」发这条消息。", "给妈妈发微信",
            listOf("打开微信", "找到「妈妈」", "输入消息", "发送"), "微信", "妈妈", "我今晚晚点回家，不用等我吃饭～", "已经发给妈妈啦。", "好的，这条消息没有发出去。")
        val en = Script("Tell Mom on WeChat I'll be home late tonight", "Sure — I'll open WeChat and send this to “Mom”.", "Message Mom on WeChat",
            listOf("Open WeChat", "Find “Mom”", "Type the message", "Send"), "WeChat", "Mom", "I'll be home late tonight, don't wait for me for dinner~", "Sent to Mom.", "OK, that message was not sent.")
        fun forLanguage(lang: String) = if (lang.startsWith("zh")) zh else en
    }
}

class FakeSession(private val sc: Script = Script.zh) {
    val rows = mutableStateListOf<Row>()
    var waiting by mutableStateOf<Waiting?>(null); private set
    var thinking by mutableStateOf(false); private set
    var mood by mutableStateOf(Mood.Idle); private set
    val started get() = rows.isNotEmpty()
    val busy get() = thinking || waiting != null || (rows.lastOrNull() as? Row.Task)?.phase == TaskPhase.Running
    private var seq = 0L
    private var stage = 0

    private val steps get() = sc.steps

    fun send(text: String) {
        rows.add(Row.User(++seq, text)); stage = 1; thinking = true; mood = Mood.Thinking
    }

    /** Advance the scripted flow by one visible state. */
    fun next() {
        when (stage) {
            0 -> send(sc.ask)
            1 -> { thinking = false; rows.add(Row.Assistant(++seq, sc.plan)); task(0, TaskPhase.Running); mood = Mood.Working; stage = 2 }
            2 -> { task(2, TaskPhase.Running); stage = 3 }
            3 -> { task(3, TaskPhase.WaitingYou); waiting = Waiting.Approve(sc.app, sc.to, sc.body); mood = Mood.Waiting; stage = 4 }
            4 -> { waiting = Waiting.Preparing; mood = Mood.Working; stage = 5 }
            5 -> { waiting = null; task(4, TaskPhase.Done); rows.add(Row.Assistant(++seq, sc.done)); mood = Mood.Success; stage = 6 }
            else -> reset()
        }
    }

    fun allow() { if (waiting is Waiting.Approve) { stage = 4; next() } }
    fun deny() { waiting = null; task(3, TaskPhase.Stopped); rows.add(Row.Assistant(++seq, sc.denied)); mood = Mood.Fail; stage = 6 }
    fun stop() { thinking = false; waiting = null; (rows.lastOrNull { it is Row.Task } as? Row.Task)?.let { task(it.steps.count { s -> s.done }, TaskPhase.Stopped) }; mood = Mood.Idle; stage = 6 }
    fun reset() { rows.clear(); waiting = null; thinking = false; mood = Mood.Idle; stage = 0 }

    private fun task(done: Int, phase: TaskPhase) {
        val t = Row.Task(-1, sc.title, steps.mapIndexed { i, s -> Step(s, i < done) }, phase)
        val i = rows.indexOfFirst { it is Row.Task }
        if (i >= 0) rows[i] = t.copy(id = rows[i].id) else rows.add(t.copy(id = ++seq))
    }
}
