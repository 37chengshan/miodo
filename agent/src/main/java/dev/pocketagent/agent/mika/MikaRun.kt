package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.RetryPolicy
import com.wangzan101.mika.core.agent.SpeedFlags
import com.wangzan101.mika.core.agent.TaskState as MikaTaskState
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.gate.ConfirmationRequest
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunInbox
import com.wangzan101.mika.core.run.RunInput
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.tool.HandBack
import com.wangzan101.mika.core.tool.HandBackOutcome
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.Usage as MikaUsage
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ActionResult
import dev.pocketagent.agent.FixedTexts
import dev.pocketagent.agent.IntentCopy
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.Texts
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.agent.confirm.ConfirmWords
import dev.pocketagent.agent.display.MechanicalBudget
import dev.pocketagent.agent.display.OwnerAnswer
import dev.pocketagent.agent.display.WaitForOwner
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.engine.EvidenceLedger
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Observation
import dev.pocketagent.agent.SendSettled
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.m0c.display.TaskMove
import dev.pocketagent.obstacle.HumanReason
import dev.pocketagent.sysintent.Refusal
import dev.pocketagent.sysintent.SystemIntents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.time.Instant
import java.time.ZoneId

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
        val expectsSend: Boolean = false,
        val settleSend: ((Approval, Observation, Observation?) -> LoopResult)? = null,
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
        val launchApp: (suspend (packageName: String, cold: Boolean) -> Boolean) = { _, _ -> false },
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
        /** The task's budget and card continue across package/display segments. */
        val budgetMeter: dev.pocketagent.agent.display.BudgetMeter? = null,
        val publishEvent: ((RunUiEvent) -> Unit)? = null,
        /** A staged fill leaves text in the composer for the separately approved send stage. */
        val persistSmsDraft: Boolean = true,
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
        /**
         * G3a/C1/C7: the earlier turns of this conversation, through Mika's own history mechanism.
         *
         * `AgentLoop.run(RunSpec)` puts them in a pinned `prior_turns` context block (clip = Int.MAX_VALUE), so the
         * current goal is never compressed away and the model can resolve "try that again" without asking which
         * task.
         * Empty for a caller with no conversation (a test, a one-shot).
         */
        val priorTurns: List<Turn> = emptyList(),
        /**
         * C4/C6: the phone's installed apps, `(package, label)`, sorted by label the way `installedAppLines` sorts.
         *
         * Two uses: the loop's `installedApps` input (knowledge matching and app-name labels), and one block in the
         * system prompt, because a list the model does not receive is a fact it will deny ("Taobao is not
         * installed").
         */
        val installedApps: List<Pair<String, String>> = emptyList(),
        /**
         * b16: whether the task's display still exists. Asked before and after every read, like the old loop.
         *
         * Defaulted true for every host without a device layer; the session's factory passes the platform's answer.
         */
        val displayExists: () -> Boolean = { true },
        /** VD-1124 §3: the shell's root-task listing and the move that brings an escaped task home. Null on main. */
        val listTasks: (() -> List<TaskMove.RootTask>?)? = null,
        val moveTask: ((Int) -> TaskMove.MoveOutcome?)? = null,
        /** True while a hand-over is in progress: the app being on the owner's screen is then intended. */
        val handedOver: () -> Boolean = { false },
        /**
         * W2a/F2/F3: where the loop's `hand_to_user` waits for the owner.
         *
         * Null keeps Mika's own LocalInteraction behaviour (a caller with no UI); the session passes the same
         * [WaitForOwner] the old loop uses, so the concrete reason reaches the card and "handled it" can be bounded.
         */
        val waitForOwner: WaitForOwner? = null,
        /** How long one owner wait may last; the old loop's one hour. */
        val handoverTimeoutMs: Long = dev.pocketagent.agent.display.OWNER_WAIT_MS,
        /**
         * The owner-facing sentence for a [MikaHostEnding], or null to use its wire detail.
         *
         * The session has the copy table and the app label, so a card can say "the system closed Notion" rather
         * than a code.
         */
        val hostEndingText: (MikaHostEnding) -> String? = { null },
        val ownerFinishedAnswer: String = "You finished this task yourself.",
        /**
         * Mika's `request_confirmation` is also a question to the owner, but its words are a declared purchase, not a
         * text reply. The session renders them with its own copy and this returns `(question, choices)`; the choices
         * are the two answers the watcher maps to Mika's `ConfirmChoice`. Null keeps the tool's internal fail-closed
         * wait (a host with no owner card).
         */
        val confirmationQuestion: ((ConfirmationRequest) -> Pair<String, List<String>>)? = null,
        /** Lightweight single-snapshot read (no stability loop) used by `phone_wait` appear/disappear polls. */
        val observeLight: (() -> dev.pocketagent.contracts.Observation)? = null,
        /**
         * Review #3 (c): builds the gate for the app `open_app` moved this run to.
         *
         * A switch launches a different package, but the engine still carries the old `targetPackage` and the old
         * conversation's `recipientRef` — a send in the new app would be judged against the app it left. The
         * session's `rebuildEngineFor` settles the old approval and builds the new engine; this run then submits
         * through it and reads the new display's backend. Null means a host that cannot rebind (tests, replays).
         */
        val rebuildEngineFor: (suspend (String) -> dev.pocketagent.engine.ApprovalEngine?)? = null,
        /**
         * V-04: the host's launch seam for `phone_launch_app` (the session's `openAppDuringRun`).
         *
         * Null keeps the old typed refusal for a host with no device layer. On the device it is the one launch path
         * that knows this task's display and the ordered app-options/shell attempts, so the model's launch tool and
         * the planned target's launch cannot take two different routes.
         */
        val openApp: (suspend (String, Boolean) -> Boolean)? = null,
        /**
         * B2 (11-29 walk): hands the front back to [String] after the owner answered in Miodo.
         *
         * An answer given in Miodo leaves Miodo in front of the app the run was on, and the next reads found no app
         * window: the run ended as app_closed_by_system while the app sat untouched behind Miodo. The host knows the
         * run's display and how to step Miodo aside without disturbing the app's own back stack; null is a host with
         * no device layer.
         */
        val returnToApp: (suspend (String) -> Boolean)? = null,
        /** Main-display check: true when Miodo's own window is currently on top of display 0. */
        val ownUiInFront: () -> Boolean = { false },
        /** Main-display helper: asks Miodo's own window to step aside so the underlying task/launcher is visible. */
        val stepAsideOwnUi: () -> Boolean = { false },
        /**
         * D6/D3: the host's memory block for this run, rendered by the app's own live source at run start (the
         * `MikaMemoryForRun` seam). It becomes the loop's `ContextKind.Memory` context; null injects nothing.
         */
        val memory: String? = null,
        /**
         * C4: the host's attachment parts for this run's first user message.
         *
         * Built once by the session with the frozen main model's vision flag and the local OCR/PDF extractors, so a
         * picture goes as an image only to a model that declared vision; everything else arrives as text or as an
         * [dev.pocketagent.agent.mika.capabilities.AttachmentFailure] the session turned into a notice. Empty means
         * the owner sent no attachment.
         */
        val attachmentParts: List<com.wangzan101.mika.core.model.Part> = emptyList(),
        /**
         * C5: where a clean success writes its route, and the two switches read frozen for this run.
         *
         * The host owns the directory (`File(filesDir, "routes")`); this run only records or matches in it. A run
         * with no store records and replays nothing, exactly as before C5.
         */
        val routeStore: com.wangzan101.mika.core.replay.RouteStore? = null,
        /** Read once when this run starts; a switch flipped mid-run cannot change what the run may record. */
        val routeRecordEnabled: Boolean = false,
        /** Only a replay-enabled run gets a matcher; a record-only run still captures route targets. */
        val routeReplayEnabled: Boolean = false,
        /**
         * D6/C4: the Lane C sandbox port. Offered to the loop's sandbox tools only while the backend says it is
         * usable; null keeps every sandbox tool out of the model's list.
         */
        val sandbox: com.wangzan101.mika.core.cap.sandbox.SandboxPort? = null,
        /**
         * D6/C1: the host's alarm readback. The tool-facing port fills `nextAlarmBefore/After` only where the gated
         * V-28 result left them null, so the tool's AlarmCheck can say "unconfirmed" honestly; the run's own
         * Stop/observations keep the raw port.
         */
        val readNextAlarm: (() -> Long?)? = null,
        val readAutoRotate: (() -> String?)? = null,
        /** Original owner input kept separate from the composed plan and conversation prompt. */
        val ownerInstruction: String? = null,
        val datedAlarmTexts: Texts = FixedTexts,
        /**
         * D6/C3: the host's gated task-display browser open — `Ok` only after the named package really has the URL
         * in front. Null keeps `phone_open_link` unadvertised; this is not `SystemIntent.OpenLink`, which routes to
         * the owner's main display on purpose. Share stays null until the approved task-display share path exists.
         */
        val browserOpen: (suspend (String, String) -> com.wangzan101.mika.core.uistate.ActionResult)? = null,
        /** F12: optional VisionService wired from `snapshot.vision` (never receives blocked/secure screens). */
        val vision: com.wangzan101.mika.core.vision.VisionService? = null,
        val visionEnabled: Boolean = false,
        /** F12: bundled + learned App/site knowledge store. */
        val knowledge: com.wangzan101.mika.core.knowledge.KnowledgeStore? = null,
        /** F12: GuideCatalog combining bundled guides and personal skills. */
        val skills: com.wangzan101.mika.core.knowledge.GuideCatalog? = null,
        /** F12: writable/readable PersonalSkills backing `skill_save` & `SkillDrafter`. */
        val personalSkills: com.wangzan101.mika.core.skills.PersonalSkills? = null,
        /** F12: live Mika MemoryStore adapter backing memory_* tools and loop context. */
        val memoryStore: com.wangzan101.mika.core.memory.MemoryStore? = null,
        /** F12: read-only RunRecords backing `history_read`. */
        val runRecords: com.wangzan101.mika.core.record.RunRecords? = null,
        /** F12: grounded Verifier for outward/unverified final answers. */
        val verifier: com.wangzan101.mika.core.verify.Verifier? = null,
        /** F13: runtime resolver for device default SMS package (e.g. `com.android.mms`). */
        val defaultSmsPackage: () -> String? = { null },
        /** F13: Android Context forwarded to [SmsDraftCompletion] when available. */
        val androidContext: android.content.Context? = null,
        /** F12: optional task-display share handler wired into [MikaBrowserActions]. */
        val shareText: (suspend (String, String) -> com.wangzan101.mika.core.uistate.ActionResult)? = null,
        /** F11/E2E: optional structured stage-timing log listener (`mika-start`/`mika-step`/`mika-end`). */
        val onStageTimingLog: ((String) -> Unit)? = null,
        /** F12: callback with captured [dev.pocketagent.engine.RunRecord], grounding verdict, and safe frame count. */
        val onRunRecordCaptured: ((dev.pocketagent.engine.RunRecord, dev.pocketagent.engine.Grounding.Record?, Int) -> Unit)? = null,
        /** F11: optional IntentGate judge model for single-entry discussion vs action routing. */
        val intentJudge: com.wangzan101.mika.core.model.ChatModel? = null,
        /** B6: keyless web search backend exposing Mika's `web_search` tool for live benchmark/spec lookups. */
        val webSearch: com.wangzan101.mika.core.search.WebSearch? = null,
        /** True when the host's upfront launch of [pkg] failed or crashed before entering the loop. */
        val initialLaunchFailed: Boolean = false,
        /** Optional pre-resolved uninstalled target app `(pkg, displayName)` from the user sentence. */
        val missingTargetApp: Pair<String, String>? = null,
    )

    /** What a finished run tells the session. [status] is the loop's own ending, not a sentence. */
    data class Finished(
        val runId: String,
        val status: MikaTaskState,
        val answer: String?,
        val reason: String?,
        val stoppedAtMs: Long?,
        val actions: List<GateScreenPort.GateAction>,
        /** Non-null when the host itself ended the run: display lost, app closed, an empty tree, or an escaped app. */
        val hostEnding: MikaHostEnding? = null,
        /** The host's wire-level rule (`display_lost`, `vd-escape`, `app_closed_by_system`, `empty_tree_no_effect`). */
        val hostDetail: String? = null,
        /** D6/C3: the browser pages this run really showed (URL-bar reads), so the card can cite what opened. */
        val browserSources: List<dev.pocketagent.agent.mika.capabilities.BrowserSource> = emptyList(),
        val ownerFinished: Boolean = false,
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
    private val sendSettlement = SendSettled()

    /**
     * F5C item 6: the last observation the port was handed, for the observe trace.
     *
     * The port is where the loop reads the screen, so this is the same frame the model acted on. Written by the
     * port's own `observe` lambda (which runs on the loop's coroutine) and read when that read's tool result comes
     * back, so the trace's three stages belong to one read rather than to whatever the screen is doing now.
     */
    @Volatile
    private var lastRead: dev.pocketagent.contracts.Observation? = null
    @Volatile private var ownerFinished = false

    /** F5C item 6: writes this run's observation rows, one per read whose tool result reaches the bridge. */
    private val observeTrace = MikaObserveTrace(options.observeTrace)

    /** D6/C3: the tool-facing browser port for this run, so its recorded URL-bar sources reach [Finished]. */
    private var browserPort: dev.pocketagent.agent.mika.capabilities.BrowserScreenPort? = null

    /**
     * Review #3 (c): the engine a successful `open_app` switch moved this run to, or null before any switch.
     *
     * Every later read and submit uses this engine's backend and gate, not the one that was built for the app the
     * run left. Null is the ordinary first segment and every test without a rebind seam.
     */
    @Volatile
    private var boundEngine: dev.pocketagent.engine.ApprovalEngine? = null

    /** F12: the last tool the model called, including tools that never reach the port (end_not_done, hand_to_user). */
    @Volatile
    private var lastTool: String? = null

    /** What the run ended with, once it has. Read by an inline caller that wanted the outcome, not a handle. */
    @Volatile
    private var finished: Finished? = null

    /** The loop currently running, so a host fact found while waiting can stop it. */
    @Volatile
    private var currentLoop: AgentLoop? = null

    /** A host decision waits here when it is made off the loop's coroutine (the owner wait); read after it ends. */
    @Volatile
    private var pendingHalt: MikaHalt? = null

    /** F3: "handled it" on an unchanged screen is the old loop's mechanical bound, not a new counter. */
    private val handledUnchanged = MechanicalBudget()

    @Volatile
    private var activeInbox: RunInbox? = null

    private val thoughtBuffer = StringBuilder()
    private val announcedToolCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val runRecord = dev.pocketagent.engine.RunRecord(clock = options.clock)
    private var safeFrameCount = 0
    private var totalLlmMs = 0L
    private var totalActionWaitMs = 0L

    /**
     * F13: Delivers mid-run owner guidance into Mika's [RunInbox] without cancelling or interrupting
     * an active `DispatchGate` physical submission.
     */
    fun steer(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || stopping.get()) return false
        val inbox = activeInbox ?: return false
        inbox.steer(options.runId, trimmed)
        return true
    }

    /**
     * F13: Publishes incremental reasoning deltas onto the task card's live [RunUiEvent.Thought] stream.
     */
    fun publishReasoningPiece(piece: String) {
        if (piece.isEmpty() || stopping.get()) return
        val snapshot = synchronized(thoughtBuffer) {
            thoughtBuffer.append(piece)
            thoughtBuffer.toString()
        }
        publish(
            RunUiEvent.Thought(
                runId = options.runId,
                seq = nextSeq(),
                atMs = options.clock(),
                text = snapshot,
            ),
        )
    }

    /** Stops this attempt's thinking timer and preserves the complete reasoning returned by the model. */
    fun onModelTurnCompleted(event: MikaTraceEvent) {
        if (event.runId == options.runId && !stopping.get()) {
            closeThought(options.clock(), event.reasoning)
        }
    }

    private fun closeThought(atMs: Long, finalText: String? = null) {
        val text = synchronized(thoughtBuffer) {
            val complete = finalText?.takeIf { it.isNotBlank() } ?: thoughtBuffer.toString()
            thoughtBuffer.setLength(0)
            complete
        }
        if (text.isNotEmpty()) publish(RunUiEvent.Thought(runId = options.runId, seq = nextSeq(), atMs = atMs, text = text, done = true))
    }

    private fun announceToolCall(callId: String, name: String, atMs: Long, summary: String = "") {
        if (!announcedToolCalls.add(callId)) return
        lastTool = "$callId/$name"
        publish(RunUiEvent.ToolCall(options.runId, nextSeq(), atMs, callId, name, summary, ToolOutcome.Running))
        if (!planShownRunning) {
            planShownRunning = true
            if (options.plan.isNotEmpty()) {
                publish(RunUiEvent.Step(options.runId, nextSeq(), atMs, 0, StepUiState.Current))
            }
        }
    }

    private fun logTiming(line: String) {
        DisplayPlanningView.logger(line)
        options.onStageTimingLog?.let { cb -> runCatching { cb(line) } }
    }

    /** Starts the run on [scope]; the returned handle is what the session keeps for stop and for its timeline. */
    fun start(scope: CoroutineScope): Handle {
        check(started.compareAndSet(false, true)) { "a run starts once" }
        val port = createPort()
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
        val port = createPort()
        return try {
            runLoop(port, options.clock())
            finished ?: Finished(options.runId, MikaTaskState.Cancelled, null, null, options.clock(), port.actions.toList())
        } finally {
            // A cancelled loop leaves runLoop through CancellationException, which already published the ending and
            // recorded the outcome; nothing may be thrown from the finally itself.
            runCatching { stopInFlight(port) }
        }
    }

    /**
     * The one port a run talks to the phone through, with the host's own checks in front of every read.
     *
     * The guard needs the port's recorded actions to count taps that changed nothing, and the port needs the guard
     * for its reads; the small holder breaks that cycle without a second observation path.
     */
    private fun createPort(): GateScreenPort {
        fun bindPixels(engine: ApprovalEngine) {
            engine.installPixelObservationEnricher { raw ->
                kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    OcrObservation.enrich(raw, options.media) ?: if (options.media.lastCaptureRefusal() == "vd_frame_stale") {
                        raw.copy(elements = emptyList(), ocrInput = null, channel = OcrObservation.CHANNEL, treeProblem = "vd_frame_stale")
                    } else raw
                }
            }
        }
        bindPixels(options.engine)
        val holder = arrayOfNulls<GateScreenPort>(1)
        val guard = MikaHostGuard(
            displayId = options.displayId,
            pkg = options.pkg,
            displayExists = options.displayExists,
            handedOver = options.handedOver,
            listTasks = options.listTasks,
            moveTask = options.moveTask,
            observe = { observationForRun() },
            clock = options.clock,
            actions = { holder[0]?.actions?.toList().orEmpty() },
            log = { line -> DisplayPlanningView.logger(line) },
            // An empty tree is the OCR fallback's input, not an ending: the port names the reason if the picture
            // has no text either.
            ocrFallback = true,
            ownUiInFront = options.ownUiInFront,
            stepAsideOwnUi = options.stepAsideOwnUi,
        )
        val port = GateScreenPort(
            engine = options.engine,
            displayId = options.displayId,
            packageName = options.pkg,
            runId = options.runId,
            clock = options.clock,
            observe = { guard.read().also { lastRead = it; observeTrace.read(it) } },
            latestStamp = { latestStampForRun() },
            onAction = { action -> publishAction(action) },
            waiter = ScreenQuietWaiter(contentVersion = options.contentVersion),
            // One launch seam: MSP's cancellable, cold-aware launcher when the host gives one (else CAP-3's), then the
            // review #3 (c) rebind so a send in the new app is judged by that app's engine, never the one it left.
            launchApp = { pkg: String, cold: Boolean ->
                val opened = options.openApp?.invoke(pkg, cold) ?: options.launchApp(pkg, cold)
                val rebuild = options.rebuildEngineFor
                when {
                    !opened -> false
                    rebuild == null -> true
                    else -> {
                        val next = runCatching { rebuild(pkg) }.getOrNull()
                        if (next == null) {
                            DisplayPlanningView.logger("mika-launch rebind failed pkg=$pkg")
                            false
                        } else {
                            holder[0]?.rebind(next, pkg)
                            DisplayPlanningView.logger("mika-launch rebind pkg=$pkg engine=ok")
                            true
                        }
                    }
                }
            },
            // CAP-3's live list when the host gives one, else MSP's list captured at task start: one source for the model.
            installedApps = { options.listApps().ifEmpty { options.installedApps } },
            media = options.media,
            observeLight = options.observeLight ?: { guard.read() },
            // The frame's OCR becomes the read only when the tree has no elements; a real tree always wins.
            enrich = { obs -> OcrObservation.enrich(obs, options.media) },
            ocrFallback = true,
            settleSend = options.settleSend?.let { callback ->
                { approval: Approval, before: Observation, after: Observation? ->
                    sendSettlement.wrap { _, start, end -> callback(approval, start, end) }(
                        approval.approvalId, before, after,
                    )
                }
            },
            defaultSmsPackage = options.defaultSmsPackage,
            dismissPopups = true,
            onSafeFrame = { safeFrameCount++ },
            onRebind = { next, pkg ->
                bindPixels(next)
                boundEngine = next
                guard.updatePackage(pkg)
            },
            initialLaunchFailedPkg = options.pkg.takeIf { options.initialLaunchFailed && it.isNotBlank() },
            readOnlyTask = ReadOnlyTaskPolicy.isReadOnlyInspection(options.ownerInstruction ?: options.goal),
            readNextAlarm = options.readNextAlarm,
            onUnsettledSendAttempt = { reason -> sendSettlement.noteUnsettledAttempt(reason) },
            commerceReadOnly = CommerceReadOnlyGuard.requested(options.ownerInstruction ?: options.goal),
        )
        holder[0] = port
        return port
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
        logTiming("mika-start run=${options.runId} pkg=${options.pkg} display=${options.displayId} mode=${options.mode}")
        publish(
            RunUiEvent.Started(
                runId = options.runId, seq = nextSeq(), atMs = startedAt,
                title = options.goal, app = options.app, plan = options.plan, taskRowId = options.taskRowId,
            ),
        )
        options.plan.forEachIndexed { i, _ ->
            publish(RunUiEvent.Step(options.runId, nextSeq(), startedAt, i, dev.pocketagent.agent.runui.StepUiState.Pending))
        }
        if (finishDatedAlarm(port, startedAt)) return
        if (!options.expectsSend && options.attachmentParts.isEmpty() &&
            ReadOnlyTaskPolicy.isAutoRotateOnly(options.ownerInstruction ?: options.goal)
        ) {
            val answer = options.readAutoRotate?.invoke()
            logTiming("mika-local-read run=${options.runId} setting=auto_rotate available=${answer != null}")
            if (options.stopped()) {
                finish(MikaTaskState.Cancelled, null, null, startedAt, port)
                return
            }
            if (answer != null) {
                finish(MikaTaskState.Succeeded(answer), answer, null, startedAt, port)
                return
            }
        }
        // D6/C1: the model-facing port is the gated V-28 action plus the AlarmManager readback; the run's own port
        // stays raw for Stop and the observation guards. C4: the sandbox port comes from the session's options.
        val toolScreen: com.wangzan101.mika.core.uistate.ScreenPort = TimedScreenPort(
            options.readNextAlarm?.let { read -> AlarmReadbackPort(port, read) } ?: port,
            log = { DisplayPlanningView.logger(it) },
        )
        // D6/C3: the browser App route rides the same one chain; the open callback is the host's task-display launch
        // (not SystemIntent.OpenLink), and the URLs the browser really showed are recorded from its URL bar.
        val browserActions = options.browserOpen?.let { open ->
            dev.pocketagent.agent.mika.capabilities.MikaBrowserActions(
                open = { url, pkg ->
                    val result = open(url, pkg)
                    // A browser that is really in front is a different app for the gate: the approval snapshot,
                    // target package and conversation ref must follow it, exactly as `open_app` does. Opening the
                    // page without this leaves the next tap judged against the app the run left.
                    val rebuild = options.rebuildEngineFor
                    if (result is com.wangzan101.mika.core.uistate.ActionResult.Ok && rebuild != null) {
                        val next = runCatching { rebuild(pkg) }.getOrNull()
                        if (next == null) {
                            com.wangzan101.mika.core.uistate.ActionResult.Failed(
                                "rebind_failed",
                                "$pkg is in front but the gate could not be rebound to it; observe the screen before acting.",
                            )
                        } else {
                            port.rebind(next, pkg)
                            result
                        }
                    } else {
                        result
                    }
                },
                share = options.shareText ?: { pkg, text -> toolScreen.shareText(pkg, text) },
                clock = options.clock,
            )
        }
        val dispatchScreen: com.wangzan101.mika.core.uistate.ScreenPort = browserActions
            ?.let { actions ->
                dev.pocketagent.agent.mika.capabilities.BrowserScreenPort(toolScreen, actions)
                    .also { browserPort = it }
            }
            ?: toolScreen
        val resolvedSkills = options.skills
            ?: dev.pocketagent.agent.mika.capabilities.defaultBundledCatalog(options.personalSkills)
        val resolvedKnowledge = options.knowledge
            ?: com.wangzan101.mika.core.knowledge.KnowledgeStore(
                dev.pocketagent.agent.mika.capabilities.MikaExtraKnowledge.withHostEntries(
                    com.wangzan101.mika.core.knowledge.KnowledgeStore.loadBundled(),
                ),
            )
        val resolvedVisionService = options.vision
        val resolvedVisionEnabled = options.visionEnabled && options.capabilities.vision
        val compact = options.flags.compactContext
        val goalLower = options.goal.lowercase()
        val needsAlarmTools = ALARM_GOAL_CUES.any { it in goalLower }
        val needsCalendarTools = CALENDAR_GOAL_CUES.any { it in goalLower }
        val needsSkillCatalogTools = SKILL_GOAL_CUES.any { it in goalLower }
        val effectiveDisabledTools = buildSet {
            addAll(options.disabledTools)
            add("spawn_agent")
            // A text-only main model cannot view screenshots; withhold `phone_screenshot` so it does not spend a turn
            // calling it and getting `save_path_required` when the folder-only sandbox adapter is attached.
            if (!resolvedVisionEnabled) {
                add("phone_screenshot")
                if (resolvedVisionService == null) {
                    add("view_image")
                }
            }
            // The host's folder-only sandbox adapter does not back Linux shell commands (`exitCode = 126`) or export.
            if (options.sandbox is dev.pocketagent.agent.mika.capabilities.MikaSandboxPortAdapter) {
                add("run_command")
                add("run_bundled_script")
                add("share_file")
            }
            if (compact) {
                addAll(COMPACT_HARD_DISABLED_TOOLS)
            }
        }
        val effectiveDeferredTools = if (!compact) emptySet() else buildSet {
            addAll(COMPACT_DEFERRED_TOOLS)
            if (!needsAlarmTools) {
                add("phone_set_alarm")
                add("phone_set_timer")
                add("phone_show_alarms")
            }
            if (!needsCalendarTools) {
                add("phone_add_calendar_event")
            }
            if (!needsSkillCatalogTools) {
                add("skill_search")
                add("skill_read")
                add("skill_save")
                add("knowledge_search")
                add("knowledge_read")
            }
            removeAll(effectiveDisabledTools)
        }
        val extraGuides = if (!compact) emptyList() else listOf(
            com.wangzan101.mika.core.general.OnDemandGuide(
                id = "guide:summary_table",
                summary = "4-section mobile portrait comparison table template for prices, benchmarks, and 12306 train schedules",
                content = { StructuredSummaryPrompt.SUMMARY_TEMPLATE_GUIDANCE.trim() },
            ),
            com.wangzan101.mika.core.general.OnDemandGuide(
                id = "guide:slider_scale",
                summary = "1-based slider/font/display scale counting rules",
                content = { StructuredSummaryPrompt.SCALE_AND_POSITION_GUIDANCE.trim() },
            ),
        )
        val tools = toolDispatcher(
            dispatchScreen,
            visionEnabled = resolvedVisionEnabled,
            skills = resolvedSkills,
            vision = resolvedVisionService,
            inlineScreen = options.flags.inlineScreen,
            adaptiveVision = options.flags.adaptiveVision,
            disabledTools = effectiveDisabledTools,
            sandbox = options.sandbox,
            deepLinks = options.flags.deepLinks,
            memory = options.memoryStore,
            personalSkills = options.personalSkills,
            runRecords = options.runRecords,
            webSearch = options.webSearch,
            compactContext = compact,
            deferredTools = effectiveDeferredTools,
            extraGuides = extraGuides,
        )
        // P0-1 (speed review): whenever the host has already pre-launched the target app (pkg non-empty and launch
        // did not fail), pre-expand the phone group before building the system prompt and making the first model
        // call — regardless of compact mode — so turn 1 always exposes phone_observe/tap/type/scroll and includes
        // both the phone guide and handover safety rules.
        if (options.pkg.isNotBlank() && !options.initialLaunchFailed) tools.expand("phone")
        // C5: one learning sink per run over the session's route store, composed with the card/evidence bridge so
        // both see the same events. The matcher is only built for a replay-enabled run; record-only runs do not
        // offer a route back.
        val bridgeSink = EventBridge()
        val routeLearning = options.routeStore?.let { store ->
            dev.pocketagent.agent.mika.capabilities.MikaRouteLearning(
                goal = options.goal,
                runId = options.runId,
                store = store,
                tools = tools.index,
                clock = options.clock,
                recordEnabled = { options.routeRecordEnabled },
            )
        }
        val runSink: com.wangzan101.mika.core.record.RunSink = if (routeLearning == null) {
            bridgeSink
        } else {
            object : com.wangzan101.mika.core.record.RunSink {
                override fun event(e: com.wangzan101.mika.core.record.RunEvent) {
                    // Learning first: it owns nothing but the event list, and the bridge publishes to the card.
                    routeLearning.event(e)
                    bridgeSink.event(e)
                }

                override fun media(mediaId: Int, png: ByteArray) = bridgeSink.media(mediaId, png)
            }
        }
        val routes = if (options.routeReplayEnabled && routeLearning != null) {
            routeLearning.matcher(options.model)
        } else {
            null
        }
        // F5C item 4: the model's call id, not the target ref, is what an action is recorded under. The dispatcher
        // knows it as it starts each call; the port reads it when it builds the request, which is inside that call.
        tools.onCallId = { id -> port.currentCallId = id }
        val smsDraft = if (options.persistSmsDraft) {
            SmsDraftCompletion(
                goal = options.goal,
                packageName = options.pkg,
                observe = options.observe,
                defaultSmsPkg = options.defaultSmsPackage(),
                context = options.androidContext,
            ) { port.back() }
        } else null
        val resolvedVerifier = options.verifier ?: com.wangzan101.mika.core.verify.Verifier(
            textModel = options.model,
            visionModel = null,
            ops = dev.pocketagent.agent.mika.capabilities.AndroidImageOps,
        )
        val installedForMissing = options.listApps().ifEmpty { options.installedApps }
            .map { (pkg, label) -> dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp(pkg, label) }
        val missingTarget = options.missingTargetApp ?: if (options.pkg.isBlank() && installedForMissing.isNotEmpty()) {
            dev.pocketagent.agent.knowledge.AppNameResolver.resolveMissingFromSentence(
                sentence = options.goal,
                installed = installedForMissing,
            )
        } else {
            null
        }
        val matchedAtStart = buildList {
            resolvedKnowledge.matchTask(options.goal, Int.MAX_VALUE, options.installedApps).forEach { add(it.name) }
            if (options.pkg.isNotBlank()) {
                resolvedKnowledge.byPackage(options.pkg)?.name?.takeIf { it !in this }?.let { add(it) }
            }
        }
        logTiming(
            "appskill-match run=${options.runId} pkg=${options.pkg.ifBlank { "none" }} " +
                "matched=${if (matchedAtStart.isEmpty()) "none" else matchedAtStart.joinToString(",")}",
        )
        val loop = AgentLoop(
            model = options.model,
            tools = tools,
            basePrompt = basePromptWithApps(missingTarget),
            knowledge = resolvedKnowledge,
            extraKnowledgePackages = listOfNotNull(options.pkg.takeIf { it.isNotBlank() }),
            onToolStarted = { callId, name -> announceToolCall(callId, name, options.clock()) },
            skills = resolvedSkills,
            recommendSkills = !compact || needsSkillCatalogTools,
            memory = options.memoryStore,
            verifier = resolvedVerifier,
            streamReplies = true,
            // tt 11-30: Mika's own product path runs with this off (TaskRun.kt). On, every answer after a tap paid a
            // second model call (41 s on the emulator) whose JSON verdict streamed into the chat as a bubble.
            reviewFinalAnswer = false,
            intentJudge = options.intentJudge,
            beforeAccept = {
                if (ownerFinished) com.wangzan101.mika.core.agent.BeforeAccept.Accept
                else smsDraft?.check() ?: com.wangzan101.mika.core.agent.BeforeAccept.Accept
            },
            // A step budget is the host's, not the loop's default: a screen loop that never ends is a run the owner
            // has to kill, and Mika's own default is meant for a supervised agent.
            maxSteps = options.maxSteps,
            sink = runSink,
            // C5: a replay-enabled run gets the matcher; `flags.replay` also makes the loop capture route targets.
            routes = routes,
            // Align with upstream Mika RetryPolicy (3 exponential-backoff retries with jitter), bounded by a 45s
            // per-task wait cap so transient network drops or slow TTFB spikes recover cleanly without stalling runs.
            retry = RetryPolicy(maxRetries = 3, baseMs = 1_000L, maxBackoffMs = 6_000L, taskWaitBudgetMs = 45_000L),
            flags = options.flags,
            clock = options.clock,
            // C4/C6: the same installed list the old planner puts in its prompt, for Mika's knowledge matching and
            // app-name labels. The prompt block above is what the model reads; this is what the loop's own matching
            // uses, and both come from one sorted list so they cannot disagree.
            installedApps = { options.installedApps },
            // W2a: the loop's internal input/confirm timeouts are only the backstop. When an owner card exists, the
            // session's wait ends first (by [OWNER_TIMEOUT_GRACE_MS]) so a timeout becomes the specific ending below
            // instead of Mika's tool-level no-answer that keeps the card up after the loop has moved on.
            inputTimeoutMs = if (options.waitForOwner != null) {
                options.handoverTimeoutMs + OWNER_TIMEOUT_GRACE_MS
            } else {
                AgentLoop.DEFAULT_INPUT_TIMEOUT_MS
            },
            confirmTimeoutMs = if (options.waitForOwner != null) {
                options.handoverTimeoutMs + OWNER_TIMEOUT_GRACE_MS
            } else {
                null
            },
        )
        currentLoop = loop
        // F5C item 5: the loop's own state is the trace's turn. Bound here, before the first model call, so even
        // that call's row names the step it belongs to.
        options.turnSource?.bind { loop.state.value }
        // F2/F3: `hand_to_user` waits inside the loop; the session's own wait port is how the card learns the concrete
        // reason and how "handled it" comes back. Without it the loop would wait for an answer nobody can send.
        val inbox = RunInbox()
        activeInbox = inbox
        try {
            coroutineScope {
                val ownerWatcher = if (options.waitForOwner != null) {
                    launch { watchOwner(loop, inbox) }
                } else {
                    null
                }
                val ending: MikaTaskState = try {
                // RunSpec carries the conversation's earlier turns into Mika's own pinned context block (G3a), so
                // "现在再试一下" resolves against what this conversation already said; the goal itself is the task
                // message and is never compressed away.
                val result = loop.run(
                    RunSpec(
                        id = RunId(options.runId),
                        goal = options.goal,
                        threadId = options.runId,
                        priorTurns = options.priorTurns,
                        memory = options.memory,
                        attachmentParts = options.attachmentParts,
                    ),
                    inbox,
                )
                // Opening or operating a different app cannot resolve a required package's failed launch.
                val unresolvedPkg = port.unresolvedNotInstalledPkg()
                    ?: missingTarget?.first?.takeUnless(port::interactedWith)
                val normalized = if (result is MikaTaskState.Succeeded && unresolvedPkg != null) {
                    val label = missingTarget?.takeIf { it.first == unresolvedPkg }?.second ?: "Target app"
                    val fallbackReason = "$label ($unresolvedPkg) is not installed on this phone"
                    MikaTaskState.Failed(result.answer.trim().ifBlank { fallbackReason }, FailKind.GaveUp)
                } else {
                    result
                }
                // Mika's last-step conclusion deliberately skips beforeAccept; it still cannot turn a missing
                // persisted SMS draft into Done when its step budget is exhausted.
                val effectiveExpectsSend = options.expectsSend ||
                    dev.pocketagent.agent.SendIntentDetector.expectsMessageSend(options.ownerInstruction ?: options.goal, false)
                val receipt = if (normalized is MikaTaskState.Succeeded) {
                    sendSettlement.verdict(LoopResult.Done(normalized.answer, ownerFinished = ownerFinished), effectiveExpectsSend)
                } else null
                if (normalized is MikaTaskState.Succeeded && ownerFinished) {
                    normalized.copy(answer = options.ownerFinishedAnswer)
                } else if (normalized is MikaTaskState.Succeeded && smsDraft?.check() is com.wangzan101.mika.core.agent.BeforeAccept.Continue) {
                    MikaTaskState.Failed("sms_draft_not_saved", FailKind.Guard)
                } else if (receipt is LoopResult.HandedBack) {
                    MikaTaskState.Failed(receipt.detail ?: SendSettled.UNCONFIRMED, FailKind.Guard)
                } else normalized
            } catch (e: CancellationException) {
                ownerWatcher?.cancel()
                // A host fact carried as cancellation is not the owner's Stop: it has its own ending and reason.
                val host = pendingHalt ?: (e as? MikaHalt)
                if (host != null) {
                    finish(host, startedAt, port)
                    return@coroutineScope
                }
                finish(MikaTaskState.Cancelled, null, null, startedAt, port)
                throw e
            } finally {
                ownerWatcher?.cancel()
            }
            val host = pendingHalt
            if (host != null) {
                finish(host, startedAt, port)
            } else {
                // C5: only a clean success is Done; a doubtful answer or one with unconfirmed claims is Partial, and
                // the learning gate decides the rest from the ending itself.
                routeLearning?.finish(
                    ending,
                    when {
                        ending is com.wangzan101.mika.core.agent.TaskState.Succeeded &&
                            !ending.doubtful && ending.unconfirmed.isEmpty() ->
                            com.wangzan101.mika.core.agent.RunOutcome.Done
                        ending is com.wangzan101.mika.core.agent.TaskState.Succeeded ->
                            com.wangzan101.mika.core.agent.RunOutcome.Partial
                        ending is com.wangzan101.mika.core.agent.TaskState.Cancelled ->
                            com.wangzan101.mika.core.agent.RunOutcome.Unknown
                        else -> com.wangzan101.mika.core.agent.RunOutcome.NotPossible
                    },
                )
                finish(ending, answerOf(ending), reasonOf(ending), startedAt, port)
            }
        }
        } finally {
            activeInbox = null
        }
    }

    /** A dated alarm can only go through the checked native action or be handed back. No Clock editor is driven. */
    private suspend fun finishDatedAlarm(port: ScreenPort, startedAt: Long): Boolean {
        val goal = options.ownerInstruction ?: return false
        if (options.expectsSend || options.attachmentParts.isNotEmpty()) return false
        val now = Instant.ofEpochMilli(options.clock()).atZone(ZoneId.systemDefault())
        val request = DatedAlarmRequest.parse(goal, now.toLocalDate())
        if (request == null && !DatedAlarmRequest.looksDated(goal)) return false

        fun handBack(code: String, key: TextKey, vararg args: Any) {
            val reason = options.datedAlarmTexts.text(key, *args)
            finish(MikaTaskState.Failed(reason, FailKind.GaveUp), null, reason, startedAt, port, hostDetail = code)
        }
        if (options.stopped()) {
            finish(MikaTaskState.Cancelled, null, null, startedAt, port)
            return true
        }
        if (request == null) {
            handBack("alarm_details_required", TextKey.AlarmDetailsRequired)
            return true
        }
        val refusal = SystemIntents.alarmDateRefusal(request.intent(), now)
        if (refusal != null) {
            when {
                refusal != Refusal.AlarmDateRequiresUi -> handBack(refusal.wire, IntentCopy.key(refusal))
                request.date == now.toLocalDate().plusDays(1) &&
                    now.toLocalTime().isBefore(request.time) &&
                    now.zone.rules.getValidOffsets(now.toLocalDate().atTime(request.time)).size == 1 &&
                    now.zone.rules.getValidOffsets(request.date.atTime(request.time)).size == 1 ->
                    handBack(refusal.wire, TextKey.AlarmTomorrowTryLater, request.displayTime, request.time.toString())
                else -> handBack(refusal.wire, TextKey.AlarmDateManual, request.displayTime)
            }
            return true
        }
        val result = try {
            port.systemAction(request.action())
        } catch (halt: MikaHalt) {
            finish(halt, startedAt, port)
            return true
        } catch (cancelled: CancellationException) {
            finish(MikaTaskState.Cancelled, null, null, startedAt, port)
            throw cancelled
        } catch (_: Exception) {
            handBack("alarm_readback_unconfirmed", TextKey.AlarmLocalUnconfirmed, request.displayTime)
            return true
        }
        val requiredAt = request.date.atTime(request.time).atZone(now.zone).toInstant().toEpochMilli()
        val code = (result.result as? ActionResult.Failed)?.reason
        when {
            code == Refusal.AlarmDateRequiresUi.wire ->
                handBack(Refusal.AlarmDateRequiresUi.wire, TextKey.AlarmDateManual, request.displayTime)
            result.result is ActionResult.Ok && result.alarmReadable && result.droppedFields.isEmpty() &&
                result.nextAlarmAfter == requiredAt && result.nextAlarmAfter != result.nextAlarmBefore -> {
                val key = if (request.label == null) TextKey.AlarmLocalVerified else TextKey.AlarmLocalVerifiedWithLabel
                val answer = options.datedAlarmTexts.text(key, request.displayTime)
                logTiming("mika-local-alarm run=${options.runId} result=verified")
                finish(MikaTaskState.Succeeded(answer), answer, null, startedAt, port)
            }
            code == "alarm_label_requires_ui" ->
                handBack("alarm_label_requires_ui", TextKey.AlarmDateManual, request.displayTime)
            else -> handBack("alarm_readback_unconfirmed", TextKey.AlarmLocalUnconfirmed, request.displayTime)
        }
        return true
    }

    /**
     * C4/C6: Mika's base prompt plus the phone's installed apps, as `label = package` lines.
     *
     * The old planner sends this list as data with a header ("choose a package only from this list") so the model
     * cannot deny an app that is on the phone. It is the same rendered list (`installedAppLines`), one heading, and
     * no cap: a truncated list is what made the model say Taobao was not installed.
     */
    private fun basePromptWithApps(missingTarget: Pair<String, String>? = null): String {
        val compact = options.flags.compactContext
        val apps = if (compact) selectCompactInstalledApps(options.installedApps, options.goal, options.pkg) else options.installedApps
        val launchHint = when {
            options.pkg.isNotBlank() && options.initialLaunchFailed -> {
                val label = options.app.ifBlank { options.pkg }
                "\n\nTarget app note: The host attempted to launch $label (${options.pkg}) before the loop, but it did not stay in front (it may have crashed on startup). Try phone_launch_app at most 1-2 times; if it still fails to open, immediately call end_not_done with a clear reason in the user's language."
            }
            options.pkg.isNotBlank() -> {
                val label = options.app.ifBlank { options.pkg }
                "\n\nTarget app note: $label (${options.pkg}) has already been launched in front by the host. Start by inspecting the current screen (phone_observe) instead of calling phone_launch_app again unless you need a different app."
            }
            missingTarget != null -> {
                "\n\nMissing target app note: The requested app ${missingTarget.second} (${missingTarget.first}) is NOT installed on this phone. Do NOT call phone_launch_app or phone_list_apps and do NOT reply with plain text as if done; immediately call end_not_done with a clear explanation in the user's language stating that the app is not installed."
            }
            else -> ""
        }
        val directTargetHint = if (compact && options.pkg.isBlank() && missingTarget == null && options.installedApps.isNotEmpty()) {
            val resolved = dev.pocketagent.agent.knowledge.AppNameResolver.resolveFromSentence(
                sentence = options.goal,
                installed = options.installedApps.map { (p, l) ->
                    dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp(p, l)
                },
            ) as? dev.pocketagent.agent.knowledge.AppNameResolver.Result.Resolved
            resolved?.let { r ->
                val lbl = r.label?.ifBlank { r.pkg } ?: r.pkg
                "\n\nDirect launch hint: Target app is $lbl (${r.pkg}). Call phone_launch_app(package=\"${r.pkg}\") directly; do NOT call phone_list_apps first."
            }.orEmpty()
        } else ""
        val alarmHint = if (compact && ALARM_GOAL_CUES.any { it in options.goal.lowercase() }) {
            "\n\nAlarm shortcut: Call phone_set_alarm once with the exact 24h hour/minute, label, and date (YYYY-MM-DD when specified). Never pass repeating days for a one-time alarm. If the timestamp is verified, report it directly and say the label was supplied to Clock if labelSubmitted=true. Only inspect the label when explicitly requested. If the timestamp remains unverified, check phone_show_alarms once; do not set the same alarm again. If the shortcut cannot represent the requested date, stop and hand back to the owner. Do not open a Clock editor or change the date or repeat schedule."
        } else ""
        val summaryGuidance = StructuredSummaryPrompt.forRun(
            hasWebSearch = options.webSearch != null,
            goal = options.goal,
            compact = compact,
        )
        return buildString {
            append(MIKA_BASE_PROMPT)
            append(launchHint)
            append(directTargetHint)
            append(alarmHint)
            append("\n\n")
            append(summaryGuidance)
            if (apps.isNotEmpty()) {
                val header = if (compact && apps.size < options.installedApps.size) {
                    "\n\nInstalled apps (key/matched subset, label = package; call phone_launch_app directly, or phone_list_apps only if needed):\n"
                } else {
                    "\n\nApps installed on this phone (complete list, label = package); call phone_launch_app directly with a package from this list without calling phone_list_apps first:\n"
                }
                append(header)
                apps.forEach { (pkg, label) -> append("- ").append(label).append(" = ").append(pkg).append('\n') }
            }
        }.trimEnd()
    }

    /**
     * W2a: every Mika wait on a person goes through the session's own owner wait.
     *
     * Three states, one card vocabulary:
     *  - `WaitingTakeover` (`hand_to_user`) — a hand-over card, its kind from the model's reason and its detail from
     *    the model's message ([takeOver][WaitForOwner.takeOver]);
     *  - `WaitingInput` (`ask_user`) — the model's own words and options ([ask][WaitForOwner.ask]); a tapped option
     *    arrives through `answerOwner(waitKey, text)` and free text through the composer, both as [OwnerAnswer.Said];
     *  - `WaitingConfirmation` (`request_confirmation`) — the session renders the declared purchase as a question
     *    with two choices, and the answer becomes Mika's `ConfirmChoice` on the same run.
     *
     * The answers go back through the loop's own [RunInbox] and its `askId`, so a button for an older card cannot
     * answer a newer ask. Stop cancels the collect and the loop together; skip and timeout end the run with their own
     * reason rather than leaving a task frozen on a person who has gone.
     */
    private suspend fun watchOwner(loop: AgentLoop, inbox: RunInbox) {
        val wait = options.waitForOwner ?: return
        loop.state.collect { state ->
            when (state) {
                is MikaTaskState.WaitingTakeover -> handleTakeover(loop, inbox, state, wait)
                is MikaTaskState.WaitingInput -> handleQuestion(loop, inbox, state, wait)
                is MikaTaskState.WaitingConfirmation -> handleConfirmation(loop, inbox, state, wait)
                else -> Unit
            }
        }
    }

    private suspend fun handleTakeover(
        loop: AgentLoop,
        inbox: RunInbox,
        state: MikaTaskState.WaitingTakeover,
        wait: WaitForOwner,
    ) {
        // A later state change (or Stop) cancels this collect, and the answer is then dropped with it.
        // A hand-over, not a question: the model's message is the card's detail, while the kind comes from the
        // reason ("login" opens a take-over card; an unnamed reason opens the blocked card). Passing it as a
        // question would offer Answer/Skip/Cancel and no way to take the screen.
        val answer = ownerAnswer {
            DisplayPlanningView.logger("mika-owner-takeover reason=${state.reason}")
            wait.takeOver(
                reason = humanReasonOf(state.reason),
                detail = state.message,
                timeoutMs = options.handoverTimeoutMs,
            )
        }
        val back = handBackFor(answer, state)
        ownerFinished = back.userFinished
        if (answer != null) returnAfterAnswer()
        inbox.send(RunInput.HandBack(back, loop.activeAsk?.askId))
    }

    private suspend fun handleQuestion(
        loop: AgentLoop,
        inbox: RunInbox,
        state: MikaTaskState.WaitingInput,
        wait: WaitForOwner,
    ) {
        // The model's own words, its options, and the session's Question card: the same one the old loop opens.
        val answer = ownerAnswer {
            DisplayPlanningView.logger("mika-owner-question options=${state.options.orEmpty().size}")
            wait.ask(state.prompt, options.handoverTimeoutMs, state.options.orEmpty())
        }
        when (answer) {
            is OwnerAnswer.Said -> {
                returnAfterAnswer()
                inbox.send(RunInput.Answer(answer.text, loop.activeAsk?.askId))
            }
            null -> haltAndStop(MikaHalt(MikaHostEnding.OwnerTimeout, "owner_timeout"))
            // Handled/FinishedMyself are not available on a Question card; if a host sends one anyway it is not an
            // answer, and continuing with a guessed answer is worse than ending.
            else -> haltAndStop(MikaHalt(MikaHostEnding.OwnerSkipped, "owner_skipped"))
        }
    }

    private suspend fun handleConfirmation(
        loop: AgentLoop,
        inbox: RunInbox,
        state: MikaTaskState.WaitingConfirmation,
        wait: WaitForOwner,
    ) {
        val rendered = options.confirmationQuestion?.invoke(state.request) ?: return
        val (question, choices) = rendered
        val answer = ownerAnswer {
            DisplayPlanningView.logger("mika-owner-confirm action=${state.request.action} app=${state.request.app}")
            wait.ask(question, options.handoverTimeoutMs, choices)
        }
        when (answer) {
            is OwnerAnswer.Said -> {
                // A tapped choice arrives verbatim; free text is accepted only when it is an unambiguous yes.
                val yes = answer.text == choices.firstOrNull() || ConfirmWords.isYes(answer.text)
                returnAfterAnswer()
                inbox.send(RunInput.Confirm(if (yes) ConfirmChoice.Once else ConfirmChoice.Deny, loop.activeAsk?.askId))
            }
            null -> haltAndStop(MikaHalt(MikaHostEnding.OwnerTimeout, "owner_timeout"))
            else -> haltAndStop(MikaHalt(MikaHostEnding.OwnerSkipped, "owner_skipped"))
        }
    }

    /**
     * B2 (11-29 walk): the run goes on after an answer, so the app it was on comes back from behind Miodo first.
     *
     * The app is the one in front on the run's last read, not the planned target: the run may have moved. A run
     * that never read a screen has no app to return to.
     */
    private suspend fun returnAfterAnswer() {
        val seam = options.returnToApp ?: return
        val pkg = lastRead?.windows
            ?.lastOrNull { it.type == dev.pocketagent.contracts.WindowType.APPLICATION && !it.ownedByUs }
            ?.pkg ?: return
        val back = try {
            seam(pkg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        DisplayPlanningView.logger("mika-owner-return pkg=$pkg back=$back")
    }

    /**
     * The wait itself, with its failure modes kept apart: a cancellation is Stop and must propagate, while a port
     * that threw is "no answer" and is handled by the caller as one.
     */
    private suspend fun ownerAnswer(block: suspend () -> OwnerAnswer?): OwnerAnswer? = try {
        options.budgetMeter?.pause()
        try { block() } finally { options.budgetMeter?.resume() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DisplayPlanningView.logger("mika-owner-wait failed=${e.javaClass.simpleName}")
        null
    }

    /**
     * What the owner's answer means to Mika's `hand_to_user`, and F3's bound on an unchanged screen.
     *
     * "Handled it" on the screen the step was refused on twice in a row is the measured card that reappears with
     * nothing changed; the same [MechanicalBudget] the old loop uses ends the run with `owner_handled_unchanged`
     * rather than asking again. Before that it tells the model, through the tool result's note, that the screen did
     * not move — so the retry can differ from the attempt that failed.
     */
    private fun handBackFor(answer: OwnerAnswer?, state: MikaTaskState.WaitingTakeover): HandBack {
        if (answer === OwnerAnswer.Handled) {
            val signature = lastRead?.let(ObservationFacts::screenSignature)
            val after = runCatching { options.observe() }.getOrNull()?.let(ObservationFacts::screenSignature)
            if (signature != null && after == signature) {
                val verdict = handledUnchanged.record("owner_handled_unchanged", signature, options.runId, 0)
                if (verdict is MechanicalBudget.Verdict.Stuck) {
                    haltAndStop(MikaHalt(MikaHostEnding.OwnerHandledUnchanged, verdict.reason))
                    return HandBack(HandBackOutcome.aborted)
                }
                return HandBack(HandBackOutcome.complete, note = OWNER_HANDLED_UNCHANGED)
            }
            after?.let(handledUnchanged::recordSuccess)
        }
        return when (answer) {
            OwnerAnswer.Handled -> HandBack(HandBackOutcome.complete, note = OWNER_HANDLED_NOTE)
            OwnerAnswer.FinishedMyself -> HandBack(HandBackOutcome.complete, userFinished = true)
            OwnerAnswer.Skipped -> HandBack(HandBackOutcome.skipped)
            is OwnerAnswer.Said -> HandBack(HandBackOutcome.complete, note = answer.text)
            null -> HandBack(HandBackOutcome.timeout)
        }
    }

    /** The loop waits off its own coroutine here, so stopping it means both cancelling it and leaving the reason. */
    private fun haltAndStop(halt: MikaHalt) {
        pendingHalt = halt
        currentLoop?.cancel()
    }

    /** The old loop's reason names, for the card's kind; "other", "decision" and "access_blocked" have no human kind. */
    private fun humanReasonOf(reason: String): HumanReason? = when (reason) {
        "captcha" -> HumanReason.CAPTCHA
        "login" -> HumanReason.LOGIN
        "payment" -> HumanReason.PAYMENT
        else -> null
    }

    /**
     * The loop's own events, as the card and Grounding see them.
     *
     * One sink rather than two subscriptions: the run's timeline and its evidence are the same events, and two
     * readers of one stream cannot disagree about what happened.
     */
    private data class PendingCallMeta(
        val tool: String,
        val actionText: String?,
        val humanSummary: String,
    )

    private inner class EventBridge : RunSink {
        private var chargedStep = -1
        private val pendingCalls = mutableMapOf<String, PendingCallMeta>()
        override fun event(e: RunEvent) {
            evidence.event(e)
            when (e) {
                    is RunEvent.ModelReply -> {
                        // U1/U9 (tt 11-30): a turn's reasoning ends with its reply. Closing it here gives the card one
                        // thought per turn with a real end, so the status line can say "acting" between turns and
                        // "thought for" adds up real thinking instead of the whole run.
                        closeThought(e.atMs)
                        if (e.step != chargedStep) {
                            chargedStep = e.step
                            options.budgetMeter?.spendTurns()
                        }
                        val stepLlmMs = e.latencyMs + e.retryWaitMs
                        totalLlmMs += stepLlmMs
                        val argsObj = runCatching { org.json.JSONObject(e.argsJson.orEmpty()) }.getOrNull()
                        val humanSummary = humanToolSummary(argsObj)
                        runRecord.step(
                            index = e.step,
                            action = e.tool ?: "answer",
                            target = humanSummary.ifBlank { e.model },
                            durationMs = stepLlmMs,
                            modelCall = dev.pocketagent.engine.RunRecord.ModelCall(
                                model = e.model ?: "",
                                tokensIn = e.inputTokens ?: 0,
                                tokensOut = e.outputTokens ?: 0,
                                latencyMs = e.latencyMs,
                                usageKnown = e.inputTokens != null || e.outputTokens != null,
                                cachedInputTokens = e.cachedTokens ?: 0,
                            ),
                        )
                        e.tool?.let { name ->
                            val callKey = e.toolCallId ?: "$name#${e.step}"
                            val actionText = buildString {
                                listOf("text", "target", "element", "app", "package", "packageName", "query", "url").forEach { key ->
                                    argsObj?.optString(key)?.takeIf { it.isNotBlank() }?.let { v ->
                                        if (isNotEmpty()) append(' ')
                                        append(v)
                                    }
                                }
                            }.takeIf { it.isNotBlank() }
                            pendingCalls[callKey] = PendingCallMeta(tool = name, actionText = actionText, humanSummary = humanSummary)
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
                        totalActionWaitMs += e.durationMs
                        val resultObj = runCatching { org.json.JSONObject(e.resultJson) }.getOrNull()
                        val toolOutcome = outcomeOf(resultObj)
                        if (resultObj?.optBoolean("ok", true) == false) {
                            val code = MikaToolFailure.logCode(resultObj.optString("error"))
                            val cause = MikaToolFailure.logCode(resultObj.optString("cause"))
                            logTiming("mika-tool-failed run=${options.runId} step=${e.step} error=$code cause=$cause")
                        }
                        val callKey = e.callId ?: "${e.tool}#${e.step}"
                        val meta = pendingCalls.remove(callKey)
                        val cleanSummary = meta?.humanSummary?.takeIf { it.isNotBlank() } ?: ""
                        runRecord.step(
                            index = e.step,
                            action = e.tool,
                            target = cleanSummary.takeIf { it.isNotBlank() },
                            effect = toolOutcome.name.lowercase(),
                            durationMs = e.durationMs,
                        )
                        logTiming("mika-step run=${options.runId} step=${e.step} tool=${e.tool} llmMs=$totalLlmMs actionWaitMs=${e.durationMs} waitMs=${e.waitMs}")
                        // Advance the checklist ONLY from verified execution results and observed screen facts.
                        if (options.plan.isNotEmpty()) {
                            val effectKind = resultObj?.optJSONObject("effect")?.optString("kind")?.takeIf { it.isNotBlank() }
                            val screenText = extractScreenEvidence(resultObj)
                            val evidenceStep = StepEvidence(
                                tool = e.tool,
                                succeeded = toolOutcome == ToolOutcome.Committed,
                                effectKind = effectKind,
                                actionText = meta?.actionText,
                                screenText = screenText,
                                expectedPackage = options.pkg,
                            )
                            PlanCursor.advanceVerified(options.plan, planIndex, evidenceStep)?.let { next ->
                                if (next in options.plan.indices) {
                                    publish(RunUiEvent.Step(options.runId, nextSeq(), e.atMs, next, StepUiState.Current))
                                }
                                (planIndex until next).forEach { publish(RunUiEvent.Step(options.runId, nextSeq(), e.atMs, it, StepUiState.Done)) }
                                planIndex = next
                            }
                        }
                        // A result can arrive for a batch child without a live start event.
                        announceToolCall(callKey, e.tool, e.atMs, cleanSummary)
                        publish(
                            RunUiEvent.ToolCall(
                                runId = options.runId, seq = nextSeq(), atMs = e.atMs,
                                callId = callKey, name = e.tool,
                                summary = cleanSummary.ifBlank { summarise(e.resultJson) },
                                outcome = toolOutcome,
                            ),
                        )
                    }
                is RunEvent.TaskEnded -> Unit // finish() publishes the one Ended, with the reason
                else -> Unit
            }
        }
    }

    /** A tool result's three-way outcome, from the gate's status rather than from the model's words. */
    private fun outcomeOf(result: org.json.JSONObject?): ToolOutcome =
        if (result?.optBoolean("ok", true) == false) {
            MikaToolFailure.outcome(result.optString("error"), result.optString("cause"))
        } else ToolOutcome.Committed

    private fun humanToolSummary(args: org.json.JSONObject?): String {
        if (args == null) return ""
        val keys = listOf("app", "text", "query", "target", "element", "label", "name", "url", "packageName", "package", "direction", "reason")
        for (k in keys) {
            val raw = args.optString(k).trim()
            if (raw.isNotEmpty() && !raw.startsWith("{") && !raw.startsWith("[")) {
                val clean = raw.replace('\n', ' ').trim()
                return if (clean.length <= 48) clean else clean.take(48) + "…"
            }
        }
        return ""
    }

    private fun summarise(json: String): String {
        val one = json.replace('\n', ' ').trim()
        return if (one.length <= SUMMARY_CHARS) one else one.take(SUMMARY_CHARS) + "…"
    }

    /** Extracts real on-screen text from a ToolResult payload (elements/added/visibleText/app) for plan verification. */
    private fun extractScreenEvidence(obj: org.json.JSONObject?): String? {
        if (obj == null) return null
        val sb = StringBuilder()
        fun appendText(v: String?) {
            val clean = v?.trim().orEmpty()
            if (clean.isEmpty() || sb.length >= 1200) return
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(clean.take(120))
        }
        fun collectElements(arr: org.json.JSONArray?) {
            if (arr == null) return
            val limit = minOf(arr.length(), 40)
            for (i in 0 until limit) {
                val item = arr.opt(i)
                when (item) {
                    is org.json.JSONObject -> {
                        appendText(item.optString("name"))
                        appendText(item.optString("text"))
                        appendText(item.optString("label"))
                    }
                    is String -> appendText(item)
                }
                if (sb.length >= 1200) break
            }
        }
        appendText(obj.optString("currentApp"))
        appendText(obj.optString("app_switched"))
        appendText(obj.optString("description"))
        collectElements(obj.optJSONArray("elements"))
        collectElements(obj.optJSONArray("visibleText"))
        collectElements(obj.optJSONArray("matches"))
        val screen = obj.optJSONObject("screen")
        if (screen != null) {
            appendText(screen.optString("currentApp"))
            collectElements(screen.optJSONArray("elements"))
            collectElements(screen.optJSONArray("added"))
            collectElements(screen.optJSONArray("changed"))
            collectElements(screen.optJSONArray("visibleText"))
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun publishThought(step: Int) {
        // A step's reasoning is already in the trace; the card's thought stream gets its text from the reply event's
        // own content when the producer sends one. Kept as a no-op hook so a later producer can fill it without the
        // card having to learn a second event.
        if (step > 0) Unit
    }

    private fun finish(
        ending: MikaTaskState,
        answer: String?,
        reason: String?,
        startedAt: Long,
        port: ScreenPort,
        hostEnding: MikaHostEnding? = null,
        hostDetail: String? = null,
    ) {
        val result = when (ending) {
            is MikaTaskState.Succeeded -> RunResult.Done
            is MikaTaskState.Cancelled -> RunResult.Stopped
            else -> RunResult.Failed
        }
        // F12: one line per ending, with the identity of the last action and the loop's own reason. A release build
        // has no run record to read, so logcat is the only evidence of why a task stopped; screen text and typed
        // input never appear here.
        val totalMs = (options.clock() - startedAt).coerceAtLeast(0L)
        logEnding(ending, reason, hostEnding, hostDetail, port, totalMs)
        options.onRunRecordCaptured?.let { capture ->
            val verdict = evidence.state().verdict
            runCatching { capture(runRecord, verdict, safeFrameCount) }
        }
        if (result == RunResult.Done && options.plan.size == 1) {
            publish(RunUiEvent.Step(options.runId, nextSeq(), options.clock(), 0, StepUiState.Done))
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
            hostEnding = hostEnding,
            ownerFinished = ownerFinished && ending is MikaTaskState.Succeeded,
            hostDetail = hostDetail,
            browserSources = browserPort?.sources.orEmpty(),
        )
        finished = record
        options.onFinished(record)
    }

    /** A host ending, in the same shape as any other so the card and the session read one vocabulary. */
    private fun finish(halt: MikaHalt, startedAt: Long, port: ScreenPort) {
        val sentence = options.hostEndingText(halt.ending) ?: halt.detail
        finish(
            MikaTaskState.Failed(sentence, FailKind.Guard),
            answer = null,
            reason = sentence,
            startedAt = startedAt,
            port = port,
            hostEnding = halt.ending,
            hostDetail = halt.detail,
        )
    }

    private fun logEnding(
        ending: MikaTaskState,
        reason: String?,
        hostEnding: MikaHostEnding?,
        hostDetail: String?,
        port: ScreenPort,
        totalMs: Long = 0L,
    ) {
        val last = (port as? GateScreenPort)?.actions?.lastOrNull()
        val kind = when (ending) {
            is MikaTaskState.Succeeded -> "done"
            is MikaTaskState.Cancelled -> "stopped"
            is MikaTaskState.Failed -> "failed"
            else -> "other"
        }
        // A host ending's rule *is* its wire fact; otherwise the loop's own reason and FailKind are the answer.
        val engineReason = hostDetail ?: reason ?: "none"
        val rule = hostDetail ?: hostEnding?.name?.lowercase()
            ?: (ending as? MikaTaskState.Failed)?.kind?.name?.lowercase()
            ?: "none"
        logTiming(
            "mika-end run=${options.runId} ending=$kind engineReason=$engineReason rule=$rule " +
                "lastTool=${lastTool ?: "none"} " +
                "lastAction=${last?.let { "${it.toolCallId}/${it.kind}" } ?: "none"} " +
                "lastStatus=${last?.status ?: "none"} display=${options.displayId} " +
                "totalMs=$totalMs llmTotalMs=$totalLlmMs actionWaitTotalMs=$totalActionWaitMs safeFrames=$safeFrameCount",
        )
    }

    private fun answerOf(state: MikaTaskState): String? =
        (state as? MikaTaskState.Succeeded)?.answer?.let(FinalAnswerSanitizer::sanitize)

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
    /** The observation for this read: the rebound engine's backend after a switch, the session's before it. */
    private fun observationForRun(): dev.pocketagent.contracts.Observation {
        val engine = boundEngine
        return if (engine == null) boundObservation(options) else boundObservationOf(options, engine.observeForLoop())
    }

    /** The stamp the submit-time check reads, from the engine this run currently submits through. */
    private fun latestStampForRun(): dev.pocketagent.contracts.ObservationStamp? {
        val engine = boundEngine
        return if (engine == null) options.latestStamp() else engine.latestStampForRun()
    }

    private fun boundObservation(options: Options): dev.pocketagent.contracts.Observation =
        boundObservationOf(options, options.observe())

    private fun boundObservationOf(
        options: Options,
        obs: dev.pocketagent.contracts.Observation,
    ): dev.pocketagent.contracts.Observation {
        // A frame from another display, another app or an older generation is not "the screen this run is looking
        // at". The honest answer is a blank frame: Mika's loop treats an unreadable screen as a reason to wait, and
        // the host guard's empty-tree rules decide when waiting is over. Returning the foreign frame itself is how a
        // model acts on display 0 while the task thinks it is on its own display.
        return if (options.bindsTo(obs)) obs else blankOf(obs)
    }

    /** The same observation's identity with nothing on it: no windows, no elements, and not a blocked app. */
    private fun blankOf(obs: dev.pocketagent.contracts.Observation): dev.pocketagent.contracts.Observation =
        obs.copy(windows = emptyList(), elements = emptyList(), blockedApp = false, imeKey = null)

    // ---- plumbing ----------------------------------------------------------------------------

    private val seq = AtomicLong(0)

    @Volatile private var planShownRunning = false
    @Volatile private var planIndex = 0

    private fun nextSeq(): Long = seq.incrementAndGet()

    private fun publish(event: RunUiEvent) {
        options.publishEvent?.invoke(event) ?: ledger.publish(event)
    }

    private fun publishAction(action: GateScreenPort.GateAction) {
        if (action.status == ActionStatus.NOT_DISPATCHED || action.status == ActionStatus.UNKNOWN) {
            logTiming("mika-action-failed run=${options.runId} reason=${MikaToolFailure.logCode(action.code.orEmpty())}")
        }
        publish(
            RunUiEvent.ToolCall(
                runId = options.runId, seq = nextSeq(), atMs = action.atMs,
                callId = action.toolCallId, name = action.kind,
                summary = action.code ?: action.status.name.lowercase(),
                outcome = when (action.status) {
                    ActionStatus.COMPLETED, ActionStatus.DISPATCHED -> ToolOutcome.Committed
                    ActionStatus.UNKNOWN -> ToolOutcome.Uncertain
                    ActionStatus.NOT_DISPATCHED -> MikaToolFailure.outcome(action.code.orEmpty())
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
            "phone_set_wheel",
            "phone_system_command",
            "phone_calendar_bulk_insert",
            "spawn_agent",
        )

        /** 紧凑模式下硬禁用的极少用/易引起首步空等的工具。 */
        internal val COMPACT_HARD_DISABLED_TOOLS: Set<String> = setOf(
            "wait",
            "phone_event",
            "phone_run",
            "phone_app_after_task",
            "phone_share_audio",
            "phone_share_image",
        )

        /**
         * 按需延迟加载的工具池（类 Claude Code `defer_loading`）：
         * 首轮仅在 On-Demand 目录里占 1 行索引（不发完整 JSON schema），模型调用 `load_tool_guide` 后动态展开；
         * 即使模型直接按名调用也会自动激活执行，零能力损失。
         */
        internal val COMPACT_DEFERRED_TOOLS: Set<String> = setOf(
            "phone_long_press",
            "phone_swipe",
            "phone_clear_text",
            "phone_press_key",
            "phone_gesture",
            "phone_share_text",
            "phone_query",
            "phone_find",
            "phone_extract",
            "phone_collect",
            "phone_dialog",
            "phone_wait",
            "phone_diagnose",
            "phone_list_elements",
            "view_past_screens",
            "memory_search",
            "memory_save",
            "memory_edit",
            "history_read",
        )

        // Goal cue words are matched against what the owner typed, like MemoryWords: translating them would change
        // which tasks the fast path recognises, not which language the app speaks.
        private val ALARM_GOAL_CUES = listOf("闹钟", "定时", "计时", "倒计时", "alarm", "timer") // i18n-allow: goal cue keyword, never shown
        private val CALENDAR_GOAL_CUES = listOf("日历", "日程", "会议提醒", "calendar", "event", "schedule") // i18n-allow: goal cue keyword, never shown
        private val SKILL_GOAL_CUES = listOf("技能", "教我", "保存技能", "学一下", "skill") // i18n-allow: goal cue keyword, never shown
        private const val COMPACT_MAX_INSTALLED_APPS = 40

        /** 紧凑模式下若手机已装 App 超过 40 个，优先保留目标包、句中提及的 App 及核心系统/常用包，避免百余行清单吃掉 ~2k token。 */
        internal fun selectCompactInstalledApps(
            all: List<Pair<String, String>>,
            goal: String,
            targetPkg: String,
        ): List<Pair<String, String>> {
            if (all.size <= COMPACT_MAX_INSTALLED_APPS) return all
            val g = goal.lowercase()
            val prioritized = LinkedHashMap<String, String>()
            // 1. 目标包与句中名称/包名命中的 App
            all.forEach { (pkg, label) ->
                val l = label.lowercase()
                if ((targetPkg.isNotBlank() && pkg == targetPkg) ||
                    (l.length >= 2 && l in g) ||
                    pkg.lowercase() in g
                ) {
                    prioritized[pkg] = label
                }
            }
            // 2. 核心高频系统与应用包
            all.forEach { (pkg, label) ->
                if (prioritized.size >= COMPACT_MAX_INSTALLED_APPS) return@forEach
                if (pkg == "com.android.settings" || pkg.contains("clock") || pkg.contains("contacts") ||
                    pkg.contains("messaging") || pkg.contains("chrome") || pkg.contains("browser") ||
                    pkg.contains("tencent.mm") || pkg.contains("jingdong") || pkg.contains("pinduoduo") ||
                    pkg.contains("MobileTicket") || pkg.contains("dianping") || pkg.contains("benchchat") ||
                    pkg.contains("taobao") || pkg.contains("alipay") || pkg.contains("meituan")
                ) {
                    prioritized.putIfAbsent(pkg, label)
                }
            }
            // 3. 补足剩余配额
            for ((pkg, label) in all) {
                if (prioritized.size >= COMPACT_MAX_INSTALLED_APPS) break
                prioritized.putIfAbsent(pkg, label)
            }
            return prioritized.entries.map { it.key to it.value }
        }
        /**
         * U25: the UI merges "Handled" and "I finished it myself" into a single "I'm done" button that sends
         * [OwnerAnswer.Handled]. Because the owner may have completed the entire goal manually (for example,
         * signed in and sent the message or placed the order), instruct the model to inspect the current screen
         * first and conclude as done without repeating any send/submit/order action if the goal is already met.
         */
        const val OWNER_HANDLED_NOTE =
            "The owner says they have taken care of it. Inspect the current screen first: " +
                "if the task goal is already achieved, conclude directly as done in plain text with no tool call " +
                "(do not send, submit, or place an order again); otherwise continue from the current screen."

        /** F3: what the model is told when "handled it" left the screen exactly where the refused step found it. */
        const val OWNER_HANDLED_UNCHANGED =
            "The owner says they handled it, but the screen has not changed: the same step will be refused again. " +
                "Do something else, ask the owner, or finish with your answer."

        /** How much longer Mika's own tool wait lasts than the owner card, so the card's timeout decides first. */
        const val OWNER_TIMEOUT_GRACE_MS = 10_000L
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
    maxImages = 2,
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
        "it means the task could not be done. " +
        "When producing reasoning or brief thoughts, match the owner's language (for example, concise Chinese for Chinese tasks). " +
        "In your final reply to the owner, speak only about the requested result and visible facts in natural language; " +
        "never mention internal mechanics such as tool calls, tools, execution steps, step counts, internal tool names, " +
        "or that calling tools/steps has ended."

/**
 * D6/C1: the tool-facing screen port. The gated action path is the delegate's own V-28 `systemAction` — exactly one
 * dispatch route, never a second one — and this wrapper only adds the AlarmManager readback into the fields the
 * gated result left null, so the alarm tools' `AlarmCheck` reads the phone rather than a claim. The run keeps the
 * raw port for Stop, the observation guards and everything else.
 */
internal class AlarmReadbackPort(
    private val delegate: com.wangzan101.mika.core.uistate.ScreenPort,
    private val readNextAlarm: () -> Long?,
) : com.wangzan101.mika.core.uistate.ScreenPort by delegate {
    override val supportsSystemActions: Boolean get() = true

    override suspend fun systemAction(
        action: com.wangzan101.mika.core.uistate.SystemAction,
    ): com.wangzan101.mika.core.uistate.SystemActionResult {
        val before = runCatching { readNextAlarm() }.getOrNull()
        val result = delegate.systemAction(action)
        val after = runCatching { readNextAlarm() }.getOrNull()
        return result.copy(
            nextAlarmBefore = result.nextAlarmBefore ?: before,
            nextAlarmAfter = result.nextAlarmAfter ?: after,
            alarmReadable = result.alarmReadable || after != null || before != null,
        )
    }
}
