package dev.pocketagent.agent

import dev.pocketagent.agent.display.DisplayActionSubmitter
import dev.pocketagent.agent.display.DeviceGateHook
import dev.pocketagent.agent.display.DisplayAgentLoop
import dev.pocketagent.agent.display.DisplayPlanner
import dev.pocketagent.agent.display.LoopBudget
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult
import kotlinx.coroutines.delay

/**
 * One run of the general loop, wired to the device.
 *
 * The session and the engine live in the same process, so this is plain objects rather than a binder seam: the
 * observation comes from the engine's own backend for the task's display, and every action goes through the same
 * `submit` the owner's approval goes through. Nothing here talks to the device directly — that is the point, since
 * the loop must not have a path around the gate.
 */
internal class DisplayRun(
    /**
     * The gate this run submits through. **A var on purpose** (c13 a).
     *
     * `open_app` moves the task to another app, and the engine that gates an action is bound to one `targetPackage`
     * and one `recipientRef` — an action in the new app must go through a new engine. The first version of this
     * wiring captured the constructor argument in four lambdas, so a swap could only have changed the field and not
     * what the lambdas used; every closure below reads this property instead.
     */
    @Volatile private var engine: ApprovalEngine,
    private val planner: DisplayPlanner,
    private val displayId: Int,
    private val packageName: String,
    /** M02: the app as the owner knows it, for the progress line. Null in a host/test that has no plan. */
    private val appName: String? = null,
    private val runId: String,
    private val clock: Clock,
    private val emit: (StepEvent) -> Unit,
    private val budget: LoopBudget = LoopBudget(),
    /**
     * VD-1124 §3: the shell's own task listing, and the move that brings an escaped task home.
     *
     * Both null for a run with no device layer (a replay, a preview, a run on the owner's own screen): the loop then
     * has nothing to watch and behaves exactly as before.
     */
    /**
     * c13c K2: the `open_app` the session's launch seam has confirmed in front, for the loop to adopt on its next
     * read. Read-and-clear, because the confirmation is one-shot. Null (the default: a replay, a test) means nothing
     * is ever expected.
     */
    private val takePendingOpen: (() -> String?)? = null,
    /** c13c K7: this phone's launcher and IME packages, so the loop never adopts them. */
    private val neverAdopted: Set<String>? = null,
    private val listTasks: (() -> List<dev.pocketagent.m0c.display.TaskMove.RootTask>?)? = null,
    private val moveTask: ((Int) -> dev.pocketagent.m0c.display.TaskMove.MoveOutcome)? = null,
    /** See [dev.pocketagent.agent.display.DisplayAgentLoop]: the owner answered and the run goes on. */
    private val afterAnswer: (suspend (pkg: String) -> Unit)? = null,
    /** True while a hand-over is in progress: the app being on the owner's screen is then intended. */
    private val handedOver: () -> Boolean = { false },
    /**
     * A3/E1: the capture path asks "which packages may this run photograph?" while the run is going.
     *
     * Null for a host with no service (a replay, a test). The loop's set is read live; installing it here rather than
     * at construction is what makes the capture see the set as it is *now*.
     */
    private val installAllowed: ((() -> Set<String>)?) -> Unit = {},
    /**
     * Reads the screen from its *picture* when the accessibility tree cannot describe it.
     *
     * Null means no fallback in this build (a test, or a host without the capture path): a screen with no tree is
     * then handed back as NOT_READABLE, exactly as before.
     */
    private val textFallback: dev.pocketagent.agent.display.TextScreenFallback? = null,
    /**
     * M06b: the visual fallback and the frame proof for a screen with neither a tree nor readable text.
     *
     * All defaulted: every existing caller and test keeps the old exactly-NO_VIEW behaviour.
     */
    private val vision: dev.pocketagent.agent.vision.VisionFallback? = null,
    private val visionBound: (suspend (Observation) -> dev.pocketagent.agent.vision.FrameOutcome?)? = null,
    private val visionLease: () -> String? = { null },
    private val visionBudget: dev.pocketagent.agent.vision.VisionFallback.Budget =
        dev.pocketagent.agent.vision.VisionFallback.Budget(),
    /**
     * W1d: whether the run may touch the screen right now. Passed straight through to the loop, which keeps the
     * wait out of the budget; null for a host with no device layer (previews, the gallery, every replay).
     */
    private val deviceGate: DeviceGateHook? = null,
    /**
     * W3a/W3b: where this run's screens and record go.
     *
     * Defaulted to [dev.pocketagent.agent.display.LoopObserver.NONE] so every existing caller and test is unchanged;
     * the session passes a real one when it has a store. Passed straight into the loop rather than read here, so the
     * loop stays the only thing that decides what to do next.
     */
    private val observer: dev.pocketagent.agent.display.LoopObserver = dev.pocketagent.agent.display.LoopObserver.NONE,
    /**
     * W2a: where the run waits for the owner instead of ending. Null keeps the old behaviour, which is what every
     * replay and every test that does not ask for waiting gets.
     */
    private val waitForOwner: dev.pocketagent.agent.display.WaitForOwner? = null,
    /**
     * M01c: called after the engine reports an action completed, so the next still can ring where the tap landed.
     *
     * Only a completed action is reported: a stale/refused one never touched the screen, and a ring on that frame
     * would claim it did. Defaulted so every existing caller and test is unchanged.
     */
    private val onAction: (dev.pocketagent.contracts.ActionRequest) -> Unit = {},
    /**
     * M08b: what a settled send tells the caller, or null to keep the old behaviour.
     *
     * Called with the action's key and the screen before and after the tap; the answer's `mayRetry` is what stops
     * an unknown outcome from being sent again.
     */
    private val sendOutcome: ((String, dev.pocketagent.contracts.Observation, dev.pocketagent.contracts.Observation?) -> dev.pocketagent.agent.display.LoopResult)? = null,
    /**
     * Prefix of this loop's action ids. One run can hold several loops (a staged cross-app task runs one per stage
     * under the same task id), and the journal keys its record by task and action id: two stages both writing
     * "vd-0" made a send's DISPATCHED look COMPLETED by the earlier stage's entry. Defaulted for single loops.
     */
    private val actionIdPrefix: String = "vd",
    /**
     * b16: whether the display this run is on still exists; null for a host with no device layer (tests, replays).
     *
     * The loop ends with DISPLAY_LOST the moment this answers false, instead of spending its blind allowance on a
     * screen the platform has removed.
     */
    private val displayExists: (() -> Boolean)? = null,
    /**
     * The task-wide meter this segment reports into (TOOLS-1124 c12 requirement 2).
     *
     * Defaulted to null, so every existing caller and test — a preview, a replay, a cross-app stage — keeps its own
     * fixed budget exactly as before. Only the session's first segment and its continuation share one.
     */
    private val budgetMeter: dev.pocketagent.agent.display.BudgetMeter? = null,
    /**
     * Builds the engine for the app `open_app` moved the run to (c13 a), or null when this host cannot (a replay, a
     * cross-app stage that already owns its own switch).
     *
     * The session supplies it: `rebuildEngineFor` knows the blocklist and the leased display, and it also settles any
     * approval left open on the old engine. False (or null) means the run does **not** pretend to be in the new app.
     */
    private val rebuildEngineFor: (suspend (pkg: String) -> ApprovalEngine?)? = null,
    /**
     * F2: the raw→filtered→prompt alignment, for a debug build that records observations.
     *
     * Null (the default) keeps every existing caller and test exactly as it was. The session passes the service's
     * writer; the wording comes from the loop's own prompt renderer, so the third stage is what was sent.
     */
    private val observeTrace: dev.pocketagent.agent.display.ObserveTraceWriter? = null,
    /**
     * F5-B: which loop drives this run, frozen when the task started.
     *
     * [EngineChoice.Old] (the default) runs exactly the loop above. [EngineChoice.Mika] runs Mika's `AgentLoop`
     * instead, through the same gate, the same stop latch and the same observation backend — see [runMika]. There is
     * no third path: the choice is one value, read once, and a preference changed mid-run cannot reach this object.
     *
     * Every segment receives the task's frozen choice explicitly. Package switches and display continuations
     * keep the same approval gate, task-wide budget and card timeline; a missing Mika factory refuses the run.
     */
    private val engineChoice: EngineChoice = EngineChoice.Old,
    /**
     * F5-B: where a Mika run publishes the card's F4 events.
     *
     * Null uses the process's own ledger (`TaskRunHold`), which is what the app supplies; a test passes its own so it
     * can assert on the card without touching the process. Unused on the [EngineChoice.Old] path, where the card is
     * built from `StepEvent`s exactly as it was before F5-B.
     */
    private val runLedger: dev.pocketagent.agent.runui.TaskRunLedger? = null,
    /**
     * F5-B: builds this run's Mika loop against the gate and display it is given, and waits for its ending.
     *
     * A factory rather than a constructed run because a Mika run needs the session's context (the model settings,
     * the conversation row) while the *gate* is this object's — and the gate is bound to one app and one display.
     * Null (the default, and every old-path caller) is what makes the Mika branch unreachable without wiring.
     */
    private val mikaRun: (suspend (goal: String, engine: ApprovalEngine, displayId: Int) -> dev.pocketagent.agent.mika.MikaRun.Finished)? = null,
) {

    /**
     * b14: the packages this run's own evidence adopted (see [dev.pocketagent.agent.display.AllowedPackages]).
     *
     * Written once when the run ends. Empty until then, and empty for a run that never adopted anything. A staged
     * task hands this to its state machine so "the model opened another package mid-stage" is not mistaken for the
     * owner leaving the app.
     */
    @Volatile
    var adoptedAfterRun: Set<String> = emptySet()
        private set

    /**
     * Whether this run may have had an **effect** on the phone — the fact a staged task must not replay.
     *
     * b17 item 1: this used to be "an action was handed to the engine", which counted `NOT_DISPATCHED` (the gate
     * refused it before it touched anything) and missed `open_app` (which starts an app without going through
     * `submit` at all). Both are wrong in the dangerous direction: a refusal looked like a side effect, and a real
     * launch looked like none. The rule is now "could this have changed anything":
     *  - counted: COMPLETED / DISPATCHED / UNKNOWN, and every launch this run actually asked for;
     *  - not counted: NOT_DISPATCHED — and any exception counts, fail-closed.
     */
    @Volatile
    var submittedAny: Boolean = false
        private set

    /**
     * Runs until the loop has an answer, needs the owner, or runs out of what it may spend.
     *
     * The observation is read through the engine's backend *for this display*: the owner's screen shows something
     * else entirely, and reading it would report the task's own app as absent.
     */
    suspend fun run(userText: String, afterTurn: () -> Unit = {}): LoopResult {
        // F5-B: one branch, decided by a value frozen when the task started. A Mika run takes the same screen, the
        // same gate and the same stop latch; what differs is which code decides the next step.
        if (engineChoice == EngineChoice.Mika) return runMika(userText)
        var current: Observation = engine.observeForRun()
        // One watcher per run: its attempt count is the run's, not the process's (PhoneGo 6be6d1f counts per run and
        // measured that a success does not reset the budget).
        val escape = if (listTasks != null && moveTask != null) {
            dev.pocketagent.agent.display.EscapedApp(
                pkg = packageName,
                ownDisplay = displayId,
                handedOver = handedOver,
                log = { line -> dev.pocketagent.agent.display.logEscape(line) },
            )
        } else {
            null
        }
        val loop = DisplayAgentLoop(
            observer = observer,
            afterAnswer = afterAnswer,
            // §3: judge before every read, and move the task here so the loop only has to decide what a verdict
            // means. A move that cannot run (no lease shell any more) is still an attempt — it was made.
            watchForEscape = escape?.let { watcher ->
                {
                    // An unreadable listing is "no evidence", not "no escape": the watcher treats it as Fine.
                    val verdict = watcher.judge(listTasks!!.invoke().orEmpty())
                    if (verdict is dev.pocketagent.agent.display.EscapedApp.Verdict.PullBack) {
                        val outcome = runCatching { moveTask!!.invoke(verdict.taskId) }.getOrNull()
                        if (outcome == null) watcher.couldNotMove(verdict.taskId, "no_lease_shell")
                        else watcher.moved(verdict.taskId, outcome)
                        // A refused or unverified move is not a success, and the caller's loop reads again: the next
                        // judge call sees the same task and spends the next attempt (or gives up).
                        if (outcome?.ok == true) {
                            // Moved and verified: the caller must drop the observation it was about to reuse and
                            // read the display the app is now on. Reporting Fine here reused the old screen — the
                            // §1 review's severe bug.
                            dev.pocketagent.agent.display.EscapedApp.Verdict.Moved(verdict.taskId)
                        } else {
                            // The move failed: the display still lacks the app, so reading it and planning against
                            // it would be worse than waiting. The caller skips this read; the next judgement spends
                            // the next attempt, and the cap ends the run.
                            dev.pocketagent.agent.display.EscapedApp.Verdict.PullBack(verdict.taskId, verdict.attempt)
                        }
                    } else {
                        verdict
                    }
                }
            },
            sendOutcome = sendOutcome,
            actionIdPrefix = actionIdPrefix,
            displayExists = displayExists ?: { true },
            budgetMeter = budgetMeter,
            // c13 a: the swap happens on the loop's thread, between two of its turns, so the engine this run submits
            // through can change without two threads disagreeing about which one is current.
            pendingOpen = takePendingOpen,
            neverAdopted = neverAdopted,
            swapEngineFor = rebuildEngineFor?.let { rebuild ->
                { pkg ->
                    val next = rebuild(pkg)
                    if (next == null) {
                        false
                    } else {
                        engine = next
                        true
                    }
                }
            },
            budget = budget,
            clock = clock,
            route = null,
            observe = { current = engine.observeForRun(); current },
            // A blank tree gets one 300 ms re-read before the picture pass or an "unreadable" wait; the wait is
            // real wall time on a device, so it lives in the wiring rather than in the loop's own default.
            blankRetryPause = { delay(it) },
            // FIX1 P1-6: this is a peek at what the backend currently holds *without* capturing, which is what the
            // step's before/after comparison needs. It used to be `current.stamp()` — the cached observation — so
            // the submitter's check below compared a value with itself and could never fail. Asking the backend
            // makes the comparison real; the engine's own gate still does the authoritative re-check.
            stamp = { engine.latestStampForLoop() },
            // FIX1 P1-3: settle must mean "the screen stopped changing", not "capture again". A slow app was
            // being reported as STRANDED because three identical captures arrived while it was still loading.
            settle = { current = settleStable(); current },
            planner = planner.apply {
                // a22: a model request can outlast the display. While it is in flight the loop's own "does this
                // display still exist" answer is asked, and a confirmed absence cancels the request instead of
                // waiting out a screen the run will never read. A main-screen run is never watched: its display is
                // the owner's and does not go away.
                if (this is dev.pocketagent.agent.display.ModelDisplayPlanner) {
                    whileWaiting = displayExists?.takeIf { displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID }?.let { exists -> { !exists() } }
                }
            },
            submitter = DisplayActionSubmitter { request, plannedAt ->
                // A real comparison: `plannedAt` is the stamp the view was built from, and this asks the backend
                // what it holds *now*. A screen that moved while the model was thinking is refused here rather
                // than being acted on; the engine's gate re-checks the same thing authoritatively.
                val now = engine.latestStampForLoop()
                if (now != null && plannedAt != now) {
                    FlowResult(
                        dev.pocketagent.engine.TaskState.HANDOFF,
                        dev.pocketagent.contracts.ActionResult(
                            dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED,
                            "stale_plan",
                        ),
                    )
                } else {
                    // b17 item 1: only a status that may have had an effect counts. The exception case is
                    // fail-closed below (a submit that threw may still have reached the input layer).
                    val result = try {
                        engine.submit(request)
                    } catch (t: Throwable) {
                        submittedAny = true
                        throw t
                    }
                    // The *action's* status is the effect question: NOT_DISPATCHED never touched the phone.
                    if (mayHaveHadAnEffect(result.action.status)) submittedAny = true
                    // M01c: only a completed action earns the tap ring on the next still.
                    if (result.state == dev.pocketagent.engine.TaskState.COMPLETED) onAction(request)
                    result
                }
            },
            displayId = displayId,
            packageName = packageName,
            appName = appName,
            ocrFallback = textFallback?.let { fallback ->
                { observation -> fallback.viewFor(observation, displayId, packageName) }
            },
            // A3 (session A's half): the OCR fallback must judge the picture against the same packages the tree
            // view does. It is built per read from the loop's current set, because that set grows on evidence
            // (Settings -> settings.intelligence after one tap) and a set captured at wiring time would still
            // read the old package's window.
            ocrFallbackForPackages = textFallback?.let { fallback ->
                { observation, packages -> fallback.viewFor(observation, displayId, packages) }
            },
            // M02: why a fallback gave nothing (no capture, protected, empty), for the progress line.
            fallbackOutcome = { textFallback?.lastOutcome },
            vision = vision,
            visionBound = visionBound,
            visionLease = visionLease,
            visionBudget = visionBudget,
            fallbackRefusal = {
                if (textFallback?.protected == true) {
                    dev.pocketagent.agent.display.LoopHandback.PROTECTED_SCREEN
                } else {
                    null
                }
            },
            emit = emit,
            runId = runId,
            deviceGate = deviceGate,
            waitForOwner = waitForOwner,
            // PhoneGo 5283a24 (MIT): a frame of a display drawing nothing is waited out, not planned against.
            // The fallback's verdict belongs to the observation generation it captured, so a readable screen is
            // never mistaken for the blank one that came before it.
            blankFrame = { observation -> textFallback?.blankFor(observation) == true },
            observeTrace = observeTrace,
        )
        // The capture path reads the run's packages while the run is going, and nothing after it: a later run must
        // not inherit this one's set.
        installAllowed { loop.allowedNow() }
        return try {
            loop.run(userText, afterTurn)
        } finally {
            // b14: what this stage's evidence *did* adopt, read before the run is torn down. A staged task's next
            // stage uses this instead of the front-screen snapshot: the model opening another package mid-stage
            // (Settings -> its search app) is the agent's own doing, not the owner leaving.
            // b17 item 3: the package that was **confirmed in front when this stage ended**, not the accumulated
            // table. A → B → A left A's run claiming B was "adopted", so the owner opening B themselves would be
            // let through as the model's own doing. One package, and only if the loop actually settled on it.
            adoptedAfterRun = loop.confirmedFrontNow()?.let { setOf(it) } ?: emptySet()
            installAllowed(null)
        }
    }

    /**
     * F5-B: one run of Mika's loop, on this run's screen and through this run's gate.
     *
     * What is the host's stays the host's — the display, the gate, the observation backend, the stop latch, the
     * record. What changes is who decides the next step: Mika's `AgentLoop` asks the model and calls one tool per
     * turn, and the tool reaches the device only through [dev.pocketagent.agent.mika.GateScreenPort], which submits
     * the same [dev.pocketagent.contracts.ActionRequest] the old loop submitted, into the same engine.
     *
     * The loop runs **in this coroutine**, on the session's loop job. That is what makes the owner's Stop the same
     * mechanism on both paths: `EngineSession.stop()` cancels the job, Mika's loop sees the cancellation, publishes
     * its own `Stopped` ending and rethrows. No second handle exists to keep in step with the session.
     *
     * The run is built by the session ([mikaRun]) because only the session has the model settings and the
     * conversation row; this function's part is the display's — hand the factory this run's gate and display, and
     * turn the loop's ending into the vocabulary the session already reads.
     */
    private suspend fun runMika(userText: String): LoopResult {
        val factory = mikaRun
            ?: return LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.ENGINE, "mika_not_wired")
        val meter = budgetMeter ?: dev.pocketagent.agent.display.BudgetMeter(budget, clock)
        meter.spentLimit()?.let { return LoopResult.HandedBack(it) }
        meter.begin()
        val ending = try {
            dev.pocketagent.agent.mika.withinMikaBudget(meter) { factory(userText, engine, displayId) }
        } catch (_: dev.pocketagent.agent.mika.MikaBudgetTimeout) {
            return LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.TIME, "task_time_budget")
        }
        submittedAny = ending.actions.any { mayHaveHadAnEffect(it.status) }
        // F12: ensure RunObserver / RunRecordStore records Mika endings rather than bypassing persistence at run():217.
        when (val st = ending.status) {
            is com.wangzan101.mika.core.agent.TaskState.Succeeded ->
                observer.onDone(st.answer)
            is com.wangzan101.mika.core.agent.TaskState.Failed ->
                observer.onStopped(ending.hostDetail ?: st.reason)
            else ->
                observer.onStopped(ending.hostDetail ?: ending.reason ?: "cancelled")
        }
        // Mika's terminal states are Succeeded / Cancelled / Failed. A Cancelled run is one the owner stopped, and
        // the session's stop path already cancels this coroutine: `DisplayRun.run` never returns for it (the
        // CancellationException propagates, exactly as it does on the old path). So Cancelled is not mapped to a
        // handback here — mapping it would let a stop reach `finishRun` as "the phone refused the step", which is
        // the lying card the old loop's cancellation handling exists to prevent.
        return mikaEndingOf(ending)
    }

    /**
     * Waits until the screen stops changing, then returns what it settled on.
     *
     * [signature] is what "changed" means: the foreground window and its visible labels, never the refs (those
     * are minted per capture). Two consecutive equal readings are not enough — a list that redraws once between
     * frames looks equal twice — so this requires the same signature for [STABLE_MS] with a [TIMEOUT_MS] ceiling.
     */
    private fun settleStable(): Observation {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var last = engine.observeForRun()
        var lastSignature = signatureOf(last)
        var stableSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
            val next = engine.observeForRun()
            val signature = signatureOf(next)
            if (signature == lastSignature) {
                if (System.currentTimeMillis() - stableSince >= STABLE_MS) return next
            } else {
                lastSignature = signature
                stableSince = System.currentTimeMillis()
            }
            last = next
        }
        // The ceiling is not an error: a screen that never stops moving is exactly what the loop's own
        // identical-observation rule reports, and returning here keeps this layer from inventing an outcome.
        return last
    }

    // b20 item 5: one rule, in `ObservationFacts`, so the loop and the session cannot disagree about whether a switch
    // flip counts as a change. (State is part of it; refs and bounds are not.)
    private fun signatureOf(observation: Observation): String =
        dev.pocketagent.engine.ObservationFacts.screenSignature(observation)

    internal companion object {
        /**
         * b17 item 1: whether an action's status means "this may have changed the phone".
         *
         * The two mistakes this replaces, both in the unsafe direction: `NOT_DISPATCHED` counted (the gate refused
         * the step before it touched anything, so a stage looked unreplayable for free) and a real `open_app` launch
         * did not count at all (it never goes through `submit`).
         */
        fun mayHaveHadAnEffect(status: dev.pocketagent.contracts.ActionStatus): Boolean =
            status != dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED


        /** How long the screen must be unchanged before it counts as settled. */
        const val STABLE_MS = 400L

        /** How often to look while settling. */
        const val POLL_MS = 100L

        /** The settle ceiling; after this the loop decides what a still-moving screen means. */
        const val TIMEOUT_MS = 3_000L
    }
}

/** The backend's current stamp, without capturing: what the gate would plan against right now. */
private fun ApprovalEngine.latestStampForLoop(): ObservationStamp? = latestStampForRun()

/** The observation this run starts from, through the engine's backend (which is already bound to the display). */
private fun ApprovalEngine.observeForRun(): Observation = observeForLoop()

/** The stamp of what this run is looking at, for the step's before/after comparison. */
internal fun Observation.stamp(): ObservationStamp = ObservationStamp(
    taskId = taskId,
    epoch = epoch,
    displayId = displayId,
    incarnation = incarnation,
    generation = generation,
    contentVersion = contentVersion,
)

/**
 * F5C item 7: Mika's ending, in the card's vocabulary. Kept as a function so the three kinds can be asserted
 * without a device.
 *
 * `FailKind` is the loop's own classification of why it stopped, and each kind is a different fact:
 *
 *  - Model      — the model call failed (or the model kept talking instead of acting). Nothing was refused;
 *                 the next step is the network, the key or the model.                    -> MODEL_FAILED
 *  - StepLimit / TokenLimit / TimeLimit — the run spent a budget (steps, tokens, wall time). Nothing failed on
 *                 the phone; the task was too long or too big.                            -> STEP_BUDGET
 *  - Guard / GaveUp / anything else — the loop stopped itself: a guard fired, or the model said it could not
 *                 do it. Nothing failed on the phone.                                    -> LOOP_GAVE_UP
 *
 * None of them is ENGINE ("the phone would not carry out the step"), which is what every one of them used to
 * reach the card as. The loop's own word travels in `detail`, so the report can name the failure without this
 * layer inventing a sentence it does not own.
 */
internal fun mikaEndingOf(ending: dev.pocketagent.agent.mika.MikaRun.Finished): LoopResult {
    // A host ending is a fact about the phone, decided before the model could spend its budget. It travels under the
    // old loop's own reason so EngineSession's existing EscapePolicy question (Auto) / stop (VirtualOnly) runs
    // unchanged — the Mika path must not invent a second way to ask about the owner's screen.
    ending.hostEnding?.let { host ->
        val detail = ending.hostDetail ?: host.name.lowercase()
        return when (host) {
            dev.pocketagent.agent.mika.MikaHostEnding.DisplayLost ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.DISPLAY_LOST, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.EscapedToMain ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.ESCAPED_TO_MAIN, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.AppClosed ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.APP_CLOSED, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.AppLaunchFailed ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.APP_LAUNCH_FAILED, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.EmptyTree ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.EMPTY_TREE, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.WeChatTree ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.WECHAT_TREE, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.VirtualFrameStale ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.NO_VIEW, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.MainLandingUnverified ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.APP_LAUNCH_FAILED, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.OwnerHandledUnchanged ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.STUCK_MECHANICAL, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.OwnerSkipped ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.OWNER_SKIPPED, detail)
            dev.pocketagent.agent.mika.MikaHostEnding.OwnerTimeout ->
                LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.OWNER_TIMEOUT, detail)
        }
    }
    val status = ending.status
    return when (status) {
        is com.wangzan101.mika.core.agent.TaskState.Succeeded ->
            LoopResult.Done(
                ending.answer.orEmpty(),
                ownerFinished = ending.ownerFinished,
                verificationPending = ending.hostDetail == dev.pocketagent.agent.mika.ALARM_READBACK_UNCONFIRMED,
            )
        is com.wangzan101.mika.core.agent.TaskState.Failed -> LoopResult.HandedBack(
            when (status.kind) {
                com.wangzan101.mika.core.agent.FailKind.Model -> when (status.code) {
                    // F5C item 7 + V-28: four provider causes, four sentences. The card's next step differs for a
                    // rejected key, a rate limit, a provider 5xx and an unreachable service; one generic "model
                    // failed" sent the owner to the wrong page for all four.
                    com.wangzan101.mika.core.agent.FailureCode.ModelAuth ->
                        dev.pocketagent.agent.display.LoopHandback.MODEL_KEY
                    com.wangzan101.mika.core.agent.FailureCode.ModelRateLimited ->
                        dev.pocketagent.agent.display.LoopHandback.MODEL_RATE
                    com.wangzan101.mika.core.agent.FailureCode.ModelServer ->
                        dev.pocketagent.agent.display.LoopHandback.MODEL_SERVER
                    com.wangzan101.mika.core.agent.FailureCode.ModelUnreachable ->
                        dev.pocketagent.agent.display.LoopHandback.MODEL_UNREACHABLE
                    else -> dev.pocketagent.agent.display.LoopHandback.MODEL_FAILED
                }
                com.wangzan101.mika.core.agent.FailKind.StepLimit,
                com.wangzan101.mika.core.agent.FailKind.TokenLimit,
                com.wangzan101.mika.core.agent.FailKind.TimeLimit,
                -> dev.pocketagent.agent.display.LoopHandback.STEP_BUDGET
                com.wangzan101.mika.core.agent.FailKind.Guard -> when (status.reason) {
                    "send_unknown", "send_unconfirmed", "send_ticket_missing" ->
                        dev.pocketagent.agent.display.LoopHandback.UNCERTAIN
                    else -> dev.pocketagent.agent.display.LoopHandback.LOOP_GAVE_UP
                }
                else -> dev.pocketagent.agent.display.LoopHandback.LOOP_GAVE_UP
            },
            status.reason,
        )
        // Unreachable in practice (a cancelled run rethrows); if a host ever reached here the honest answer is
        // that nothing finished, not that the task succeeded. A cancelled run is the owner's own stop, so it is
        // not a gate refusal either.
        else -> LoopResult.HandedBack(dev.pocketagent.agent.display.LoopHandback.LOOP_GAVE_UP, "cancelled")
    }
}
