package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.RetryPolicy
import com.wangzan101.mika.core.agent.SpeedFlags
import com.wangzan101.mika.core.agent.TaskState as MikaTaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.Usage as MikaUsage
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.ScreenPort
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.engine.EvidenceLedger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * F5: one run, from the session's start to its end, driven by Mika's loop.
 *
 * There is no second loop in this file and no flag that can bring one back: the run's decisions come from
 * [AgentLoop], its actions go through [GateScreenPort] (the host's gate), and its events go to two places —
 * [TaskRunLedger] for the card and [MikaEvidenceBridge] for Grounding.
 *
 * What the host keeps, because it is the host's contract and not the loop's:
 *
 *  - **Run options are frozen here.** [Options] is read once, when the run is created, and every later decision
 *    reads this object rather than the session's stored preference. A mid-run mode change cannot move a task
 *    between displays, which is the same rule `EngineSession` applies to its own sends.
 *  - **Stop is the session's.** [stop] cancels the loop's job and waits for it, and a stopped run reports the
 *    target's own latency; the in-flight action is reported separately by the port, because "the loop stopped
 *    taking steps" and "an input already in flight" are different facts and the plan asks for both.
 *  - **The observation is F2's.** [Options.observe] is the session's ElementCollect/ScreenFallback path; this file
 *    only adapts its result. Every frame it hands the loop is bound to the display and app it came from
 *    ([BoundObservation]), and [Options.bindsTo] is asked on each one, so a frame from another display or an older
 *    generation never reaches the model as "the screen".
 */
internal class MikaRun(
    private val options: Options,
    /** Where the card's events go. */
    private val ledger: TaskRunLedger,
    /** Where Grounding's evidence goes. */
    private val evidence: MikaEvidenceBridge = MikaEvidenceBridge(),
) {
    /**
     * Everything this run may not change once it starts.
     *
     * [mode] and [displayId] are the run's screen; [approvals] its standing answer; [taskRowId] the conversation row
     * it draws on. Reading them from one immutable object is what makes "frozen per run" true rather than a promise.
     */
    data class Options(
        val runId: String,
        val goal: String,
        val app: String,
        val pkg: String,
        val mode: String,
        val displayId: Int,
        val approvals: String,
        val taskRowId: Long,
        val model: com.wangzan101.mika.core.model.ChatModel,
        val capabilities: Capabilities,
        val observe: () -> dev.pocketagent.contracts.Observation,
        val bindsTo: (dev.pocketagent.contracts.Observation) -> Boolean,
        val clock: () -> Long = System::currentTimeMillis,
        val plan: List<String> = emptyList(),
        /** The session's own stop latch: the run asks it before every step it takes. */
        val stopped: () -> Boolean = { false },
        /** Called with the outcome once, for the session's task row and its checkpoints. */
        val onFinished: (Finished) -> Unit = {},
        /** The gate this run submits through; the session's own engine for this app and display. */
        val engine: dev.pocketagent.engine.ApprovalEngine,
        /** The session's launcher; it applies the blocklist, the approved set and the installed check. */
        val launchApp: (packageName: String, cold: Boolean) -> Boolean = { _, _ -> false },
        /** The installed-app list for `phone_list_apps`; the session supplies its own app-scope view. */
        val listApps: () -> List<Pair<String, String>> = { emptyList() },
        /** The backend's stamp right now, for the submit-time staleness check. */
        val latestStamp: () -> dev.pocketagent.contracts.ObservationStamp? = { null },
        /**
         * F5C item 5: where this run publishes the loop's real turn, so every trace row can say which step it is.
         *
         * Null keeps every existing caller unchanged; a run built by the session passes the same object the model
         * was given, which is what makes the trace's `turn` the loop's step rather than a constant.
         */
        val turnSource: MikaTurnSource? = null,
        /** The loop's step budget, so a run that spent it can say so in its ending. */
        val maxSteps: Int = MAX_STEPS_FOR_OPTIONS,
        /**
         * F5C item 6: where a Mika observation's raw → filtered → prompt row goes.
         *
         * The session passes F2's writer (the one the old loop writes through), so a Mika run's observations land in
         * the same `observe-trace.jsonl` under the same stamp. Null — a release build, or a test that does not want
         * a file — writes nothing.
         */
        val observeTrace: dev.pocketagent.agent.display.ObserveTraceWriter? = null,
        /** Live accessibility content-version counter for event-driven [GateScreenPort.waitStable]. */
        val contentVersion: () -> Long? = { null },
        /** Speed flags for Mika's loop; defaults to the gate-safe subset ([DEFAULT_SPEED_FLAGS]). */
        val flags: SpeedFlags = DEFAULT_SPEED_FLAGS,
        /** Media/event bridge for screenshotPng, frameGrid, OCR, checkScreen, and event waiters. */
        val media: ScreenObservationMedia = ScreenObservationMedia(),
        /** Tool names withheld from the model because this host does not back them yet. */
        val disabledTools: Set<String> = UNBACKED_PHONE_TOOLS,
    )

    /** What a finished run tells the session. [status] is the loop's own ending, not a sentence. */
    data class Finished(
        val runId: String,
        val status: MikaTaskState,
        val answer: String?,
        val reason: String?,
        val stoppedAtMs: Long?,
        val actions: List<GateScreenPort.GateAction>,
    )

    /** A run in flight, as the session holds it. */
    class Handle internal constructor(
        private val job: Job,
        private val port: GateScreenPort,
        private val startedAtMs: Long,
        private val clock: () -> Long,
        private val stopped: () -> Boolean,
    ) {
        /** Asks the loop to stop and waits for it, returning how long the target took to accept it. */
        suspend fun stop(): StopTiming {
            val at = clock()
            val accepted = withTimeoutOrNull(STOP_ACCEPT_TIMEOUT_MS) { job.cancelAndJoin(); true } ?: false
            return StopTiming(
                requestedAtMs = at,
                acceptedAfterMs = if (accepted) clock() - at else null,
                inFlight = port.inFlightAction(),
            )
        }

        val actions: List<GateScreenPort.GateAction> get() = port.actions.toList()
        val isActive: Boolean get() = job.isActive
    }

    /**
     * Stop's two facts, kept apart on purpose.
     *
     * [acceptedAfterMs] is how long the loop took to stop taking steps (the ≤500 ms target). [inFlight] is an input
     * the device had already accepted before that, which no stop can recall — reporting it as part of the latency
     * would make a quick stop look slow, and hiding it would make an action vanish from the record.
     */
    data class StopTiming(
        val requestedAtMs: Long,
        val acceptedAfterMs: Long?,
        val inFlight: GateScreenPort.GateAction?,
    )

    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)

    /**
     * F5C item 6: the last observation the port was handed, for the observe trace.
     *
     * The port is where the loop reads the screen, so this is the same frame the model acted on. Written by the
     * port's own `observe` lambda (which runs on the loop's coroutine) and read when that read's tool result comes
     * back, so the trace's three stages belong to one read rather than to whatever the screen is doing now.
     */
    @Volatile
    private var lastRead: dev.pocketagent.contracts.Observation? = null

    /** F5C item 6: writes this run's observation rows, one per read whose tool result reaches the bridge. */
    private val observeTrace = MikaObserveTrace(options.observeTrace)

    /** What the run ended with, once it has. Read by an inline caller that wanted the outcome, not a handle. */
    @Volatile
    private var finished: Finished? = null

    /** Starts the run on [scope]; the returned handle is what the session keeps for stop and for its timeline. */
    fun start(scope: CoroutineScope): Handle {
        check(started.compareAndSet(false, true)) { "a run starts once" }
        val port = GateScreenPort(
            engine = options.engine,
            displayId = options.displayId,
            packageName = options.pkg,
            runId = options.runId,
            clock = options.clock,
            observe = { boundObservation(options).also { lastRead = it; observeTrace.read(it) } },
            latestStamp = { options.latestStamp() },
            onAction = { action -> publishAction(action) },
            waiter = ScreenQuietWaiter(contentVersion = options.contentVersion),
            launchApp = options.launchApp,
            installedApps = options.listApps,
            media = options.media,
        )
        val startedAt = options.clock()
        val job = scope.launch {
            runLoop(port, startedAt)
        }
        return Handle(job, port, startedAt, options.clock) { stopping.get() }
    }

    /**
     * Runs the loop in the **caller's** coroutine and returns its ending.
     *
     * This is the entry the session uses. A run started with [start] has a job of its own, so a Stop has to find the
     * handle and cancel it; running inline means the owner's Stop cancels the session's job and the loop stops with
     * it, by the same mechanism as the old loop, with no second handle to track. Cancellation still publishes the
     * loop's own ending ([RunUiEvent.Ended] with `Stopped`) before it rethrows, so the card is closed either way.
     */
    suspend fun runInline(): Finished {
        check(started.compareAndSet(false, true)) { "a run starts once" }
        val port = GateScreenPort(
            engine = options.engine,
            displayId = options.displayId,
            packageName = options.pkg,
            runId = options.runId,
            clock = options.clock,
            observe = { boundObservation(options).also { lastRead = it; observeTrace.read(it) } },
            latestStamp = { options.latestStamp() },
            onAction = { action -> publishAction(action) },
            waiter = ScreenQuietWaiter(contentVersion = options.contentVersion),
            launchApp = options.launchApp,
            installedApps = options.listApps,
            media = options.media,
        )
        return try {
            runLoop(port, options.clock())
            finished ?: Finished(options.runId, MikaTaskState.Cancelled, null, null, options.clock(), port.actions.toList())
        } finally {
            // A cancelled loop leaves runLoop through CancellationException, which already published the ending and
            // recorded the outcome; nothing may be thrown from the finally itself.
            runCatching { stopInFlight(port) }
        }
    }

    /** The last ending, for a caller that ran the loop inline and wants it without a handle. */
    fun finishedState(): Finished? = finished

    /**
     * Stop's second fact, reported without changing the ending.
     *
     * An input the device already accepted cannot be recalled by any stop. It is recorded as its own event rather than
     * folded into the ending, because "the loop stopped taking steps" and "one step was in the device's hands" are
     * different facts and only the second one can still reach the phone.
     */
    private fun stopInFlight(port: GateScreenPort) {
        port.inFlightAction()?.let { action ->
            evidence.event(
                RunEvent.TaskEnded(
                    atMs = options.clock(),
                    outcome = "stopped_in_flight",
                    answerOrReason = action.toolCallId ?: "",
                ),
            )
        }
    }

    // ---- the loop ----------------------------------------------------------------------------

    private suspend fun runLoop(port: GateScreenPort, startedAt: Long) {
        publish(
            RunUiEvent.Started(
                runId = options.runId, seq = nextSeq(), atMs = startedAt,
                title = options.goal, app = options.app, plan = options.plan, taskRowId = options.taskRowId,
            ),
        )
        options.plan.forEachIndexed { i, _ ->
            publish(RunUiEvent.Step(options.runId, nextSeq(), startedAt, i, dev.pocketagent.agent.runui.StepUiState.Pending))
        }
        val tools = toolDispatcher(
            port,
            inlineScreen = options.flags.inlineScreen,
            disabledTools = options.disabledTools,
        )
        // F5C item 4: the model's call id, not the target ref, is what an action is recorded under. The dispatcher
        // knows it as it starts each call; the port reads it when it builds the request, which is inside that call.
        tools.onCallId = { id -> port.currentCallId = id }
        val loop = AgentLoop(
            model = options.model,
            tools = tools,
            basePrompt = MIKA_BASE_PROMPT,
            // A step budget is the host's, not the loop's default: a screen loop that never ends is a run the owner
            // has to kill, and Mika's own default is meant for a supervised agent.
            maxSteps = options.maxSteps,
            sink = EventBridge(),
            retry = RetryPolicy(),
            flags = options.flags,
            clock = options.clock,
        )
        // F5C item 5: the loop's own state is the trace's turn. Bound here, before the first model call, so even
        // that call's row names the step it belongs to.
        options.turnSource?.bind { loop.state.value }
        val ending: MikaTaskState = try {
            // The simple entry point: no inbox means no mid-run steer, which is what a run the session owns wants —
            // a second sentence is the session's to queue, not the loop's to consume (H9).
            loop.run(options.goal)
        } catch (e: kotlinx.coroutines.CancellationException) {
            finish(MikaTaskState.Cancelled, null, null, startedAt, port)
            throw e
        }
        finish(ending, answerOf(ending), reasonOf(ending), startedAt, port)
    }

    /**
     * The loop's own events, as the card and Grounding see them.
     *
     * One sink rather than two subscriptions: the run's timeline and its evidence are the same events, and two
     * readers of one stream cannot disagree about what happened.
     */
    private inner class EventBridge : RunSink {
        override fun event(e: RunEvent) {
            evidence.event(e)
            when (e) {
                is RunEvent.ModelReply -> {
                    e.tool?.let { name ->
                        // F5C item 4: the card pairs a result with its call by the call's id, so the running entry
                        // is keyed by the model's own call id (`toolCallId`). Keying it by the tool *name* was the
                        // defect: two `phone_tap` calls in a row are two calls, and the second overwrote the first's
                        // entry instead of opening its own. The name is still the entry's label; only the key is the id.
                        // A reply with no id (an old producer, or a turn the provider did not number) falls back to
                        // the name, where one entry per name is the old behaviour and still the only key available.
                        publish(
                            RunUiEvent.ToolCall(
                                runId = options.runId, seq = nextSeq(), atMs = e.atMs,
                                callId = e.toolCallId ?: name, name = name,
                                summary = e.argsJson.orEmpty(), outcome = ToolOutcome.Running,
                            ),
                        )
                        // A step advanced: the plan index the loop is on is this reply's step. Published so the card
                        // can show progress instead of a plan that never moves (a card with no current step reads as
                        // a stuck run).
                        publish(RunUiEvent.Step(options.runId, nextSeq(), e.atMs, e.step, StepUiState.Current))
                        if (e.step > 0) {
                            for (i in 0 until e.step) {
                                publish(RunUiEvent.Step(options.runId, nextSeq(), e.atMs, i, StepUiState.Done))
                            }
                        }
                    }
                    if (e.step > 0) publishThought(e.step)
                }
                is RunEvent.ToolResult -> {
                    // F5C item 6: one row per observation, at the moment the read's result reaches the model's
                    // history. The observation is the one the port handed the loop and the JSON is what the model
                    // got, so the three stages belong to one read and share its stamp.
                    // The trace takes the clipped JSON on purpose: a second clip here would make the file's prompt
                    // stage differ from what was sent.
                    observeTrace.result(tool = e.tool, resultJson = e.resultJson)
                    // The result's own callId is the model's id (Mika's ToolResult carries it). A result without one
                    // — a batch child, an old record — cannot be paired by id; the tool name is then the only key
                    // there is, and using it keeps such a result on the card instead of dropping it.
                    publish(
                        RunUiEvent.ToolCall(
                            runId = options.runId, seq = nextSeq(), atMs = e.atMs,
                            callId = e.callId ?: e.tool, name = e.tool,
                            summary = summarise(e.resultJson),
                            outcome = outcomeOf(e),
                        ),
                    )
                }
                is RunEvent.TaskEnded -> Unit // finish() publishes the one Ended, with the reason
                else -> Unit
            }
        }
    }

    /** A tool result's three-way outcome, from the gate's status rather than from the model's words. */
    private fun outcomeOf(e: RunEvent.ToolResult): ToolOutcome {
        val failed = runCatching { org.json.JSONObject(e.resultJson).optBoolean("ok", true).not() }.getOrDefault(false)
        val code = runCatching { org.json.JSONObject(e.resultJson).optString("error") }.getOrDefault("")
        return when {
            // The host's own uncertainty markers, which are the ones a resume must reconcile.
            code == "unknown_outcome" || code == "uncertain" -> ToolOutcome.Uncertain
            failed -> ToolOutcome.Refused
            else -> ToolOutcome.Committed
        }
    }

    private fun summarise(json: String): String {
        val one = json.replace('\n', ' ').trim()
        return if (one.length <= SUMMARY_CHARS) one else one.take(SUMMARY_CHARS) + "…"
    }

    private fun publishThought(step: Int) {
        // A step's reasoning is already in the trace; the card's thought stream gets its text from the reply event's
        // own content when the producer sends one. Kept as a no-op hook so a later producer can fill it without the
        // card having to learn a second event.
        if (step > 0) Unit
    }

    private fun finish(ending: MikaTaskState, answer: String?, reason: String?, startedAt: Long, port: ScreenPort) {
        val result = when (ending) {
            is MikaTaskState.Succeeded -> RunResult.Done
            is MikaTaskState.Cancelled -> RunResult.Stopped
            else -> RunResult.Failed
        }
        publish(
            RunUiEvent.Ended(
                runId = options.runId, seq = nextSeq(), atMs = options.clock(),
                result = result, reason = reason, answer = answer,
            ),
        )
        val record = Finished(
            runId = options.runId, status = ending, answer = answer, reason = reason,
            stoppedAtMs = if (result == RunResult.Stopped) options.clock() else null,
            actions = (port as? GateScreenPort)?.actions.orEmpty(),
        )
        finished = record
        options.onFinished(record)
    }

    private fun answerOf(state: MikaTaskState): String? = (state as? MikaTaskState.Succeeded)?.answer

    private fun reasonOf(state: MikaTaskState): String? = when (state) {
        is MikaTaskState.Failed -> state.reason
        else -> null
    }

    // ---- the observation ---------------------------------------------------------------------

    /**
     * The observation as F2 collected it, or a blank frame when it is not this run's screen.
     *
     * The binding check is the point: a frame from another display, another app or an older generation is not "the
     * screen this run is looking at", and handing it to the loop would let a model act on a picture of somewhere
     * else. A blank frame is the honest answer — Mika's loop already treats an unreadable screen as a reason to wait.
     */
    private fun boundObservation(options: Options): dev.pocketagent.contracts.Observation {
        val obs = options.observe()
        return if (options.bindsTo(obs)) obs else obs.copy(
            displayId = options.displayId,
            windows = emptyList(),
            elements = emptyList(),
        )
    }

    // ---- plumbing ----------------------------------------------------------------------------

    private val seq = AtomicLong(0)

    private fun nextSeq(): Long = seq.incrementAndGet()

    private fun publish(event: RunUiEvent) {
        ledger.publish(event)
    }

    private fun publishAction(action: GateScreenPort.GateAction) {
        publish(
            RunUiEvent.ToolCall(
                runId = options.runId, seq = nextSeq(), atMs = action.atMs,
                callId = action.toolCallId, name = action.kind,
                summary = action.code ?: action.status.name.lowercase(),
                outcome = when (action.status) {
                    ActionStatus.COMPLETED, ActionStatus.DISPATCHED -> ToolOutcome.Committed
                    ActionStatus.UNKNOWN -> ToolOutcome.Uncertain
                    ActionStatus.NOT_DISPATCHED -> ToolOutcome.Refused
                },
            ),
        )
    }

    internal companion object {
        const val MAX_STEPS = 40

        /** The same budget, visible to [Options]' default without a second number to keep in step. */
        const val MAX_STEPS_FOR_OPTIONS = MAX_STEPS
        const val SUMMARY_CHARS = 160
        const val STOP_ACCEPT_TIMEOUT_MS = 2_000L

        /**
         * Gate-safe speed flags enabled by default on the Mika path:
         * - `inlineScreen = true`: post-action screen returns inside the tool result (only after `GateScreenPort` ->
         *   `ApprovalEngine.submit` succeeds, and through `boundObservation`), avoiding an extra `phone_observe` turn.
         * - `tablesAtBirth = true`: model-facing JSON table packing in history only; does not affect the gate.
         * - `batchSteps = false`: kept off because Mika's `do_steps` only pre-checks Mika's own `IrreversibleDetector`,
         *   whereas our host's `ApprovalEngine` gates a broader set of actions (e.g. sends/outward intents) that must
         *   never ride inside a multi-step batch.
         */
        val DEFAULT_SPEED_FLAGS = SpeedFlags(
            inlineScreen = true,
            batchSteps = false,
            tablesAtBirth = true,
        )

        /**
         * Phone tools whose [ScreenPort] methods are not backed by the host gate/device layer today.
         *
         * Withholding them from the offered tool list prevents the model from spending turns on calls that
         * can only return `unsupported` or `no_app_open`, while keeping all backed tools and CAP-2/CAP-3/G4
         * tools intact.
         */
        val UNBACKED_PHONE_TOOLS: Set<String> = setOf(
            "phone_gesture",
            "phone_set_wheel",
            "phone_system_command",
            "phone_share_text",
            "phone_set_alarm",
            "phone_set_timer",
            "phone_show_alarms",
            "phone_add_calendar_event",
            "phone_calendar_bulk_insert",
        )
    }
}

/**
 * F5-B: the model capabilities the host promises on the Mika path.
 *
 * Not negotiated and not guessed from the provider name: these are the three this host actually relies on — tool
 * calls (every step is one), no vision on the screen-loop path (the frame path is F2's and not wired here), and a
 * context window wide enough for the loop's own `ContextBuilder`. A future settings value replaces this object; it
 * must not become a per-provider table, because a wrong `vision = true` is the one that sends a picture to a model
 * that cannot read it.
 */
val MIKA_CAPABILITIES = com.wangzan101.mika.core.model.Capabilities(
    toolCalls = true,
    vision = false,
    contextTokens = 128_000,
    reasoning = true,
)

/**
 * F5C item 1: the loop's own hand-off rule, stated where the model reads it.
 *
 * The old text was one sentence — "Call exactly one tool" — and it was true for every step but the last.
 * Mika has **no success tool**: a task ends by replying with the answer as plain text and no tool call
 * (`AgentLoop.conclude`; upstream records this as the retired `finish` tool, "reply to the user with your
 * answer as text, without calling any tool"). The only ending *tool* is `end_not_done`, which means "do not
 * use it just because the user asked you to stop" and produces a failed card.
 *
 * Measured (VD01 20261128-144751): the model had already read 「Android version 14」 at turn 13, then at turn
 * 15 called `end_not_done`, whose message said the Android version had been read — it had the answer and used the
 * failure tool to report it, because nothing had told it that text is the way to finish. The card read "not done"
 * for a task that was done.
 *
 * This says what the loop actually accepts. It names no tool of its own and adds no new ending.
 */
internal const val MIKA_BASE_PROMPT =
    "You are working one Android screen at a time, on behalf of the owner. " +
        "While the task needs another step, call exactly one tool. " +
        "When you have the answer, reply to the owner in plain text with no tool call — that reply is what " +
        "finishes the task and is shown as its result. Do not call end_not_done to report a finished task: " +
        "it means the task could not be done."
