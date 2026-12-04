package dev.pocketagent.agent.display

import dev.pocketagent.agent.StepEvent
import dev.pocketagent.agent.vision.bindsTo
import dev.pocketagent.obstacle.HumanReason
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.cancel

/**
 * What one run is allowed to spend. Whichever runs out first ends the run and hands the task back.
 *
 * The turn limit is a *spend* limit, not a step limit: every turn is one model call, and a model that keeps
 * saying "wait" would otherwise cost money until the owner notices.
 */
data class LoopBudget(
    val maxTurns: Int = DEFAULT_TURNS,
    val maxDurationMs: Long = DEFAULT_DURATION_MS,
    /** Consecutive turns that produced the same screen before we conclude nothing will change. */
    val maxIdenticalObservations: Int = DEFAULT_IDENTICAL,
    /**
     * Consecutive reads the loop threw away as stale (`Refresh`) before it stops trying.
     *
     * A `Refresh` is not a turn: no screen the model saw went by, so a run that only refreshes has asked the model
     * nothing at all. It is bounded on its own so that a loop which can never get a current view — a backend that
     * cannot answer the stamp peek, a view that keeps being replaced — ends in about a second instead of spending
     * the whole 90-second budget re-reading the same screen. Four: a screen that moved once while the model was
     * planning costs one, a pair costs two, and four in a row means the loop is not converging.
     */
    val maxRefreshes: Int = DEFAULT_REFRESHES,
) {
    companion object {
        /**
         * 60 turns (c12 requirement 1).
         *
         * 12 was the wrong unit: a Settings task takes 2–3 turns, but ordering food, or filling a form with a search,
         * a scroll and three edits, does not fit in twelve — measured as one half of "the assistant can do too
         * little". Mika's normal runs are unbounded and stop on the stall detectors (its 60-step constant is for
         * evaluation only; PhoneGo's tasks run 25–35 steps). Those detectors are **untouched**: identical screens,
         * refreshes, the stall watch and the mechanical bound are the real brakes, and they still end a run that is
         * going nowhere long before the turn count does.
         */
        const val DEFAULT_TURNS = 60

        /**
         * Twenty minutes (c12 requirement 1).
         *
         * The old 90 s was inherited from the same 12-turn era. What ends a stuck run is the detectors above, not the
         * clock; this ceiling exists for a task nobody is watching. Waiting for the owner is *not* counted (the loop
         * pauses its clock), so a person taking their time does not consume it.
         */
        const val DEFAULT_DURATION_MS = 20 * 60_000L

        /**
         * How long one dispatched action stays valid — **not** the run's budget.
         *
         * These were the same number, which was harmless while it was 90 s and would have been a safety bug the moment
         * the run's budget became twenty minutes: an approval or an action would have counted as fresh for twenty
         * minutes after the screen it was planned against. Ninety seconds is the old value, kept deliberately: it is
         * the window in which "the owner approved this specific tap on this specific screen" still means anything.
         */
        const val ACTION_DEADLINE_MS = 90_000L

        /** PhoneGo's "stranded" rule: three identical screens mean waiting will not help. */
        const val DEFAULT_IDENTICAL = 3
        const val DEFAULT_REFRESHES = 4

        /** Turns a run gets, once, to act on the answer to a question it asked on its last turn. */
        const val ANSWER_GRACE_TURNS = 5
    }
}

/** Why the loop stopped without an answer. Each one is something the owner can be told. */
enum class LoopHandback {
    /** The turn budget ran out. */
    TURNS,

    /** The loop itself threw: our own fault, not the phone's (U17: a release-build crash read "the phone would not"). */
    INTERNAL,

    /** The wall-clock budget ran out. */
    TIME,

    /** The screen stopped changing, so no further turn could help. */
    STRANDED,

    /**
     * The same call kept landing on the same screen, and telling the model once did not change that.
     *
     * Its own reason, distinct from STRANDED: STRANDED means "nothing is changing on screen"; this means "the
     * model is doing the same thing regardless", which is a different sentence to the owner and a different
     * thing to fix.
     */
    STALLED,

    /**
     * The phone kept refusing steps mechanically and the retry bound ran out (TOOLS-1124 c11).
     *
     * Not [ENGINE] and not a wait: each refusal provably had no effect, the loop re-read and tried something else, and
     * after three on one screen (or six in the run) the honest answer is that this task cannot make progress on this
     * screen. Its own value so the card can say so instead of "the phone would not carry out the step".
     */
    STUCK_MECHANICAL,

    /** The engine refused the action, or could not dispatch it: the loop must not invent its own outcome. */
    ENGINE,

    /** No readable screen for the task's app (closed, or no longer foreground). */
    NO_VIEW,

    /**
     * The screen is readable and belongs to an app this run may not act on (TOOLS-1124 A1–A3).
     *
     * Its own value, not [NO_VIEW], because the two produce different sentences and one of them was a lie: on 5560 a
     * tap handed the frame to `settings.intelligence`, this loop refused 30 readable reads, and the card told the
     * owner that it could not read the screen of the app it had just read 30 times. Nothing was unreadable — the
     * front was somebody else's app.
     */
    OTHER_APP_IN_FRONT,

    /**
     * b16: the display the run is on **no longer exists**.
     *
     * Not [NO_VIEW] and not [ENGINE]: the screen did not go dark or wrong, the platform removed it (wireless
     * debugging turned off kills the helper, and the system drops the display with it). Reads stop being worth
     * waiting for and the owner's next step is a different one — ask whether the rest may run on their screen.
     */
    DISPLAY_LOST,

    /**
     * H8/H18: the display is there but the app's process is gone — no application window at all.
     *
     * Not [NO_VIEW]: the screen did not go unreadable, the app that should be on it no longer exists. Its own value
     * so the card can say "the system closed the app" and the owner knows a retry needs the app opened again, while
     * an unreadable page would send them looking for an accessibility setting that is fine.
     */
    APP_CLOSED,

    /**
     * H8/H18, V-17: a window is there but its accessibility tree has zero nodes, or taps on that unchanged empty
     * screen changed nothing. A self-drawn app (WeChat) gives the loop nothing to plan against.
     *
     * Not [NO_VIEW] for the same reason as [APP_CLOSED]: the screen was captured and has a window; what it lacks is
     * nodes. Its own value so the card says so, instead of "I could not read the screen" about a screen it read.
     */
    EMPTY_TREE,

    /**
     * WeChat's tree is empty and its own accessibility mode is off.
     *
     * The cause is the app's setting, not our service: Mika's WeChat guide records that the list and chat pages
     * are self-drawn; the app itself has no readable tree on the measured phone. Its own value so the card
     * names that setting and never sends the owner to an accessibility toggle that is already on.
     */
    WECHAT_TREE,

    /**
     * A model question was skipped: the owner pressed "skip" on the answer card.
     *
     * Its own value rather than [DECLINED]: nothing was approved or refused, the owner chose not to answer, and the
     * card says that instead of putting a refusal in their mouth.
     */
    OWNER_SKIPPED,

    /**
     * A model question got no answer within the owner wait.
     *
     * The run is frozen on that question, so leaving it alive would be a task waiting for a person who has gone
     * away. The sentence says so and the owner can ask again.
     */
    OWNER_TIMEOUT,

    /** Dispatched but unverified: nothing may be retried, because a retry could repeat a real action. */
    UNCERTAIN,

    /** The owner was asked and said no (or the check of who they are did not pass). Nothing was done. */
    DECLINED,

    /** The step needs the owner to confirm it is them, and this phone has no screen lock to confirm with. */
    NO_LOCK,

    /**
     * The phone stayed locked (or dark) so the task could not be carried on.
     *
     * Its own value, not [ENGINE]: nothing was refused and nothing went wrong on the phone — the owner simply
     * did not unlock, and coming back to unlock and asking again is exactly what will work.
     */
    LOCKED,

    /**
     * The model call failed, in one of five ways the owner can act on.
     *
     * These are *not* [ENGINE]. A key the provider rejected, an account out of money, a rate limit, the
     * provider's own 5xx or a network that cannot reach it are all facts about the model service; telling
     * the owner "the phone would not carry out the step" sends them to look at the wrong thing entirely
     * (that was the bug). One value per cause, so each has its own sentence and its own next step.
     */
    MODEL_KEY,
    MODEL_CREDIT,
    MODEL_RATE,
    MODEL_SERVER,
    MODEL_UNREACHABLE,
    MODEL_REPLY,

    /**
     * The model kept answering without a tool call, so nothing was ever done (c15).
     *
     * Its own value, and deliberately not [STRANDED]: the screen never stopped changing, the model never asked it to.
     * The measured 5560 run ended "the screen stopped changing" after two reads of a page that was fine, because a
     * talking turn was folded into a wait and three waits on one screen read as a stall. What the owner is owed is
     * the truth — the model did not act — because the next step (a different model, or a plain answer) follows from
     * that and nothing follows from "your phone is stuck".
     */
    MODEL_NO_ACTION,

    /**
     * The screen cannot be read *and* cannot be captured.
     *
     * A page that is secure against screenshots (FLAG_SECURE) gives a capturer one flat colour, and its
     * accessibility tree may be withheld as well. Nothing here can describe it, so the owner has to take over —
     * Mika hands these back for the same reason, and telling them "I cannot read the screen" without saying why
     * would leave them retrying a task that cannot work.
     */
    PROTECTED_SCREEN,

    /**
     * VD-1124 §3: the run's app moved to the owner's own display and could not be brought back.
     *
     * Two attempts are made first (PhoneGo 6be6d1f, counted as attempts because a successful pull is undone by the
     * next keystroke). After that the owner is told which app escaped and takes over — following it onto their
     * screen would act where they are reading.
     */
    ESCAPED_TO_MAIN,

    /**
     * F5C item 7: the run ended because the **model call failed** — not because the phone refused anything.
     *
     * Mika's loop ends in `TaskState.Failed(kind = Model)` when its own call chain gives up (attempt 4 of the F7
     * emulator run: `Network` after 34.5 s, then `BadResponse` after 12.9 s, and the run ended). The card used to
     * read "the phone would not carry out the step" — [ENGINE] — which points the owner at the wrong thing.
     * [detail] carries the loop's own word for the failure (`Network`, `BadResponse`, …) so the report can name it
     * without inventing a sentence this layer does not own.
     */
    MODEL_FAILED,

    /**
     * F5C item 7: the run ended because it **spent its step budget** (Mika's `FailKind.StepLimit`).
     *
     * Distinct from [ENGINE] and from [TURNS]: [TURNS] is the old loop's own budget, counted by its own turns;
     * this is Mika's `maxSteps`, and saying "the phone refused" for it is the lie item 7 exists to remove.
     */
    STEP_BUDGET,

    /**
     * Repeated attempts to launch the target app failed or crashed before reaching the foreground.
     */
    APP_LAUNCH_FAILED,

    /**
     * F5C item 7: the run ended because **the loop gave up** — its own guard/closeout stopped it, or the model
     * stopped acting on its own without an answer (`FailKind.Guard`, `GaveUp`, `Model` without a failing call).
     *
     * Not [ENGINE]: nothing was refused and nothing failed on the phone.
     */
    LOOP_GAVE_UP,
}

/**
 * The loop's view of the phone's usability (W1d).
 *
 * Three answers rather than a boolean, because "usable again after you unlocked it" is not the same as "usable
 * all along": after a wait, this iteration's observation was taken on the other side of an unlock and must be
 * re-read before anything is proposed against it.
 */
enum class DeviceGateAnswer {
    /** Usable; the observation in hand is good. */
    Ready,

    /** It was locked and the owner unlocked it: usable, but the screen must be read again. */
    Waited,

    /** Still locked, or the run has used up its waits. The task is handed back, never retried. */
    Blocked,
}

/** What the loop needs from the device layer. Injected, so every case is a replay. */
fun interface DeviceGateHook {
    suspend fun awaitUsable(): DeviceGateAnswer
}

/**
 * What the loop reports as it runs, so the pieces that need a run's history can be attached without changing the
 * loop itself.
 *
 * A listener rather than state inside the loop: the loop is where two other people are working, and everything here
 * is "answer a question about what happened" rather than "decide what to do next".
 */
interface LoopObserver {
    fun onToolStarted(label: String) {}
    fun onToolFinished(state: dev.pocketagent.agent.ToolActivityState) {}

    /** One screen as it was read, before the model is asked about it. [step] is the turn number. */
    fun onObserved(step: Int, pkg: String?, text: String) {}

    /**
     * A read was a frame of a display that is drawing nothing, so the loop waited and captured again.
     *
     * Its own callback rather than [onObserved] with empty text: a blank frame is not evidence about the task,
     * and putting it in the ledger would let a later answer be "verified" against a screen nobody could read
     * (PhoneGo 5283a24, MIT).
     */
    fun onBlank(step: Int) {}

    /** The screen a step acted on had ended: the answer arrived. */
    fun onDone(answer: String) {}

    /** The run stopped without an answer. [reason] is the loop's own word, never a sentence. */
    fun onStopped(reason: String) {}

    /**
     * M02: what the run is doing, or waiting for, while it runs.
     *
     * Defaulted so every existing observer (the run record, the evidence ledger, the tests) keeps compiling and
     * keeps exactly its old behaviour; only an observer that wants the card's line overrides it.
     */
    fun onProgress(progress: RunProgress) {}

    companion object {
        val NONE: LoopObserver = object : LoopObserver {}
    }
}

sealed interface LoopResult {
    /** The owner's question is answered. [receipt]: [answer] is the app's own line (a verified send), not the model's. */
    data class Done(
        val answer: String,
        val ownerFinished: Boolean = false,
        val receipt: Boolean = false,
        /** A write may have occurred and needs inspection. The finished task cannot be resumed automatically. */
        val verificationPending: Boolean = false,
    ) : LoopResult

    /** The model needs something only the owner knows. */
    data class Ask(val question: String) : LoopResult

    data class HandedBack(val reason: LoopHandback, val detail: String? = null) : LoopResult
}

/**
 * S4: the general agent loop — observe, ask the model, act, wait, observe again.
 *
 * Three properties make it safe rather than clever, and each one is a replay in `DisplayAgentLoopTest`:
 *
 *  - **Nothing is submitted without a fresh binding.** [DisplayAgentStep] compares the stamp the plan was made
 *    against with the stamp afterwards; a screen that changed while the model was thinking is re-read, not
 *    acted on. A ref minted from a replaced observation can never reach the gate.
 *  - **Nothing is submitted for a ref the model was not shown.** [DisplayPlanningView] mints a ref only for an
 *    element that is actionable, uniquely referenced in *this* observation and not a credential field.
 *    Duplicate refs and relabelled elements therefore have no name to name.
 *  - **Nothing is retried after an uncertain dispatch.** [ActionStatus.UNKNOWN] ends the run: the engine's own
 *    rule is that a maybe-performed action is never repeated.
 *
 * The loop never decides a run's outcome: it returns a [LoopResult] and the session turns that into rows.
 */
internal class DisplayAgentLoop(
    /**
     * Where a run's history goes: the evidence ledger and the run record. Defaulted so every existing caller and
     * test is unchanged.
     */
    private val observer: LoopObserver = LoopObserver.NONE,
    private val observe: () -> Observation,
    /**
     * The pause before one blank read is re-read.
     *
     * Defaulted to no wait so every replay and test keeps its exact read sequence; the device wiring
     * ([dev.pocketagent.agent.DisplayRun]) passes `delay`, which is what makes the re-read mean "give the
     * screen a moment to draw".
     */
    private val blankRetryPause: suspend (Long) -> Unit = {},
    /**
     * The backend's current stamp — a *peek*, not a new capture. This is what the step compares before and
     * after the model call, so a screen that moved while the model was thinking is detected without paying for
     * a second observation.
     */
    private val stamp: () -> dev.pocketagent.contracts.ObservationStamp?,
    /** Waits for the screen to stop changing; the caller owns the polling policy. */
    private val settle: () -> Observation,
    private val planner: DisplayPlanner,
    private val submitter: DisplayActionSubmitter,
    private val displayId: Int,
    private val packageName: String,
    /**
     * M02: the app as the owner knows it, for the progress line ("WeChat", not `com.tencent.mm`).
     *
     * Null keeps the existing callers/tests unchanged; the reporter then omits the name and the sentence that
     * needs it is not shown.
     */
    private val appName: String? = null,
    /**
     * The fallback for a screen the accessibility tree cannot describe.
     *
     * Android 14's `accessibilityDataSensitive` makes a page's window hand out no root at all, and then the tree
     * is not "empty" — it is *absent*. Mika's answer, which we take: read the picture instead. The fallback
     * captures the display, recognises its text and returns a view built from that text, or null when the screen
     * genuinely has nothing to offer.
     */
    private val ocrFallback: (suspend (Observation) -> DisplayPlanningView?)? = null,
    /**
     * TOOLS-1124 A3: the same fallback, told which packages this run may act on.
     *
     * The single-argument [ocrFallback] binds the target package at wiring time, and the allowed set grows while the
     * run goes (a tap in Settings hands the frame to its search package). This form is asked with the set as it is
     * *now*, so the picture is read against the windows the tree view would accept.
     */
    private val ocrFallbackForPackages: (suspend (Observation, Set<String>) -> DisplayPlanningView?)? = null,
    /** Why the fallback had nothing, when it had nothing: a protected screen is the owner's, not a retry. */
    private val fallbackRefusal: () -> LoopHandback? = { null },
    /**
     * M02: what the last fallback attempt decided (`no_capture`, `protected`, `frame_refused:…`, `empty`, …).
     *
     * Read only to name a wait on the card: a capture that failed and a page that is merely still painting are
     * different sentences. Null/unknown keeps the existing behaviour — no extra event.
     */
    private val fallbackOutcome: () -> String? = { null },
    /**
     * Whether the frame behind an observation was a display that is drawing nothing.
     *
     * PhoneGo 5283a24 (MIT): the moment after a task is moved between displays is black, and handing that to the
     * planner reads as "the page did not change" until the budget runs out. A blank read is a wait and a fresh
     * capture instead, and never a look the model paid for.
     *
     * Defaulted to "never blank", so every existing replay and test is unchanged.
     */
    private val blankFrame: (Observation) -> Boolean = { false },
    /**
     * M06b: the visual fallback for a screen with neither a tree nor readable text.
     *
     * Null keeps every existing replay and test unchanged. A non-null fallback is only consulted when the tree
     * and OCR both produced nothing, and only when its own provider resolution says a picture may be asked about.
     */
    private val vision: dev.pocketagent.agent.vision.VisionFallback? = null,
    /**
     * VD-1124 §3: what to do when the run's app is on the owner's display instead of this one.
     *
     * Called before every read, with the shell's own task listing. It returns [EscapedApp.Verdict.Fine] when there
     * is nothing to do, [EscapedApp.Verdict.PullBack] when the caller moved the task home (the read in hand was
     * taken on a display the app has left, so it is dropped), and [EscapedApp.Verdict.GaveUp] when the attempt
     * budget is spent — the run is then handed back with the cause instead of following the app.
     *
     * Null (the default) is a run with no device layer, a run on the owner's own screen, and every replay.
     */
    private val watchForEscape: (() -> EscapedApp.Verdict)? = null,
    /**
     * Called once when the owner has answered and the run goes on (c16): the host puts the task's app back in front
     * if our own chat is. Never called from a blind read — a cold start is blind too. Null: nothing to do.
     * The package is the one the run is on now, which `open_app` may have changed (c17).
     */
    private val afterAnswer: (suspend (pkg: String) -> Unit)? = null,
    /** M06b: the capture bound to the current observation, asked once per turn for a vision-only screen. */
    private val visionBound: (suspend (dev.pocketagent.contracts.Observation) -> dev.pocketagent.agent.vision.FrameOutcome?)? = null,
    /** M06b: the display lease the run holds; the gate refuses a picture without it. */
    private val visionLease: () -> String? = { null },
    /** M06b: two model calls per step, two locates per run (M06a's constants). */
    private val visionBudget: dev.pocketagent.agent.vision.VisionFallback.Budget =
        dev.pocketagent.agent.vision.VisionFallback.Budget(),
    /** A known route (from the planner): planned once up front, then the loop works the screen. */
    private val route: List<String>?,
    /** Emits with the run id already attached, so a late event can be recognised as late. */
    private val emit: (StepEvent) -> Unit,
    /** The run these steps belong to. */
    private val runId: String = "loop",
    private val budget: LoopBudget = LoopBudget(),
    private val clock: Clock = FixedClock,
    /**
     * Whether the run may touch the screen right now (W1d).
     *
     * Asked before every step that would act. A wait happens while the phone is locked or dark — injected touches
     * are dropped on a dark screen, and an action dispatched into one becomes an `UNCERTAIN` this loop may never
     * retry — and the wait is kept out of the run's budget for the same reason an approval wait is.
     *
     * Null (the default) is "no gate": every existing replay, and any host without the device layer.
     */
    private val deviceGate: DeviceGateHook? = null,
    /**
     * Where a run that needs the owner waits instead of ending (W2a).
     *
     * Before this existed, `ask_user` ended the run and the answer came back as a new send: the screen the model
     * was looking at was gone, and the task started over. PhoneGo's `_ask` and Mika's `WaitingTakeover` keep the run
     * alive, which is what "wait for me here" means to the owner. Null (the default) keeps the old behaviour, so
     * every existing replay and test is unaffected.
     */
    private val waitForOwner: WaitForOwner? = null,
    /**
     * How long one wait may last before the run is handed back. An hour: long enough for a person to find their
     * phone and a code, short enough that a task nobody is watching does not hold a screen forever.
     */
    private val waitTimeoutMs: Long = OWNER_WAIT_MS,
    /**
     * M02: how long one model call may take before the card says the model is still thinking.
     *
     * Eight seconds, measured on the wall clock: shorter than that and every reasoning model would flash the
     * notice on a normal call; longer and the owner reads an unchanging card for the length of the wait they
     * complained about. A test does not need to hit it.
     */
    private val modelSlowMs: Long = DEFAULT_MODEL_SLOW_MS,
    /**
     * M02: how long a gate call may take before it counts as waiting for a person.
     *
     * Dispatch itself is milliseconds. A gate call still running after a second is an approval wait; publishing
     * it immediately would instead flash "waiting for you" on every hands-off action.
     */
    private val ownerWaitMs: Long = DEFAULT_OWNER_WAIT_MS,
    /**
     * M08b: asked after a send's screen settles, with the action key and the screen before and after the tap.
     *
     * Null keeps the old behaviour (no ledger, no receipt) so every replay and every test that does not ask for it
     * is unchanged.
     */
    private val sendOutcome: ((String, Observation, Observation?) -> LoopResult)? = null,
    /**
     * Prefix of this loop's action ids. One run can hold several loops (a staged cross-app task runs one per stage
     * under the same task id), and the journal keys its record by task and action id: two stages both writing
     * "vd-0" made a send's DISPATCHED look COMPLETED by the earlier stage's entry. Defaulted for single loops.
     */
    private val actionIdPrefix: String = "vd",
    /**
     * This app's own package, so the agent never adopts its own UI (TOOLS-1124 A1–A3).
     *
     * Null keeps every existing caller and test unchanged: `AllowedPackages` then skips only that one rule, which is
     * the pre-existing behaviour for a host that has no window of its own on the task's screen.
     */
    private val ownPackage: String? = null,
    /** The task-wide meter this segment reports into; null for a standalone loop (c12 requirement 2). */
    private val budgetMeter: BudgetMeter? = null,
    /**
     * Swaps the gate to the app `open_app` just opened (c13 a), or null when this host cannot (c12 item 3).
     *
     * Called **after** the new app is confirmed in front and **before** the next action, so nothing is ever planned
     * against the old engine's `targetPackage`. False means the swap did not happen: the loop then tells the model
     * plainly and does not act on the new screen through an engine that still believes it is in the old app.
     *
     * A suspend function because the host rebuilds an engine; null keeps every existing caller and test unchanged.
     */
    private val swapEngineFor: (suspend (pkg: String) -> Boolean)? = null,
    /**
     * A package `open_app` has just succeeded with, waiting for the next read to confirm it (c13c K2).
     *
     * The planner cannot record it: it is built before this loop exists. The session's `open_app` path leaves the
     * package here, and the loop hands it to the adoption rule on its next read — once, and still subject to seeing
     * the package in front with content. Null (the default) is every existing caller and test.
     */
    private val pendingOpen: (() -> String?)? = null,
    /**
     * The packages this phone must never act on: its actual HOME handlers and enabled IMEs (c13c K7).
     *
     * Null (the default) falls back to the AOSP ids, which is right for a test and wrong for a vivo phone.
     */
    private val neverAdopted: Set<String>? = null,
    /**
     * The package the current engine is bound to (c13c K3).
     *
     * Defaults to this loop's own [packageName]: the run starts bound to the app the task is about. A swap updates
     * it, which is what lets A → B → A come back — the allowed set cannot answer this, because it says what may be
     * *acted on*, not what the gate is currently *looking at*.
     */
    private var enginePackage: String? = packageName,
    /**
     * b16: whether the display this run is on still exists.
     *
     * The one fact that tells "the screen is unreadable for a moment" from "there is no screen any more". A display
     * the platform removed (wireless debugging off kills the helper) answers false, and the loop then ends with
     * [LoopHandback.DISPLAY_LOST] at once instead of spending its blind allowance on a screen that is not there.
     *
     * Null keeps every existing caller and test unchanged: a host without a device layer has no display to lose.
     */
    private val displayExists: () -> Boolean = { true },
    /**
     * F2: raw→filtered→prompt alignment for every observation, when a debug build records it.
     *
     * Null (the default) is every existing caller and test: the file is a diagnostic, and a run that does not ask
     * for it pays nothing.
     */
    private val observeTrace: ObserveTraceWriter? = null,
) {
    private val elapsed = PausableClock(clock)

    /**
     * The task's shared accounting, when this loop is one segment of a longer task (c12 requirement 2).
     *
     * The budget this loop was built with is already "what is left" (the session derives it from the meter). What the
     * meter adds is the *reporting*: turns as they are spent and the pauses this segment took, so the continuation's
     * budget is the remainder rather than the whole allowance again. Null keeps every existing caller and test exactly
     * as it was — a standalone loop with a fixed budget.
     */
    private val meter: BudgetMeter? = budgetMeter

    /**
     * The packages this run may act on (TOOLS-1124 A1–A3).
     *
     * Seeded with the task's target and grown only on evidence — one of our own dispatched actions, then a different
     * package in front on the same display — so a tap that opens another package's activity is followed and the
     * owner's own app switch is not. See [AllowedPackages] for the rules and the measured failure they come from.
     */
    /**
     * How many mechanical refusals this run may absorb (TOOLS-1124 c11).
     *
     * One per run, for the same reason as [allowedPackages]: a finished run's refusals must not spend the next
     * task's allowance.
     */
    private val mechanicalRefusals = MechanicalBudget()

    /**
     * How many times "the owner handled it, and the screen did not change" this run may be told to the model (c16 F3).
     *
     * Its own budget rather than [mechanicalRefusals] because the two are different events: that one counts the
     * phone refusing a step, this one counts a *person's* answer that changed nothing. Sharing would make an owner
     * who pressed "handled it" twice spend the whole run's mechanical allowance.
     */
    private val ownerHandledUnchanged = MechanicalBudget()

    private val allowedPackages = AllowedPackages(
        target = packageName,
        ownPackage = ownPackage,
        // c13c K7: the phone's own launcher and enabled IMEs, when the session could ask. Null keeps the AOSP
        // fallback for every caller that has no package manager (tests, replays).
        never = neverAdopted,
    )

    /**
     * The packages this run may act on *right now*.
     *
     * The set grows on evidence (a tap that opens another package's activity). A capture or a view built from a set
     * read once at wiring time would keep describing the app the run has already left, so the host reads it live.
     */
    fun allowedNow(): Set<String> = allowedPackages.current()

    /**
     * b17 item 3: the app this run last confirmed in front, or null before any read.
     *
     * Distinct from [allowedNow] on purpose. The allowed set is cumulative (A → B → A leaves both), which is right
     * for "what may I act on" and wrong for "who did I switch to": a staged task that let the accumulated set excuse
     * the *owner* opening B afterwards was reading a history as a present fact.
     */
    fun confirmedFrontNow(): String? = lastConfirmedFront

    /** b17 item 3: the package the last settled read found in front, and that this run allowed. */
    @Volatile private var lastConfirmedFront: String? = null

    /** M06b: the proven frame for the current turn, if this turn is a vision-only screen. */
    private var visionFrame: dev.pocketagent.agent.vision.FrameOutcome? = null

    /** M06b: the observation that frame was bound to (the locate re-validates against it). */
    private var visionObservation: dev.pocketagent.contracts.Observation? = null

    /**
     * The step, built per run because the M02 progress reporter is per run.
     *
     * The budget pause brackets the gate call only: `submit` is where the run waits for a person, and that wait
     * must not count against the run's 90 seconds. A slow *action* still does. The two slow-watches live here
     * because they are waits the loop's own thread cannot observe: the model and gate calls block it.
     */
    private fun stepFor(progress: RunProgressReporter, spendTurn: () -> Unit) = DisplayAgentStep(
        planner = planner,
        submitter = submitter,
        toolStarted = observer::onToolStarted,
        aroundSubmit = { body ->
            elapsed.pause()
            // M02: an action is being dispatched. If the gate is still inside this call after a second, it is
            // waiting for a person; the timer is cancelled the instant dispatch returns.
            progress.post(RunPhase.Executing)
            val waiting = progress.slowAfter(
                afterMs = ownerWaitMs,
                still = RunPhase.Executing,
                stillReason = null,
                report = RunPhase.AwaitingOwner,
            )
            try {
                body()
            } finally {
                waiting()
                elapsed.resume()
            }
        },
        // M02: the one model call. The notice has to be fired from another dispatcher, because this thread is
        // inside the blocking provider call; see RunProgressReporter.slowAfter.
        aroundPlan = { block ->
            spendTurn()
            progress.post(RunPhase.Planning)
            val slow = progress.slowAfter(
                afterMs = modelSlowMs,
                still = RunPhase.Planning,
                stillReason = null,
                report = RunPhase.Planning,
                reportReason = WaitReason.ModelSlow,
            )
            try {
                block()
            } finally {
                slow()
            }
        },
        // M06b: the vision turn's one action. It reads the frame/observation captured for this turn, so a locate
        // after the screen moved is refused rather than answered from a stale picture.
        visionLocate = vision?.let { fallback ->
            { view, tool ->
                val observation = visionObservation
                if (observation == null) {
                    dev.pocketagent.agent.vision.VisionFallback.Outcome.Refused(
                        dev.pocketagent.agent.vision.FrameRefusalKind.NO_CAPTURE,
                    )
                } else {
                    fallback.locate(
                        view = view,
                        bound = visionFrame,
                        wanted = tool.wanted,
                        evidence = dev.pocketagent.agent.vision.ScreenEvidence(
                            treeComplete = false,
                            treeNodes = 0,
                            ocrLines = 0,
                            wantedFoundByOcr = false,
                        ),
                        observation = observation,
                        expectedLease = visionLease(),
                        budget = visionBudget,
                        expectedLabel = tool.label,
                    )
                }
            }
        },
        // `wait_until` is the one tool that spends wall time on purpose, so it is the one that needs the screen
        // reader and a clock: reading every 250 ms here is what keeps a slow page from costing a turn per read.
        readScreen = { observe() },
        // A blank display answers neither "there" nor "gone": the wait keeps looking (PhoneGo 5283a24, MIT).
        blankRead = blankFrame,
        // c18 item 6: a `scroll_to` is many gestures inside one turn, so it asks the run's own budget between them.
        // Stop arrives as a cancellation of the caller's coroutine, which `runCatching` cannot swallow and which the
        // loop rethrows; this is about the clock, which nothing else could check mid-search.
        mayContinue = { elapsed.budgetNow() - startAt < budget.maxDurationMs },
        clock = clock,
    )
    /**
     * The name [AllowedPackages] judges evidence by, taken from the request that was actually dispatched.
     *
     * Never from the model's own wording: a request that says "wait" changed nothing on screen, and using it as the
     * cause of the next foreground change would adopt whatever the owner did in between.
     */
    private fun toolNameOf(request: dev.pocketagent.contracts.ActionRequest?): String = when (request?.params) {
        is dev.pocketagent.contracts.ActionParams.Tap -> "tap"
        is dev.pocketagent.contracts.ActionParams.TapAt -> "tap_text"
        dev.pocketagent.contracts.ActionParams.LongPress -> "long_press"
        dev.pocketagent.contracts.ActionParams.DoubleTap -> "double_tap"
        is dev.pocketagent.contracts.ActionParams.SetText,
        is dev.pocketagent.contracts.ActionParams.SetTextAt,
        -> "type"
        is dev.pocketagent.contracts.ActionParams.EditorAction -> "press_key"
        is dev.pocketagent.contracts.ActionParams.Scroll -> "scroll"
        is dev.pocketagent.contracts.ActionParams.Swipe -> "swipe"
        dev.pocketagent.contracts.ActionParams.Back -> "back"
        is dev.pocketagent.contracts.ActionParams.Key -> "press_key"
        is dev.pocketagent.contracts.ActionParams.System -> "system"
        null -> "none"
    }

    private val startAt = elapsed.budgetNow()

    /**
     * Runs the task, publishing progress on the way.
     *
     * The wrapper owns the per-run reporter and its timer scope. Every way out of [runBody] — done, ask, handback,
     * stop cancellation, an exception — passes through the same `finally`, so `Finished` is published exactly once
     * and no slow-watch outlives the run.
     */
    suspend fun run(userText: String, afterTurn: () -> Unit = {}): LoopResult {
        val timers = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        val progress = RunProgressReporter(
            runId = runId,
            app = appName,
            clock = clock,
            timers = timers,
            emit = observer::onProgress,
        )
        try {
            return runBody(userText, afterTurn, progress)
        } finally {
            progress.finish()
            timers.cancel()
        }
    }

    /** [afterTurn] runs between turns, so a caller can persist state or check for a stop. */
    private suspend fun runBody(
        userText: String,
        afterTurn: () -> Unit,
        progress: RunProgressReporter,
    ): LoopResult {
        route?.takeIf { it.isNotEmpty() }?.let { emit(StepEvent.Planned(runId, it)) }
        var turns = 0
        // Once per run: a question asked on the last turn that the owner answers gets turns to act on the answer.
        var graceTurns = 0
        fun maxTurns() = budget.maxTurns + graceTurns
        fun spendTurn() {
            turns++
            meter?.spendTurns(1)
        }
        // Charge when planning starts: a stale read before this call is free; one after it isn't.
        val step = stepFor(progress, ::spendTurn)
        var identical = 0
        // F12: every engine-caused ending names the action, the gate's reason and the rule. Identity only — never
        // screen text or typed input — so the line is safe in a release build, which is where the device run had
        // nothing to read.
        fun logEngineEnd(reason: String?, request: dev.pocketagent.contracts.ActionRequest?, rule: String? = null) {
            val action = request?.let { "${it.actionId}/${toolNameOf(it)}" } ?: "none"
            val named = reason ?: "none"
            DisplayPlanningView.logger(
                "engine-end run=$runId action=$action reason=$named rule=${rule ?: named} turn=$turns display=$displayId",
            )
        }
        var previous: String? = null
        /** Reads thrown away as stale since the last turn that reached the model; see [LoopBudget.maxRefreshes]. */
        var refreshes = 0
        // W5A: the screen this run is on, and the switches it asked for. Declared with the other per-run state so
        // the identity is per run, not per process: two runs on two displays must not share an answer.
        var screenWatch: ScreenWatch? = null
        // FIX1 P1-4: the verified lines, so the model can see what it already did instead of repeating it.
        val done = mutableListOf<String>()
        /** Whether any action was ever dispatched. Distinguishes "the page never moves" from "my steps do nothing". */
        var dispatched = false
        // Questions the owner answered while this run waited, so the next model turn learns what they said
        // instead of asking again. Kept out of [done]: nothing happened on screen.
        val answered = mutableListOf<Pair<String, String>>()
        var actionId = 0
        var interruptionReported = false
        /** Poki's StallWatch: the same call, or two calls taking turns, on a screen that never changes. */
        val stall = StallWatch()
        val stallPolicy = StallPolicy()
        /** The one change-of-approach line, shown to the planner on the turn after a stall was reported. */
        var nudge: String? = null
        // PhoneGo c7c121c: scrolls in a row. At [TurnContext.SCROLL_RUN] `scroll` is withheld until anything else
        // completes; a long page still reads, a page scrolled twenty times does not.
        var scrollRun = 0
        // 11-22 (OCR): scroll_to swipes the same way, so it is withheld with scroll and counts toward the run.
        fun withheld(): Set<String> = if (scrollRun >= TurnContext.SCROLL_RUN) setOf("scroll", "scroll_to") else emptySet()
        /** The settled screen the previous turn ended on, if this turn may start from it. */
        var pendingObservation: Observation? = null
        /** Popups closed in this step and in this run: Poki's per-step and per-run bounds. */
        var popupsClosedThisStep = 0
        var popupsClosedThisRun = 0
        /** False until the first screen of this run is readable: that first one may be a cold app start. */
        var firstViewSeen = false
        /**
         * The **element** this run last typed into, from the observation it was typed on (c13 R1).
         *
         * The first version kept a ref, which cannot work: refs are minted per read and two reads share none, so the
         * step could never find the field again and every submit fell back to "the only editable field" (and, with two
         * of them, to telling the model to tap the input — forever). An element's identity survives a re-read.
         *
         * Cleared on a package switch (the field belonged to the old app) and when `open_app` moves the run.
         */
        var lastTypedElement: Element? = null
        // What the engine is bound to right now; a swap inside the loop reassigns it (c13c K3).
        fun enginePkg(): String? = enginePackage
        // When the current run of unreadable screens started, in budget time. Null means "the screen is
        // readable"; the first screen after launch gets a much longer allowance than a mid-run transition.
        var blindSince: Long? = null
        /** Reads spent on the current unreadable stretch; the backstop for a clock that does not move. */
        var blindReads = 0
        /** When the current "page is there but has nothing actionable" stretch started, in budget time. */
        var pageSeenSince: Long? = null
        /** Reads spent on the current "page is there, nothing actionable" stretch; the clock-independent ceiling. */
        var emptyPageReads = 0
        // PhoneGo 5283a24: a display that is drawing nothing after a move. Its own short patience, kept out of the
        // blind allowance so a transient blank does not spend the run's 3 s (or 12 s cold-start) budget.
        var blankSince: Long? = null
        var blankReads = 0


        while (true) {
            // Out of turns: say what was actually done. A run that reached the Wi-Fi page and stopped is not the
            // same as one that never left the home screen, and the owner can only tell them apart if the answer
            // says which — PhoneGo's `_achieved` / "做到了一半".
            if (turns >= maxTurns()) {
                return LoopResult.HandedBack(LoopHandback.TURNS, done.takeIf { it.isNotEmpty() }?.joinToString("；"))
            }
            if (elapsed.budgetNow() - startAt >= budget.maxDurationMs) return LoopResult.HandedBack(LoopHandback.TIME)

            // A settled screen from the previous turn is reused: the effect verdict already read it, and reading
            // the tree twice for one moment is both slower and a chance for the two reads to disagree.
            // VD-1124 §3: the app may have left this display between turns (a NEW_TASK page, a deep link, the
            // platform's own launch decision). The listing is read *before* the screen, because every read taken
            // while the app is elsewhere describes a display it is no longer on.
            when (val escape = watchForEscape?.invoke()) {
                is EscapedApp.Verdict.Moved -> {
                    // The app is home again, but everything in hand was read from the display it had left. Both the
                    // pending observation and this turn's read would describe the wrong screen, so the loop starts
                    // a fresh iteration instead of planning against them.
                    pendingObservation = null
                    continue
                }
                is EscapedApp.Verdict.PullBack -> {
                    // The move did not land: this display has no app to read. Reading it and planning against an
                    // empty screen is how a run acts on nothing; skip the turn and let the next judgement spend the
                    // remaining attempt (the cap then ends the run with the cause).
                    pendingObservation = null
                    continue
                }
                EscapedApp.Verdict.GaveUp ->
                    return LoopResult.HandedBack(LoopHandback.ESCAPED_TO_MAIN, detail = "vd-escape")
                else -> Unit
            }

            // M02: the loop is looking at the screen now. A reused observation still means "this is what the run
            // is working on", which is what the card says.
            progress.post(RunPhase.ReadingScreen)
            var observation = pendingObservation ?: observe()
            pendingObservation = null
            // A blank tree is given one short re-read before it is judged: a window that has just switched, is
            // repainting, or has not been handed to the accessibility service yet reads empty for a moment, and
            // the picture pass or the "unreadable" wait it would otherwise trigger costs far more (Mika 2fa4e1a3,
            // narrowed by 82b08529: a window the system reports unreadable is not retried).
            observation = BlankReadRetry.read(observation, allowedPackages.current(), displayId, blankRetryPause) { observe() }
            // M06b: the locate re-validates against this very observation; a frame from another turn is refused.
            visionObservation = observation
            visionFrame = null
            // W5A contract: ownership is the screen (display + backend incarnation), not the front package, and a
            // switch this loop asked for is neither a stall nor a loss. The route comes from the observation
            // itself, so a run whose backend was rebuilt is told, and one that walked into another app on the same
            // screen is not.
            //
            // This is a *different* question from the stall watch below: that one asks "is the model repeating
            // itself on a screen that will not move", this one asks "is this still my screen, and did I mean to be
            // here". A planned switch therefore clears both — the reads a launch takes must not count as the model
            // failing to make progress, or a legitimate cross-app run would end STALLED.
            val watch = screenWatch ?: ScreenWatch(ScreenRoute.of(observation)).also { screenWatch = it }
            pendingOpen?.invoke()?.let { wanted ->
                allowedPackages.expect(wanted, displayId)
                // The launch arrived: this read is the arrival. The watch is told *before* it classifies, because a
                // rebuilt backend is a new incarnation and would otherwise read as "the run lost its screen"
                // (c13c K2 — the reason the first `open_app` looked like it never connected).
                watch.planSwitch()
            }
            when (watch.classify(ScreenRoute.of(observation))) {
                ScreenChange.Lost ->
                    // b16: a lost route on a display that no longer exists is the display, not the app.
                    return LoopResult.HandedBack(
                        if (displayExists()) LoopHandback.NO_VIEW else LoopHandback.DISPLAY_LOST,
                    )
                ScreenChange.Planned -> {
                    identical = 0
                    previous = null
                    stall.reset()
                }
                ScreenChange.Progress -> Unit
            }
            // b17 item 3: whatever this settled read shows in front, when it is an app this run may act on.
            dev.pocketagent.engine.ObservationFacts.foregroundPackage(observation)
                ?.takeIf { allowedPackages.allows(it) }
                ?.let { lastConfirmedFront = it }


            // TOOLS-1124 A1–A3: a switch our own action caused makes its package part of this run, so the view below
            // can be built for it. This is the measured 5560 case — Settings → settings.intelligence after one tap —
            // and it is deliberately evidence-gated: see AllowedPackages for why the owner's own switch is not ours.
            // Nothing here relaxes admission or the blocklist; both answer "can this be read" before we ask "may this
            // run act on it".
            // c13c K2: the session's `open_app` succeeded and named a package. Hand it to the adoption rule now, on
            // the read that is about to be checked — the rule still has to see the package in front with content.
            // **Not** consumed here: `open_app` returns once the app is in front, but the read the loop takes next
            // can still race a first frame. The expectation stays until the package is actually seen (below), so a
            // read that arrives early does not throw the confirmation away — that race is exactly how the original
            // version never adopted anything.
            var swappedThisIteration = false
            allowedPackages.needsSwitchTo(observation, displayId, enginePkg())?.let { adopted ->
                // The order matters (c13 a): adopt only once the new package is *confirmed in front*, which is what
                // `adoptable` proves, and swap the gate **before** the next action so nothing is planned against the
                // old engine's `targetPackage`.
                val swap = swapEngineFor
                // Same package: the engine is already bound to it, so there is nothing to rebuild (c13c K3). This is
                // also what keeps a repeated `open_app` confirmation from tearing down a healthy engine.
                val swapped = if (swap == null || adopted == enginePkg()) {
                    true
                } else {
                    runCatching { swap(adopted) }.getOrDefault(false)
                }
                if (!swapped) {
                    // Not adopted: acting here would go through an engine that still believes it is in the old app.
                    // The model is told, and the loop's own refusal path (the view will not build for a package the
                    // run may not act on) ends the run honestly rather than acting on a screen nothing gates.
                    nudge = "opened $adopted, but I could not take over that app's screen; ask the owner or finish"
                    DisplayPlanningView.logger("allow-adopt refused pkg=$adopted display=$displayId")
                    allowedPackages.clearExpected()
                } else {
                    allowedPackages.adopt(adopted)
                    allowedPackages.clearExpected()
                    swappedThisIteration = true
                    enginePackage = adopted
                    // b17 item 3: the front this run itself confirmed by switching to it.
                    lastConfirmedFront = adopted
                    // The field belonged to the app this run just left; its identity can never match the new app's
                    // tree. Same for the observation the next turn must re-take.
                    lastTypedElement = null
                    // A log line, not a step: the card's rows are the task's own progress and the owner's copy comes
                    // from the copy table. "Followed into X" is a mechanic, and a mechanic written here would be text
                    // the owner never asked to read (VIVO F9).
                    DisplayPlanningView.logger("allow-adopt pkg=$adopted display=$displayId")
                }
            }

            // c13c K4: the swap just replaced the engine, and `observation` was read through the *old* one. Building
            // the view from it would plan against a tree the new engine never saw — and submitting it would send an
            // action whose target ref does not exist for the engine that now holds the gate. Read again, now that the
            // engine is bound to the new package, and use that.
            if (swappedThisIteration) {
                val fresh = settle()
                if (fresh == null) {
                    logEngineEnd("observation_unreadable_after_switch", null)
                    return LoopResult.HandedBack(LoopHandback.ENGINE, "observation_unreadable_after_switch")
                }
                observation = fresh
                // On the owner's screen a rebuilt gate reads through a new backend, with a new incarnation: without
                // this the next read is "the run lost its screen" and the task ends on the app it just followed.
                watch.arrivedAt(ScreenRoute.of(fresh))
            }

            // Something that is not the task's app is drawn over it: reported once, and never counted as one of
            // the route's steps (it is something in the way, not something the task does).
            val interruption = interruptionOver(observation)
            if (interruption != null && !interruptionReported) {
                interruptionReported = true
                emit(StepEvent.Inserted(runId, interruption))
            }

            // A screen mid-transition (the page a tap left sliding out, the new one not laid out yet) has nothing
            // visible to act on. That is a moment, not a verdict: let it settle, and hand back only when it stays
            // unreadable. It does not count toward "the screen stopped changing" either.
            // A window the service was never handed is neither a moment nor an empty page. The backend names it so
            // this branch does not wait on a tree the platform has already refused to expose (Mika keeps the
            // window; we keep the cause).
            observation.treeProblem?.let { problem ->
                DisplayPlanningView.logger("tree-problem run=$runId display=$displayId problem=$problem")
                return LoopResult.HandedBack(
                    if (packageName == WECHAT_PACKAGE) LoopHandback.WECHAT_TREE else LoopHandback.EMPTY_TREE,
                    detail = problem,
                )
            }
            var view = DisplayPlanningView.from(observation, displayId, allowedPackages.current(), lastTypedElement)
            // F2: which channel described the screen the model is about to read. It travels into the observation trace,
            // because a table read from a picture has no refs at all and a reader comparing it with the raw tree
            // without knowing that would conclude the filter lost everything.
            var source = ScreenSource.TREE
            // Why the tree's table could not be acted on, when it could not: the same word the handback carries.
            var noTarget: String? = null
            val treeHasNoTarget = view != null &&
                view.nodes.none { it.ref != null } && view.textLines.isEmpty() && !view.visionOnly

            /**
             * Reads this display's picture as text, for the one planner that can answer it.
             *
             * F2: the call is here once, for the two cases that need it (a table with rows and no target, and a tree
             * that withheld its content) — two copies of it drifted apart before, one of them skipping the
             * package-aware fallback that carries the refusal reason the log exists for.
             */
            suspend fun readByOcr(): Boolean {
                if (ocrFallback == null || planner !is TextScreenPlanner) return false
                progress.post(RunPhase.ReadingScreen)
                val packages = allowedPackages.current()
                // J4: when the package-aware fallback exists it is the ONLY one called. Its null means "this picture
                // has nothing readable" (no text, protected, no window), and asking a second fallback then took a
                // second capture and a second OCR pass — and overwrote the first one's outcome, erasing the reason
                // (`no_window_for_packages`) the log exists to carry.
                val read = if (ocrFallbackForPackages != null) {
                    ocrFallbackForPackages.invoke(observation, packages)
                } else {
                    ocrFallback!!.invoke(observation)
                } ?: return false
                view = read
                source = ScreenSource.OCR
                return true
            }

            /**
             * Offers the model a picture of **this** display, when a proven one binds to this observation.
             *
             * The binding is the safety property: a host that answered with a frame of another display (the owner's
             * phone while the task runs on a virtual screen), of another lease, or of an older moment would otherwise
             * produce a vision-only view the model reads as this screen — and the picture itself is never uploaded, so
             * the upload gate could not have caught it.
             */
            suspend fun readByPicture(): Boolean {
                val provider = vision ?: return false
                val window = observation.windows.lastOrNull {
                    it.type == dev.pocketagent.contracts.WindowType.APPLICATION
                } ?: return false
                val bound = visionBound?.invoke(observation)
                visionFrame = bound
                if (bound !is dev.pocketagent.agent.vision.FrameOutcome.Proven) return false
                if (!bound.frame.bindsTo(observation, displayId, visionLease?.invoke())) return false
                if (!provider.available()) return false
                view = DisplayPlanningView.fromVision(
                    stamp = observation.stampForPlan(),
                    packageName = packageName,
                    windowId = window.windowId,
                    windowType = window.type,
                    displayId = displayId,
                )
                source = ScreenSource.VISION
                return true
            }

            // 1. The tree described rows and none of them can be acted on: the JD shape (`- (not actionable) other:
            //    搜索栏`, nothing tappable near it, and the model answering "the search bar has no ref, so I can't tap
            //    it"). The order — this display's text, then this display's picture — is decided in one tested place.
            if (treeHasNoTarget) {
                val decision = ScreenFallback.decide(
                    treeView = view,
                    treeRows = view?.nodes?.size ?: 0,
                    hasActionable = false,
                    ocrWired = ocrFallback != null && planner is TextScreenPlanner,
                    visionWired = vision != null && vision.available() && visionBound != null,
                )
                noTarget = decision.reason
                DisplayPlanningView.logger(
                    "no-target run=$runId display=$displayId rows=${view?.nodes?.size ?: 0} " +
                        "reason=${decision.reason} next=${decision.step.wire}",
                )
                if (decision.step == ScreenSource.OCR) readByOcr()
            }

            // 2. The tree could not describe this screen. On Android 14 that is a page whose window hands out no root
            //    (accessibilityDataSensitive), and the answer is the picture: Mika's route, which we take. Only a
            //    screen with nothing on it at all reaches NO_VIEW now.
            //    No planner that can read text means the fallback has nobody to answer it: asking for a picture would
            //    cost a capture per turn to produce a view the step must reject.
            val withheldTree = view == null
            if (withheldTree) readByOcr()
            // M06b: the tree and OCR both had nothing, but a *proven* picture of this moment exists: the screen may
            // still be read by a vision model. A refused or unproven frame changes nothing — NO_VIEW stays.
            if (withheldTree && view == null && vision != null) {
                if (!readByPicture()) progress.post(RunPhase.WaitingForContent, WaitReason.VisionUnavailable)
            }
            // 3. A table of rows with no ref that OCR could not improve on is still the best evidence there is — but
            //    a picture may exist. Same rule, same order, one decision.
            if (treeHasNoTarget && source == ScreenSource.TREE && view != null) readByPicture()

            // The one local name for "the screen was read from its picture, not its tree": every rule below that used to
            // ask `fromText` is asking exactly this, and the degradation added a second way to reach it.
            val readFromText = source == ScreenSource.OCR

            if (view != null && readFromText) {
                // A view read from text (or from a picture) is not a tree: the model's step must be a coordinate, and
                // the planning layer says so through this view. Reset the loading counters — the screen is readable
                // again, however it was read. F2: the same reset applies when the tree had rows and no target and the
                // degradation produced a readable screen; otherwise those counters would keep the page "still loading"
                // while the model is already acting on it.
                blindSince = null
                blindReads = 0
                pageSeenSince = null
                emptyPageReads = 0
                firstViewSeen = true
            }
            if (view == null) {
                // b16: the display itself is gone. Checked *first*, and before any blind allowance is spent: there
                // is nothing to wait for, and the owner's next step is a different question than "I cannot read it".
                // A display that still exists keeps every waiting rule below untouched.
                if (!displayExists()) {
                    DisplayPlanningView.logger("display-lost run=$runId display=$displayId blind=$blindReads")
                    return LoopResult.HandedBack(LoopHandback.DISPLAY_LOST)
                }
                // Readable, but not ours to act on (TOOLS-1124 A1–A3). Checked before every other view==null reason:
                // the tree refused for *this* cause and nothing about it is a transient (a picture pass cannot make
                // the front app ours, and waiting cannot either). Counting it as NO_VIEW is the sentence this value
                // exists to retire — on 5560 the card said it could not read a screen it had read 30 times.
                if (!readFromText && DisplayPlanningView.refusal() ==
                    DisplayPlanningView.Companion.Refusal.OTHER_APP_IN_FRONT
                ) {
                    return LoopResult.HandedBack(
                        LoopHandback.OTHER_APP_IN_FRONT,
                        detail = dev.pocketagent.engine.ObservationFacts.foregroundPackage(observation),
                    )
                }
                // A page that exists and is drawn but has nothing to act on yet is not the same failure as a
                // screen that cannot be read at all. The first is a list still loading (the device's Wi-Fi page
                // showed three nodes and then a full list), and waiting is correct; the second is what NO_VIEW
                // is for. Only the second spends the blind allowance.
                // A window the tree cannot describe at all (WeChat on a VD: `elements=0`) is not "a list still
                // filling in". It will produce nothing however long it is waited on, so the loop must not spend the
                // run's time budget here — most of all when the picture path also had no picture (the vivo run:
                // two `no_capture` lines, then "this task ran out of time").
                val windowIsEmpty = DisplayPlanningView.emptyWindow() ==
                    DisplayPlanningView.Companion.EmptyWindow.NO_NODES
                if (windowIsEmpty && fallbackOutcome()?.startsWith("no_capture") == true) {
                    return LoopResult.HandedBack(LoopHandback.NO_VIEW, detail = "no_tree_no_frame")
                }
                if (DisplayPlanningView.refusal() == DisplayPlanningView.Companion.Refusal.NOTHING_ACTIONABLE) {
                    // M02: the first entry into this wait is what the owner needed to see within seconds —
                    // "waiting for WeChat to load" instead of a card that says nothing until the 12 s allowance
                    // expires. Repeats are throttled by the reporter, not by this call.
                    progress.post(RunPhase.WaitingForContent, WaitReason.ElementsMissing)
                    if (!firstViewSeen) firstViewSeen = true
                    // The page counts as seen, so the short allowance applies from here on; it is also a real
                    // reason to keep asking, and a screen that never gains a node still ends as NO_VIEW on the
                    // same budget rather than looping.
                    val nowNotEmpty = elapsed.budgetNow()
                    val sinceEmpty = pageSeenSince ?: nowNotEmpty.also { pageSeenSince = it }
                    // Same backstop as the blind budget: this allowance is measured on an injected clock, and a
                    // clock that never advances must not turn "the list is still loading" into a loop that never
                    // returns. A page that has produced nothing for this many reads is stuck, whatever the clock
                    // says.
                    emptyPageReads++
                    // A window with *no nodes at all* is given the cold-start allowance and no more: unlike a list
                    // that is filling in, nothing is going to arrive. Twelve seconds is the same time the cold-start
                    // case gets, which covers an app whose tree is attached a moment after its first frame.
                    // WeChat's empty page is a setting, not a cold start. Waiting the full 12 s only delays the one
                    // sentence that helps; two seconds is enough to let a page that is genuinely mid-build draw.
                    if (windowIsEmpty && packageName == WECHAT_PACKAGE &&
                        nowNotEmpty - sinceEmpty >= WECHAT_TREE_PATIENCE_MS
                    ) {
                        DisplayPlanningView.logger(
                            "wechat-tree-empty run=$runId display=$displayId reads=$emptyPageReads",
                        )
                        return LoopResult.HandedBack(LoopHandback.WECHAT_TREE, detail = "wechat_tree_unreadable")
                    }
                    val allowance = if (windowIsEmpty) BLIND_BEFORE_FIRST_VIEW_MS else EMPTY_PAGE_MS
                    if (nowNotEmpty - sinceEmpty >= allowance || emptyPageReads > MAX_BLIND_READS_CEILING) {
                        return LoopResult.HandedBack(
                            // A window with zero nodes is "the tree is empty", not "I could not read the screen".
                            // F2: a table that had rows and no ref is still a different sentence, and the typed
                            // reason is what the evidence needs ("the tree was there, nothing was tappable").
                            if (windowIsEmpty) {
                                if (packageName == WECHAT_PACKAGE) LoopHandback.WECHAT_TREE
                                else LoopHandback.EMPTY_TREE
                            } else {
                                LoopHandback.NO_VIEW
                            },
                            detail = noTarget ?: if (windowIsEmpty) "empty_window" else null,
                        )
                    }
                    settle()
                    continue
                }
            }
            if (view == null) {
                // PhoneGo 5283a24 (MIT): a display that is drawing nothing is neither a page nor a failure. The
                // moment after a task is moved between displays gives exactly that frame, and answering it with a
                // model turn is how a run spends its budget on "wait". Wait briefly, capture again, and keep the
                // read out of both the stall history and the blind allowance.
                //
                // Bounded, because FLAG_SECURE's capture is black too: a page that stays black with no window would
                // otherwise wait forever, or never report the owner's protected screen. Three blank reads or three
                // seconds of run time, whichever comes first, and then the pre-port verdict for a flat capture is
                // given back — the owner is told to take the screen. (A blank display that is genuinely transient
                // ends this stretch long before that.)
                if (blankFrame(observation)) {
                    val now = elapsed.budgetNow()
                    val since = blankSince ?: now.also { blankSince = it }
                    blankReads++
                    observer.onBlank(turns)
                    progress.post(RunPhase.WaitingForContent)
                    if (blankReads < MAX_BLANK_READS && now - since < BLANK_PATIENCE_MS) {
                        // The screen could not be drawn at all, so nothing the model did is evidence of a stall.
                        stall.reset()
                        settle()
                        continue
                    }
                    return LoopResult.HandedBack(fallbackRefusal() ?: LoopHandback.PROTECTED_SCREEN)
                }
                blankSince = null
                blankReads = 0
            }
            if (view == null) {
                // M02: name *why* the screen is not readable yet. A capture that failed, a protected page and a
                // window that is not there are three different sentences, and "cannot read the screen" for
                // all of them is the line the owner already had.
                when (val outcome = fallbackOutcome()) {
                    null -> if (!readFromText) progress.post(RunPhase.WaitingForContent, WaitReason.NoWindow)
                    else -> when {
                        outcome.startsWith("no_capture") ->
                            progress.post(RunPhase.WaitingForContent, WaitReason.ScreenshotUnavailable)
                        outcome == "protected" || outcome.contains("secure_capture") ->
                            progress.post(RunPhase.WaitingForContent, WaitReason.ProtectedWindow)
                        // The picture exists but had nothing readable (empty / ocr_failed): the generic wait,
                        // with no sentence that would claim a cause this code cannot prove.
                        else -> progress.post(RunPhase.WaitingForContent)
                    }
                }
                // Time, not a count of reads. A cold start is the case this exists for: on the device the
                // target's first window appeared 2.4 s after `am start` and the old three-read budget gave up
                // at ~2.3 s, so a run that was about to work reported "I cannot read the screen". Reads are
                // the wrong unit anyway: how long one takes depends on the backend, and the thing the owner
                // waits for is wall time.
                val now = elapsed.budgetNow()
                val since = blindSince ?: now.also { blindSince = it }
                val allowance = if (firstViewSeen) BLIND_AFTER_FIRST_VIEW_MS else BLIND_BEFORE_FIRST_VIEW_MS
                // The ceiling is a count as well as a time, and deliberately so: the budget is measured on an
                // injected clock, and a clock that never advances (a test double, a device whose monotonic
                // source stalls) would otherwise turn "the screen is not there" into an infinite loop. Reads
                // are a poor unit for the *allowance* — that is what the bug was about — but they are an
                // adequate backstop for "this will never end".
                blindReads++
                if (now - since >= allowance || blindReads > MAX_BLIND_READS_CEILING) {
                    // A screen that could not be captured either is not a blind read that ran out of time: nothing
                    // here can read it, and the owner has to take over.
                    return LoopResult.HandedBack(fallbackRefusal() ?: LoopHandback.NO_VIEW)
                }
                settle()
                continue
            }
            blindSince = null
            blindReads = 0
            pageSeenSince = null
            emptyPageReads = 0
            blankSince = null
            blankReads = 0
            firstViewSeen = true

            // "The screen stopped changing" is a verdict about a screen the loop could *act on*, and a page
            // still filling in never reaches this line: it `continue`s above as NOTHING_ACTIONABLE, so its
            // identical-looking reads cannot accumulate into STRANDED. That is deliberate — loading looks
            // identical precisely because it is loading.
            // A page read from its picture does not take part in this check at all.
            //
            // "The screen stopped changing" is a verdict about a page the loop can act on through its tree: it
            // catches the case where a tap did nothing and the same rows keep coming back. A page with no tree
            // has no rows to compare, and a picture of an idle page is identical every time by definition — so
            // counting those reads would declare a run STRANDED while it was simply waiting for its turn, which
            // is what the turn budget is for (measured on 5560: the run ended STRANDED on the Wi-Fi page after
            // two OCR reads of a screen that had not moved because nothing had asked it to).
            //
            // The ad / upgrade sheet that stands between the run and its screen, closed before the model is asked
            // about it (W1c's PopupDismiss, wired here). The component only *chooses*: the tap goes through the
            // same gate as any other action, and costs a step like any other.
            if (view.textLines.isEmpty() && popupsClosedThisRun < MAX_POPUPS_PER_RUN) {
                val outcome = dev.pocketagent.m0c.display.PopupDismiss.decide(
                    controls = view.nodes.map {
                        dev.pocketagent.m0c.display.PopupDismiss.Control(
                            label = it.label.orEmpty(),
                            clickable = it.ref != null,
                        )
                    },
                    stillForMillis = POPUP_STILL_MILLIS,
                    closedThisStep = popupsClosedThisStep,
                    closedThisRun = popupsClosedThisRun,
                )
                if (outcome is dev.pocketagent.m0c.display.PopupDismiss.Outcome.Close) {
                    val target = view.nodes.firstOrNull {
                        it.ref != null && it.label?.trim() == outcome.label.trim()
                    }?.ref
                    // c12 5b: a Tap needs an element. Falling back to `backTarget()` produced an **empty-ref Tap**,
                    // which the gate answers `target_unobservable` — a refusal nobody asked for, in a shortcut that
                    // exists to save a turn. No ref means no shortcut: the model is asked, and it can tap the control
                    // it can see or press back itself.
                    val actionTarget = target?.let { view.target(it) }
                    if (actionTarget != null) {
                        val request = dev.pocketagent.contracts.ActionRequest(
                            actionId = "${actionIdPrefix}-${actionId++}",
                            toolCallId = "popup",
                            observationGeneration = view.stamp.generation,
                            target = actionTarget,
                            params = dev.pocketagent.contracts.ActionParams.Tap,
                            // The *action*'s validity, not the run's budget: an approval must not outlive the screen
                            // it was planned against (c12 requirement 1).
                            deadline = clock.now() + LoopBudget.ACTION_DEADLINE_MS,
                        )
                        // M02: a popup tap is an action like any other, including its approval wait.
                        progress.post(RunPhase.Executing)
                        val waiting = progress.slowAfter(
                            afterMs = ownerWaitMs,
                            still = RunPhase.Executing,
                            stillReason = null,
                            report = RunPhase.AwaitingOwner,
                        )
                        val flow = try {
                            whileWaitingOnAPerson { submitter.submit(request, view.stamp) }
                        } finally {
                            waiting()
                        }
                        spendTurn()
                        popupsClosedThisStep++
                        popupsClosedThisRun++
                        if (flow.state == TaskState.COMPLETED) {
                            emit(
                                StepEvent.Inserted(
                                    runId = runId,
                                    // For the log and a host with no copy table; the card uses the key below.
                                    text = "closed a popup: ${outcome.label}",
                                    key = dev.pocketagent.agent.TextKey.PopupClosed,
                                    keyArg = outcome.label,
                                ),
                            )
                        }
                        settle()
                        afterTurn()
                        continue
                    }
                }
            }

            // "The screen stopped changing" and "the model keeps doing the same thing" are the same observation
            // from two sides, so only one of them may end the run: once anything has been dispatched, the stall
            // watch owns that judgement (it counts the calls, and it gives one change of approach first).
            // STRANDED is what is left — a screen that never moves while nothing is being done at all.
            //
            // Counted over the reads the model is actually shown. [previous] is the screen of its last look, so a
            // read equal to it is another look at a screen the model already failed to change, and the third one
            // is where asking again stops being worth a call. The count is *committed* only after the step proves
            // the read reached the model: a `Refresh` means it did not, and a stale view must not eat the
            // allowance that says "the model has had its chances" (see the read after `step.run`).
            // M06b: a vision-only view has no lines either, but it is not an empty page: the model is working
            // through a locate, and an empty tree signature would report the look itself as STRANDED.
            val lookSignature = if (view.textLines.isEmpty() && !view.visionOnly) signatureOf(observation) else null
            val lookRepeats = if (lookSignature != null && lookSignature == previous) identical + 1 else 0
            if (lookSignature != null && lookRepeats >= budget.maxIdenticalObservations - 1 && !dispatched) {
                return LoopResult.HandedBack(LoopHandback.STRANDED)
            }

            // F2: raw→filtered→prompt, for this observation, when a debug build records it. The three stages are
            // written together and only after the view exists, so the file cannot show a table that was never sent.
            observeTrace?.write(
                observation = observation,
                prompt = view?.let { planned ->
                    planned.nodes.joinToString("\n") { dev.pocketagent.agent.ModelPrompts.rowOf(it) }
                },
                filtered = view?.nodes.orEmpty().map { dev.pocketagent.agent.ModelPrompts.rowOf(it) },
                source = source,
            )

            // W1d: the phone must be usable before anything is dispatched. Asked here — after a screen was read
            // and before the model is — because a locked phone would make the model plan an action that could
            // only be dropped, spending a turn on nothing.
            when (checkDevice()) {
                DeviceGateAnswer.Blocked -> return LoopResult.HandedBack(LoopHandback.LOCKED)
                // This iteration's screen predates the unlock, so nothing in it is trustworthy.
                DeviceGateAnswer.Waited -> continue
                DeviceGateAnswer.Ready -> Unit
            }

            // The model call is the one step that can fail for reasons that have nothing to do with this
            // phone. A key the provider rejected used to escape from here and be reported by the caller as
            // "the phone would not carry out the step", which points the owner at the wrong thing; it is
            // classified here, where it happened, and handed back as a model failure.
            // M06b: a new step may spend its own two calls; the per-run locate count persists.
            visionBudget.beginStep()
            val result = try {
                step.run(
                    userText = buildTurnText(userText, answered, nudge, TurnContext(turns, maxTurns(), withheld())).also {
                        // The nudge is for one turn: it has been said, and repeating it every turn would be the
                        // noise it was meant to break through.
                        nudge = null
                    },
                    view = view,
                    actionId = "${actionIdPrefix}-${actionId++}",
                    // FIX3: `ActionRequest.deadline` is an ABSOLUTE time (the engine compares it with its own
                    // clock), so passing the budget's duration made every action already expired and every run
                    // end with `deadline_exceeded`. It is "now plus how long an action stays valid" — which is NOT
                    // the run's budget (c12 requirement 1): twenty minutes of run must not mean a twenty-minute-old
                    // approval is still good.
                    deadline = clock.now() + LoopBudget.ACTION_DEADLINE_MS,
                    latestStamp = stamp,
                    done = done.toList(),
                    context = TurnContext(turn = turns, maxTurns = maxTurns(), withheld = withheld()),
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                observer.onToolFinished(dev.pocketagent.agent.ToolActivityState.Ended)
                throw cancelled
            } catch (t: Throwable) {
                observer.onToolFinished(dev.pocketagent.agent.ToolActivityState.Ended)
                val cause = dev.pocketagent.agent.ModelFailure.of(t)
                    ?: run {
                        logEngineEnd(t.javaClass.simpleName, null)
                        return LoopResult.HandedBack(LoopHandback.ENGINE, t.javaClass.simpleName)
                    }
                return LoopResult.HandedBack(cause.handback, t.javaClass.simpleName)
            }
            observer.onToolFinished(result.activityState())
            // Commit the read as a look the model had — unless the step threw it away. A `Refresh` means the view
            // was never planned against: before planning the model was not asked at all, and after it the screen
            // it saw had already moved on (the next read is a different screen anyway). Counting those reads as
            // "screens the model failed to change" was a real bug on 5560: a backend that could not answer the
            // stamp peek produced four identical reads ~100 ms apart, a STRANDED verdict 0.4 s after Settings
            // opened, and a model that was never called — "the screen stopped changing" about a screen nobody had
            // asked to change it.
            if (result != DisplayStepResult.Refresh) {
                refreshes = 0
                // A turn without a call is not a look either: the model asked for nothing, not for time.
                //
                // a21 item 2: neither is a refused ref. The screen did not change because nothing ran — the model
                // named an element that is not there — and counting it as "the model failed to change this screen"
                // reached STRANDED after two of them, before the mechanical budget's three-on-one-screen could say
                // what actually happened. The mechanical budget owns that judgement; this counter is for screens
                // that were acted on and did not move.
                if (lookSignature != null &&
                    result !is DisplayStepResult.NoAction &&
                    // A wait that timed out acted on nothing; its nudge has to reach the model first.
                    result !is DisplayStepResult.WaitTimedOut &&
                    result !is DisplayStepResult.WaitSatisfied &&
                    result !is DisplayStepResult.InvalidRef &&
                    result !is DisplayStepResult.Malformed
                ) {
                    identical = lookRepeats
                    previous = lookSignature
                }
            }
            when (result) {
                // Never act on a discarded read. The refresh limit also bounds reads rejected before planning.
                DisplayStepResult.Refresh -> {
                    // Its own budget, so a peek that never answers ends the run instead of re-reading until the
                    // wall clock runs out. Still STRANDED for the owner: the screen they see is not changing
                    // under them either; the line that says *why* is the step's `step-refresh` log.
                    if (++refreshes >= budget.maxRefreshes) {
                        return LoopResult.HandedBack(LoopHandback.STRANDED)
                    }
                    continue
                }
                // The last turn refused an action: the run cannot act any more, so it answers with what it has.
                DisplayStepResult.FinalTurnRefused -> {
                    return LoopResult.HandedBack(
                        LoopHandback.TURNS,
                        done.takeIf { it.isNotEmpty() }?.joinToString("；"),
                    )
                }
                // A wait that timed out is not a stall and not a failure of the phone: the model is told, and the
                // next turn is the model's chance to answer with what it has instead of waiting again.
                is DisplayStepResult.WaitTimedOut -> {
                    stall.reset()
                    nudge = "wait timed out: \"${result.text}\" never ${if (result.gone) "went away" else "appeared"}"
                    afterTurn()
                }
                // c15: the model made no call. Reminded in its next request, at the price of a turn; past the bound it
                // is its own ending, because the screen is not the problem and no answer was given.
                is DisplayStepResult.NoAction -> {
                    if (result.final) return LoopResult.HandedBack(LoopHandback.MODEL_NO_ACTION)
                    settle()
                    afterTurn()
                }
                is DisplayStepResult.AppOpened -> {
                    emit(StepEvent.Appended(runId, result.line))
                    done += result.line
                    settle()
                    afterTurn()
                }
                DisplayStepResult.Wait, DisplayStepResult.WaitSatisfied -> {
                    stall.reset()
                    settle()
                    afterTurn()
                }
                // M06b: the gate refused the look. Budget spent is a nudge to ask/finish; anything else is the
                // page still unreadable (NO_VIEW), and the frame that was refused is already in the log.
                is DisplayStepResult.VisionRefused -> {
                    if (result.kind == dev.pocketagent.agent.vision.FrameRefusalKind.BUDGET_EXHAUSTED) {
                        nudge = "vision budget exhausted: do not call locate again; ask the owner or finish with done"
                        settle()
                        afterTurn()
                    } else {
                        progress.post(RunPhase.WaitingForContent, WaitReason.VisionUnavailable)
                        return LoopResult.HandedBack(LoopHandback.NO_VIEW)
                    }
                }
                // M06b: the look happened and produced no point. One nudge, then the model must ask or finish.
                is DisplayStepResult.VisionMissed -> {
                    nudge = "vision could not find it (${result.reason}): do not look for the same thing again; " +
                        "ask the owner or finish with done"
                    settle()
                    afterTurn()
                }
                // c14: the search found it. This is the only search outcome that becomes a step of the task — the
                // swipes are mechanics, and ten of them are not ten completed steps.
                is DisplayStepResult.ScrollToFound -> {
                    emit(StepEvent.Appended(runId, result.line))
                    done += result.line
                    // c18 item 5: the gestures the search really made count as movement. A search that found the text
                    // on the read it started with made none, so it must not clear a stall it never caused.
                    if (result.dispatched) dispatched = true
                    // c18 item 9: the gestures were ours, so a switch that follows is attributable to this run. The
                    // observation is the one the search left on screen — the current one, not the view the turn
                    // started with — which is what makes "the app moved because we scrolled it" a fact rather than a
                    // guess.
                    if (result.dispatched) allowedPackages.noteDispatched("scroll_to", displayId)
                    // A search is a run of swipes, so it counts as one toward the "scrolling in a row" cap: without
                    // this, alternating `scroll` and `scroll_to` reset the counter and dodged the cap the cap exists
                    // to enforce (LoopRobustTest measures it).
                    scrollRun += 1
                    // One model turn, however many swipes: the budget pays for the decision, not for the gestures.
                    // The swipes spend the run's clock, and the action's own deadline bounds them.
                    settle()
                    afterTurn()
                }
                // c14: it looked and it is not there. The model is told which way it ended, so the next turn is a
                // different move rather than the same search again. No step is appended: nothing was achieved.
                // c18 item 4: the container went away. Not the end of the list, so the model is told to read the
                // screen rather than to give up on the text, and the gestures already made are still counted.
                is DisplayStepResult.ScrollToLostContainer -> {
                    DisplayPlanningView.logger("scroll-to lost_container swipes=${result.swipes}")
                    scrollRun += 1
                    if (result.swipes > 0) dispatched = true
                    nudge = if (result.swipes == 0) "scroll_to: nothing on this screen scrolls; do not repeat this search here."
                    else "scroll_to: the screen stopped having something to scroll after ${result.swipes} swipes. " +
                        "Read it again before deciding; the text may still be further down."
                    settle()
                    afterTurn()
                }
                // c18 item 5: another window took the screen mid-search. The loop's ordinary "another app is in
                // front" path decides what that means, but the gestures really happened and are counted first.
                is DisplayStepResult.ScrollToInterrupted -> {
                    DisplayPlanningView.logger("scroll-to interrupted swipes=${result.swipes}")
                    if (result.swipes > 0) dispatched = true
                    settle()
                    afterTurn()
                }
                is DisplayStepResult.ScrollToNotFound -> {
                    DisplayPlanningView.logger("scroll-to found=false swipes=${result.swipes} end=${result.reachedEnd}")
                    scrollRun += 1
                    if (result.dispatched) dispatched = true
                    if (result.dispatched) allowedPackages.noteDispatched("scroll_to", displayId)
                    nudge = if (result.reachedEnd) {
                        "scroll_to: \"${result.text}\" is not on this screen and the list has ended (${result.swipes} " +
                            "swipes). It may be the other way, on another page, or under another name; do not repeat this search."
                    } else {
                        "scroll_to: \"${result.text}\" was not found in ${result.swipes} swipes. The list goes on, but it " +
                            "may be under another name or on another page; do not repeat this search."
                    }
                    settle()
                    afterTurn()
                }
                is DisplayStepResult.Done -> {
                    observer.onDone(result.answer)
                    return LoopResult.Done(result.answer)
                }
                is DisplayStepResult.AskUser -> {
                    // A last-turn question whose answer can no longer be used (the grace is spent) is the run's
                    // ending. A verification handover can still finish the task without another model turn.
                    val lastTurn = turns >= maxTurns()
                    val graceUsed = graceTurns > 0 || meter?.graceGranted == true
                    if (lastTurn && graceUsed && result.reason == null) return LoopResult.Ask(result.question)
                    // The owner's answer, if there is one, becomes the next thing the model reads: the run keeps
                    // its screen, its budget and its verified steps, which is the whole point of waiting here.
                    // M02: from here until the answer, the run is the owner's to move.
                    progress.post(RunPhase.AwaitingOwner)
                    // need_verification carries a reason: the card offers the hand-over, not a reply box.
                    val answer = if (result.reason == null) {
                        whileWaitingOnAPerson { waitForOwner?.ask(result.question, waitTimeoutMs, result.choices) }
                    } else {
                        awaitOwner(result.reason, result.question)
                    }
                    if (answer == null) return LoopResult.Ask(result.question)
                    if (answer is OwnerAnswer.FinishedMyself) return LoopResult.Done(OWNER_FINISHED, ownerFinished = true)
                    // The owner answered the last turn's question: give the run room to act on it, once.
                    // The task's meter keeps the grace, so a segment that takes over inherits what is left of it.
                    if (lastTurn && !graceUsed) {
                        meter?.grantGrace(LoopBudget.ANSWER_GRACE_TURNS)
                        graceTurns = LoopBudget.ANSWER_GRACE_TURNS
                    }
                    // The question and its answer are not a step of the task (nothing happened on screen), so they
                    // are not appended; the next model turn is given the answer instead.
                    answered += when {
                        answer is OwnerAnswer.Said -> result.question to answer.text
                        answer is OwnerAnswer.Skipped && result.reason != null -> result.question to OWNER_SKIPPED_CHECK
                        else -> result.question to OWNER_HANDLED
                    }
                    afterAnswer?.invoke(enginePkg() ?: packageName)
                    // W1d+W2a: answering may have involved unlocking the phone, so the next read is taken after
                    // the gate says it is usable — never planned against the screen that went dark while the owner
                    // was being asked. A refused answer ends the run the same way an ordinary lock does.
                    when (checkDevice()) {
                        DeviceGateAnswer.Blocked -> return LoopResult.HandedBack(LoopHandback.LOCKED)
                        // Usable again: the screen in hand predates the unlock, so this turn is spent re-reading
                        // rather than planning against a screen nobody could see.
                        DeviceGateAnswer.Waited -> continue
                        DeviceGateAnswer.Ready -> settle()
                    }
                    afterTurn()
                }
                // The model named something it was not offered. Nothing was tapped, so it is the same situation as
                // an element that has gone ("node_missing"): the model is told once and reads again, under the bound.
                // One wrong number used to end the whole task (5560, 11-23, right after an app switch).
                // a22: the display went away while the model was thinking. The request was cancelled; the run ends on
                // the existing display-loss path rather than reading a screen the platform has removed.
                DisplayStepResult.DisplayGone -> return LoopResult.HandedBack(
                    if (displayExists()) LoopHandback.NO_VIEW else LoopHandback.DISPLAY_LOST,
                )
                // a21 item 7: the model's own call could not be parsed. Bounded like a refused ref (the phone could
                // not carry out what was written, and nothing was dispatched), and the next request says what was
                // wrong instead of "the screen did not change".
                is DisplayStepResult.Malformed -> {
                    when (val verdict = mechanicalRefusals.record("malformed_call", signatureOf(observation), runId, turns)) {
                        is MechanicalBudget.Verdict.Stuck -> return LoopResult.HandedBack(
                            LoopHandback.STUCK_MECHANICAL,
                            verdict.reason,
                        )
                        MechanicalBudget.Verdict.Continue -> {
                            nudge = "the tool call for '${result.name}' was not usable: use only the tools listed, " +
                                "with their required arguments, and nothing invented"
                            settle()
                            afterTurn()
                        }
                    }
                }
                DisplayStepResult.InvalidRef -> {
                    when (val verdict = mechanicalRefusals.record("invalid_ref", signatureOf(observation), runId, turns)) {
                        is MechanicalBudget.Verdict.Stuck -> return LoopResult.HandedBack(
                            LoopHandback.STUCK_MECHANICAL,
                            verdict.reason,
                        )
                        MechanicalBudget.Verdict.Continue -> {
                            nudge = "the element you named is not on the current screen: use only the refs listed below"
                            settle()
                            afterTurn()
                        }
                    }
                }
                // c12 5a: a submit key with no field. Not a mechanical retry and not a wait: the model is told, in the
                // next request, to tap the field it means — the one thing that makes the next attempt different.
                is DisplayStepResult.KeyNeedsField -> {
                    // c13b R2: bounded. Under a 60-turn budget a model that keeps pressing a key with no field would
                    // otherwise spend every one of them on the same sentence. It shares the mechanical budget (three
                    // on one screen, six in the run) because it *is* the same situation — the phone cannot carry out
                    // the step, and nothing was dispatched — and the bound ends the run as STUCK_MECHANICAL rather
                    // than asking a person about a keyboard.
                    val signature = signatureOf(observation)
                    when (val verdict = mechanicalRefusals.record(
                        "key_needs_field", signature, runId, turns,
                    )) {
                        is MechanicalBudget.Verdict.Stuck -> return LoopResult.HandedBack(
                            LoopHandback.STUCK_MECHANICAL,
                            verdict.reason,
                        )
                        MechanicalBudget.Verdict.Continue -> {
                            nudge = "press_key ${result.key.wire} needs a text field: tap the input first, then press the key"
                            settle()
                            afterTurn()
                        }
                    }
                }
                is DisplayStepResult.Submitted -> {
                    dispatched = true
                    // TOOLS-1124 A1–A3: the evidence a later hand-off needs. Recorded for a *completed* dispatch
                    // only — a refused or stale action never touched the phone, and a switch after it would not be
                    // this run's doing. The tool name is taken from the request's params, so "wait" and "done" (which
                    // cannot hand the front to anything) never count.
                    if (result.flow.state == TaskState.COMPLETED) {
                        allowedPackages.noteDispatched(toolNameOf(result.request), displayId)
                    }
                    val send = result.request?.let {
                        dev.pocketagent.agent.crossapp.SendEvidence.isSendClass(it, observation)
                    } == true
                    val sendKey = "$runId:${result.flow.approval?.approvalId ?: result.request?.actionId}"
                    val refusal = result.flow.action.reason
                    if (dev.pocketagent.agent.crossapp.SendProblemCopy.refusalKey(refusal) != null) {
                        logEngineEnd(refusal, result.request)
                        return LoopResult.HandedBack(LoopHandback.ENGINE, refusal)
                    }
                    if (send && result.flow.action.status == ActionStatus.UNKNOWN && sendOutcome != null) {
                        return sendOutcome.invoke(sendKey, observation, null)
                    }
                    when (result.flow.state) {
                        TaskState.COMPLETED -> {
                            // Verified effect: it becomes a line of the task, in dispatch order. A line that
                            // closed an interruption is not a route step, so it is not appended as one.
                            if (interruption == null) {
                                emit(StepEvent.Appended(runId, result.line))
                                done += result.line
                            }
                            // c12 5a / c13 R1: remember the *element* the text went into (and the one a tap focused,
                            // which is how a field gets focus for a keyboard-driven form). Taken from the observation
                            // this action was planned against, because that is the read the request was built from.
                            rememberTypedElement(result.request, observation)?.let { lastTypedElement = it }
                            scrollRun = if (result.request?.params is dev.pocketagent.contracts.ActionParams.Scroll) scrollRun + 1 else 0
                            // Did that actually do anything?
                            //
                            // The verdict is taken **after** settling, on the screen the loop will plan against
                            // next. Judging first read the tree of a page mid-transition, where a perfectly good
                            // tap looks like no change — on a device that would have told the model "do something
                            // different" every turn. The settled observation is kept so the next iteration reuses
                            // it instead of reading the tree a second time.
                            // M02: the action is done; the run is now reading the effect. A no-effect verdict
                            // changes the sentence without waiting for the throttle.
                            progress.post(RunPhase.Verifying)
                            val settled = settle()
                            // Sending ends the run with locally classified evidence. The planner never gets a retry.
                            if (send && sendOutcome != null) return sendOutcome.invoke(sendKey, observation, settled)
                            val effect = dev.pocketagent.engine.ActionEffect.judge(
                                before = effectNodes(observation),
                                after = effectNodes(settled),
                            )
                            if (effect == dev.pocketagent.engine.ActionEffect.Kind.NoEffect) {
                                progress.post(RunPhase.Verifying, WaitReason.NoEffect)
                                nudge = "the last action had no effect: the screen did not change. Do something " +
                                    "different rather than repeating it."
                            }
                            // A call that completed but left the screen where it was is how a run stalls: the
                            // tap "worked" and nothing moved. Counted against the screen it was dispatched on.
                            // The screen the call was dispatched on, by what it shows — never its refs, which are
                            // minted per observation and would make every turn look different.
                            when (
                                val verdict = stall.record(
                                    result.line,
                                    signatureOf(observation),
                                    // A display that was not drawing is not "the same screen" the run failed to
                                    // change: it is not a screen at all (PhoneGo 5283a24, MIT).
                                    blank = blankFrame(observation),
                                )
                            ) {
                                is StallVerdict.Stalled -> when (stallPolicy.onStall(verdict.kind)) {
                                    StallAction.GIVE_UP -> return LoopResult.HandedBack(
                                        LoopHandback.STALLED,
                                        stallLine(verdict.kind, result.line),
                                    )
                                    StallAction.NUDGE -> nudge = stallLine(verdict.kind, result.line)
                                }
                                StallVerdict.Continue -> Unit
                            }
                            // `settle()` already ran above, for the effect verdict: the screen it returned is the
                            // one this turn ended on, and the next iteration starts from it.
                            pendingObservation = settled
                            afterTurn()
                        }
                        TaskState.NEEDS_OWNER, TaskState.HANDOFF -> {
                            val engineReason = result.flow.action.reason
                            // A phone with no screen lock cannot be checked by a person either: that is a real
                            // handback, not something waiting fixes.
                            if (engineReason == "no_secure_lock") return LoopResult.HandedBack(LoopHandback.NO_LOCK, engineReason)
                            // TOOLS-1124 c11: a refusal that provably had no effect is the machine's, not the
                            // owner's. The measured case was `scroll_failed` on a container that cannot scroll:
                            // the loop asked the owner to fix a gesture. Retry it here — re-read, tell the model
                            // what went wrong, continue — under a bound, and never for anything that may have been
                            // dispatched ([MechanicalRules] checks that first, fail-closed).
                            val mechanical = MechanicalRules.classify(
                                reason = engineReason,
                                status = result.flow.action.status,
                                dispatched = result.flow.action.status == ActionStatus.COMPLETED,
                            )
                            if (mechanical is MechanicalRefusal.Fatal) {
                                logEngineEnd(engineReason, result.request)
                                // b16: a step that failed because its display vanished is that, not the engine's
                                // refusal — the outcome is still honest: a dispatched action keeps its own status.
                                if (result.flow.action.status != ActionStatus.COMPLETED && !displayExists()) {
                                    // Logged like every other engine-caused ending: the action is named, its real
                                    // status, and the fact that the display is what went away (b16 F12).
                                    logEngineEnd(
                                        engineReason ?: "display_lost", result.request, rule = "display_lost",
                                    )
                                    return LoopResult.HandedBack(LoopHandback.DISPLAY_LOST)
                                }
                                return LoopResult.HandedBack(LoopHandback.ENGINE, engineReason)
                            }
                            if (mechanical is MechanicalRefusal.Retryable) {
                                val signature = signatureOf(observation)
                                when (val verdict = mechanicalRefusals.record(
                                    mechanical.reason, signature, runId, turns,
                                )) {
                                    // The bound: not an infinite loop, and not a card for the owner.
                                    is MechanicalBudget.Verdict.Stuck -> return LoopResult.HandedBack(
                                        LoopHandback.STUCK_MECHANICAL,
                                        verdict.reason,
                                    )
                                    MechanicalBudget.Verdict.Continue -> {
                                        DisplayPlanningView.logger(
                                            "mechanical-retry rule=${mechanical.reason} screen=${signature.take(80)} " +
                                                "run=${mechanicalRefusals.runTotal()}",
                                        )
                                        // The model is told, in the same request as the next screen, so the retry
                                        // differs from the attempt that failed.
                                        nudge = "the last step was refused by the phone (${mechanical.reason}): " +
                                            mechanical.hint
                                        progress.post(RunPhase.Verifying)
                                        settle()
                                        afterTurn()
                                        continue
                                    }
                                }
                            }
                            // The gate refused the step and wants the owner. Waiting is the point: the run keeps
                            // the screen, and the owner's "handled it" re-reads it rather than starting over.
                            // M02: the run is waiting on the owner now, not failing.
                            progress.post(RunPhase.AwaitingOwner)
                            // TOOLS-1124 c10, requirement 1: the one line that says *which* rule stopped the step.
                            // The name and the target's identity only — never its text, never the owner's data — so a
                            // card that says nothing can be traced back to the rule that produced it. (On 5560 the
                            // log showed kind=Blocked detail=null five times and no way to tell which rule fired.)
                            DisplayPlanningView.logger(
                                "wait-owner rule=${engineReason ?: "none"} " +
                                    "reason=${reasonFor(engineReason.orEmpty())?.name ?: "none"} " +
                                    "action=${toolNameOf(result.request)} " +
                                    "role=${result.request?.target?.role?.name ?: "none"} " +
                                    "pkg=${result.request?.target?.pkg ?: "none"}",
                            )
                            val answer = awaitOwner(engineReason?.let(::reasonFor), null, engineReason)
                                ?: run {
                                    logEngineEnd("needs_owner", result.request, engineReason ?: "needs_owner")
                                    return LoopResult.HandedBack(LoopHandback.ENGINE, "needs_owner")
                                }
                            when (answer) {
                                OwnerAnswer.FinishedMyself -> return LoopResult.Done(OWNER_FINISHED, ownerFinished = true)
                                OwnerAnswer.Skipped, OwnerAnswer.Handled, is OwnerAnswer.Said -> {
                                    // The screen may have changed under the owner's hands: settle (or re-read after
                                    // an unlock), then let the model look again. Nothing is re-dispatched here.
                                    afterAnswer?.invoke(enginePkg() ?: packageName)
                                    val before = signatureOf(observation)
                                    when (checkDevice()) {
                                        DeviceGateAnswer.Blocked -> return LoopResult.HandedBack(LoopHandback.LOCKED)
                                        // Usable again: the screen in hand predates the unlock, so this turn is spent
                                        // re-reading rather than planning against a screen nobody could see.
                                        DeviceGateAnswer.Waited -> continue
                                        DeviceGateAnswer.Ready -> Unit
                                    }
                                    val after = settle()
                                    // c16 F3: the owner said they handled it. If the screen is the *same* one the step
                                    // was refused on, nothing about the situation changed — and the measured report
                                    // is a card reappearing with the same rejected action behind it. Tell the model
                                    // so, once per unchanged screen; a second identical refusal ends the run.
                                    if (answer !is OwnerAnswer.Said && signatureOf(after) == before) {
                                        val verdict = ownerHandledUnchanged.record(
                                            "owner_handled_unchanged", before, runId, turns,
                                        )
                                        if (verdict is MechanicalBudget.Verdict.Stuck) {
                                            return LoopResult.HandedBack(
                                                LoopHandback.STUCK_MECHANICAL,
                                                verdict.reason,
                                            )
                                        }
                                        nudge = "the owner says they handled it, but the screen has not changed: " +
                                            "the same step will be refused again. Do something else, ask the " +
                                            "owner, or finish with done."
                                        DisplayPlanningView.logger(
                                            "owner-handled unchanged pkg=${result.request?.target?.pkg ?: "none"} " +
                                                "action=${toolNameOf(result.request)} run=${ownerHandledUnchanged.runTotal()}",
                                        )
                                    }
                                    afterTurn()
                                }
                            }
                        }
                        else -> {
                            // The owner's "no" is an answer, not a failure of the phone: it gets its own sentence.
                            val engineReason = result.flow.action.reason
                            if (engineReason == "auth_cancel" || engineReason == "auth_fail" ||
                                engineReason == "approval_expired"
                            ) {
                                return LoopResult.HandedBack(LoopHandback.DECLINED, engineReason)
                            }
                            val status = result.flow.action.status
                            // M11: a refused system intent says *why* (no handler, a third-party clock, bad extras…):
                            // the wire name travels as the detail so the session can give its own sentence.
                            if (status == ActionStatus.NOT_DISPATCHED && dev.pocketagent.agent.IntentCopy.refusalOf(engineReason) != null) {
                                logEngineEnd(engineReason, result.request)
                                return LoopResult.HandedBack(LoopHandback.ENGINE, engineReason)
                            }
                            val reason = if (status == ActionStatus.UNKNOWN) {
                                // Dispatched but unverified: a retry could repeat a real action.
                                LoopHandback.UNCERTAIN
                            } else {
                                LoopHandback.ENGINE
                            }
                            logEngineEnd(engineReason, result.request, status.name.lowercase())
                            return LoopResult.HandedBack(reason, status.name.lowercase())
                        }
                    }
                }
            }
        }
    }

    /**
     * Runs [block] with the run's budget clock paused, whoever it is waiting for.
     *
     * There are two kinds of wait and they can nest: a device unlock (W1d) and the owner answering (W2a). Both are
     * "somebody else's time", so both go through this one helper and one pause in [PausableClock] — two independent
     * timers would let one wait's resume end the other's pause, and a nested pair would be counted twice. The pause
     * brackets the suspension, not the turn: a slow *action* still counts, exactly as through the approval bracket
     * in [step].
     */
    private suspend fun <T> whileWaitingOnAPerson(block: suspend () -> T): T {
        elapsed.pause()
        meter?.pause()
        return try {
            block()
        } finally {
            elapsed.resume()
            meter?.resume()
        }
    }

    /**
     * Asks the device gate whether the run may act, keeping the unlock wait out of the budget.
     *
     * Called before every step that would act: an action dispatched into a dark screen becomes an `UNCERTAIN` the
     * loop may never retry, so the answer is asked *before* the model is asked to plan against that screen.
     */
    private suspend fun checkDevice(): DeviceGateAnswer {
        val gate = deviceGate ?: return DeviceGateAnswer.Ready
        return whileWaitingOnAPerson { gate.awaitUsable() }
    }

    /**
     * Waits for the owner, keeping the wait out of the budget.
     *
     * Null means there is nowhere to wait (no host, or the run ended): the caller then falls back to the old
     * behaviour of handing back. A cancellation (Stop) propagates out of the wait and out of the run unchanged.
     */
    /**
     * The element a completed action typed into or focused, from the observation it was planned against (c13 R1).
     *
     * A `SetText` names the field it wrote; a `Tap` on an editable field is how a form's field is focused before a
     * keyboard-driven submit. Anything else returns null, which *keeps* whatever was remembered before — a tap on a
     * button must not erase the field the run just typed into.
     *
     * The element comes from the observation, not from the request's target: the target carries the ref, and the ref
     * is what cannot be used later. The observation is where the element's own identity (bounds, role, view id) lives.
     */
    private fun rememberTypedElement(request: dev.pocketagent.contracts.ActionRequest?, observation: Observation): Element? {
        val params = request?.params ?: return null
        val ref = request.target.ref
        if (ref.isBlank()) return null
        val element = observation.elements.firstOrNull {
            it.ref == ref && it.pkg == request.target.pkg &&
                (request.target.windowId <= 0 || it.windowId == request.target.windowId)
        } ?: return null
        return when {
            params is dev.pocketagent.contracts.ActionParams.SetText -> element
            params is dev.pocketagent.contracts.ActionParams.Tap && element.role == ElementRole.EDIT_TEXT -> element
            else -> null
        }
    }


    private suspend fun awaitOwner(reason: HumanReason?, question: String?, detail: String? = null): OwnerAnswer? {
        val port = waitForOwner ?: return null
        return whileWaitingOnAPerson {
            // The detail is the gate's own wire name; the session turns it into the card's sentence. Passed through
            // rather than folded into [reason]: "foreground_mismatch" is not a payment, and calling it one was the
            // wrong explanation on a card that had no explanation at all.
            port.await(reason, question, waitTimeoutMs, detail)
        }
    }

    /**
     * The structured reason a stopped step is waiting on the owner, when the gate named one of the human kinds.
     *
     * **Null is the normal answer** for every other refusal, and that is deliberate: `EngineSession.awaitOwner` builds
     * the card's detail as `question ?: reason?.let(reasonText) ?: BlockedCopy.key(gateDetail)`, so a null reason is
     * what lets [dev.pocketagent.agent.BlockedCopy] say *which* class of stop it is ("the app in front changed", "the
     * element is gone"). Making this total once meant every one of those specific sentences was replaced by one vague
     * "this needs you", which is a regression, not a fix (c16b).
     *
     * The four named kinds stay because a captcha and a login open a different card (take-over, not a reply box).
     */
    private fun reasonFor(engineReason: String): HumanReason? = when (engineReason.lowercase()) {
        "captcha", "challenge" -> HumanReason.CAPTCHA
        "payment", "payment_required" -> HumanReason.PAYMENT
        "login", "sign_in" -> HumanReason.LOGIN
        "verification_code" -> HumanReason.VERIFICATION_CODE
        else -> null
    }
    /**
     * What "the screen did not change" means: the foreground window and the visible labels, never the refs —
     * those are minted per observation, so comparing them would make every frame look new.
     */
    /**
     * What the model reads this turn: the owner's words, anything they answered, and the notices.
     *
     * The clues are prepended rather than appended because a long screen listing pushes a trailing line out of
     * the model's attention, and these are the lines that change what it should do.
     */
    private fun buildTurnText(
        userText: String,
        answered: List<Pair<String, String>>,
        nudge: String?,
        context: TurnContext,
    ): String = buildString {
        nudge?.let { appendLine("## Notice").appendLine(it) }
        when (context.notice) {
            TurnNotice.HALF -> appendLine("## Notice").appendLine(progressLine(context))
            TurnNotice.THREE_QUARTERS -> appendLine("## Notice").appendLine(progressLine(context))
            TurnNotice.NONE -> Unit
        }
        if (answered.isNotEmpty()) {
            answered.forEach { (q, a) -> appendLine("Q: $q\nA: $a") }
        }
        append(userText)
    }.trim()

    /** PhoneGo's PROGRESS_NOTICE, in the words this app uses. */
    private fun progressLine(context: TurnContext): String =
        "You have used ${context.turn} of ${context.maxTurns} steps. If the target is not reachable from here, " +
            "answer with done and say what you did reach instead of continuing."

    /** What the owner is told when a run was stopped because it kept doing the same thing. */
    private fun stallLine(kind: StallKind, call: String): String = when (kind) {
        StallKind.SAME_CALL -> "stuck: \"$call\" kept landing on the same screen"
        StallKind.ALTERNATING -> "stuck: \"$call\" and the previous call kept taking turns on the same screen"
    }

    private companion object {
        /**
         * How long the screen must have held still before a dismiss control may be tapped.
         *
         * Poki's rule (Repair.swift): a page still animating has controls that are about to move, and tapping a
         * moving target is how the wrong thing gets pressed. The loop's own settle already means the screen
         * stopped changing, so the value here is the settle it just did.
         */
        const val POPUP_STILL_MILLIS = 1_000L

        /** Poki: at most five popups a run. A screen that keeps producing them is a loop worth noticing. */
        const val MAX_POPUPS_PER_RUN = 5

        /** M02: a model call still running after this long is worth a "still thinking" line. */
        const val DEFAULT_MODEL_SLOW_MS = 4_000L

        /** M02: a gate call still running after this long is a wait for a person, not a dispatch. */
        const val DEFAULT_OWNER_WAIT_MS = 1_000L
    }

    /** The tree as the effect judge wants it: what a person would notice, with no refs. */
    private fun effectNodes(observation: Observation): List<dev.pocketagent.engine.ActionEffect.Node> =
        observation.elements.filter { it.visible }.map {
            dev.pocketagent.engine.ActionEffect.Node(
                role = it.role.name,
                label = it.label.orEmpty(),
                bounds = dev.pocketagent.engine.ActionEffect.Bounds(
                    it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom,
                ),
                text = it.value,
                editable = it.role == dev.pocketagent.contracts.ElementRole.EDIT_TEXT,
            )
        }

    // b20 item 5: one rule, in `ObservationFacts`, so the loop and the session cannot disagree about whether a switch
    // flip counts as a change. (State is part of it; refs and bounds are not.)
    private fun signatureOf(observation: Observation): String =
        dev.pocketagent.engine.ObservationFacts.screenSignature(observation)

    /**
     * A window that is not the task's app drawn over it — a permission dialog, a "rate this app" card, an ad.
     * Its label becomes the inserted step, so the owner can see what the loop had to deal with.
     */
    private fun interruptionOver(observation: Observation): String? {
        val own = ObservationFacts.foregroundWindow(observation) ?: return null
        val overlay = observation.windows.lastOrNull {
            !it.ownedByUs && it.type != own.type && it.windowId != own.windowId && it.pkg != own.pkg
        } ?: return null
        val text = observation.elements
            .filter { it.windowId == overlay.windowId && it.visible && it.label?.isNotBlank() == true }
            .mapNotNull { it.label }
            .firstOrNull()
        return text ?: overlay.pkg
    }
}

/**
 * Wall time minus the time spent waiting for a person.
 *
 * A turn that needs approval blocks inside `submit` until the owner answers (or the approval expires). That wait
 * is not the agent being slow — it is the owner being asked — so counting it would end a perfectly good run with
 * `TIME` just because the owner took their time. Pausing is explicit rather than inferred from long submits: a
 * slow action still counts against the budget.
 *
 * Not thread-safe on purpose: one loop runs on one thread, and the pauses bracket a single blocking call.
 */
internal class PausableClock(private val delegate: Clock) {
    private var pausedAt: Long? = null
    private var pausedTotal: Long = 0

    /**
     * How many waits are in progress.
     *
     * Two kinds of wait can nest — an unlock wait that then needs the owner, an owner's answer that arrives while
     * the phone is still locked — and the inner one ending must not end the outer one's pause. Counting makes the
     * pause cover the union of them, which is what "somebody else's time" means; without it the outer wait's
     * remaining seconds were charged to the run.
     */
    private var depth = 0

    /** The budget's view of time: elapsed wall time with every paused stretch removed. */
    fun budgetNow(): Long = delegate.now() - pausedTotal - (pausedAt?.let { delegate.now() - it } ?: 0L)

    fun pause() {
        if (depth++ == 0) pausedAt = delegate.now()
    }

    fun resume() {
        if (depth == 0) return
        if (--depth > 0) return
        val startedAt = pausedAt ?: return
        pausedTotal += delegate.now() - startedAt
        pausedAt = null
    }
}

/** WeChat's package: its self-drawn pages have their own accessibility switch, so an empty tree names it. */
internal const val WECHAT_PACKAGE = "com.tencent.mm"

/**
 * How long a run may go without a single readable screen *before it has ever seen one*.
 *
 * This is the cold-start allowance, and it is the fix for a device bug: `launch` at 02:15:06.056, the loop
 * gave up at 02:15:08.391, and the target's first window (`SettingsHomepageActivity`) only appeared at
 * 02:15:08.803. The run reported "I cannot read the screen" about half a second before the screen existed.
 *
 * 12 s is chosen from measurements, not taste: the emulator's cold Settings start is ~2.7 s and the observed
 * total here was 2.75 s, while a slow app on a real phone takes 5–8 s. A ceiling well above the slowest
 * observed start leaves room for a first-run app (dexopt, a profile-less first launch) without letting a
 * genuinely broken run hang: the caller's own wall-clock budget still applies, and this is only the point at
 * which the loop stops waiting *on its own*.
 */
internal const val BLIND_BEFORE_FIRST_VIEW_MS = 12_000L

/**
 * How long a run may go without a readable screen once it has seen one.
 *
 * A mid-run blank is a transition (a page sliding out, a dialog closing) or a crash; both resolve or do not
 * within a couple of seconds, and waiting longer on a dead screen only makes the failure slower to report.
 */
internal const val BLIND_AFTER_FIRST_VIEW_MS = 3_000L

/**
 * How long WeChat's empty page is given before the loop names its accessibility setting.
 *
 * A self-drawn page can be empty for a moment while it lays out; it cannot become readable by waiting when the
 * app's own accessibility mode is off. Two seconds is a page build, not a cold start, and it keeps the sentence
 * from arriving after the run's budget.
 */
internal const val WECHAT_TREE_PATIENCE_MS = 2_000L

/**
 * How long a page that is visibly there may keep having nothing to act on.
 *
 * This is not the blind allowance: the screen *is* readable, it just has no node the loop may use — a list
 * that has not filled in yet, a layout still being measured. On the device the Wi-Fi page showed three nodes
 * and then a full list, so waiting is the correct answer.
 *
 * It is the same size as the cold-start allowance on purpose. "The page has not appeared" and "the page has
 * appeared but has nothing in it yet" are the same wait from the owner's side, and giving the second a
 * shorter budget (6 s was the first attempt) reintroduced the very bug this file is about: a slow list ended
 * the run a few seconds before it would have worked.
 */
internal const val EMPTY_PAGE_MS = 12_000L

/**
 * A hard ceiling on reads spent on one unreadable stretch, independent of the clock.
 *
 * The allowance above is time, which is the right unit: the device bug was three reads expiring at ~2.3 s
 * just before the screen appeared at 2.75 s. But the time comes from an injected [Clock], so a clock that
 * never advances must not mean "wait forever" — this is the backstop that turns a stalled clock into a
 * reported NO_VIEW instead of a loop that never returns.
 */
internal const val MAX_BLIND_READS_CEILING = 120

/**
 * How long one blank stretch may last before the run gives the screen back.
 *
 * The moment after a task is moved between displays is black while the platform lays the app out again; that
 * resolves in a fraction of a second. Three seconds is enough for a slow relayout. The bound exists because
 * FLAG_SECURE's own capture is black too: a page that stays black must not be waited on forever, and the owner
 * must still be told to take the screen (PhoneGo 5283a24, MIT; the bound is ours).
 */
internal const val BLANK_PATIENCE_MS = 3_000L

/**
 * Blank reads in one stretch, including the first, before the pre-port verdict is given back.
 *
 * The clock-independent half of the bound: a test double whose clock never advances must not turn "the display is
 * black" into an unbounded wait. Three reads is one detection and two re-captures.
 */
internal const val MAX_BLANK_READS = 3

/**
 * What the run says when the owner reports they finished the task themselves.
 *
 * Not a sentence for the owner (they know what they did): it is the answer the run records, and the session's own
 * copy is what gets shown. Kept as a constant so the two cannot drift.
 */
private const val OWNER_FINISHED = "the owner finished it"

/** What the model is told when the owner handled an obstacle: the screen changed, read it again. */
private const val OWNER_HANDLED = "I handled it on the phone. Read the screen again and carry on."

/** 11-22 (OCR): Skip on a hand-over is not "solved": the check may still be there, and asking again loops. */
private const val OWNER_SKIPPED_CHECK =
    "I skipped this check without solving it; it may still be on screen. Do not ask me for it again: " +
        "find another way or finish with done and say what blocked you."

/** A clock that never moves: the loop's budgets are exercised explicitly by the replays. */
private val FixedClock = object : Clock {
    override fun now(): Long = 0L
}
