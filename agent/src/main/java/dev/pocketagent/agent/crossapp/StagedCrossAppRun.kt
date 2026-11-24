package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.Subtask
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * M07b: the rule for when a plan needs the owner's cross-app card.
 *
 * Exactly the shape the temporary production refusal used: a subtask of another app, or one that carries a slot,
 * makes this a cross-app plan. A single-app plan with no slots stays on the old entry path untouched.
 */
object CrossAppPolicy {
    fun requiresCard(plan: AgentPlan): Boolean = plan.subtasks.any { subtask ->
        subtask.pkg != plan.pkg || subtask.needs.isNotEmpty() || subtask.produces != null
    }

    /** The apps the card lists: the plan's own app first, then each subtask's, in order, deduplicated. */
    fun apps(plan: AgentPlan, label: (String, String) -> String): List<dev.pocketagent.agent.CrossAppApp> {
        val ordered = buildList {
            add(plan.pkg to plan.app)
            plan.subtasks.forEach { add(it.pkg to it.app) }
        }
        return ordered.filter { it.first.isNotBlank() }
            .distinctBy { it.first }
            .map { (pkg, name) -> dev.pocketagent.agent.CrossAppApp(title = label(pkg, name), pkg = pkg) }
    }
}

/**
 * M07b: the production staged run, with the session's side effects injected.
 *
 * The object owns the order and the evidence; the caller owns the phone. [launch] must open the app on the **same**
 * display the run already holds (the adapter in `EngineSession` uses the task display and its lease), [observe]
 * reads that display, and [runStep] runs the existing single-app loop for one subtask.
 *
 * Safety properties enforced here, in order:
 *  - no launch before the whole plan's app set is inside [allowed] (the approved card's snapshot);
 *  - a switch is verified by the *new app being in front* before the next step is planned;
 *  - a step's completion produces evidence only through [CrossAppRunState.advance], which takes the observed facts;
 *  - cancel is checked before every launch and step; a run id belongs to one object, so a new run cannot advance it.
 */
class StagedCrossAppRun(
    private val runId: String,
    private val plan: AgentPlan,
    private val allowed: AllowedApps,
    /** b13b H4: the display the stages run on; swappable so the same state continues elsewhere. */
    @Volatile
    private var displayId: Int,
    private val now: () -> Long,
    /** The display is an argument, not something the caller remembered: a run that moved must not keep the old one. */
    private val launch: suspend (display: Int, pkg: String) -> Boolean,
    private val observe: (display: Int) -> Observation?,
    private val runStep: suspend (StepInput) -> StepOutcome,
    private val factsOf: (Observation) -> List<ObservedFact> = { observation ->
        observation.elements.filter { it.visible && !it.sensitiveField && it.label != null }
            .map {
                ObservedFact(
                    runId = runId,
                    sourcePkg = it.pkg,
                    text = it.label.orEmpty(),
                    stamp = observation.stamp().toString(),
                    observedAt = now(),
                )
            }
    },
    private val log: (String) -> Unit = {},
    /**
     * b13b H10: our own package, so the agent's chat being in front is not mistaken for the owner's app.
     *
     * Null keeps every existing caller unchanged: the "some other app is in front" rule then has one fewer exclusion,
     * which is what a test with no session wants.
     */
    private val ownPackage: String? = null,
    /**
     * b17 item 11: whether the task still has turns/time for another stage. True for every caller without a meter
     * (a test, a replay); the session passes its own.
     */
    private val hasBudget: () -> Boolean = { true },
    /** b17 item 13: the owner's sentence, given to the last stage so its answer can address it. */
    private val ownerQuestion: String = "",
) {

    /**
     * b14/b17 item 3: packages earlier stages adopted **on evidence**.
     *
     * Only the package a stage confirmed in front at its end enters this (see `DisplayRun.adoptedAfterRun`), so an
     * A -> B -> A history cannot make the owner's own visit to B look like the model's.
     */
    private val adoptedPackages = linkedSetOf<String>()

    /** One step's prompt input: the verified slots it needs, the missing ones, and the app being read. */
    data class StepInput(
        val subtask: Subtask,
        val pkg: String,
        val slots: Map<String, String>,
        val missingSlots: Set<String>,
        /** The fresh observation that proved [pkg] is in front; the stage's engine binds against this screen. */
        val screen: Observation,
        /**
         * This stage run's place in the task, counting every stage run once, retries included. Two equal subtasks
         * share an index in the plan; their action ids must not (11-22, OCR).
         */
        val ordinal: Int = 0,
        /** The display this stage runs on: the run's, as it is now. */
        val displayId: Int = 0,
        /**
         * b16 item 5: what this stage already did before its screen went away.
         *
         * Non-empty only for a stage resumed after a lost display. The prompt names them so the model looks at the
         * new screen before deciding instead of starting the stage over — and the send stage still confirms.
         */
        val alreadyDone: List<String> = emptyList(),
        /**
         * b17 item 13: the owner's own question, when this is the **last** stage.
         *
         * A last stage that also produces a slot used to be told "answer with only the value", so its completion
         * carried the field value and the owner's question went unanswered. The two are different jobs: the slot is
         * evidence the state machine verifies, the answer is what the person asked for.
         */
        val answerOwner: String? = null,
    )

    sealed interface StepOutcome {
        /** [claimed] is the model's claim; the slot is produced only if an observation shows it. */
        data class Completed(
            val claimed: Map<SlotName, String> = emptyMap(),
            val effectConfirmed: Boolean = true,
            /** The model's own words at the end of the stage; empty when it said none. */
            val answer: String = "",
            /**
             * b14: what this stage's own evidence adopted (the model opening another package mid-stage).
             *
             * The next stage's "is someone else in front?" check must allow these: the agent put them there. It is
             * the run's own adoption record, not a snapshot of the screen when the stage ended.
             */
            val adopted: Set<String> = emptySet(),
        ) : StepOutcome

        data class Failed(
            val problem: CrossAppProblem,
            val reconcile: Boolean = false,
            /** Whether this stage sent anything to the phone; unknown counts as yes (it must not be replayed). */
            val dispatched: Boolean = true,
            /** How the stage's own loop ended, when it ran: the owner is told this, not "a stage failed". */
            val ended: LoopResult? = null,
        ) : StepOutcome

        data object Cancelled : StepOutcome
    }

    sealed interface Result {
        /** [answer] is the last stage's own words: the plan's title is not something the model said. */
        data class Completed(val slots: Map<String, String>, val answer: String = "") : Result
        data class NeedsOwner(val pkg: String, val problem: CrossAppProblem) : Result
        data class Failed(
            val problem: CrossAppProblem,
            val verified: Map<String, String>,
            val reconcile: Boolean,
            /**
             * b13: how many stages finished, in order, before this one failed.
             *
             * A continuation on the owner's screen starts at this index: a stage that already ran is **never**
             * replayed, because its side effect may have happened (the whole reason a mid-run degrade asks instead
             * of restarting).
             */
            val doneStages: Int = 0,
            /**
             * b13b H5: true when the stage in progress had already sent an action to the screen.
             *
             * Such a stage may have had its effect, so it must not be run again on the owner's screen: the honest
             * answer is to stop and say so. Only a failure that happened *before* any dispatch (the launch never
             * showed the app, the engine was never built) may be continued.
             */
            val dispatched: Boolean = false,
            /** See [StepOutcome.Failed.ended]. */
            val ended: LoopResult? = null,
        ) : Result {
            /** The task's ending. Something that may have been sent outranks whatever else the stage said. */
            fun ending(): LoopResult = when {
                reconcile -> LoopResult.HandedBack(LoopHandback.UNCERTAIN, "cross_app_stage_unverified")
                ended != null -> ended
                dispatched -> LoopResult.HandedBack(LoopHandback.ENGINE, "cross_app_stage_dispatched")
                else -> LoopResult.HandedBack(LoopHandback.ENGINE, "cross_app_stage_unverified")
            }
        }
        data object Cancelled : Result
        data class Refused(val problem: CrossAppProblem) : Result
    }

    private val state = CrossAppRunState(runId, plan.subtasks, allowed, displayId, now)

    /**
     * The display this staged run is bound to.
     *
     * b13b H4: a degrade moves the *same* run to the owner's screen. The slots, the run id, the approved set and the
     * stage index all live in [state], so nothing is re-derived and a stage that already ran is not replayed.
     */
    val display: Int get() = displayId

    /**
     * Continue on another display (the owner's screen, after they agreed to a degrade).
     *
     * The front app is forgotten because the new screen has its own; everything that is evidence (slots, run id,
     * progress) stays. Returns false when there is nothing left to run, so a caller cannot pretend a finished plan
     * was continued.
     */
    /**
     * b16 item 5: the steps the *next* stage already did before the screen was lost.
     *
     * Set by [resumeOn] from the caller, keyed by the stage that will run next. Cleared once that stage is reported,
     * so a later resume does not inherit another stage's history.
     */
    private var resumedSteps: List<String> = emptyList()
    private var resumedForStage: Subtask? = null

    private fun resumedStepsFor(step: Subtask): List<String> =
        if (resumedForStage === step || resumedForStage == step) resumedSteps else emptyList()

    fun resumeOn(newDisplayId: Int, alreadyDone: List<String> = emptyList()): Boolean {
        if (state.index >= plan.subtasks.size) return false
        displayId = newDisplayId
        resumedSteps = alreadyDone
        resumedForStage = plan.subtasks.getOrNull(state.index)
        currentFront = ""
        log("cross-app resume display=$newDisplayId from=${state.index}")
        return true
    }

    @Volatile
    private var cancelled = false

    /** What the model said at the end of the last stage that finished. */
    @Volatile
    var lastAnswer: String = ""
        private set

    /** How many stage runs this task has started; see [StepInput.ordinal]. */
    private var stageRuns = 0

    /**
     * b14: what the stage that just ended adopted **on evidence** (the model opened them, the engine allowed it).
     *
     * Deliberately the run's own adoption record rather than a snapshot of the front screen when a stage ended: a
     * screen snapshot also contains whatever the owner did, which is exactly what the check must not permit.
     *
     * Only the last stage's, and never a stage's own app: an app from two stages ago in front is the owner going back
     * to it.
     */
    private var lastAdopted: Set<String> = emptySet()

    /** The app this run believes is in front; empty before the first verified launch. */
    @Volatile
    var currentFront: String = ""
        private set

    /** The ref the current screen offers, or null — the same guard the loop uses when acting. */
    fun resolveRef(ref: String): String? = state.resolveRef(ref)

    /** The verified slots so far (for a card or a checkpoint). */
    fun verified(): Map<String, String> = state.verified(now())

    /** The owner stopped or a new run started: no further launch or step. */
    fun cancel() {
        cancelled = true
    }

    suspend fun run(): Result {
        if (!CrossAppPolicy.requiresCard(plan)) return Result.Refused(CrossAppProblem.NotTheCurrentStep)
        if (!allowed.allows(plan.pkg)) return Result.NeedsOwner(plan.pkg, CrossAppProblem.OutsideConfirmedSet)

        while (true) {
            if (cancelled) return Result.Cancelled
            val step = plan.subtasks.getOrNull(state.index) ?: return Result.Completed(state.verified(), lastAnswer)
            if (!allowed.allows(step.pkg)) {
                return Result.NeedsOwner(step.pkg, CrossAppProblem.OutsideConfirmedSet)
            }
            // The same display, a new front app. Verification is the launch's own postcondition: a task never
            // plans against a screen that is not the app it is about to touch. Every step observes again — a page
            // that scrolled or a stage whose app was replaced must not reuse the previous screen's refs.
            // b13b H10: between stages, the owner may have gone somewhere else. If what is in front is an app we
            // never drove and never asked for, that is their app — the run hands back instead of opening over it.
            //
            // Deliberately narrow: on the *first* stage there is no "previous app" to compare with, and after a
            // move to the owner's screen (`currentFront` cleared) the screen is expected to show something else. So
            // the rule only runs when the run has already driven an app on this display.
            if (displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID && currentFront.isNotBlank()) {
                val front = runCatching { observe(displayId) }.getOrNull()?.let { ObservationFacts.foregroundPackage(it) }
                if (front != null && front.isNotBlank() &&
                    front != step.pkg && front != currentFront && front != ownPackage
                ) {
                    // b14: a package the last stage *adopted on evidence* is the agent's own doing, not the owner
                    // leaving: Settings -> its search app is a tap the model made, and the engine allowed it. Those
                    // are let through. A package with no such evidence — and anything on the blocklist — still hands
                    // back, because refusing to act where the owner went is the point of this check.
                    val adoptedByEvidence = front in lastAdopted && !dev.pocketagent.engine.AppBlocklist.blocked(front)
                    if (!adoptedByEvidence) {
                        log("cross-app other-app-in-front pkg=$front wanted=${step.pkg} previous=$currentFront")
                        return Result.NeedsOwner(front, CrossAppProblem.OtherAppInFront)
                    }
                    log("cross-app adopted-in-front pkg=$front wanted=${step.pkg}")
                }
            }
            // b17 item 9: what to launch is decided by what is in front **now**, not by the package the previous
            // stage left. Two stages of the same app after an adopted switch is the shape that broke: `currentFront`
            // still said the old package, so the run skipped the launch while a different app was actually in front.
            // b17 item 11: nothing more may be opened once the task has spent its allowance. The probe is the
            // session's meter, so the answer is the whole task's, not this stage's.
            if (!hasBudget()) {
                log("cross-app budget-exhausted stage=${state.index}")
                return Result.Failed(
                    CrossAppProblem.SlotMissing, state.verified(), reconcile = false, doneStages = state.index,
                )
            }
            // b17 item 9: the *fast path* is still the package this run last drove, but the decision is confirmed
            // against the screen: if something else is in front now, the stage is launched even when `currentFront`
            // says it is already there (two stages of one app after an adopted switch is the shape that broke).
            val frontNow = runCatching { observe(displayId) }.getOrNull()
                ?.let { ObservationFacts.foregroundPackage(it) }
            val alreadyThere = currentFront == step.pkg && (frontNow == null || frontNow == step.pkg)
            if (!alreadyThere && !launch(displayId, step.pkg)) {
                return Result.Failed(CrossAppProblem.SlotMissing, state.verified(), false, doneStages = state.index)
            }
            // b17 item 8: awaiting the app is bounded (it already polls); what must not happen is starting the
            // next app over whatever the owner has in front. When the app never appears, the run hands back.
            val screen = awaitFront(step.pkg)
            if (cancelled) return Result.Cancelled
            if (screen == null) {
                log("cross-app front-unverified pkg=${step.pkg}")
                currentFront = ""
                val front = runCatching { observe(displayId) }.getOrNull()
                    ?.let { ObservationFacts.foregroundPackage(it) }
                return Result.NeedsOwner(front ?: step.pkg, CrossAppProblem.OtherAppInFront)
            }
            currentFront = step.pkg
            state.observeScreen(step.pkg, screen.elements.map { it.ref }.toSet())
            val slots = state.plannerView(now())
            val missing = step.needs.mapNotNull { need -> need.slot.raw.takeIf { state.slot(need.slot, now()) == null } }.toSet()
            val outcome = runStep(
                StepInput(
                    step, step.pkg, slots, missing, screen,
                    ordinal = stageRuns++, displayId = displayId,
                    alreadyDone = resumedStepsFor(step),
                    // b17 item 13: only the last stage answers the owner, and only when the plan sends nothing
                    // (a sending plan's last stage is the send stage, whose whole job is the message).
                    answerOwner = if (state.index == plan.subtasks.lastIndex && !plan.sendsMessage) ownerQuestion else null,
                ),
            )
            when (outcome) {
                StepOutcome.Cancelled -> {
                    cancelled = true
                    return Result.Cancelled
                }
                is StepOutcome.Failed -> return Result.Failed(
                    outcome.problem, state.verified(), outcome.reconcile,
                    doneStages = state.index, dispatched = outcome.dispatched, ended = outcome.ended,
                )
                is StepOutcome.Completed -> {
                    if (cancelled) return Result.Cancelled
                    // b14: remember what this stage's evidence adopted, for the next stage's in-front check.
                    lastAdopted = outcome.adopted - step.pkg
                    lastAnswer = outcome.answer
                    val after = observe(displayId) ?: return Result.Failed(
                        CrossAppProblem.SlotMissing,
                        state.verified(),
                        reconcile = !outcome.effectConfirmed,
                        doneStages = state.index,
                        // The step completed, so it certainly dispatched; with effectConfirmed the effect is unknown
                        // but it happened, and without it the slot still cannot be trusted from a replay.
                        dispatched = true,
                    )
                    // b17 item 10: the evidence must come from this stage's app (or one this run adopted on
                    // evidence), not from whatever the owner has on screen. On the owner's display a coincidental
                    // value in their app would otherwise pass for the slot this stage was asked to read.
                    // Only on the owner's screen: a hidden display only ever shows the task's own apps, so a
                    // mismatch there has always been the display's business rather than a foreign app's value.
                    // Only when this step claims to have *read* a value: a step with nothing to produce has no
                    // evidence to be fooled by, and a refusal there would be a new failure mode for every plan.
                    val afterPkg = ObservationFacts.foregroundPackage(after)
                    val claimsAValue = outcome.claimed.isNotEmpty()
                    if (claimsAValue && displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID &&
                        afterPkg != null && afterPkg != step.pkg && afterPkg !in adoptedPackages
                    ) {
                        log("cross-app evidence-wrong-app pkg=$afterPkg wanted=${step.pkg}")
                        return Result.Failed(
                            CrossAppProblem.SlotAltered, state.verified(), reconcile = false,
                            doneStages = state.index, dispatched = true,
                        )
                    }
                    val facts = factsOf(after)
                    when (val handoff = state.advance(
                        StepReport(step, outcome.claimed, outcome.effectConfirmed),
                        facts,
                    )) {
                        is HandoffResult.Next -> {
                            log("cross-app next pkg=${handoff.subtask.pkg} fresh=${handoff.freshObservation}")
                            continue
                        }
                        is HandoffResult.Done -> return Result.Completed(handoff.slots, lastAnswer)
                        is HandoffResult.NeedsOwner ->
                            return Result.NeedsOwner(handoff.pkg, handoff.problem)
                        is HandoffResult.Failed ->
                            return Result.Failed(
                                handoff.problem, handoff.verified, handoff.reconcile, doneStages = state.index,
                                // The stage ran to its end; its value not checking out does not undo what it did.
                                dispatched = true,
                            )
                        is HandoffResult.Refused -> return Result.Refused(handoff.problem)
                    }
                }
            }
        }
    }

    /**
     * Activity launch can return before the destination's accessibility window is published. The bound is the
     * observation backend's own (8 s): on 5560 a cold start after an update took 2.5 s to draw plus its splash, and
     * a 3 s bound handed the task back while the app was still opening.
     */
    private suspend fun awaitFront(pkg: String): Observation? {
        var seen = "none"
        var polls = 0
        return withTimeoutOrNull(8_000L) {
            while (!cancelled) {
                val screen = observe(displayId)
                polls++
                seen = screen?.let { "display=${it.displayId} front=${ObservationFacts.foregroundPackage(it)}" } ?: "null"
                if (screen != null && screen.displayId == displayId &&
                    ObservationFacts.foregroundPackage(screen) == pkg
                ) return@withTimeoutOrNull screen
                delay(120L)
            }
            null
        }.also { if (it == null) log("cross-app front-wait pkg=$pkg polls=$polls last=$seen") }
    }

}
