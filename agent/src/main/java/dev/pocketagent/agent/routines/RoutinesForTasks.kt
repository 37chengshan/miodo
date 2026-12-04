/*
 * W4b: where saved routes meet the loop — the recording hook, the selection hook, and the plan-to-parameters mapping.
 *
 * Deliberately **not** inside `DisplayAgentLoop`. The loop is being rewritten in another branch (the observation layer
 * and the mid-run screens), and everything here attaches to points that already exist and already carry what a route
 * needs:
 *
 *  - a run's verified step lines, which the session receives through `applyStep` (the same strings the card shows);
 *  - the moment a run is known to be finished, where the session already decides `TaskState.Done`;
 *  - the moment before planning, where the session already has the owner's sentence and the app it resolved.
 *
 * Three call sites, each one line, and no loop change. That is what keeps this mergeable.
 */
package dev.pocketagent.agent.routines

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.m0c.routines.RoutineRecorderHook
import dev.pocketagent.m0c.routines.RoutineRepository
import dev.pocketagent.m0c.routines.RoutineSettings
import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineParameters

/**
 * A plan's own fields as a route's parameters, with no model call.
 *
 * The mapping is exact, not guessed: `to` is the recipient and `body` is the message, because the planner already put
 * them there for its own prompt. `query` is left null: a task title is a whole sentence, not a search term, and recording
 * it as one would make every replay ask for a field the owner was never shown. A step that genuinely needs a
 * query stops the replay with `PARAMETER_MISSING` instead — which is the honest outcome and is one line on the card.
 */
object PlanParameters {
    fun of(plan: AgentPlan): RoutineParameters = RoutineParameters(
        recipient = plan.to.takeIf { it.isNotBlank() },
        message = plan.body.takeIf { it.isNotBlank() },
    )
}

/**
 * Collects one run's step lines so they can become a route when the run ends.
 *
 * A small mutable holder rather than a field on the session: the session already has `applyStep` as its one funnel, and
 * this keeps the change to that funnel a single line. Cleared when a run starts, so a route is never built from two
 * runs' lines.
 */
class RunStepLog {
    private val lines = ArrayList<String>()

    /** Starts a new run's log. */
    fun reset() {
        lines.clear()
    }

    /** One verified action line, in the loop's own format (`tap:发送`). */
    fun add(line: String) {
        // A cap, not a filter: a loop that ran away must not make a route with a thousand steps. The cap is generous
        // (the loop's own budget is 12 turns) and dropping the tail is right, because a route is its beginning.
        if (lines.size < MAX_STEPS) lines += line
    }

    fun snapshot(): List<String> = lines.toList()

    companion object {
        const val MAX_STEPS = 40
    }
}

/**
 * The two moments a saved route needs, as two calls the session makes.
 *
 * Kept together so the session's wiring is one field and one call per point, and so a test can drive both without a
 * Compose layer, a model or a device.
 */
class RoutinesForTasks(
    private val repository: RoutineRepository,
    private val recorder: RoutineRecorderHook,
    private val settings: () -> RoutineSettings,
    /**
     * F6b/ROUTE01: where a new route's page guard is written, or null when this build keeps no guards.
     *
     * A guard is what makes a replay stop when the app changed under it, so the recorder writes one whenever it can. Null
     * is a real configuration (a test, a host with no writable directory) and means the route runs with the package
     * check only — never that recording is off.
     */
    private val guards: RouteGuardStore? = null,
    /** What the phone says about the app and page the run starts on; null when it cannot be read. */
    private val startScreen: () -> RouteLiveScreen? = { null },
) {
    private val log = RunStepLog()
    /** The page the run started on, captured at [runStarted] so a guard describes where the route begins. */
    @Volatile
    private var startLive: RouteLiveScreen? = null

    /**
     * Called when a run starts, before its first step, so nothing from the previous run leaks into a route.
     *
     * The screen is read here rather than at save time: by the time a run is done it has left the page it started on, and
     * a guard recorded from the last screen would describe the wrong one.
     */
    fun runStarted() {
        log.reset()
        startLive = runCatching { startScreen() }.getOrNull()
    }

    /** Called for every verified action line — the session's existing `applyStep` funnel. */
    fun stepVerified(line: String) {
        if (!settings().recordEnabled) return
        log.add(line)
    }

    /**
     * Called once, where the session already knows the run's result.
     *
     * Only [dev.pocketagent.agent.display.LoopResult.Done] saves a route. A question, a handback or a stop is a run that
     * did not do what the task said, and a route recorded from one would replay a half-finished sequence.
     *
     * Returns the saved route, or null when nothing was saved (recording off, nothing to replay, or a write failure).
     */
    fun runFinished(result: dev.pocketagent.agent.display.LoopResult, plan: AgentPlan): Routine? {
        val saved = if (result is dev.pocketagent.agent.display.LoopResult.Done &&
            !result.verificationPending && settings().recordEnabled
        ) {
            recorder.recordSuccess(
                stepLines = log.snapshot(),
                taskTitle = plan.title,
                pkg = plan.pkg,
                params = PlanParameters.of(plan),
            )?.also { route -> writeGuard(route) }
        } else {
            null
        }
        log.reset()
        startLive = null
        if (saved != null) repository.refresh()
        return saved
    }

    /**
     * Before planning: the route that fits this task, if replay is on and one fits.
     *
     * Returns null in every other case, which is the default — the loop then plans and runs exactly as it does today.
     * The caller is expected to *offer* this to the model as a known route, not to run it silently; the replay path is
     * [dev.pocketagent.routines.RoutineReplay] and it stops the moment a screen does not match, handing the rest back.
     */
    fun proposal(task: String, pkg: String): Routine? = repository.proposalFor(task, pkg, settings())

    /**
     * Writes the guard for a route that was just saved.
     *
     * Best-effort by design: a route without a guard still runs (with the package check), and refusing to save the route
     * because its guard could not be written would lose the recording the owner just earned.
     */
    private fun writeGuard(route: Routine) {
        val store = guards ?: return
        val live = startLive ?: return
        runCatching { store.save(route.id, RouteGuard.record(live)) }
    }

    /**
     * The guard for a route about to run, or a package-only guard when none was written.
     *
     * The fallback is deliberate and is not a bug: routes recorded before this change have no guard file, and refusing
     * them all would break every saved route on an upgrade. A package-only guard still catches "the route is for
     * another app", which is the one drift a saved file can be checked for without a page recording.
     */
    fun guardFor(route: Routine): RouteGuard =
        guards?.load(route.id) ?: RouteGuard(appPackage = route.appPackage)
}
