package dev.pocketagent.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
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
    /**
     * Every sentence this session says, from the app's string resources. Injected so the module keeps its
     * "pure logic is testable without Android" property and a test can pass fixed strings.
     */
    private val texts: Texts = ResourcesTexts(context),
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
    @Volatile
    var lastRejectedRunId: String? = null
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != ACTION_AGENT_EVENT) return
            val event = intent.getStringExtra("event") ?: return
            val payload = runCatching { JSONObject(intent.getStringExtra("payload") ?: "{}") }.getOrNull() ?: return
            onEngineEvent(event, payload)
        }
    }

    init {
        context.registerReceiver(
            receiver,
            IntentFilter(ACTION_AGENT_EVENT),
            "dev.pocketagent.agent.permission.AGENT_EVENT",
            null,
            Context.RECEIVER_EXPORTED,
        )
    }

    /** True when the in-process engine accepted the command; there is no cross-package path. */
    private fun command(extras: Map<String, String?>): Boolean {
        val intent = Intent("dev.pocketagent.m0c.CMD").apply {
            putExtra("agentPackage", context.packageName)
            extras.forEach { (k, v) -> if (v != null) putExtra(k, v) }
        }
        val local = dev.pocketagent.m0c.M0cService.instance
        if (local != null) {
            local.handleDebugCommand(extras["cmd"], intent)
            return true
        }
        return false
    }

    private fun failDispatch(message: String) {
        receiptJob?.cancel()
        // End the live task row first so `busy` clears and the next send is accepted, even
        // though updateTask() cannot run once the plan is gone.
        mutable.update { AgentLogic.engineAbsentState(it, clock()) }
        plan = null
        activeRunId = null
        AgentRunService.stop(context)
        say(message)
    }

    override fun say(text: String) {
        mutable.update { it.copy(rows = it.rows + Row.Assistant(++seq, text)) }
    }

    override fun answer(text: String, reply: String) {
        mutable.update { it.copy(rows = it.rows + Row.User(++seq, text) + Row.Assistant(++seq, reply)) }
    }

    override fun send(text: String) {
        if (text.isBlank()) return
        if (AgentLogic.rejectsSend(state.value)) {
            say(texts.text(TextKey.Busy))
            return
        }
        mutable.update {
            it.copy(rows = it.rows + Row.User(++seq, text), thinking = true, mood = Mood.Thinking, waiting = null)
        }
        plannerJob?.cancel()
        plannerJob = scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { planner.plan(text, PlanContext()) } }
            result.onSuccess { p ->
                if (!AgentLogic.supportsPackage(p.pkg)) {
                    mutable.update {
                        it.copy(thinking = false, mood = Mood.Tripped,
                            rows = it.rows + Row.Assistant(++seq, texts.text(TextKey.UnsupportedPkg, p.pkg)))
                    }
                    return@onSuccess
                }
                val p = p.copy(
                    pkg = AgentLogic.resolvePackage(
                        p.pkg,
                        context.packageName,
                        dev.pocketagent.m0c.M0cService.instance?.inboxActivityClass() != null,
                    ),
                )
                plan = p
                mutable.update { ui ->
                    ui.copy(
                        thinking = false, mood = Mood.Working,
                        rows = ui.rows + Row.Assistant(++seq, texts.text(TextKey.PlanReady, p.app, p.to)) +
                            Row.Task(++seq, p.title, p.app, p.pkg,
                                AgentLogic.steps(p.steps, TaskState.Running, current = 0, waiting = false, doneCount = 0),
                                p.steps.drop(1), TaskState.Running, clock()),
                    )
                }
                startEngine(text, p)
            }.onFailure { t ->
                if (t is kotlinx.coroutines.CancellationException) throw t
                mutable.update {
                    it.copy(
                        thinking = false, mood = Mood.Tripped,
                        rows = it.rows + Row.Assistant(++seq, plannerMessage(t)),
                    )
                }
            }
        }
    }

    private fun plannerMessage(t: Throwable): String = when (AgentLogic.plannerFailureKind(t)) {
        PlannerFailureKind.AUTH -> texts.text(TextKey.PlannerAuth)
        PlannerFailureKind.NETWORK -> texts.text(TextKey.PlannerNetwork)
        PlannerFailureKind.UNCONFIGURED -> texts.text(TextKey.PlannerUnconfigured)
        PlannerFailureKind.RATE_LIMITED -> texts.text(TextKey.PlannerRateLimited)
        PlannerFailureKind.PARSE -> texts.text(TextKey.PlannerParse)
    }

    private fun startEngine(userText: String, p: AgentPlan) {
        if (dev.pocketagent.m0c.M0cService.instance == null) {
            failDispatch(texts.text(TextKey.EngineUnreachable))
            return
        }
        val runId = "m1-${UUID.randomUUID().toString().take(8)}"
        activeRunId = runId
        accepted = false
        receiptJob?.cancel()
        AgentRunService.start(context)
        launchTargetFromForeground(p)
        val dispatched = command(
            mapOf(
                "cmd" to "start",
                "scenario" to "M1-send",
                "nonce" to runId,
                "runId" to runId,
                "body" to p.body,
            ),
        )
        if (!dispatched) {
            failDispatch(texts.text(TextKey.EngineUnreachable))
            return
        }
        receiptJob = scope.launch {
            kotlinx.coroutines.delay(6_000)
            if (AgentLogic.startTimedOut(accepted, 6_000) &&
                AgentLogic.receiptMayApply(activeRunId, runId, accepted)
            ) {
                receiptJob?.cancel()
                activeRunId = null
                AgentRunService.stop(context)
                updateTask(TaskState.Failed, ended = true)
                mutable.update {
                    it.copy(mood = Mood.Tripped, thinking = false,
                        rows = it.rows + Row.Assistant(++seq, texts.text(TextKey.EngineUnreachable)))
                }
            }
        }
    }

    /** appui is foreground when the owner sends, so opening the target is allowed here. */
    private fun launchTargetFromForeground(p: AgentPlan) {
        runCatching {
            val activity = if (p.pkg == context.packageName) {
                dev.pocketagent.m0c.M0cService.instance?.inboxActivityClass()
                    ?: "${p.pkg}.inbox.InboxActivity"
            } else {
                "${p.pkg}.MainActivity"
            }
            val intent = Intent(Intent.ACTION_MAIN)
                .setClassName(p.pkg, activity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            context.startActivity(intent)
        }.onFailure { Log.w("EngineSession", "target launch failed", it) }
        Thread.sleep(600)
    }

    private fun onEngineEvent(event: String, payload: JSONObject) {
        val runId = payload.optString("runId")
        if (event == "rejected") lastRejectedRunId = runId
        if (!AgentLogic.acceptsRun(activeRunId, runId)) return
        when (event) {
            "scenario-start" -> { accepted = true; receiptJob?.cancel() }
            "rejected" -> {
                accepted = true
                receiptJob?.cancel()
                activeRunId = null
                AgentRunService.stop(context)
                updateTask(TaskState.Failed, ended = true)
                mutable.update { it.copy(thinking = false, mood = Mood.Tripped,
                    rows = it.rows + Row.Assistant(++seq, texts.text(TextKey.Rejected, payload.optString("reason")))) }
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
                val reason = payload.optString("reason")
                val taskState = AgentLogic.terminalState(engineState, status, reason)
                // agent-flow is the end of the engine's plan in every state, a handoff included: the clock stops here.
                updateTask(taskState, ended = true)
                mutable.update { ui ->
                    ui.copy(
                        mood = when (taskState) {
                            TaskState.Done -> Mood.Done
                            TaskState.NeedsYou -> Mood.Waiting
                            TaskState.Stopped -> Mood.Ready
                            else -> Mood.Tripped
                        },
                        waiting = if (taskState == TaskState.NeedsYou) Waiting.Handoff else null,
                    )
                }
                val message = AgentLogic.terminalMessage(engineState, status, reason)
                say(
                    when (message) {
                        TerminalMessage.LaunchBlocked -> texts.text(TextKey.TargetLaunchBlocked)
                        is TerminalMessage.Key -> texts.text(message.key)
                    },
                )
                if (waiting is Waiting.Approve && engineState == "STOPPED" && status == "NOT_DISPATCHED") {
                    say(texts.text(TextKey.NotSent))
                }
                if (AgentLogic.shouldStopRunService(activeRunId, runId)) {
                    activeRunId = null
                    AgentRunService.stop(context)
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
            val steps = AgentLogic.steps(p.steps, taskState, idx, waiting, idx)
            ui.copy(rows = ui.rows.map { if (it.id == old.id) old.copy(steps = steps, state = taskState, endedAt = if (ended) clock() else null, upcoming = if (ended) emptyList() else p.steps.drop(steps.size)) else it })
        }
    }

    override fun allow() {
        if (waiting !is Waiting.Approve) return
        if (!command(mapOf("cmd" to "allow"))) say(texts.text(TextKey.CommandNotDelivered))
    }

    override fun deny() {
        if (waiting !is Waiting.Approve) return
        if (!command(mapOf("cmd" to "deny"))) say(texts.text(TextKey.CommandNotDelivered))
    }

    override fun dismissHandoff() {
        if (state.value.waiting != Waiting.Handoff) return
        mutable.update { it.copy(waiting = null, mood = Mood.Ready) }
    }

    override fun stop() {
        plannerJob?.cancel()
        val hadRun = activeRunId != null
        receiptJob?.cancel()
        // Keep activeRunId: the engine's terminal agent-flow for this run must
        // still pass the strict run filter so UNKNOWN/NOT_DISPATCHED wording is shown.
        if (hadRun) {
            val delivered = command(mapOf("cmd" to "stop"))
            if (!delivered) {
                // Keep the outcome unknown: the engine never acknowledged the stop.
                mutable.update { it.copy(waiting = null) }
                say(texts.text(TextKey.CommandNotDelivered))
            }
        }
        val runId = activeRunId
        scope.launch {
            kotlinx.coroutines.delay(15_000)
            if (activeRunId == runId) {
                AgentRunService.stop(context)
                activeRunId = null
            }
        }
        val t = state.value.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (hadRun && t != null && t.state !in setOf(TaskState.Done, TaskState.Stopped, TaskState.Failed)) {
            updateTask(TaskState.Stopped, ended = true)
        }
        mutable.update { it.copy(thinking = false, waiting = null, mood = Mood.Ready) }
    }

    override fun restore(rows: List<Row>): Boolean {
        // Opening history must never cancel a live task: the engine keeps running and the caller is
        // told to wait (or stop it first).
        if (!AgentLogic.mayRestoreHistory(state.value, activeRunId)) return false
        plannerJob?.cancel()
        receiptJob?.cancel()
        plan = null
        // A restored conversation is history: no task in it is running, nothing is waiting.
        val restored = rows.map { row ->
            if (row is Row.Task) row.copy(state = AgentLogic.historyTaskState(row.state), upcoming = emptyList(), endedAt = row.endedAt ?: clock())
            else row
        }
        mutable.value = AgentUiState(rows = restored)
        seq = restored.maxOfOrNull { it.id } ?: 0L
        return true
    }

    override fun reset() {
        plannerJob?.cancel()
        receiptJob?.cancel()
        val runId = activeRunId
        if (runId != null) command(mapOf("cmd" to "stop"))
        activeRunId = null
        AgentRunService.stop(context)
        mutable.value = AgentUiState()
        plan = null
        seq = 0
    }

    override fun close() {
        AgentRunService.stop(context)
        runCatching { context.unregisterReceiver(receiver) }
        scope.cancel()
    }

    companion object {
        const val ACTION_AGENT_EVENT = "dev.pocketagent.m0c.AGENT_EVENT"
    }
}
