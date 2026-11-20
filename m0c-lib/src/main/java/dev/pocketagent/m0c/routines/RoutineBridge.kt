/*
 * W4b: the Android side of a route — reading an observation into replay nodes, submitting through the gate, and the
 * one listener that turns a successful run into a saved route.
 *
 * This file is deliberately thin. Everything that decides anything lives in `m0c-core` (`RoutineRecorder`,
 * `RoutineResolver`, `RoutineReplay`), because those are the parts that have to be provable without a phone. What is
 * here is the wiring: how an `Element` becomes a `ReplayNode`, how a `Submitted` becomes an `ActionResult`, and where
 * the recorder is called from.
 *
 * It attaches to the loop **through what the loop already emits** - the step lines it writes for the card - rather than
 * by changing the loop. That is what keeps this commit mergeable while the observation layer is being rewritten
 * elsewhere.
 */
package dev.pocketagent.m0c.routines

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import dev.pocketagent.routines.ReplayHost
import dev.pocketagent.routines.ReplayNode
import dev.pocketagent.routines.Routine
import dev.pocketagent.routines.RoutineParameters
import dev.pocketagent.routines.RoutineRecorder
import dev.pocketagent.routines.RoutineStore
import dev.pocketagent.routines.Submitted

/**
 * An observation as replay nodes.
 *
 * Two things are dropped, both because a replay must not act on them:
 *  - an element that is not visible (an offscreen row still has bounds, and tapping it is tapping something else);
 *  - an element whose package is not the task's app. The gate would refuse it, but resolving it would pick the wrong
 *    element when the system UI happens to use the same word ("允许").
 *
 * The fraction is taken against the **display**, and the display's frame is passed in rather than derived from the
 * elements: a union of the visible elements is not the screen (one button on a page would read as the centre of the
 * screen), and that would make "where the recorded element was" say nothing. [EngineReplayHost] supplies the real
 * bounds from the display; a caller without them cannot tell two same-named elements apart and should say so.
 */
object ReplayNodes {
    /**
     * [extent] is the display's frame. Without it there is no honest fraction, so the list is empty and the replay stops
     * at its first step rather than tapping a guess.
     */
    fun of(observation: Observation, pkg: String, extent: dev.pocketagent.contracts.Bounds): List<ReplayNode> {
        return observation.elements.mapNotNull { element ->
            if (!element.visible) return@mapNotNull null
            // An element with no area has not been laid out: a replay resolving it would tap the corner of the screen.
            if (element.bounds.right <= element.bounds.left || element.bounds.bottom <= element.bounds.top) return@mapNotNull null
            if (pkg.isNotBlank() && element.pkg != pkg) return@mapNotNull null
            val (x, y) = fraction(element, extent) ?: return@mapNotNull null
            ReplayNode(
                // The contract's Element does not carry the platform resource id; the identifier signal is left to the
                // backends that will add it. A null here is a weaker key, never a wrong one.
                identifier = null,
                role = element.role.name.lowercase(),
                label = element.label,
                ref = element.ref,
                xFraction = x,
                yFraction = y,
                // OCR nodes are not in an observation today; the flag is here so a future screenshot fallback cannot
                // quietly become something a replay taps.
                fromPicture = false,
            )
        }
    }

    /**
     * The element's centre as a fraction of [frame], or null when the frame has no area.
     *
     * A zero-area frame is a window that has not been laid out yet; its fractions would be divisions by zero, and a NaN
     * would make every distance a NaN and the comparison in `chooseByPlace` nonsense. Null drops it instead.
     */
    fun fraction(element: Element, frame: dev.pocketagent.contracts.Bounds): Pair<Double, Double>? {
        val width = frame.right - frame.left
        val height = frame.bottom - frame.top
        if (width <= 0 || height <= 0) return null
        val cx = (element.bounds.left + element.bounds.right) / 2.0
        val cy = (element.bounds.top + element.bounds.bottom) / 2.0
        val x = (cx - frame.left) / width
        val y = (cy - frame.top) / height
        // Chrome can sit slightly outside its window; clamping keeps a fraction a fraction.
        return x.coerceIn(0.0, 1.0) to y.coerceIn(0.0, 1.0)
    }
}

/**
 * A [ReplayHost] over the engine.
 *
 * Every action goes through `ApprovalEngine.submit`, exactly as a model's action does. Nothing here can approve, bypass
 * or retry past the gate: an owner prompt and a refusal are both passed up unchanged, and the replay stops on them.
 */
class EngineReplayHost(
    private val engine: ApprovalEngine,
    private val taskId: String,
    private val pkg: String,
    private val observation: () -> Observation?,
    /** The display's frame in pixels, for the recorded-place tie-breaker. */
    private val displayBounds: () -> dev.pocketagent.contracts.Bounds,
    private val nowMs: () -> Long,
    private val deadlineMs: Long = 30_000,
) : ReplayHost {

    private var counter = 0

    override fun observe(): List<ReplayNode>? {
        val seen = observation() ?: return null
        // An empty list and an unreadable screen are different things: the replay waits on the second and stops on the
        // first. An observation with nothing in it is a page still drawing itself.
        if (seen.elements.isEmpty()) return null
        return ReplayNodes.of(seen, pkg, displayBounds())
    }

    override fun submit(node: ReplayNode?, action: String, text: String?, generation: Long): Submitted {
        val seen = observation() ?: return Submitted.Stale
        val params = when (action) {
            "type" -> ActionParams.SetText(text.orEmpty())
            "back" -> ActionParams.Back
            "scroll" -> ActionParams.Scroll("forward")
            "long_press" -> ActionParams.LongPress
            else -> ActionParams.Tap
        }
        // The target is looked up again in this observation: the gate revalidates the ref against its own observation,
        // and a ref from an older one is what it refuses as stale.
        val target = if (node == null) {
            // `back` and `scroll` act on the window; the gate still needs a target, and the screen is the foreground app.
            val window = seen.windows.lastOrNull { it.type == WindowType.APPLICATION }
                ?: seen.windows.lastOrNull()
                ?: return Submitted.Refused("no window to act on")
            ActionTarget(ref = "", pkg = window.pkg, windowId = window.windowId, windowType = window.type)
        } else {
            val element = seen.elements.firstOrNull { it.ref == node.ref } ?: return Submitted.Stale
            val window = seen.windows.firstOrNull { it.windowId == element.windowId }
                ?: return Submitted.Stale
            ActionTarget(
                ref = element.ref,
                pkg = element.pkg,
                windowId = element.windowId,
                windowType = window.type,
                role = element.role,
                label = element.label,
            )
        }
        val request = ActionRequest(
            actionId = "$taskId-replay-${counter++}",
            toolCallId = "replay-$counter",
            observationGeneration = seen.generation,
            target = target,
            params = params,
            deadline = nowMs() + deadlineMs,
        )
        return when (val flow = engine.submit(request)) {
            is FlowResult -> when (flow.state) {
                TaskState.COMPLETED -> Submitted.Done
                TaskState.AWAITING_APPROVAL, TaskState.NEEDS_OWNER -> Submitted.AwaitingOwner
                TaskState.DENIED, TaskState.REJECTED, TaskState.EXPIRED, TaskState.STOPPED,
                TaskState.NEEDS_RECONCILE,
                -> Submitted.Refused(flow.action.reason ?: flow.state.name.lowercase())
                // A handoff is "the observation moved": the replay resolves again on a fresh screen.
                TaskState.HANDOFF -> Submitted.Stale
                // Dispatched but not yet judged, or the gate let it through: the effect is the next observation's business.
                TaskState.AUTHORIZED, TaskState.IDLE, TaskState.UNKNOWN ->
                    if (flow.action.dispatched) Submitted.Done else Submitted.Stale
            }
        }
    }
}

/**
 * Turns a finished run into a saved route, when the run is one worth keeping.
 *
 * This is the whole integration with the loop: no call site inside `DisplayAgentLoop`, only the point where the session
 * already knows a run is finished, handed that run's own step lines. A run that ended in a question, a stop or a handoff
 * never reaches here, because the session only calls this for a completed run.
 *
 * [paramsOf] is the plan-to-parameters mapping, and it is deterministic: the plan already carries `to` and `body`, and
 * the search term is the owner's own wording with the variable taken out. Nothing asks a model what the variable was.
 */
class RoutineRecorderHook(
    private val store: RoutineStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Saves a route for a successful run, or null when the run is not one.
     *
     * A run with no parameters is still saved ("open Wi-Fi and forget this network" has nothing variable in it). A run
     * whose lines are all waits is not: [RoutineRecorder] refuses it, because a route that replays nothing cannot work.
     */
    fun recordSuccess(stepLines: List<String>, taskTitle: String, pkg: String, params: RoutineParameters): Routine? {
        val now = clock()
        val routine = RoutineRecorder.record(
            stepLines = stepLines,
            name = taskTitle,
            appPackage = pkg,
            targetTitle = taskTitle,
            params = params,
            nowMs = now,
            id = "r$now",
        ) ?: return null
        return if (store.save(routine)) routine else null
    }
}

