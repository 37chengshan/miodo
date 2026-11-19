package dev.pocketagent.agent

import dev.pocketagent.agent.display.DisplayActionSubmitter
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
    private val runId: String,
    private val clock: Clock,
    private val emit: (StepEvent) -> Unit,
    private val budget: LoopBudget = LoopBudget(),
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
            budget = budget,
            clock = clock,
            route = null,
            observe = { current = engine.observeForRun(); current },
            // Peek, not capture: the step compares the stamp it planned against with the stamp afterwards, and a
            // capture would make every comparison look like a change.
            stamp = { current.stamp() },
            settle = { current = engine.observeForRun(); current },
            planner = planner,
            submitter = DisplayActionSubmitter { request, plannedAt ->
                // The engine re-checks the binding and the stamp itself; passing both through keeps one rule.
                if (plannedAt != current.stamp()) {
                    FlowResult(
                        dev.pocketagent.engine.TaskState.HANDOFF,
                        dev.pocketagent.contracts.ActionResult(
                            dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED,
                            "stale_plan",
                        ),
                    )
                } else {
                    engine.submit(request)
                }
            },
            displayId = displayId,
            packageName = packageName,
            emit = emit,
            runId = runId,
        )
        return loop.run(userText, afterTurn)
    }
}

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
