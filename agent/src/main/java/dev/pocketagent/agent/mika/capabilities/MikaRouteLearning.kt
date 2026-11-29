package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.agent.LearnGate
import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.decision.DecisionModel
import com.wangzan101.mika.core.knowledge.KnowledgeStore
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.replay.Route
import com.wangzan101.mika.core.replay.RouteMatcher
import com.wangzan101.mika.core.replay.RouteRecorder
import com.wangzan101.mika.core.replay.RouteStore
import com.wangzan101.mika.core.tool.ToolIndex

/**
 * Lane C5: one successful Mika run becomes a route, and the next matching run can offer it again.
 *
 * The loop already emits exactly the events [RouteRecorder] needs (`ActionTarget`, `ToolResult`, `TaskEnded`); this
 * adapter is the sink that keeps them for the run and writes the route only when [LearnGate] says the run was really
 * done. A failed, unverified, partial, cancelled or takeover run therefore records nothing. The saved route goes
 * through [RouteStore.putReplacing], so a re-recorded path with the same template replaces the old one instead of
 * growing a second route.
 *
 * Replay is the same store, handed to [RouteMatcher] and then to `AgentLoop(routes = ...)`, with
 * `SpeedFlags.replay` on. The model still chooses whether to use the route; this adapter does not run one silently.
 *
 * Wiring: in `MikaRun`, wrap `EventBridge` with this sink (both receive events, in that order), call [finish] with
 * the loop's `TaskState` after `loop.run`, and pass [matcher] to `AgentLoop` when replay is enabled.
 */
class MikaRouteLearning(
    private val goal: String,
    private val runId: String,
    private val store: RouteStore,
    private val tools: ToolIndex,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The owner's record switch; recording is off by default in this build. */
    private val recordEnabled: () -> Boolean = { false },
) : RunSink {
    private val events = mutableListOf<RunEvent>()

    override fun event(e: RunEvent) {
        synchronized(events) { events += e }
    }

    fun runStarted() {
        synchronized(events) { events.clear() }
    }

    /**
     * The one write point, after the run is over. Returns the saved route, or null when this run must not be
     * recorded (the same gate the old `RoutinesForTasks` used, now fed by Mika's own event stream).
     */
    fun finish(end: TaskState, outcome: RunOutcome): Route? {
        val save = LearnGate.shouldSaveRoute(recordEnabled(), end, outcome, runId, goal)
        val snapshot = synchronized(events) { events.toList() }
        val route = if (save) runCatching { RouteRecorder.record(goal, snapshot, clock(), tools) }.getOrNull() else null
        synchronized(events) { events.clear() }
        if (route != null) store.putReplacing(route)
        return route
    }

    /** The matcher the loop uses to find a saved route before planning. */
    fun matcher(
        model: ChatModel,
        knowledge: KnowledgeStore? = null,
        decision: DecisionModel? = null,
    ): RouteMatcher = RouteMatcher(model, store, knowledge, decision)
}
