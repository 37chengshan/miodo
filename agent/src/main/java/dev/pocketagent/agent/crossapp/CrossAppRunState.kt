package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.SlotName
import dev.pocketagent.agent.SlotNeed
import dev.pocketagent.agent.SlotShape
import dev.pocketagent.agent.Subtask

/**
 * M07a: the state machine of a task that walks more than one app, with no session attached.
 *
 * Three design rules are mechanisms here rather than conventions (see `loop/specs/W5A-DESIGN.md` §1.3–§2.5):
 *
 *  1. **A slot's value comes off a screen, never out of a model.** [EvidenceSlot] can only be built from an
 *     [ObservedFact], and [EvidenceSlots.produce] takes what the model *claimed* and uses it only to find the
 *     observed line it matches. A claim that matches nothing produces no slot — so the next step is told "no value
 *     for this slot" and has to ask or change its approach, instead of silently carrying an invented value.
 *  2. **A switch keeps the display and drops the refs.** A planned app change goes through the same lease and
 *     display (re-leasing would lose the run's screen), and the caller is told to observe again: every `ref` from
 *     the old app's screen is invalid the moment the front app changes.
 *  3. **An app outside the confirmed set is a question, not a launch.** The screen can say "open Settings" as
 *     much as it likes: [CrossAppTargets.forPkg] refuses to act and the run hands back to the owner.
 *
 * Nothing here is wired into `EngineSession` yet (M07b does that); the file is pure so every rule is replayable
 * on the JVM.
 */

/**
 * One value as it was **observed**: which app's screen, the line verbatim, the observation stamp it came from, and
 * when. This is the only source an [EvidenceSlot] may be built from.
 */
data class ObservedFact(
    /** The run this observation belongs to; a fact from another run can never fill this run's slot. */
    val runId: String,
    /** The app whose screen it was read from (the front window's package). */
    val sourcePkg: String,
    /** The line, verbatim — tree text or OCR, not a summary. */
    val text: String,
    /** The observation stamp (generation/incarnation) the line was read with, for the "same screen" checks. */
    val stamp: String,
    /** Wall clock of the read; a slot's expiry counts from it. */
    val observedAt: Long,
)

/** How a screen and a message may spell the same value differently. */
object SlotValues {

    /**
     * The comparison form of [text] under [shape].
     *
     * TEXT is exact apart from whitespace: a name or an address must not be "close enough". The other shapes
     * exist because a page says `18°` where the message says `18°C`, and refusing that would make the feature
     * unusable rather than safer.
     */
    fun normalize(shape: SlotShape, text: String): String {
        val raw = text.trim()
        return when (shape) {
            SlotShape.TEXT -> raw.replace(Regex("\\s+"), " ")
            SlotShape.PHONE -> raw.filter { it.isDigit() }.ifEmpty { raw }
            SlotShape.TIME -> raw.replace(Regex("\\s+"), " ").lowercase()
            SlotShape.URL -> raw.lowercase().trimEnd('/')
            SlotShape.NUMBER -> Regex("-?\\d+(?:[.,]\\d+)?").find(raw)?.value?.replace(',', '.') ?: raw
        }
    }

    /** Whether two spellings are the same value under [shape]. */
    fun same(shape: SlotShape, observed: String, claimed: String): Boolean =
        normalize(shape, observed).equals(normalize(shape, claimed), ignoreCase = shape != SlotShape.TEXT)
}

/**
 * A value one step produced, with where it came from and how long it is good for.
 *
 * The constructor is internal on purpose: nothing outside this file builds one without going through
 * [EvidenceSlots.produce], which is the check that the value was observed.
 */
class EvidenceSlot internal constructor(
    val name: SlotName,
    /**
     * The line exactly as it was read off the screen. This is what the prompt and the card show: a value the model
     * cannot spell differently without the reader noticing (W5A design §1.3).
     */
    val text: String,
    /** The comparison form of [text] (see [SlotValues]); what the draft check compares. */
    val normalizedValue: String,
    val sourcePkg: String,
    val stamp: String,
    val runId: String,
    /** Wall clock after which this value is no longer trusted (the screen may have changed since). */
    val expiry: Long,
) {
    /** Usable now, for this run: an expired value or one from another run is not a value at all. */
    fun usable(now: Long, runId: String): Boolean = this.runId == runId && now <= expiry

    override fun toString(): String = "EvidenceSlot($name, $text, from=$sourcePkg@$stamp, run=$runId)"
}

/** Where a slot comes from, and the one place its value is decided. */
object EvidenceSlots {

    /** How long a value read off a screen is trusted, unless a caller says otherwise. */
    const val DEFAULT_TTL_MS = 10 * 60 * 1000L

    /**
     * The slot a step produced, or null.
     *
     * [claimed] is what the model said the value was. It is **never stored**: it is used only to find the observed
     * line it matches, and the slot carries that line's text, package, stamp and time. A claim with no matching
     * observation produces nothing — the model cannot give a slot a value, only point at one.
     */
    fun produce(
        name: SlotName,
        shape: SlotShape,
        claimed: String?,
        facts: List<ObservedFact>,
        runId: String,
        now: Long,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): EvidenceSlot? {
        if (claimed.isNullOrBlank()) return null
        val observed = facts.firstOrNull { fact ->
            fact.runId == runId && SlotValues.same(shape, fact.text, claimed)
        } ?: return null
        return EvidenceSlot(
            name = name,
            text = observed.text,
            normalizedValue = SlotValues.normalize(shape, observed.text),
            sourcePkg = observed.sourcePkg,
            stamp = observed.stamp,
            runId = runId,
            expiry = observed.observedAt + ttlMs,
        )
    }
}

/** Where a step's demand for an app came from. A screen is content, never an instruction. */
enum class StepSource { Plan, Model, Screen }

/** What to do about an app a step wants to use. */
sealed interface TargetDecision {
    /** Inside the confirmed set: the run may use it. [inPlan] is false for an app added mid-run (a card line). */
    data class Use(val pkg: String, val inPlan: Boolean) : TargetDecision

    /** Not in the set the owner confirmed: nothing is launched until they say yes, and the card says why. */
    data class AskOwner(val pkg: String, val source: StepSource) : TargetDecision
}

/** The app-set rule, in one place: the confirmation is the whole permission, the screen never adds to it. */
object CrossAppTargets {

    fun forPkg(pkg: String, allowed: AllowedApps, planPkgs: Set<String>, source: StepSource = StepSource.Plan): TargetDecision {
        // A demand that came from what a screen said is never acted on: even inside the set, the honest answer is
        // a question, because the owner never asked for that app — the screen did.
        if (source == StepSource.Screen) return TargetDecision.AskOwner(pkg, source)
        if (!allowed.allows(pkg)) return TargetDecision.AskOwner(pkg, source)
        return TargetDecision.Use(pkg, inPlan = pkg in planPkgs)
    }
}

/** Why a cross-app step did not do what it was asked to. */
enum class CrossAppProblem {
    /** The app is not in the set the owner confirmed (or the screen asked for it at all). */
    OutsideConfirmedSet,

    /** The step's produced value could not be verified against an observation. */
    SlotMissing,

    /** The claimed value contradicts what was observed. */
    SlotAltered,

    /** The draft that was approved (recipient and body) is not the draft about to be sent. */
    DraftChanged,

    /** The value's window has expired, or it belongs to another run. */
    SlotExpired,

    /** A completion for a step that is not the one in progress. */
    NotTheCurrentStep,

    /**
     * b13b H10: the owner went to another app between stages.
     *
     * Not a failure: nothing was attempted on the wrong screen. The run hands back so the owner's app is not covered
     * by the next stage's launch.
     */
    OtherAppInFront,
}

/** The step a loop reports as done, and what it claims it produced. */
data class StepReport(
    val subtask: Subtask,
    /**
     * The model's claim about the produced value. Never stored: see [EvidenceSlots.produce]. Empty means "it
     * produced nothing", which is a legitimate outcome for a step whose value could not be read.
     */
    val claimed: Map<SlotName, String> = emptyMap(),
    /** False when the effect of the step could not be confirmed (a send whose outcome is unknown, a tap with no change). */
    val effectConfirmed: Boolean = true,
)

/** What an advance wants the caller to do next. */
sealed interface HandoffResult {

    /** Run [subtask] next on the same display. */
    data class Next(
        val subtask: Subtask,
        /** The display the run already holds; a switch never re-leases one. */
        val displayId: Int,
        /**
         * True when the app changed: the caller must observe the new screen before acting, and **no ref from the
         * previous app** may be used. The lease/display is the same; the observations are not.
         */
        val freshObservation: Boolean,
        /** Slot name → value for this step's prompt, only the slots it needs and only usable ones. */
        val slots: Map<String, String>,
        /** Slots the step needs that have no usable value: the planner is told, so it asks instead of inventing. */
        val missingSlots: Set<String> = emptySet(),
        /**
         * An app added mid-run that the confirmed set covers, as its display name.
         *
         * The card composes the sentence (`TextKey.CrossAppInserted`) with it: copy belongs to `res/values`, and
         * the state machine only knows which app the plan did not name.
         */
        val insertedApp: String? = null,
    ) : HandoffResult

    /** Everything the plan asked for is done. */
    data class Done(val slots: Map<String, String>) : HandoffResult

    /** The owner must answer before anything is launched. */
    data class NeedsOwner(val pkg: String, val problem: CrossAppProblem, val source: StepSource) : HandoffResult

    /**
     * The step failed. [verified] keeps the slots that were already confirmed (so a resumed attempt does not re-ask
     * for facts it already has), and [reconcile] says the failed step *may have happened* and must not be retried
     * blindly.
     */
    data class Failed(
        val problem: CrossAppProblem,
        val verified: Map<String, String>,
        val reconcile: Boolean,
    ) : HandoffResult

    /** A malformed or stale completion: nothing was done, and nothing will be. */
    data class Refused(val problem: CrossAppProblem) : HandoffResult
}

/** The exact draft a send was approved with; the approval dies when any of it changes. */
data class ApprovedDraft(
    val recipient: String,
    val body: String,
    /** The slot values the approved body carried, as they were at approval time. */
    val slots: Map<SlotName, String>,
)

/**
 * One run's cross-app state.
 *
 * [subtasks] is the plan's own list; [allowed] is what the owner confirmed; [displayId] is the display the run
 * already has. Everything mutating is done by [advance] and [fail], so a caller cannot make the state disagree with
 * the ledger.
 */
class CrossAppRunState(
    val runId: String,
    private val subtasks: List<Subtask>,
    private val allowed: AllowedApps,
    val displayId: Int,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    /** The step in progress; equal to `subtasks.size` when the plan is done. */
    var index: Int = 0
        private set

    /** The live slots, by name. Expired and foreign-run slots are pruned on use, not trusted. */
    private val slots = LinkedHashMap<SlotName, EvidenceSlot>()

    /** Steps spent on the current app without progress; reset whenever the app changes. */
    var noProgressOnApp: Int = 0
        private set

    /** The app currently in front of the run (the package of the step in progress, or the last one done). */
    var currentPkg: String = subtasks.firstOrNull()?.pkg.orEmpty()
        private set

    /** The app the model added mid-run (inside the confirmed set), for the card's own sentence. */
    private var insertedApp: String? = null

    /**
     * The refs the screen the run is currently looking at offers, and which app's screen that was.
     *
     * Refs are minted per observation. After an app switch the old screen is not in front any more, so both the
     * set and the package guard are cleared: [resolveRef] then answers null for every ref from before the switch,
     * which is what keeps the model from tapping a control that no longer exists.
     */
    private var observedPkg: String = ""
    private var observedRefs: Set<String> = emptySet()

    /** The caller reports a fresh observation: the app in front, and the refs it minted. */
    fun observeScreen(pkg: String, refs: Set<String>) {
        observedPkg = pkg
        observedRefs = refs
    }

    /** The ref this step may act on, or null when it is from another app's screen (or from no observation yet). */
    fun resolveRef(ref: String): String? =
        ref.takeIf { it in observedRefs && observedPkg == currentPkg }

    /** The verified slots, for a card or a resumed run; expired ones are left out. */
    fun verified(now: Long = this.now()): Map<String, String> =
        slots.values.filter { it.usable(now, runId) }.associate { it.name.raw to it.text }

    /** The slot with [name], or null when it is missing, expired or from another run. */
    fun slot(name: SlotName, now: Long = this.now()): EvidenceSlot? =
        slots[name]?.takeIf { it.usable(now, runId) }

    /**
     * The context the next step's prompt gets: **only** the slots it needs, and only the ones still usable.
     *
     * Giving a step every slot the run ever produced is how a value leaks into an app that has no business seeing
     * it — a location into a weather provider, a phone number into a chat app it was never for.
     */
    fun plannerView(now: Long = this.now()): Map<String, String> {
        val step = subtasks.getOrNull(index) ?: return emptyMap()
        return step.needs.mapNotNull { need ->
            slot(need.slot, now)?.let { need.slot.raw to it.text }
        }.toMap()
    }

    /** The shape a produced slot is compared under: the one its consumer asked for, TEXT when nobody says. */
    fun shapeOf(name: SlotName): SlotShape = subtasks.firstNotNullOfOrNull { step ->
        step.needs.firstOrNull { it.slot == name }?.shape
    } ?: SlotShape.TEXT

    /**
     * A step finished: verify it, fill its slot, and decide what is next.
     *
     * The order is the requirement: the completion must be the *current* step; its produced value must be found on
     * a screen (never the model's word); the next step's app must be inside the confirmed set. Everything that
     * fails keeps what was already verified.
     */
    suspend fun advance(completed: Subtask, evidence: List<ObservedFact>): HandoffResult =
        advance(StepReport(completed), evidence)

    suspend fun advance(report: StepReport, evidence: List<ObservedFact>): HandoffResult {
        val current = subtasks.getOrNull(index) ?: return HandoffResult.Refused(CrossAppProblem.NotTheCurrentStep)
        if (report.subtask != current) return HandoffResult.Refused(CrossAppProblem.NotTheCurrentStep)

        if (!report.effectConfirmed) {
            // The step ran but its effect is unknown: keep everything verified so far, mark the window for
            // reconciliation (this unit does not reconcile), and do not advance.
            return HandoffResult.Failed(CrossAppProblem.SlotMissing, verified(), reconcile = true)
        }

        // The produced value, if any, comes from an observed line the claim points at.
        current.produces?.let { name ->
            val shape = shapeOf(name)
            val produced = EvidenceSlots.produce(
                name = name,
                shape = shape,
                claimed = report.claimed[name],
                facts = evidence,
                runId = runId,
                now = now(),
            )
            if (produced != null) {
                slots[name] = produced
            } else if (report.claimed[name] != null) {
                // It claimed a value and the screen does not show it. That is not "no value": it is a
                // contradiction, and the loop must not build on it.
                return HandoffResult.Failed(CrossAppProblem.SlotAltered, verified(), reconcile = false)
            }
            // A step that produced nothing (no claim) is legitimate: the next step is told it has no value.
        }

        index++
        val next = subtasks.getOrNull(index) ?: return HandoffResult.Done(verified())

        // A planned switch keeps the display; the refs do not survive it.
        val switched = next.pkg != current.pkg
        if (switched) {
            noProgressOnApp = 0
            insertedApp = null
            // The new app has not been observed yet: every ref minted on the old screen names a window that is
            // no longer in front.
            observedPkg = ""
            observedRefs = emptySet()
        }
        currentPkg = if (switched) next.pkg else currentPkg

        CrossAppTargets.forPkg(next.pkg, allowed, subtasks.map { it.pkg }.toSet()).let { decision ->
            when (decision) {
                is TargetDecision.AskOwner ->
                    return HandoffResult.NeedsOwner(decision.pkg, CrossAppProblem.OutsideConfirmedSet, decision.source)
                is TargetDecision.Use -> if (!decision.inPlan) {
                    // Allowed but not planned: the model added it, so the card says so after the fact.
                    insertedApp = next.app
                }
            }
        }

        return HandoffResult.Next(
            subtask = next,
            displayId = displayId,
            freshObservation = switched,
            slots = plannerView(),
            missingSlots = next.needs.mapNotNull { need -> need.slot.raw.takeIf { slot(need.slot) == null } }.toSet(),
            insertedApp = insertedApp,
        )
    }

    /**
     * Re-reads a slot from a fresh observation, through the same provenance rule as a newly produced one.
     *
     * A value that matches no observed line is not stored and does not replace the old one: a step that looks
     * again and cannot find the value has not learned anything.
     */
    fun refreshSlot(
        name: SlotName,
        shape: SlotShape,
        claimed: String?,
        facts: List<ObservedFact>,
        now: Long = this.now(),
    ): Boolean {
        val produced = EvidenceSlots.produce(
            name = name, shape = shape, claimed = claimed, facts = facts, runId = runId, now = now,
        ) ?: return false
        slots[name] = produced
        return true
    }

    /** A step the model wants to run *now*, not the plan's next one (a mid-run app). */
    fun requestStep(subtask: Subtask, source: StepSource = StepSource.Model): HandoffResult {
        val decision = CrossAppTargets.forPkg(subtask.pkg, allowed, subtasks.map { it.pkg }.toSet(), source)
        return when (decision) {
            is TargetDecision.AskOwner ->
                HandoffResult.NeedsOwner(decision.pkg, CrossAppProblem.OutsideConfirmedSet, decision.source)
            is TargetDecision.Use ->
                HandoffResult.Next(
                    subtask = subtask,
                    displayId = displayId,
                    freshObservation = subtask.pkg != currentPkg,
                    slots = subtask.needs.mapNotNull { need -> slot(need.slot)?.let { need.slot.raw to it.text } }.toMap(),
                    missingSlots = subtask.needs.mapNotNull { need -> need.slot.raw.takeIf { slot(need.slot) == null } }.toSet(),
                    insertedApp = if (!decision.inPlan) subtask.app else null,
                )
        }
    }

    /** A screen was read and nothing changed on it. The cap is the loop's business; counting is the state's. */
    fun noteNoProgress(): Int {
        noProgressOnApp++
        return noProgressOnApp
    }

    /**
     * Records the draft a send was approved with.
     *
     * The recipient and body are the *exact* strings that were on the card, and the slot values they carried are
     * frozen with them. Any later drift — the recipient changed, a slot re-observed as a different value — makes
     * [draftStillApproved] false, which is a new card rather than a silent send.
     */
    fun approveDraft(recipient: String, body: String, now: Long = this.now()): ApprovedDraft =
        ApprovedDraft(recipient, body, slots.values.filter { it.usable(now, runId) }.associate { it.name to it.normalizedValue })

    /** Whether [draft] is still the draft the owner approved, with the same slot values as they were then. */
    fun draftStillApproved(draft: ApprovedDraft, recipient: String, body: String, now: Long = this.now()): Boolean {
        if (draft.recipient != recipient || draft.body != body) return false
        return draft.slots.all { (name, value) ->
            val live = slot(name, now) ?: return@all false
            live.normalizedValue == value
        }
    }

    /** A step failed in a way that says nothing about its effect (a tap refused). Verified values are kept. */
    fun fail(problem: CrossAppProblem, reconcile: Boolean = false): HandoffResult =
        HandoffResult.Failed(problem, verified(), reconcile)
}
