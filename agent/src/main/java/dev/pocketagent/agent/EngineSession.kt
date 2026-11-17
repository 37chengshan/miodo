package dev.pocketagent.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/**
 * Real session: plans with [planner], starts the existing M0-C task through its
 * command surface, and mirrors journal/approval events into UI rows. M0-C keeps
 * the approval authority and the actual input dispatch.
 */
class EngineSession(
    private val context: Context,
    private val planner: Planner = LlmPlanner(context),
    private val clock: () -> Long = System::currentTimeMillis,
) : AgentSession {
    private val mutable = MutableStateFlow(AgentUiState())
    override val state: StateFlow<AgentUiState> = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var plannerJob: Job? = null
    private var seq = 0L
    private var plan: AgentPlan? = null
    private var activeRunId: String? = null
    private var accepted = false
    private var receiptJob: Job? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != ACTION_AGENT_EVENT) return
            val event = intent.getStringExtra("event") ?: return
            val payload = runCatching { JSONObject(intent.getStringExtra("payload") ?: "{}") }.getOrNull() ?: return
            onEngineEvent(event, payload)
        }
    }

    init {
        context.registerReceiver(receiver, IntentFilter(ACTION_AGENT_EVENT), Context.RECEIVER_EXPORTED)
    }

    private fun command(extras: Map<String, String?>) {
        val intent = Intent("dev.pocketagent.m0c.CMD").apply {
            setClassName("dev.pocketagent.m0c", "dev.pocketagent.m0c.CommandReceiver")
            putExtra("agentPackage", context.packageName)
            extras.forEach { (k, v) -> if (v != null) putExtra(k, v) }
        }
        context.sendBroadcast(intent)
    }

    override fun say(text: String) {
        mutable.update { it.copy(rows = it.rows + Row.Assistant(++seq, text)) }
    }

    override fun answer(text: String, reply: String) {
        mutable.update { it.copy(rows = it.rows + Row.User(++seq, text) + Row.Assistant(++seq, reply)) }
    }

    override fun send(text: String) {
        if (text.isBlank()) return
        if (busy) {
            say("我还在处理上一条任务，先等它完成或点停止。")
            return
        }
        mutable.update {
            it.copy(rows = it.rows + Row.User(++seq, text), thinking = true, mood = Mood.Thinking, waiting = null)
        }
        plannerJob?.cancel()
        plannerJob = scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { planner.plan(text, PlanContext()) } }
            result.onSuccess { p ->
                if (p.pkg != "dev.pocketagent.m0target") {
                    mutable.update {
                        it.copy(thinking = false, mood = Mood.Tripped,
                            rows = it.rows + Row.Assistant(++seq, "M1 只支持目标应用 M0 Inbox，计划目标是 ${p.pkg}。"))
                    }
                    return@onSuccess
                }
                plan = p
                mutable.update { ui ->
                    ui.copy(
                        thinking = false, mood = Mood.Working,
                        rows = ui.rows + Row.Assistant(++seq, "好的，我打开${p.app}，把这条消息发给「${p.to}」。") +
                            Row.Task(++seq, p.title, p.app, p.pkg,
                                p.steps.mapIndexed { i, s -> Step(s, if (i == 0) StepState.Current else StepState.Current) },
                                p.steps.drop(1), TaskState.Running, clock()),
                    )
                }
                startEngine(text, p)
            }.onFailure { t ->
                if (t is kotlinx.coroutines.CancellationException) throw t
                mutable.update {
                    it.copy(
                        thinking = false, mood = Mood.Tripped,
                        rows = it.rows + Row.Assistant(++seq, "我现在没法规划这个任务：${t.message ?: "未知错误"}"),
                    )
                }
            }
        }
    }

    private fun startEngine(userText: String, p: AgentPlan) {
        val runId = "m1-${UUID.randomUUID().toString().take(8)}"
        activeRunId = runId
        accepted = false
        receiptJob?.cancel()
        command(
            mapOf(
                "cmd" to "start",
                "scenario" to "M1-send",
                "nonce" to runId,
                "runId" to runId,
                "body" to p.body,
            ),
        )
        receiptJob = scope.launch {
            kotlinx.coroutines.delay(6_000)
            if (!accepted && activeRunId == runId) {
                updateTask(TaskState.Failed, ended = true)
                mutable.update {
                    it.copy(mood = Mood.Tripped, thinking = false,
                        rows = it.rows + Row.Assistant(++seq, "引擎没有响应；请确认无障碍服务和引擎已开启。"))
                }
            }
        }
    }

    private fun onEngineEvent(event: String, payload: JSONObject) {
        val runId = payload.optString("runId")
        if (activeRunId != null && runId.isNotEmpty() && runId != activeRunId) return
        when (event) {
            "scenario-start" -> { accepted = true; receiptJob?.cancel() }
            "rejected" -> {
                accepted = true
                updateTask(TaskState.Failed, ended = true)
                mutable.update { it.copy(thinking = false, mood = Mood.Tripped,
                    rows = it.rows + Row.Assistant(++seq, "引擎拒绝了这个任务：${payload.optString("reason")}")) }
            }
            "agent-step" -> {
                val name = payload.optString("step")
                val state = payload.optString("state")
                val p = plan ?: return
                val done = when (name) {
                    "focus" -> 1
                    "setText" -> 2
                    "send" -> 3
                    else -> 0
                }
                updateTask(TaskState.Running, current = done.coerceAtMost(p.steps.size - 1).coerceAtLeast(0))
            }
            "agent-approval" -> {
                val app = payload.optString("app", plan?.app ?: "M0 Inbox")
                val to = payload.optString("to", plan?.to ?: "")
                val body = payload.optString("body", plan?.body ?: "")
                mutable.update { it.copy(waiting = Waiting.Approve(app, to, body), mood = Mood.Waiting) }
                updateTask(TaskState.NeedsYou, waiting = true)
            }
            "agent-flow" -> {
                val engineState = payload.optString("state")
                val waiting = state.value.waiting
                mutable.update { it.copy(waiting = null) }
                val status = payload.optString("status")
                when (engineState) {
                    "COMPLETED" -> { updateTask(TaskState.Done, ended = true); mutable.update { it.copy(mood = Mood.Done) }; say("已经发给${plan?.to ?: "收件人"}了。") }
                    "STOPPED" -> { updateTask(TaskState.Stopped, ended = true); mutable.update { it.copy(mood = Mood.Ready) }
                        say(if (status == "NOT_DISPATCHED") "已停止，这条消息没有发出去。" else "已停止；是否已经发出需要人工确认。") }
                    "NEEDS_OWNER", "HANDOFF" -> {
                        if (payload.optString("reason") == "body_equals_hint" && status == "NOT_DISPATCHED") {
                            updateTask(TaskState.Failed, ended = true)
                            mutable.update { it.copy(mood = Mood.Tripped) }
                            say("正文与输入框提示相同，无法安全区分提示和真实内容，已拒绝发送。")
                        } else {
                            updateTask(TaskState.NeedsYou); mutable.update { it.copy(waiting = Waiting.Handoff, mood = Mood.Waiting) }
                            say("需要人工确认这条消息是否已经发出。")
                        }
                    }
                    else -> { updateTask(TaskState.Failed, ended = true); mutable.update { it.copy(mood = Mood.Tripped) }
                        say(if (status == "NOT_DISPATCHED") "任务失败，这条消息没有发出去。" else "任务状态未知，请人工确认这条消息是否已经发出。") }
                }
                if (waiting is Waiting.Approve && engineState == "STOPPED" && status == "NOT_DISPATCHED") {
                    say("这条消息没有发出去。")
                }
            }
        }
    }

    private fun updateTask(
        taskState: TaskState,
        current: Int = -1,
        waiting: Boolean = false,
        ended: Boolean = false,
    ) {
        val p = plan ?: return
        mutable.update { ui ->
            val old = ui.rows.lastOrNull { it is Row.Task } as? Row.Task ?: return@update ui
            val idx = if (current >= 0) current else old.steps.count { it.state == StepState.Done }
            val steps = p.steps.take(if (ended) p.steps.size else (idx + 1).coerceAtMost(p.steps.size)).mapIndexed { i, text ->
                Step(text, when {
                    ended -> StepState.Done
                    waiting && i == idx -> StepState.Waiting
                    i < idx -> StepState.Done
                    else -> StepState.Current
                })
            }
            ui.copy(rows = ui.rows.map { if (it.id == old.id) old.copy(steps = steps, state = taskState, endedAt = if (ended) clock() else null, upcoming = if (ended) emptyList() else p.steps.drop(steps.size)) else it })
        }
    }

    override fun allow() {
        if (waiting !is Waiting.Approve) return
        command(mapOf("cmd" to "allow"))
    }

    override fun deny() {
        if (waiting !is Waiting.Approve) return
        command(mapOf("cmd" to "deny"))
    }

    override fun stop() {
        plannerJob?.cancel()
        command(mapOf("cmd" to "stop"))
        val t = state.value.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (t != null && t.state !in setOf(TaskState.Done, TaskState.Stopped, TaskState.Failed)) {
            updateTask(TaskState.Stopped, ended = true)
        }
        mutable.update { it.copy(thinking = false, waiting = null, mood = Mood.Ready) }
    }

    override fun reset() {
        plannerJob?.cancel()
        command(mapOf("cmd" to "stop"))
        mutable.value = AgentUiState()
        plan = null
        seq = 0
    }

    override fun close() {
        runCatching { context.unregisterReceiver(receiver) }
        scope.cancel()
    }

    companion object {
        const val ACTION_AGENT_EVENT = "dev.pocketagent.m0c.AGENT_EVENT"
    }
}
