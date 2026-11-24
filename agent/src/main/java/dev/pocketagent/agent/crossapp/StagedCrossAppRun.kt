package dev.pocketagent.agent.crossapp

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
    private val displayId: Int,
    private val now: () -> Long,
    private val launch: (pkg: String) -> Boolean,
    private val observe: () -> Observation?,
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
) {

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
    )

    sealed interface StepOutcome {
        /** [claimed] is the model's claim; the slot is produced only if an observation shows it. */
        data class Completed(
            val claimed: Map<SlotName, String> = emptyMap(),
            val effectConfirmed: Boolean = true,
        ) : StepOutcome

        data class Failed(val problem: CrossAppProblem, val reconcile: Boolean = false) : StepOutcome

        data object Cancelled : StepOutcome
    }

    sealed interface Result {
        data class Completed(val slots: Map<String, String>) : Result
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
        ) : Result
        data object Cancelled : Result
        data class Refused(val problem: CrossAppProblem) : Result
    }

    private val state = CrossAppRunState(runId, plan.subtasks, allowed, displayId, now)

    /** The one display this staged run is bound to; a switch never changes it. */
    val display: Int get() = state.displayId

    @Volatile
    private var cancelled = false

    /** How many stage runs this task has started; see [StepInput.ordinal]. */
    private var stageRuns = 0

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
            val step = plan.subtasks.getOrNull(state.index) ?: return Result.Completed(state.verified())
            if (!allowed.allows(step.pkg)) {
                return Result.NeedsOwner(step.pkg, CrossAppProblem.OutsideConfirmedSet)
            }
            // The same display, a new front app. Verification is the launch's own postcondition: a task never
            // plans against a screen that is not the app it is about to touch. Every step observes again — a page
            // that scrolled or a stage whose app was replaced must not reuse the previous screen's refs.
            if (currentFront != step.pkg && !launch(step.pkg)) {
                return Result.Failed(CrossAppProblem.SlotMissing, state.verified(), false, doneStages = state.index)
            }
            val screen = awaitFront(step.pkg)
            if (cancelled) return Result.Cancelled
            if (screen == null) {
                log("cross-app front-unverified pkg=${step.pkg}")
                currentFront = ""
                return Result.Failed(CrossAppProblem.SlotMissing, state.verified(), false, doneStages = state.index)
            }
            currentFront = step.pkg
            state.observeScreen(step.pkg, screen.elements.map { it.ref }.toSet())
            val slots = state.plannerView(now())
            val missing = step.needs.mapNotNull { need -> need.slot.raw.takeIf { state.slot(need.slot, now()) == null } }.toSet()
            val outcome = runStep(StepInput(step, step.pkg, slots, missing, screen, ordinal = stageRuns++))
            when (outcome) {
                StepOutcome.Cancelled -> {
                    cancelled = true
                    return Result.Cancelled
                }
                is StepOutcome.Failed -> return Result.Failed(outcome.problem, state.verified(), outcome.reconcile, doneStages = state.index)
                is StepOutcome.Completed -> {
                    if (cancelled) return Result.Cancelled
                    val after = observe() ?: return Result.Failed(
                        CrossAppProblem.SlotMissing,
                        state.verified(),
                        reconcile = !outcome.effectConfirmed,
                        doneStages = state.index,
                    )
                    val facts = factsOf(after)
                    when (val handoff = state.advance(
                        StepReport(step, outcome.claimed, outcome.effectConfirmed),
                        facts,
                    )) {
                        is HandoffResult.Next -> {
                            log("cross-app next pkg=${handoff.subtask.pkg} fresh=${handoff.freshObservation}")
                            continue
                        }
                        is HandoffResult.Done -> return Result.Completed(handoff.slots)
                        is HandoffResult.NeedsOwner ->
                            return Result.NeedsOwner(handoff.pkg, handoff.problem)
                        is HandoffResult.Failed ->
                            return Result.Failed(
                                handoff.problem, handoff.verified, handoff.reconcile, doneStages = state.index,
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
                val screen = observe()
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
