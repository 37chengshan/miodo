package dev.pocketagent.agent.display

import dev.pocketagent.agent.StepEvent
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.TaskState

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
) {
    companion object {
        /** 12 turns: a Settings task takes 2–3, a long app task 8–10, a runaway model stops at 12. */
        const val DEFAULT_TURNS = 12
        const val DEFAULT_DURATION_MS = 90_000L
        /** PhoneGo's "stranded" rule: three identical screens mean waiting will not help. */
        const val DEFAULT_IDENTICAL = 3
    }
}

/** Why the loop stopped without an answer. Each one is something the owner can be told. */
enum class LoopHandback {
    /** The turn budget ran out. */
    TURNS,

    /** The wall-clock budget ran out. */
    TIME,

    /** The screen stopped changing, so no further turn could help. */
    STRANDED,

    /** The engine refused the action, or could not dispatch it: the loop must not invent its own outcome. */
    ENGINE,

    /** No readable screen for the task's app (closed, or no longer foreground). */
    NO_VIEW,

    /** Dispatched but unverified: nothing may be retried, because a retry could repeat a real action. */
    UNCERTAIN,

    /** The owner was asked and said no (or the check of who they are did not pass). Nothing was done. */
    DECLINED,

    /** The step needs the owner to confirm it is them, and this phone has no screen lock to confirm with. */
    NO_LOCK,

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
}

sealed interface LoopResult {
    /** The owner's question is answered. */
    data class Done(val answer: String) : LoopResult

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
    private val observe: () -> Observation,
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
    /** A known route (from the planner): planned once up front, then the loop works the screen. */
    private val route: List<String>?,
    /** Emits with the run id already attached, so a late event can be recognised as late. */
    private val emit: (StepEvent) -> Unit,
    /** The run these steps belong to. */
    private val runId: String = "loop",
    private val budget: LoopBudget = LoopBudget(),
    private val clock: Clock = FixedClock,
    /**
     * Runs [block] while the budget clock is paused. The gate blocks here when the owner has to approve
     * something, and that wait is not the agent spending the run's time.
     */

) {
    private val elapsed = PausableClock(clock)

    /**
     * The step, built here so the budget pause is part of the loop rather than something a caller could forget.
     *
     * The pause brackets the gate call only: `submit` is where the run waits for a person, and that wait must not
     * count against the run's 90 seconds. A slow *action* still does.
     */
    private val step = DisplayAgentStep(
        planner = planner,
        submitter = submitter,
        aroundSubmit = { body ->
            elapsed.pause()
            try {
                body()
            } finally {
                elapsed.resume()
            }
        },
    )
    private val startAt = elapsed.budgetNow()

    /** [afterTurn] runs between turns, so a caller can persist state or check for a stop. */
    suspend fun run(userText: String, afterTurn: () -> Unit = {}): LoopResult {
        route?.takeIf { it.isNotEmpty() }?.let { emit(StepEvent.Planned(runId, it)) }
        var turns = 0
        var identical = 0
        var previous: String? = null
        // FIX1 P1-4: the verified lines, so the model can see what it already did instead of repeating it.
        val done = mutableListOf<String>()
        var actionId = 0
        var interruptionReported = false
        var blind = 0

        while (true) {
            if (turns >= budget.maxTurns) return LoopResult.HandedBack(LoopHandback.TURNS)
            if (elapsed.budgetNow() - startAt >= budget.maxDurationMs) return LoopResult.HandedBack(LoopHandback.TIME)

            val observation = observe()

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
            val view = DisplayPlanningView.from(observation, displayId, packageName)
            if (view == null) {
                if (++blind >= MAX_BLIND_READS) return LoopResult.HandedBack(LoopHandback.NO_VIEW)
                settle()
                continue
            }
            blind = 0

            val signature = signatureOf(observation)
            identical = if (signature == previous) identical + 1 else 0
            previous = signature
            if (identical >= budget.maxIdenticalObservations - 1) return LoopResult.HandedBack(LoopHandback.STRANDED)

            // The model call is the one step that can fail for reasons that have nothing to do with this
            // phone. A key the provider rejected used to escape from here and be reported by the caller as
            // "the phone would not carry out the step", which points the owner at the wrong thing; it is
            // classified here, where it happened, and handed back as a model failure.
            val result = try {
                step.run(
                    userText = userText,
                    view = view,
                    actionId = "vd-${actionId++}",
                    // FIX3: `ActionRequest.deadline` is an ABSOLUTE time (the engine compares it with its own
                    // clock), so passing the budget's duration made every action already expired and every run
                    // end with `deadline_exceeded`. It is "now plus what the run may still spend".
                    deadline = clock.now() + budget.maxDurationMs,
                    latestStamp = stamp,
                    done = done.toList(),
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                val cause = dev.pocketagent.agent.ModelFailure.of(t)
                    ?: return LoopResult.HandedBack(LoopHandback.ENGINE, t.javaClass.simpleName)
                return LoopResult.HandedBack(cause.handback, t.javaClass.simpleName)
            }
            when (result) {
                // The screen moved under the proposal: read it again instead of acting. Not a turn — no model
                // call was wasted on our side, and the next one is against the new screen.
                DisplayStepResult.Refresh -> continue
                DisplayStepResult.Wait -> {
                    settle()
                    turns++
                    afterTurn()
                }
                is DisplayStepResult.Done -> return LoopResult.Done(result.answer)
                is DisplayStepResult.AskUser -> return LoopResult.Ask(result.question)
                // The model named something it was not offered. Nothing was tapped, and the owner is told.
                DisplayStepResult.InvalidRef -> return LoopResult.HandedBack(LoopHandback.ENGINE, "invalid_ref")
                is DisplayStepResult.Submitted -> {
                    turns++
                    when (result.flow.state) {
                        TaskState.COMPLETED -> {
                            // Verified effect: it becomes a line of the task, in dispatch order. A line that
                            // closed an interruption is not a route step, so it is not appended as one.
                            if (interruption == null) {
                                emit(StepEvent.Appended(runId, result.line))
                                done += result.line
                            }
                            settle()
                            afterTurn()
                        }
                        TaskState.NEEDS_OWNER, TaskState.HANDOFF -> {
                            val engineReason = result.flow.action.reason
                            if (engineReason == "no_secure_lock") return LoopResult.HandedBack(LoopHandback.NO_LOCK, engineReason)
                            return LoopResult.HandedBack(LoopHandback.ENGINE, "needs_owner")
                        }
                        else -> {
                            // The owner's "no" is an answer, not a failure of the phone: it gets its own sentence.
                            val engineReason = result.flow.action.reason
                            if (engineReason == "auth_cancel" || engineReason == "auth_fail") {
                                return LoopResult.HandedBack(LoopHandback.DECLINED, engineReason)
                            }
                            val status = result.flow.action.status
                            val reason = if (status == ActionStatus.UNKNOWN) {
                                // Dispatched but unverified: a retry could repeat a real action.
                                LoopHandback.UNCERTAIN
                            } else {
                                LoopHandback.ENGINE
                            }
                            return LoopResult.HandedBack(reason, status.name.lowercase())
                        }
                    }
                }
            }
        }
    }

    /**
     * What "the screen did not change" means: the foreground window and the visible labels, never the refs —
     * those are minted per observation, so comparing them would make every frame look new.
     */
    private fun signatureOf(observation: Observation): String {
        val window = ObservationFacts.foregroundWindow(observation)
        val labels = observation.elements.filter { it.visible }.joinToString("\u0001") { "${it.role}:${it.label}" }
        return "${window?.pkg}/${window?.windowId}/${observation.blockedApp}/$labels"
    }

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

    /** The budget's view of time: elapsed wall time with every paused stretch removed. */
    fun budgetNow(): Long = delegate.now() - pausedTotal - (pausedAt?.let { delegate.now() - it } ?: 0L)

    fun pause() {
        if (pausedAt == null) pausedAt = delegate.now()
    }

    fun resume() {
        val startedAt = pausedAt ?: return
        pausedTotal += delegate.now() - startedAt
        pausedAt = null
    }
}

/** How many unreadable screens in a row it takes to hand back (a transition is usually one or two). */
internal const val MAX_BLIND_READS = 3

/** A clock that never moves: the loop's budgets are exercised explicitly by the replays. */
private val FixedClock = object : Clock {
    override fun now(): Long = 0L
}
