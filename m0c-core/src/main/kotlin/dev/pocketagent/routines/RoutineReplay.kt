/*
 * W4b: replaying a route — the step machine, kept to what can be decided from an observation and a gate result.
 *
 * Poki's replay (`core/Routines.swift`, 1121–1400) walks its steps, waits for each target, requires a unique match,
 * checks the texts the recording expects, and stops the whole run at the first step whose screen is not the recorded
 * one. The rules are kept. What is added is what this app's safety model requires and Poki does not have: every action
 * still goes through `ApprovalEngine.submit`, so a replayed tap on a sensitive control is approved like any other tap,
 * and a replay the gate refuses **stops** instead of improvising.
 *
 * A step machine rather than a loop with sleeps, for one reason: whether a step landed is decided by a *fresh*
 * observation taken after the action, which is the same judgement the ordinary loop makes. Each [turn] is one
 * observation, so the caller can drive this from the tick it already has and no thread is owned here.
 *
 * The phase after an action matters and is why this is not a simple `for` over steps: a step is only "done" once the
 * screen after it shows what the recording expected. A step that dispatched is not a step that worked.
 */
package dev.pocketagent.routines

/** What the replay can do to the device. Implemented over the engine's gate; faked in tests. */
interface ReplayHost {
    /**
     * The nodes on screen now, or null when there is no readable screen (a loading page, an app that just opened).
     *
     * Null is not empty: an empty screen is a page with nothing on it, and a null screen is a page that is not ready.
     * The replay waits through the second and stops on the first.
     */
    fun observe(): List<ReplayNode>?

    /**
     * Submits one action through the gate and reports what it did.
     *
     * The action is named by [node], never by a coordinate: the gate's own revalidation is what makes the action land on
     * the element the replay resolved, and a coordinate would bypass it.
     *
     * [generation] is the observation the caller's host should dispatch against; the host owns the mapping to its own
     * stamp, because only it knows how the observation was taken.
     */
    fun submit(node: ReplayNode?, action: String, text: String?, generation: Long): Submitted
}

/** What the gate said about one submitted action. */
sealed interface Submitted {
    /** Dispatched; whether it worked is the next observation's business. */
    data object Done : Submitted

    /** The observation moved under the action; the replay re-resolves and retries once. */
    data object Stale : Submitted

    /** Refused or could not dispatch: the replay stops here. */
    data class Refused(val reason: String) : Submitted

    /** A person must approve, and none is present to ask. */
    data object AwaitingOwner : Submitted
}

/**
 * The replay's state, driven one observation at a time.
 *
 * Turn shape: `resolve` (find the step's element on this screen) → `act` (gate it) → `verify` (the next observation
 * must carry the step's expectation) → next step.
 */
class RoutineReplay(
    private val routine: Routine,
    private val values: Map<String, String>,
    private val host: ReplayHost,
    /** How many observations a step may wait through before its screen counts as the wrong one. */
    private val waitTurns: Int = 30,
) {
    /** Set once the run is over; the caller charges it to the ledger. */
    var outcome: RoutineOutcome? = null
        private set

    private var index = 0
    private var phase = Phase.Resolve
    private var waited = 0
    private var retriedStale = false
    private var generation = 0L

    /** The step just acted on, waiting for its screen to be verified. */
    private var acted: RoutineStep? = null

    private enum class Phase { Resolve, Verify }

    val isDone: Boolean get() = outcome != null

    /** Zero-based index of the step being handled, for a progress line. */
    val currentStep: Int get() = index

    /**
     * One turn. Returns false once [outcome] is set.
     *
     * A null screen (an app opening, a page loading) is waited through up to [waitTurns]; an empty screen is a screen
     * with nothing on it, which is a mismatch, not a wait.
     */
    fun turn(): Boolean {
        if (isDone) return false
        val nodes = host.observe()
        if (nodes == null) {
            if (++waited >= waitTurns) return stop(RoutineStopReason.TARGET_MISSING, "no readable screen")
            return true
        }
        return when (phase) {
            Phase.Resolve -> resolve(nodes)
            Phase.Verify -> verify(nodes)
        }
    }

    // ---------------------------------------------------------------- resolve

    private fun resolve(nodes: List<ReplayNode>): Boolean {
        val step = routine.steps.getOrNull(index) ?: return complete()
        // `back` and `scroll` act on the screen, not on an element: there is nothing to resolve, so there is nothing
        // that can be the wrong element. They still go through the gate.
        if (step.action == "back" || step.action == "scroll") return act(step, null)
        val target = step.target ?: return stop(
            RoutineStopReason.TARGET_MISSING,
            "step ${index + 1}: the recording kept no target for a ${step.action}",
        )
        return when (val found = RoutineResolver.resolve(target, nodes)) {
            is TargetResolution.Missing ->
                if (++waited >= waitTurns) {
                    stop(
                        RoutineStopReason.TARGET_MISSING,
                        "step ${index + 1}: ${target.label ?: target.identifier ?: "the target"} is not on the screen",
                    )
                } else {
                    true
                }
            is TargetResolution.Ambiguous -> stop(
                RoutineStopReason.TARGET_AMBIGUOUS,
                "step ${index + 1}: ${found.candidates.size} elements read " +
                    "\"${target.label ?: target.identifier}\", none nearer the recorded place",
            )
            is TargetResolution.Found -> act(step, found.node)
        }
    }

    private fun act(step: RoutineStep, node: ReplayNode?): Boolean {
        val text = if (step.action == "type") {
            val filled = RoutineRecorder.fill(step, values)
            if (filled.missing.isNotEmpty()) {
                // A recipient nobody supplied must not be typed as a blank: that is how a message goes to no one.
                return stop(
                    RoutineStopReason.PARAMETER_MISSING,
                    "step ${index + 1} needs ${filled.missing.joinToString(", ")}",
                )
            }
            filled.text
        } else {
            null
        }
        when (val result = host.submit(node, step.action, text, generation)) {
            Submitted.Done -> {
                acted = step
                phase = Phase.Verify
                waited = 0
                retriedStale = false
                return true
            }
            Submitted.Stale -> {
                // One retry: the screen moved between the observation and the gate's revalidation. A second is a screen
                // that is not holding still, which is a stop rather than a third attempt.
                if (retriedStale) return stop(RoutineStopReason.TARGET_MISSING, "step ${index + 1}: the screen kept moving")
                retriedStale = true
                generation += 1
                return true
            }
            is Submitted.Refused -> return stop(RoutineStopReason.GATE_REFUSED, result.reason)
            Submitted.AwaitingOwner -> return stop(
                RoutineStopReason.NEEDS_APPROVAL,
                "step ${index + 1} needs the owner's approval",
            )
        }
    }

    // ---------------------------------------------------------------- verify

    /**
     * The screen after the action must carry the step's expectation.
     *
     * A step with no expectation is verified by having dispatched, which is all the recording could claim. A step that
     * *had* an expectation and does not find it is the case this whole design exists for: the route did something, and
     * the app went somewhere else — the model takes over from here.
     */
    private fun verify(nodes: List<ReplayNode>): Boolean {
        val step = acted ?: return complete()
        if (!RoutineResolver.carries(nodes, step.expect)) {
            return stop(
                RoutineStopReason.EXPECTATION_MISSING,
                "step ${index + 1}: the screen does not show ${step.expect.joinToString(", ")}",
            )
        }
        acted = null
        phase = Phase.Resolve
        index += 1
        waited = 0
        if (index >= routine.steps.size) return complete()
        return true
    }

    private fun complete(): Boolean {
        outcome = RoutineOutcome.Completed(routine.steps.size)
        return false
    }

    private fun stop(reason: RoutineStopReason, detail: String?): Boolean {
        outcome = RoutineOutcome.Stopped(index, reason, detail)
        return false
    }
}
