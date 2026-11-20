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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/**
 * Real session: plans with [planner], starts the existing M0-C task through its
 * command surface, and mirrors journal/approval events into UI rows. M0-C keeps
 * the approval authority and the actual input dispatch.
 */
/**
 * Gives a task's display back even when the task is being cancelled.
 *
 * This is the one line that has to be right in a `finally`: `stop()` cancels the loop job, and a
 * suspended call in the finally of a cancelled job throws before it does anything. Without
 * [kotlinx.coroutines.NonCancellable] the display and its helper process would outlive the task with
 * nobody driving them — silently, because the exception is the normal cancellation of a stopped run.
 *
 * Extracted from the session so the rule is testable with a cancelling coroutine instead of an
 * emulator: `EngineSession` needs a Context, a service and a shell, and none of those change what
 * "the release still runs" means.
 */
internal suspend fun releaseDisplayRegardlessOfCancellation(
    release: (suspend () -> Unit)?,
    warn: (String) -> Unit = {},
) {
    withContext(kotlinx.coroutines.NonCancellable) {
        runCatching { release?.invoke() }.onFailure { warn("display release failed: ${it.javaClass.simpleName}") }
    }
}

/**
 * The bundled app guides, loaded once per process.
 *
 * Knowledge is an enhancement: any failure here answers null, and the task runs exactly as it did before the
 * guides existed. It must never be the reason a task cannot start.
 */
private object AppKnowledge {
    @Volatile
    private var store: dev.pocketagent.agent.knowledge.KnowledgeStore? = null

    fun forText(context: android.content.Context, text: String, language: String): String? {
        if (text.isBlank()) return null
        val loaded = store ?: dev.pocketagent.agent.knowledge.KnowledgeStore
            .load(dev.pocketagent.agent.knowledge.AssetKnowledgeSource(context.applicationContext.assets))
            .also { store = it }
        // The owner's sentence is matched against names and aliases; a package is not known yet.
        val pkg = dev.pocketagent.agent.knowledge.KnowledgePrompt
            .matchPackage(loaded, text)
            ?: return null
        return dev.pocketagent.agent.knowledge.KnowledgePrompt
            .forTask(loaded, pkg = pkg, nameOrAlias = null, language = language)
    }
}

class EngineSession(
    private val context: Context,
    private val planner: Planner = LlmPlanner(context),
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Every sentence this session says, from the app's string resources. Injected so the module keeps its
     * "pure logic is testable without Android" property and a test can pass fixed strings.
     */
    private val texts: Texts = ResourcesTexts(context),
    /** Where the stored run mode comes from; null means Auto (previews, and any host without the setting). */
    private val runModePreference: (() -> RunMode)? = null,
    /** Where the in-process engine comes from; null-safe for previews and injected by the tests. */
    private val engineProbe: () -> dev.pocketagent.m0c.M0cService? = { dev.pocketagent.m0c.M0cService.instance },
    /**
     * Starts the target activity. The engine is foreground when the owner sends, so this is allowed here; the
     * seam exists so a test can prove *whether* a launch happened, which is the whole question the belt check
     * answers.
     */
    private val launcher: (Intent) -> Unit = { context.startActivity(it) },
    /**
     * What the phone has installed, and whether a plan's app may be opened.
     *
     * A seam because the answer comes from PackageManager, which no unit test has: the tests that matter here are
     * about *what the session does with* a refusal, not about reading a package list.
     */
    private val apps: (String) -> InstalledApps.Result = { pkg -> InstalledApps(context).resolve(pkg) },
    /**
     * The loop's planner.
     *
     * A seam for the device harness: the model leg needs a key and a live provider, and a debug build can be
     * given a recorded script instead so the *wiring* (launch → gate → steps → answer) is what is under test.
     * Null means "build the real one".
     */
    private val loopPlanner: dev.pocketagent.agent.display.DisplayPlanner? = null,
    /**
     * Where a task's display comes from.
     *
     * A seam because the device layer needs a Context, a shell and a helper process, none of which a unit
     * test has: what the tests here prove is *ordering* — the display exists before anything is launched
     * onto it, and it is released on every way out — not that a helper starts.
     */
    private val taskDisplays: ((dev.pocketagent.m0c.display.DisplayMode) -> dev.pocketagent.m0c.display.TaskDisplay?)? =
        null,
) : AgentSession {
    private val mutable = MutableStateFlow(AgentUiState())

    /**
     * The installed-app list, used to turn a name the owner said into a package.
     *
     * A property rather than a re-constructed [InstalledApps] at the call site: the intervention sits in the
     * planning path, and a test replaces this to answer without a phone.
     */
    internal var appsForNaming: InstalledApps? = InstalledApps(context)

    /**
     * The agent's screen while it works on a virtual display, and the smooth stream when there is one.
     *
     * Both stay null for any run on the owner's own screen: a main-screen task must not be mirrored,
     * because mirroring it would put the owner's other content into our window. The device layer owns
     * the pixels; this class only publishes them.
     */
    private val frameFlow = MutableStateFlow<LiveFrame?>(null)
    private val streamFlow = MutableStateFlow<LiveStream?>(null)

    override val liveFrame: StateFlow<LiveFrame?> = frameFlow.asStateFlow()
    override val liveStream: StateFlow<LiveStream?> = streamFlow.asStateFlow()

    /** Set by the virtual-display runner once a lease exists; cleared whenever the run ends. */
    fun publishFrame(frame: LiveFrame?) {
        frameFlow.value = frame
    }

    /** Publishes the video stream for this run, or null to stop showing one. */
    fun publishStream(stream: LiveStream?) {
        streamFlow.value = stream
    }
    override val state: StateFlow<AgentUiState> = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var plannerJob: Job? = null

    /**
     * Identifies the current send. Stop, reset and restore move it on, so a callback or a result
     * belonging to an older send is dropped instead of touching the new conversation (THINK-FIX1 item 2).
     */
    private var sendToken = 0L

    /** The buffer and row of the send in flight; stop() closes them with their real text. */
    private var liveThought: LiveThought? = null

    private class LiveThought(val token: Long, val id: Long, val buffer: ThoughtBuffer)
    private var seq = 0L
    private var plan: AgentPlan? = null
    private var activeRunId: String? = null
    private var accepted = false
    private var receiptJob: Job? = null

    /** The loop running the current task, if any. Cancelled by stop() so a stopped run stops spending. */
    private var loopJob: Job? = null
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
        // The planning layer is pure JVM and cannot call Log itself; on a device its refusal line is exactly
        // what answers "the app was on screen, so why did the run say it could not read it".
        dev.pocketagent.agent.display.DisplayPlanningView.logger = { line -> Log.i("M0C", line) }
        context.registerReceiver(
            receiver,
            IntentFilter(ACTION_AGENT_EVENT),
            "dev.pocketagent.agent.permission.AGENT_EVENT",
            null,
            Context.RECEIVER_EXPORTED,
        )
    }

    /** True when the in-process engine accepted the command; there is no cross-package path. */
    /**
     * The in-process engine, or null. Everything that touches it goes through here, so a test can see whether
     * a plan reached it at all — and so no call site has to know the service is a singleton.
     */
    private fun engine(): dev.pocketagent.m0c.M0cService? = engineProbe()

    private fun command(extras: Map<String, String?>): Boolean {
        val intent = Intent("dev.pocketagent.m0c.CMD").apply {
            putExtra("agentPackage", context.packageName)
            extras.forEach { (k, v) -> if (v != null) putExtra(k, v) }
        }
        val local = engine()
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

    /** A blocked app is named by the display name the plan carries, falling back to the package id. */
    private fun appLabelOf(p: AgentPlan): String = p.app.ifBlank { p.pkg }

    override fun say(text: String) {
        mutable.update { it.copy(rows = it.rows + Row.Assistant(++seq, text)) }
    }

    override fun answer(text: String, reply: String) {
        mutable.update { it.copy(rows = it.rows + Row.User(++seq, text) + Row.Assistant(++seq, reply)) }
    }

    /**
     * The mode the running task was started in, resolved once per send and never re-read afterwards.
     *
     * Readable because the UI has to *say* it: the owner picked a mode, and a task that quietly ignored it
     * would look like the setting does nothing (S5 shows it on the task card).
     */
    var activeRunMode: RunMode = RunMode.Auto
        private set

    /** A send without an override: the stored preference decides, exactly like [send] with empty options. */
    override fun send(text: String) = send(text, RunOptions())

    /**
     * The mode this task runs in, resolved **once** when it starts and never re-read: a mid-run change of the
     * stored preference must not move a task between the hidden display and the owner's screen.
     *
     * Every send resolves its own, which is why the plain overload delegates here with no override — a
     * long-press choice belongs to the one task it was made for (S4 review).
     */
    override fun send(text: String, options: RunOptions) {
        if (text.isBlank()) return
        activeRunMode = options.resolveMode(preferredRunMode())
        if (AgentLogic.rejectsSend(state.value)) {
            say(texts.text(TextKey.Busy))
            return
        }
        // The thought row exists from the first moment, even before any reasoning arrives: the UI
        // shows "thinking · Ns" from it, and it ends when planning ends (whatever the outcome).
        // Inserted after the user's line, so rows read "you said…" then "thinking…".
        mutable.update {
            it.copy(rows = it.rows + Row.User(++seq, text), thinking = true, mood = Mood.Thinking, waiting = null)
        }
        val thoughtId = ++seq
        mutable.update { it.copy(rows = ThoughtRows.start(it.rows, thoughtId, clock())) }
        plannerJob?.cancel()
        val token = ++sendToken
        plannerJob = scope.launch {
            val buffer = ThoughtBuffer()
            val thought = LiveThought(token, thoughtId, buffer)
            liveThought = thought
            var flushJob: Job? = null
            val planLanguage = LlmPlanner.reasoningLanguage(context.resources.configuration.locales[0].language)
            val planContext = PlanContext(
                // The language the UI actually renders with: the first locale, mapped onto the two
                // resource sets the app ships (a French phone shows Chinese, so it reasons in Chinese).
                language = planLanguage,
                // Resolved from the owner's own sentence, before any screen exists: the planner cannot know the
                // package yet, and the name or alias they used is exactly what a guide is keyed on.
                knowledge = AppKnowledge.forText(context, text, planLanguage),
                reasoning = { piece ->
                // Called on the client's worker thread. The callback may arrive after Stop (it was
                // already in flight); the token check drops it, and nothing is ever published for an
                // ended row (ThoughtRows.withText refuses one anyway).
                if (token != sendToken) return@PlanContext
                buffer.append(piece)?.let { live -> updateThought(thoughtId, live) }
                // A piece kept back by the throttle must appear even if no more reasoning arrives.
                if (flushJob?.isActive != true) {
                    buffer.millisUntilNextFlush()?.let { wait ->
                        flushJob = scope.launch {
                            kotlinx.coroutines.delay(wait)
                            if (token == sendToken) updateThought(thoughtId, buffer.flush())
                        }
                    }
                }
                },
            )
            val result = runCatching {
                // runInterruptible: cancelling this job interrupts the blocking await(), which the
                // client contract treats as cancel() — the HTTP stream really stops.
                kotlinx.coroutines.runInterruptible(Dispatchers.IO) { planner.plan(text, planContext) }
            }
            flushJob?.cancel()
            // An older send (stopped, reset, replaced) must not finish, report, or start anything.
            if (token != sendToken) return@launch
            finishThought(thoughtId, buffer)
            if (result.isFailure) {
                val failure = result.exceptionOrNull()
                // Cancellation is not a failure: stop() already ended the row and the mood.
                if (failure is kotlinx.coroutines.CancellationException || failure is dev.pocketagent.llm.LlmError.Cancelled) {
                    liveThought = null
                    return@launch
                }
            }
            if (token != sendToken) return@launch
            result.onSuccess { p ->
                // App-blocklist: a plan that lands in a bank, wallet or password manager is refused here, before
                // the target is opened and before the engine is asked to do anything inside it.
                if (dev.pocketagent.engine.AppBlocklist.blocked(p.pkg)) {
                    mutable.update {
                        it.copy(thinking = false, mood = Mood.Tripped,
                            rows = it.rows + Row.Assistant(++seq, texts.text(TextKey.BlockedApp, appLabelOf(p))))
                    }
                    return@onSuccess
                }
                if (!AgentLogic.supportsPackage(p.pkg)) {
                    mutable.update {
                        it.copy(thinking = false, mood = Mood.Tripped,
                            rows = it.rows + Row.Assistant(++seq, texts.text(TextKey.UnsupportedPkg, p.pkg)))
                    }
                    return@onSuccess
                }
                // VD-MC-WIRE: any app the owner has may be driven, so the check is facts about the phone —
                // installed, launchable, not on the blocklist — rather than a package allowlist. A refusal
                // happens here, before anything is opened, so the announcement and the task row never promise a
                // run that will not happen.
                when (val resolved = apps(p.pkg)) {
                    is InstalledApps.Result.Refused -> {
                        val (key, args) = LoopOutcome.launchRefusedLine(
                            appLabelOf(p),
                            resolved.reason,
                        )
                        mutable.update {
                            it.copy(
                                thinking = false, mood = Mood.Tripped,
                                rows = it.rows + Row.Assistant(
                                    ++seq,
                                    texts.text(key, *args.toTypedArray()) + " " +
                                        texts.text(LoopOutcome.refusalKey(resolved.reason)),
                                ),
                            )
                        }
                        return@onSuccess
                    }
                    is InstalledApps.Result.Ready -> Unit
                }
                // Poki's find_app, applied where it changes an outcome: the planner writes `pkg` itself, and a
                // task about an app the model has never heard of produces a guessed id whose only symptom is
                // "not installed" at launch. When the owner named an app that is actually installed, that name
                // wins over the guess. No name, or an unresolvable one, leaves the plan exactly as it was.
                val named = runCatching { appsForNaming?.resolveNamed(p.app) }.getOrNull()
                    ?: runCatching { appsForNaming?.resolveNamed(text) }.getOrNull()
                val p = p.copy(
                    pkg = (named as? dev.pocketagent.agent.knowledge.AppNameResolver.Result.Resolved)?.pkg
                        ?: AgentLogic.resolvePackage(p.pkg, context.packageName, bundledInbox()),
                )
                plan = p
                mutable.update { ui ->
                    ui.copy(
                        thinking = false, mood = Mood.Working,
                        rows = ui.rows + Row.Assistant(
                            ++seq,
                            // A send task names a recipient; anything else says what actually happens next.
                            // `sendsMessage` is the plan's own answer (see AgentPlan), so this cannot be
                            // decided by a field the model filled in to satisfy a schema.
                            if (!p.sendsMessage) {
                                texts.text(TextKey.PlanReadyApp, p.app)
                            } else {
                                texts.text(TextKey.PlanReady, p.app, p.to)
                            },
                        ) +
                            Row.Task(++seq, p.title, p.app, p.pkg,
                                AgentLogic.steps(p.steps, TaskState.Running, current = 0, waiting = false, doneCount = 0),
                                p.steps.drop(1), TaskState.Running, clock()),
                    )
                }
                startEngine(text, p)
            }.onFailure { t ->
                if (t is kotlinx.coroutines.CancellationException) throw t
                // This row is saved to history, so it carries a classification, never a provider
                // body (which can quote reasoning or an echoed key).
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
        PlannerFailureKind.NO_CREDIT -> texts.text(TextKey.PlannerNoCredit)
        PlannerFailureKind.RATE_LIMITED -> texts.text(TextKey.PlannerRateLimited)
        PlannerFailureKind.PARSE -> texts.text(TextKey.PlannerParse)
    }

    /** Publishes a live reasoning update, keeping the row's identity so the UI does not re-animate. */
    private fun updateThought(id: Long, text: String) {
        mutable.update { ui -> ui.copy(rows = ThoughtRows.withText(ui.rows, id, text)) }
    }

    /**
     * Ends the send in flight: the row closes with the buffer's full text, not the last published
     * slice (a piece inside the 250 ms window would otherwise be lost for good), and the handle is
     * released so a later stop cannot touch it again.
     */
    private fun endLiveThought() {
        val thought = liveThought ?: return
        liveThought = null
        thought.buffer.close()
        finishThought(thought.id, thought.buffer)
    }

    /** Ends the thought row: every path out of planning (success, failure, stop) calls this once. */
    private fun finishThought(id: Long, buffer: ThoughtBuffer) {
        if (liveThought?.id == id) liveThought = null
        val finalText = buffer.text().ifEmpty { null }
        val endedAt = clock()
        mutable.update { ui -> ui.copy(rows = ThoughtRows.end(ui.rows, id, endedAt, finalText)) }
    }

    private fun startEngine(userText: String, p: AgentPlan) {
        val service = engine()
        if (service == null) {
            failDispatch(texts.text(TextKey.EngineUnreachable))
            return
        }
        val runId = "m1-${UUID.randomUUID().toString().take(8)}"
        activeRunId = runId
        accepted = true
        receiptJob?.cancel()
        AgentRunService.start(context)

        // FIX1 P1-5: the planner comes first. Without a model the run cannot plan a screen it has not seen, and
        // opening the app anyway would have put a window in front of the owner for a task that was already over.
        val plannerForLoop: dev.pocketagent.agent.display.DisplayPlanner = runCatching {
            modelDisplayPlanner(plan?.pkg)
        }.getOrElse {
            activeRunId = null
            AgentRunService.stop(context)
            updateTask(TaskState.Failed, ended = true)
            mutable.update {
                it.copy(mood = Mood.Tripped, thinking = false,
                    rows = it.rows + Row.Assistant(++seq, texts.text(TextKey.PlannerUnconfigured)))
            }
            return
        }

        // FIX1 P0-1: the loop blocks (approval waits, accessibility reads), so it runs on its own single thread.
        // Only the UI updates come back to Main — otherwise the approval card cannot be drawn and answered, and
        // the run deadlocks against the person it is waiting for.
        val mode = activeRunMode
        loopJob = scope.launch(LoopDispatcher.single) {
            // The task's screen is created *here*, before anything else, and released in the finally below.
            // Order matters both ways: a launch before the display exists lands on the owner's screen (and the
            // observation then reports a screen the task is not on), and a display outliving the task keeps a
            // shell process and a hidden window alive with nobody driving them.
            var release: (suspend () -> Unit)? = null
            try {
                val screen = startTaskDisplay(mode, runId)
                if (!screen.run) return@launch
                release = screen.release
                // One launch, on the task's display, before the loop reads anything (TargetLaunch owns the decision).
                // It runs here and not on Main: a virtual-display launch is a round trip through the lease shell (up
                // to its 20 s timeout), and on Main that froze the app into an ANR before the first step.
                launchTargetFromForeground(p)
                val displayId = service.currentTaskDisplay()
                val engineHandle = runCatching { service.newEngine(runId, displayId = displayId) }.getOrNull()
                if (engineHandle == null) {
                    scope.launch { if (activeRunId == runId) failDispatch(texts.text(TextKey.EngineUnreachable)) }
                    return@launch
                }
                val run = DisplayRun(
                    engine = engineHandle,
                    planner = plannerForLoop,
                    displayId = displayId,
                    packageName = p.pkg,
                    runId = runId,
                    // FIX3: the engine's own clock is `currentTimeMillis` (see M0cService.WallClock) and an action's
                    // deadline is compared with it, so the run must measure time the same way. `elapsedRealtime` is a
                    // different epoch entirely: a deadline built from it is always in the past for the gate.
                    clock = object : dev.pocketagent.contracts.Clock {
                        override fun now(): Long = System.currentTimeMillis()
                    },
                    // Emitted from the loop thread; the row is UI state, so the write happens on Main.
                    emit = { event -> scope.launch { applyStep(event) } },
                )
                val result = runCatching { run.run(userText) }.getOrElse {
                    Log.w("EngineSession", "loop failed", it)
                    dev.pocketagent.agent.display.LoopResult.HandedBack(
                        dev.pocketagent.agent.display.LoopHandback.ENGINE,
                        it.javaClass.simpleName,
                    )
                }
                // Stopped by the owner: stop() has already said so and ended the row. The loop only comes back here
                // once the blocking call it was in (an approval wait) returns, and reporting that as the phone
                // refusing the step would contradict the owner's own stop.
                if (!isActive) {
                    scope.launch {
                        if (activeRunId == runId) {
                            activeRunId = null
                            AgentRunService.stop(context)
                        }
                        engine()?.endEngineFor(runId)
                    }
                    return@launch
                }
                if (activeRunId != runId) return@launch
                // Back on Main: the row, the mood and the task state are all UI.
                scope.launch { finishRun(runId, result, p) }
            } finally {
                // Every way out of a task passes here: done, ask, handback, stop, an exception. The release is
                // idempotent, so a path that already ended the display costs nothing.
                //
                // NonCancellable is not cosmetic: stop() cancels this job, and a suspended call in a finally
                // of a cancelled job throws before it does anything — the display and its helper would then
                // outlive the task with nobody driving them. Everything inside must run to completion.
                releaseDisplayRegardlessOfCancellation(release) { line -> Log.w("EngineSession", line) }
            }
        }
    }

    /**
     * Whether this task runs at all, and what ends its screen.
     *
     * [release] is null for a run on the owner's own screen (Foreground, or Auto that fell back): there is
     * nothing to give back, because nothing was made.
     */
    private class TaskScreen(val run: Boolean, val release: (suspend () -> Unit)? = null)

    /**
     * Makes the task's screen and says so when it could not.
     *
     * Auto that cannot get a display still runs — on the owner's screen — and the card says one line about
     * it, because a task that silently appears in front of someone is worse than one that explains itself.
     * VirtualOnly does not run at all: taking the owner's screen is the one thing that mode forbids.
     */
    private suspend fun startTaskDisplay(mode: RunMode, runId: String): TaskScreen {
        val source = taskDisplays ?: { m: dev.pocketagent.m0c.display.DisplayMode -> engine()?.taskDisplay(m) }
        val displayMode = mode.toDisplayMode()
        // No device layer at all (a preview, or a build without the service) is the same decision as a
        // display that could not be made, so both go through one place and cannot disagree.
        val started = runCatching { source(displayMode) }.getOrNull()?.start()
            ?: dev.pocketagent.m0c.display.TaskDisplayStart.unavailable(
                displayMode,
                dev.pocketagent.m0c.display.TaskDisplayRefusal.NO_TRANSPORT,
            )
        return when (started) {
            is dev.pocketagent.m0c.display.TaskDisplayStart.OnVirtual -> TaskScreen(run = true, release = started.release)
            // Foreground by request: the owner's own screen, and nothing to release.
            dev.pocketagent.m0c.display.TaskDisplayStart.OnMain -> TaskScreen(run = true)
            is dev.pocketagent.m0c.display.TaskDisplayStart.FellBackToMain -> {
                scope.launch { if (activeRunId == runId) say(texts.text(TextKey.VirtualFellBack)) }
                TaskScreen(run = true)
            }
            is dev.pocketagent.m0c.display.TaskDisplayStart.HandedBack ->
                refuseRun(runId, TextKey.VirtualUnavailable, detail = started.reason.name.lowercase())
        }
    }

    /** Ends a task before it starts: one line, the row closed, and nothing left running. */
    private fun refuseRun(runId: String, key: TextKey, detail: String?): TaskScreen {
        scope.launch {
            if (activeRunId != runId) return@launch
            mutable.update { it.copy(mood = Mood.Tripped) }
            say(texts.text(key))
            if (detail != null) Log.w("EngineSession", "task display refused reason=$detail")
            failDispatch(texts.text(TextKey.EngineUnreachable))
        }
        return TaskScreen(run = false)
    }

    /**
     * The loop's planner, backed by whatever model the owner configured (see [ModelDisplayPlanner.from]).
     *
     * [pkg] is the app this run will drive, resolved before the loop starts. It is passed so the bundled guide
     * for *that* app is what goes into the prompt: knowledge for a different app would describe a screen the
     * loop is not looking at, which is worse than no guide at all.
     */
    private fun modelDisplayPlanner(pkg: String?): dev.pocketagent.agent.display.DisplayPlanner =
        loopPlanner ?: dev.pocketagent.agent.display.ModelDisplayPlanner.from(context, pkg)

    /** One line for how the run ended, from [LoopOutcome] so both languages have it. */
    private fun finishRun(runId: String, result: dev.pocketagent.agent.display.LoopResult, p: AgentPlan) {
        activeRunId = null
        AgentRunService.stop(context)
        // FIX1 P1-7: the engine belongs to this run; leaving it behind would let a later task reuse the
        // observation backend and the pending approval of a finished one. The display lease is not ours to
        // close — it outlives a task and is released by the helper or by unregistering.
        engine()?.endEngineFor(runId)
        // The card has to say how the run ended: a handback is a task that did not finish (the card opens on the
        // steps it did get through), and only a question is the owner's turn. "Needs you" with nothing to answer
        // left the card amber and closed, with no step to show.
        endLoopTask(
            when (result) {
                is dev.pocketagent.agent.display.LoopResult.Done -> TaskState.Done
                is dev.pocketagent.agent.display.LoopResult.Ask -> TaskState.YourTurn
                // The owner said no: the task stopped because they chose so, it did not fail.
                is dev.pocketagent.agent.display.LoopResult.HandedBack ->
                    if (result.reason == dev.pocketagent.agent.display.LoopHandback.DECLINED) TaskState.Stopped else TaskState.Failed
            },
        )
        val line = when (result) {
            is dev.pocketagent.agent.display.LoopResult.Done -> texts.text(TextKey.LoopDone, result.answer)
            is dev.pocketagent.agent.display.LoopResult.Ask -> texts.text(TextKey.LoopAsk, result.question)
            is dev.pocketagent.agent.display.LoopResult.HandedBack -> texts.text(
                TextKey.LoopHandedBack,
                handbackReason(result.reason, p),
            )
        }
        // The card leads with the reason when the run failed: a failed task's first line used to be
        // "Settings, not finished", and a wrong key was only explained in the chat below it. The reason is
        // also what carries the way to fix it, so the card and its action cannot disagree.
        if (result is dev.pocketagent.agent.display.LoopResult.HandedBack) {
            // A model failure gets a short label on the card (the chat line below has the whole sentence);
            // any other handback keeps the card's own "didn't finish" line.
            val reason = LoopOutcome.cardKey(result.reason)?.let { texts.text(it) }
            mutable.update { ui ->
                ui.copy(
                    rows = ui.rows.map { row ->
                        if (row is Row.Task && row.id == (ui.rows.lastOrNull { it is Row.Task } as? Row.Task)?.id) {
                            row.copy(reason = reason, suggestion = LoopOutcome.actionKey(result.reason))
                        } else {
                            row
                        }
                    },
                )
            }
        }
        mutable.update { it.copy(mood = Mood.Done, thinking = false, waiting = null, rows = it.rows + Row.Assistant(++seq, line)) }
    }

    /** The reason a handback gives, as one sentence, from the shared table. */
    private fun handbackReason(reason: dev.pocketagent.agent.display.LoopHandback, p: AgentPlan): String =
        texts.text(
            LoopOutcome.reasonKey(reason),
            *LoopOutcome.reasonArgs(reason, p.app.ifBlank { p.pkg }).toTypedArray(),
        )

    /**
     * S4: one line from the agent loop becomes one line of the task.
     *
     * [StepEvent.applyTo] owns the ordering rules (an appended action goes last, an interruption goes before
     * the step it got in the way of, a late plan cannot replace what already happened), so this only has to
     * find the row and write it back.
     */
    override fun applyStep(event: StepEvent) {
        // A late event from a run that is no longer the live one must not touch this task's row: a stopped run's
        // model reply can land seconds later, and appending its line would show the owner an action that run
        // never took. `activeRunId` is the same id the engine uses to accept or drop its own events.
        if (event.runId != (activeRunId ?: event.runId)) return
        mutable.update { ui ->
            val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
            // A plan that arrives before the row exists creates it: the loop plans, then acts.
            if (task == null) {
                val planned = event.applyTo(emptyList())
                if (planned.isEmpty()) return@update ui
                // The row is what the owner reads while the task runs, so an empty title is a blank card.
                // The plan the loop is working is the truth; when there is none, the step itself names the app.
                val working = plan
                return@update ui.copy(
                    rows = ui.rows + Row.Task(
                        ++seq,
                        title = working?.title?.takeIf { it.isNotBlank() } ?: planned.first().text,
                        app = working?.app?.takeIf { it.isNotBlank() } ?: working?.pkg.orEmpty(),
                        pkg = working?.pkg.orEmpty(),
                        steps = planned, upcoming = emptyList(),
                        state = TaskState.Running, startedAt = clock(),
                    ),
                )
            }
            val worded = if (event is StepEvent.Appended) event.copy(text = LoopOutcome.stepText(event.text, texts)) else event
            val steps = worded.applyTo(task.steps)
            if (steps == task.steps) return@update ui
            // Once the loop acts, what it did is the list: the plan's later steps were a guess made before the
            // screen was read, and leaving them under the real actions shows two versions of the same task.
            val upcoming = if (event is StepEvent.Appended) emptyList() else task.upcoming
            // A verified action after an approval means the owner answered and it happened: the card is no longer
            // waiting on them.
            val answered = event is StepEvent.Appended && ui.waiting is Waiting.Approve
            ui.copy(
                rows = ui.rows.map {
                    if (it.id == task.id) {
                        task.copy(steps = steps, upcoming = upcoming, state = if (answered) TaskState.Running else task.state)
                    } else {
                        it
                    }
                },
                waiting = if (answered) null else ui.waiting,
                // The loop keeps the run alive while it works; the row must say so.
                mood = if (ui.mood == Mood.Thinking || answered) Mood.Working else ui.mood,
            )
        }
    }

    /**
     * The stored preference. appui owns the setting (`RunModePref`, SharedPreferences "app"/"run_mode"), and
     * the engine must not depend on appui — so the host supplies it, defaulting to Auto.
     */
    private fun preferredRunMode(): RunMode = runModePreference?.invoke() ?: RunMode.Auto

    /**
     * The device layer's own three answers for the same question.
     *
     * Declared in one place because the two enums exist for a reason: the session may grow modes the device
     * layer must not know about, and a second mapping somewhere else is how a task ends up on the wrong screen.
     */
    private fun RunMode.toDisplayMode(): dev.pocketagent.m0c.display.DisplayMode = when (this) {
        RunMode.Auto -> dev.pocketagent.m0c.display.DisplayMode.Auto
        RunMode.VirtualOnly -> dev.pocketagent.m0c.display.DisplayMode.VirtualOnly
        RunMode.Foreground -> dev.pocketagent.m0c.display.DisplayMode.Foreground
    }

    /**
     * Whether [pkg] may run the scripted scenario **in this build**.
     *
     * Both gates go through here, and it answers for a planned package and for a resolved one, so the belt
     * check cannot disagree with the check it is backing up (single APK: the inbox resolves to our package).
     */
    private fun bundledInbox(): Boolean = engine()?.inboxActivityClass() != null

    /** appui is foreground when the owner sends, so opening the target is allowed here. */
    private fun launchTargetFromForeground(p: AgentPlan) {
        // Belt and braces: even a caller that forgot the check above cannot bring a blocked app forward.
        if (dev.pocketagent.engine.AppBlocklist.blocked(p.pkg)) return
        runCatching {
            // The launcher activity comes from the package manager, never from the package id: an app's entry
            // activity often has a different name, and this app's id and namespace differ.
            val resolved = when (val r = apps(p.pkg)) {
                is InstalledApps.Result.Ready -> r.target
                is InstalledApps.Result.Refused -> return
            }
            val component = AgentLogic.LaunchComponent(resolved.pkg, resolved.activity)
            // The inbox's class name is resolved from the installed package, never built by appending to the
            // application id: this app id is `...appui.proto` while the code namespace is `...appui`, so a
            // `"$pkg.inbox.InboxActivity"` is a class that does not exist and every launch fails with
            // `Error type 3` — which the caller then reports as an observation failure.
            // Our own package as a target means the bundled inbox, never the launcher entry: the launcher activity
            // is the chat itself, and opening it on the task's display moved the owner's whole app off their screen.
            val ownPackage = resolved.pkg == context.packageName
            val activity = (if (ownPackage) engine()?.inboxActivityClass() else component.activity) ?: run {
                Log.w("EngineSession", "inbox activity is not resolvable; refusing the launch")
                return
            }
            val intent = Intent(Intent.ACTION_MAIN)
                .setClassName(p.pkg, activity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            // VD-MB-S3 r2: a task bound to a virtual display must be opened *there*. Starting it on the default
            // display is what pulled the inbox back to display 0 after it had been placed on the virtual one, and
            // the observation then reported `target_unobservable` for the display the plan targets.
            val service = engine()
            val display = service?.currentTaskDisplay() ?: 0
            Log.i(
                "EngineSession",
                "target-launch-decision service=${service != null} display=$display anyVd=${service?.hasAnyVirtualDisplay()} pkg=${p.pkg}",
            )
            // One launch source, decided in TargetLaunch: a bound display is opened only through its lease
            // shell, and a lease that did not resolve is a refusal rather than a fallback to the owner's
            // screen. Both halves are regressions that shipped twice (see TargetLaunchTest).
            when (val decision = TargetLaunch.decide(display, service?.hasAnyVirtualDisplay() == true)) {
                TargetLaunch.Decision.Foreground -> {
                    Log.w("EngineSession", "launch-main-display-path pkg=${p.pkg} activity=$activity")
                    launcher(intent)
                }
                is TargetLaunch.Decision.OnLeaseDisplay -> {
                    // Starting an activity on another display is a privileged operation: the app cannot do it,
                    // and `am start` from the app's uid is refused, so the lease's shell is the only channel.
                    val launched = service?.launchOnTaskDisplay(p.pkg, activity) ?: false
                    if (!launched) {
                        Log.w("EngineSession", "target launch on display ${decision.displayId} refused")
                    }
                }
                is TargetLaunch.Decision.Refused -> {
                    Log.w("EngineSession", "target launch refused reason=${decision.reason}")
                }
            }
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
            // 完全放手: the engine approved the step itself. It is not "waiting" — nobody is being asked —
            // but the owner still reads what happened, and the step stays attributed to them.
            "agent-approval-auto" -> {
                val to = payload.optString("to", plan?.to ?: "")
                mutable.update { it.copy(waiting = null, mood = Mood.Working) }
                say(texts.text(TextKey.AutoApproved, to))
            }
            "agent-approval" -> {
                // The engine names the package; the card names the app the owner asked for.
                val pkg = payload.optString("app")
                val app = plan?.takeIf { it.pkg == pkg && it.app.isNotBlank() }?.app ?: pkg.ifBlank { plan?.app ?: "" }
                val to = payload.optString("to", plan?.to ?: "")
                val body = payload.optString("body", plan?.body ?: "")
                mutable.update { it.copy(waiting = Waiting.Approve(app, to, body), mood = Mood.Waiting) }
                // The loop's steps stay: rebuilding them from the plan here wiped every verified action off the card.
                setTaskState(TaskState.NeedsYou)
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

    /**
     * Ends a loop run's row. Unlike [updateTask] it keeps the steps the loop appended — rebuilding them from the
     * plan is what wiped every verified action off the card the moment the run ended. Only the step still under
     * way takes the outcome: done when the task is answered, failed when it was handed back.
     */
    /** Changes only the task's state, keeping its steps (see [endLoopTask]). */
    private fun setTaskState(taskState: TaskState) {
        mutable.update { ui ->
            val old = ui.rows.lastOrNull { it is Row.Task } as? Row.Task ?: return@update ui
            ui.copy(rows = ui.rows.map { if (it.id == old.id) old.copy(state = taskState) else it })
        }
    }

    private fun endLoopTask(taskState: TaskState) {
        mutable.update { ui ->
            val old = ui.rows.lastOrNull { it is Row.Task } as? Row.Task ?: return@update ui
            val steps = old.steps.map { step ->
                when {
                    step.state != StepState.Current -> step
                    taskState == TaskState.Done -> step.copy(state = StepState.Done)
                    taskState == TaskState.Failed -> step.copy(state = StepState.Failed)
                    else -> step
                }
            }
            ui.copy(rows = ui.rows.map { if (it.id == old.id) old.copy(steps = steps, state = taskState, endedAt = clock(), upcoming = emptyList()) else it })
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
        // Invalidating the token first means anything already in flight (a callback parsed before
        // cancel(), a result that wins the dispatch race) is dropped instead of reporting an error
        // or touching the next conversation.
        sendToken++
        endLiveThought()
        plannerJob?.cancel()
        // FIX1 P0-2: cancelling the job is what actually stops the loop. The engine's stop is still sent (it ends
        // the run the gate knows about), but a loop left running would keep calling submit after the owner said
        // stop — and an approval already waiting must return stopped rather than proceed.
        loopJob?.cancel()
        loopJob = null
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
        val wasAsking = state.value.waiting is Waiting.Approve
        if (hadRun && t != null && t.state !in setOf(TaskState.Done, TaskState.Stopped, TaskState.Failed)) {
            // The loop's verified steps stay on the card; only the one under way is cut short.
            endLoopTask(TaskState.Stopped)
            // One line, because the owner pressed it: a stop during an approval is the case worth spelling out.
            say(texts.text(if (wasAsking) TextKey.TerminalStoppedNotDispatched else TextKey.LoopStopped))
        }
        // Stopping mid-thought ends it: a row left live would say "thinking" forever.
        val endedAt = clock()
        mutable.update {
            it.copy(
                thinking = false, waiting = null, mood = Mood.Ready,
                rows = ThoughtRows.endAllLive(it.rows, endedAt),
            )
        }
    }

    override fun restore(rows: List<Row>): Boolean {
        // Opening history must never cancel a live task: the engine keeps running and the caller is
        // told to wait (or stop it first).
        if (!AgentLogic.mayRestoreHistory(state.value, activeRunId)) return false
        // History replaces the conversation: the send in flight (if any) is superseded, so a late
        // callback or result must not append to rows that no longer belong to it.
        sendToken++
        endLiveThought()
        plannerJob?.cancel()
        receiptJob?.cancel()
        plan = null
        // A restored conversation is history: no task in it is running, nothing is waiting.
        val restored = ThoughtRows.normalizedForRestore(rows).map { row ->
            if (row is Row.Task) row.copy(state = AgentLogic.historyTaskState(row.state), upcoming = emptyList(), endedAt = row.endedAt ?: clock())
            else row
        }
        mutable.value = AgentUiState(rows = restored)
        seq = restored.maxOfOrNull { it.id } ?: 0L
        return true
    }

    override fun reset() {
        sendToken++
        // The rows go away, but the old buffer must stop accumulating: a callback already in flight
        // would otherwise keep appending to a thought nobody will ever read.
        liveThought?.buffer?.close()
        liveThought = null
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

    override fun quoteLast(quote: dev.pocketagent.agent.Quote) {
        mutable.update { it.copy(rows = quoteLastUser(it.rows, quote)) }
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
