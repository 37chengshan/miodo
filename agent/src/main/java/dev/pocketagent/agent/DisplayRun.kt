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

/**
 * One run of the general loop, wired to the device.
 *
 * The session and the engine live in the same process, so this is plain objects rather than a binder seam: the
 * observation comes from the engine's own backend for the task's display, and every action goes through the same
 * `submit` the owner's approval goes through. Nothing here talks to the device directly — that is the point, since
 * the loop must not have a path around the gate.
 */
internal class DisplayRun(
    private val engine: ApprovalEngine,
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
     * Pulls the task back onto this run's display when it jumped to the owner's screen (PhoneGo 6be6d1f, MIT).
     *
     * Called before every read the model is asked about. The attempt budget belongs to the caller: one guard per
     * run, so "two attempts for this run" is the caller's object, not this loop's state. Null keeps the old
     * behaviour for every host and test without a device layer.
     */
    private val guardDisplay: (() -> Boolean)? = null,
) {

    /**
     * Runs until the loop has an answer, needs the owner, or runs out of what it may spend.
     *
     * The observation is read through the engine's backend *for this display*: the owner's screen shows something
     * else entirely, and reading it would report the task's own app as absent.
     */
    suspend fun run(userText: String, afterTurn: () -> Unit = {}): LoopResult {
        var current: Observation = engine.observeForRun()
        val loop = DisplayAgentLoop(
            observer = observer,
            sendOutcome = sendOutcome,
            actionIdPrefix = actionIdPrefix,
            budget = budget,
            clock = clock,
            route = null,
            observe = { current = engine.observeForRun(); current },
            // FIX1 P1-6: this is a peek at what the backend currently holds *without* capturing, which is what the
            // step's before/after comparison needs. It used to be `current.stamp()` — the cached observation — so
            // the submitter's check below compared a value with itself and could never fail. Asking the backend
            // makes the comparison real; the engine's own gate still does the authoritative re-check.
            stamp = { engine.latestStampForLoop() },
            // FIX1 P1-3: settle must mean "the screen stopped changing", not "capture again". A slow app was
            // being reported as STRANDED because three identical captures arrived while it was still loading.
            settle = { current = settleStable(); current },
            planner = planner,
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
                    val result = engine.submit(request)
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
            // PhoneGo 6be6d1f (MIT): a page that jumped to the owner's screen is pulled back before it is read.
            recoverDisplay = guardDisplay,
            // PhoneGo 5283a24 (MIT): a frame of a display drawing nothing is waited out, not planned against.
            // The fallback's verdict belongs to the observation generation it captured, so a readable screen is
            // never mistaken for the blank one that came before it.
            blankFrame = { observation -> textFallback?.blankFor(observation) == true },
        )
        return loop.run(userText, afterTurn)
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

    private fun signatureOf(observation: Observation): String {
        val window = dev.pocketagent.engine.ObservationFacts.foregroundWindow(observation)
        val labels = observation.elements.filter { it.visible }.joinToString("\u0001") { "${it.role}:${it.label}" }
        return "${window?.pkg}/${window?.windowId}/${observation.blockedApp}/$labels"
    }

    private companion object {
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
