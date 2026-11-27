package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult

/**
 * F5: the one action path between Mika's loop and this app's gate.
 *
 * Mika's loop decides *what* to do; this class decides whether it may, and is the only place a device input is
 * asked for. Everything it protects is the host's own contract, not Mika's:
 *
 *  - **The gate decides, not the loop.** Every action becomes an [ActionRequest] submitted through
 *    [ApprovalEngine], which owns `DispatchGate`, the stop latch and the send ledger. The loop never reaches an
 *    input backend, so there is no second path to bypass.
 *  - **A stale observation commits zero times.** [ActionRequest.observationGeneration] is the generation of the
 *    observation the model was looking at; a frame captured after that is refused by the engine before any input.
 *    [BoundObservation] carries the same facts the loop's own stamp does, so the two cannot disagree.
 *  - **Unknown is not success.** [ActionStatus.UNKNOWN] maps to `ToolOutcome.Uncertain` and reaches the model as an
 *    error it must reconcile, never as something that happened.
 *  - **A refusal is typed and costs nothing.** A refused action returns [ActionResult.Failed] with the gate's own
 *    code, which the loop puts on the call's `callId` as an error result.
 *
 * The port is a [ScreenPort] because that is Mika's seam, but every method that could touch the phone funnels
 * through [submit]; [ScreenPort.snapshot] is the only read, and it comes from the host's own observation backend
 * (F2's ElementCollect path) rather than a second traversal.
 */
internal class GateScreenPort(
    private val engine: ApprovalEngine,
    /** The display this run is on; a frame from another display is not this run's screen. */
    private val displayId: Int,
    private val packageName: String,
    private val runId: String,
    private val clock: () -> Long,
    /** The observation the loop should read, already captured through F2's path. */
    private val observe: () -> Observation,
    /** The stamp of what the backend holds right now, for the submit-time staleness check. */
    private val latestStamp: () -> ObservationStamp?,
    /** Refusals and accepts are both evidence; the session writes them to the run record. */
    private val onAction: (GateAction) -> Unit = {},
) : ScreenPort {

    /** One action as the gate saw it, for the run record and for a test to assert on. */
    data class GateAction(
        val toolCallId: String,
        val ref: String?,
        val kind: String,
        val status: ActionStatus,
        val code: String? = null,
        val atMs: Long,
    )

    /** The observation the last [snapshot] returned, so a ref can be resolved to the element it named. */
    @Volatile
    private var current: Observation? = null

    /** Every action this port attempted, in order. */
    val actions: MutableList<GateAction> = java.util.Collections.synchronizedList(mutableListOf())

    /**
     * The last action the device accepted but has not finished, if any.
     *
     * Stop reports this separately from how long the loop took to stop: an input already handed to the backend
     * cannot be recalled, and calling it part of the stop latency would hide a real action from the record.
     */
    fun inFlightAction(): GateAction? = actions.lastOrNull { it.status == ActionStatus.DISPATCHED }

    /** The generation the model's frames are stamped with; a submit must carry it or a newer one. */
    val observationGeneration: Long get() = current?.generation ?: 0L

    override suspend fun snapshot(): ScreenSnapshot {
        val obs = observe()
        current = obs
        return toSnapshot(obs)
    }

    override suspend fun peek(): ScreenSnapshot = snapshot()

    override suspend fun screenshotPng(): ByteArray? = null

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult =
        submit(ref, "tap", ActionParams.Tap)

    override suspend fun tapXY(x: Int, y: Int): ActionResult =
        // A coordinate tap has no element to name. The gate needs a target, so it is refused here rather than
        // invented: Mika's own tools prefer a ref, and a point that came from a screenshot has its own tool.
        refused("point_not_addressable")

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult {
        val target = ref ?: return refused("no_target_ref")
        return submit(target, "type", ActionParams.SetText(text))
    }

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult {
        val target = ref ?: return refused("no_target_ref")
        return submit(target, "clear", ActionParams.SetText(""))
    }

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
        val obs = current ?: autoSnapshot()
        val target = ref ?: obs.elements.firstOrNull { it.scrollable }?.ref
        ?: return refused("no_scrollable_target")
        return submit(target, "scroll", ActionParams.Scroll(if (down) "forward" else "backward"))
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult =
        refused("point_not_addressable")

    override suspend fun back(): ActionResult = refused("no_target_ref")

    override suspend fun pressKey(keyCode: Int): ActionResult = refused("no_target_ref")

    /**
     * A launch is not an input event, so it does not go through this port.
     *
     * The host launches apps through its own seam (`EngineSession`'s launcher, which checks the app is installed and
     * allowed); routing it through the action gate here would be a second launch path with its own rules. Mika's
     * phone_launch_app tool is therefore supplied by the host adapter, and this port refuses it rather than pretend.
     */
    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = refused("launch_not_an_input")

    override suspend fun waitStable(timeoutMs: Long): Boolean = true

    override suspend fun listApps(): List<Pair<String, String>> = emptyList()

    // ---- the one place an input is asked for -------------------------------------------------

    private fun submit(
        ref: String,
        kind: String,
        params: ActionParams,
        targetPkg: String? = null,
    ): ActionResult {
        val obs = current ?: autoSnapshot()
        val element = obs.elements.firstOrNull { it.ref == ref }
        // A ref the observation does not contain is not this run's screen any more (or never was). Refusing it here
        // is the "wrong screen commits zero times" rule at its cheapest point.
        if (element == null) return refuse(ref, kind, "ref_not_in_observation")
        val target = ActionTarget(
            ref = ref,
            pkg = targetPkg ?: element.pkg,
            windowId = element.windowId,
            windowType = WindowType.APPLICATION,
            role = element.role,
            label = element.label,
            // The run's own display: the engine checks the whole observation is on it, so an action on a virtual
            // display must say so or it would be refused as "wrong display" for a screen that is exactly right.
            displayId = displayId,
        )
        return submitTarget(target, kind, params, obs)
    }

    private fun submitTarget(
        target: ActionTarget,
        kind: String,
        params: ActionParams,
        obs: Observation,
    ): ActionResult {
        val ref = target.ref
        val request = ActionRequest(
            actionId = "$runId-$ref-${clock()}",
            toolCallId = ref,
            observationGeneration = obs.generation,
            target = target,
            params = params,
            deadline = clock() + ACTION_DEADLINE_MS,
        )
        // Recorded as *dispatched* before the call returns: an input the device has accepted is in flight from the
        // moment it is handed over, and stop has to be able to report that fact even if the commit is still running.
        record(ref, kind, ActionStatus.DISPATCHED, null)
        // The gate may refuse for any of its own reasons; the loop only ever sees a typed result.
        val result: FlowResult = runCatching { engine.submit(request) }.getOrElse {
            actions.removeLastOrNull()
            return refuse(ref, kind, "gate_error")
        }
        val status = result.action.status
        val code = result.action.reason
        // Update the entry recorded before the call: same action, final status.
        val at = actions.indexOfLast { it.toolCallId == (ref ?: kind) }
        val final = GateAction(toolCallId = ref ?: kind, ref = ref, kind = kind, status = status, code = code, atMs = clock())
        if (at >= 0) actions[at] = final else actions += final
        onAction(final)
        return when (status) {
            ActionStatus.COMPLETED -> ActionResult.Ok(changed = true)
            ActionStatus.DISPATCHED -> ActionResult.Ok(changed = null)
            // The host cannot say what happened: the model must reconcile, never be told it worked.
            ActionStatus.UNKNOWN -> ActionResult.Failed("unknown_outcome")
            ActionStatus.NOT_DISPATCHED -> ActionResult.Failed(code ?: "refused")
        }
    }

    private fun autoSnapshot(): Observation = observe().also { current = it }

    private fun refused(code: String): ActionResult {
        record(null, "refused", ActionStatus.NOT_DISPATCHED, code)
        return ActionResult.Failed(code)
    }

    private fun refuse(ref: String?, kind: String, code: String): ActionResult {
        record(ref, kind, ActionStatus.NOT_DISPATCHED, code)
        return ActionResult.Failed(code)
    }

    private fun record(ref: String?, kind: String, status: ActionStatus, code: String?) {
        val action = GateAction(toolCallId = ref ?: kind, ref = ref, kind = kind, status = status, code = code, atMs = clock())
        actions += action
        onAction(action)
    }

    /**
     * The host's observation as Mika's snapshot.
     *
     * Every element the model may see keeps its ref, its own package and window, and its clickable/editable facts.
     * A node the host filtered out is not here, which is F2's rule: the model sees what was collected, and the
     * collection is the one place that decides.
     */
    private fun toSnapshot(obs: Observation): ScreenSnapshot {
        val window = obs.windows.lastOrNull { it.type == WindowType.APPLICATION } ?: obs.windows.lastOrNull()
        // The largest element rectangle is the screen's own size: the observation does not carry a display rect,
        // and inventing one from a window would be a number the loop then trusts.
        val width = obs.elements.maxOfOrNull { it.bounds.right } ?: 0
        val height = obs.elements.maxOfOrNull { it.bounds.bottom } ?: 0
        return ScreenSnapshot(
            snapshotId = obs.generation.toString(),
            packageName = window?.pkg ?: packageName,
            elements = obs.elements.map(::toElement),
            width = width,
            height = height,
            // A blocked app is not readable: the loop must not be handed its labels.
            protected = obs.blockedApp,
            hasWindow = obs.windows.isNotEmpty(),
        )
    }

    /** The host's role names, as the strings Mika's element table prints. */
    private fun roleOf(e: Element): String = when (e.role) {
        ElementRole.TEXT -> "text"
        ElementRole.EDIT_TEXT -> "edittext"
        ElementRole.BUTTON -> "button"
        ElementRole.IMAGE -> "image"
        ElementRole.LIST_ITEM -> "listitem"
        ElementRole.CHECKBOX -> "checkbox"
        ElementRole.OTHER -> "other"
    }

    private fun toElement(e: Element): UiElement = UiElement(
        ref = e.ref,
        role = roleOf(e),
        name = e.label ?: e.value.orEmpty(),
        centerX = (e.bounds.left + e.bounds.right) / 2,
        centerY = (e.bounds.top + e.bounds.bottom) / 2,
        bounds = listOf(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom),
        resourceId = null,
        clickable = e.actionable,
        editable = e.role == ElementRole.EDIT_TEXT,
        scrollable = e.scrollable,
        focused = false,
        secret = e.sensitiveField,
    )

    private companion object {
        /** One action's own budget; the engine's gate re-checks the stop latch inside it. */
        const val ACTION_DEADLINE_MS = 10_000L
    }
}

/**
 * The observation a run is looking at, with the identity a stale check needs.
 *
 * Kept separate from [GateScreenPort] so the loop's model of "what I was looking at" and the gate's do not drift:
 * this is built from the same [Observation] the port hands to the snapshot.
 */
internal data class BoundObservation(
    val displayId: Int,
    val generation: Long,
    val packageName: String?,
    val capturedAtMs: Long,
) {
    /** Whether this binding still describes [obs]: same display, same or newer generation, same app. */
    fun bindsTo(obs: Observation): Boolean =
        obs.displayId == displayId && obs.generation >= generation && obs.windows.firstOrNull()?.pkg == packageName

    companion object {
        fun of(obs: Observation) = BoundObservation(
            displayId = obs.displayId,
            generation = obs.generation,
            packageName = obs.windows.firstOrNull()?.pkg,
            capturedAtMs = obs.capturedAt,
        )
    }
}
