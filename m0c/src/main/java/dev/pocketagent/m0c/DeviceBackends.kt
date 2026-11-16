package dev.pocketagent.m0c

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Capability
import dev.pocketagent.contracts.CapabilityStatus
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import java.util.UUID

data class CapturedWindow(
    val pkg: String,
    val windowId: Int,
    val layer: Int,
    val active: Boolean,
    val elements: List<Element>,
)

/**
 * Observation backend: active non-own application windows only. Generations are
 * scoped by an incarnation id so a restart is not compared against a previous
 * process' counter.
 */
class DeviceObservationBackend(
    private val service: M0cService,
    private val targetPkg: String,
    private val waitForTarget: Boolean = true,
    private val timeoutMillis: Long = 5000L,
) : ObservationBackend {
    private val incarnation = UUID.randomUUID().toString()
    @Volatile
    private var generation = 0L

    override fun observe(taskId: String, epoch: Long): Observation {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        var captured: List<CapturedWindow> = emptyList()
        while (true) {
            captured = service.captureAppWindows()
            val active = captured.lastOrNull { it.active }
            if (active != null && (!waitForTarget || active.pkg == targetPkg)) {
                if (active.pkg == targetPkg) service.noteTargetObservable()
                return observation(taskId, epoch, captured, active)
            }
            if (!waitForTarget || SystemClock.uptimeMillis() >= deadline) {
                return observation(taskId, epoch, captured, null)
            }
            Thread.sleep(25)
        }
    }

    override fun latestGeneration(): Long? = generation

    private fun observation(
        taskId: String,
        epoch: Long,
        captured: List<CapturedWindow>,
        active: CapturedWindow?,
    ): Observation {
        generation++
        return Observation(
            taskId = taskId,
            epoch = epoch,
            capturedAt = System.currentTimeMillis(),
            generation = generation,
            incarnation = incarnation,
            windows = captured.map { Window(it.pkg, WindowType.APPLICATION, ownedByUs = false) },
            elements = active?.elements.orEmpty(),
            imeKey = service.captureImeKeyElement(),
            capabilities = listOf(
                Capability("accessibility", CapabilityStatus.AVAILABLE),
                Capability("gestures", CapabilityStatus.AVAILABLE),
            ),
        ).also {
            Log.i(
                M0cService.TAG,
                "observation inc=${incarnation.take(8)} gen=$generation active=${active?.pkg} " +
                    "windows=${it.windows.joinToString(",") { w -> w.pkg }} elements=${it.elements.size}",
            )
        }
    }
}

private sealed class AndroidPreparation : InputPreparation

private data class GesturePreparation(
    val request: ActionRequest,
    val sensitive: Boolean,
    val x: Float,
    val y: Float,
    val kind: String,
    val fallbackNode: AccessibilityNodeInfo?,
) : AndroidPreparation() {
    override val description: String = "gesture:${request.actionId}:$kind"
}

private data class TextPreparation(
    val request: ActionRequest,
    val node: AccessibilityNodeInfo,
    val text: String,
) : AndroidPreparation() {
    override val description: String = "text:${request.actionId}"
}

private data class ScrollPreparation(
    val request: ActionRequest,
    val node: AccessibilityNodeInfo,
) : AndroidPreparation() {
    override val description: String = "scroll:${request.actionId}"
}

/**
 * Two-phase input:
 * - [prepare] resolves nodes, waits for layout/IME and computes coordinates. It
 *   performs no focus, click, gesture or IME action.
 * - [commit] is invoked by the gate inside its serialized commit lock and does
 *   exactly one physical injection.
 */
class DeviceInputBackend(private val service: M0cService) : InputBackend {
    override fun prepare(
        request: ActionRequest,
        sensitive: Boolean,
        policy: InputPolicy,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        return try {
            when (val params = request.params) {
                ActionParams.Tap -> prepareTap(request, sensitive, cancelled)
                is ActionParams.TapAt -> prepareTapAt(request, sensitive, params.x, params.y, cancelled)
                is ActionParams.SetText -> {
                    val node = service.resolveNode(request.target)
                        ?: return failed("node_missing")
                    InputPreparationResult.Ready(TextPreparation(request, node, params.text))
                }

                is ActionParams.EditorAction -> prepareEditor(request, sensitive, cancelled)
                is ActionParams.Scroll -> {
                    val node = service.resolveNode(request.target)
                        ?: return failed("node_missing")
                    InputPreparationResult.Ready(ScrollPreparation(request, node))
                }
            }
        } catch (t: Throwable) {
            Log.e(M0cService.TAG, "input-prepare-exception ref=${request.target.ref}", t)
            failed("prepare_exception")
        }
    }

    override fun rebind(
        preparation: InputPreparation,
        finalObservation: dev.pocketagent.contracts.Observation,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        if (cancelled()) return failed("cancelled_before_rebind")
        return when (val prep = preparation as AndroidPreparation) {
            is TextPreparation -> {
                val target = findObserved(prep.request, finalObservation)
                if (target == null) failed("target_missing_at_rebind") else InputPreparationResult.Ready(prep)
            }

            is ScrollPreparation -> {
                val target = findObserved(prep.request, finalObservation)
                if (target == null) failed("target_missing_at_rebind") else InputPreparationResult.Ready(prep)
            }

            is GesturePreparation -> {
                if (prep.kind == "ime-key") {
                    val input = findObserved(prep.request, finalObservation)
                    if (input == null || input.role != dev.pocketagent.contracts.ElementRole.EDIT_TEXT) {
                        return failed("ime_editor_missing_at_rebind")
                    }
                    val key = finalObservation.imeKey ?: return failed("ime_key_missing_at_rebind")
                    if (!service.isOnScreen(
                            android.graphics.Rect(
                                key.bounds.left,
                                key.bounds.top,
                                key.bounds.right,
                                key.bounds.bottom,
                            ),
                        )
                    ) {
                        return failed("ime_key_offscreen_at_rebind")
                    }
                    InputPreparationResult.Ready(
                        prep.copy(
                            x = (key.bounds.left + key.bounds.right) / 2f,
                            y = (key.bounds.top + key.bounds.bottom) / 2f,
                        ),
                    )
                } else if (prep.kind == "tap_xy") {
                    val pointHits = finalObservation.elements.filter {
                        it.visible && it.actionable &&
                            prep.x.toInt() >= it.bounds.left && prep.x.toInt() < it.bounds.right &&
                            prep.y.toInt() >= it.bounds.top && prep.y.toInt() < it.bounds.bottom
                    }
                    val hit = pointHits.minByOrNull {
                        (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top)
                    } ?: return failed("point_hit_missing_at_rebind")
                    if (hit.pkg != prep.request.target.pkg || hit.ref != prep.request.target.ref ||
                        (prep.request.target.windowId > 0 && hit.windowId != prep.request.target.windowId)
                    ) {
                        return failed("point_hit_identity_changed")
                    }
                    InputPreparationResult.Ready(prep)
                } else {
                    val target = findObserved(prep.request, finalObservation)
                        ?: return failed("target_missing_at_rebind")
                    val oldX = prep.x.toInt()
                    val oldY = prep.y.toInt()
                    val stillInside = oldX >= target.bounds.left && oldX < target.bounds.right &&
                        oldY >= target.bounds.top && oldY < target.bounds.bottom
                    if (!stillInside) return failed("prepared_geometry_changed")
                    InputPreparationResult.Ready(
                        prep.copy(
                            x = (target.bounds.left + target.bounds.right) / 2f,
                            y = (target.bounds.top + target.bounds.bottom) / 2f,
                        ),
                    )
                }
            }
        }
    }

    private fun findObserved(
        request: ActionRequest,
        observation: dev.pocketagent.contracts.Observation,
    ): dev.pocketagent.contracts.Element? = observation.elements.firstOrNull {
        it.pkg == request.target.pkg &&
            it.ref == request.target.ref &&
            (request.target.windowId <= 0 || it.windowId == request.target.windowId)
    }

    private fun prepareTap(
        request: ActionRequest,
        sensitive: Boolean,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        if (!service.settleBeforeCommit(cancelled)) return failed("cancelled_before_commit")
        var node = service.resolveNode(request.target)
            ?: return failed("node_missing")
        val deadline = SystemClock.uptimeMillis() + 1800L
        while (SystemClock.uptimeMillis() <= deadline) {
            if (cancelled()) return failed("cancelled_before_commit")
            val bounds = service.boundsOf(node)
            if (service.isOnScreen(bounds)) {
                return InputPreparationResult.Ready(
                    GesturePreparation(
                        request = request,
                        sensitive = sensitive,
                        x = bounds.exactCenterX(),
                        y = bounds.exactCenterY(),
                        kind = "tap",
                        fallbackNode = if (sensitive) null else node,
                    ),
                )
            }
            Thread.sleep(100)
            node = service.resolveNode(request.target) ?: node
        }
        return failed("bounds_unavailable")
    }

    private fun prepareTapAt(
        request: ActionRequest,
        sensitive: Boolean,
        x: Int,
        y: Int,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        if (!service.settleBeforeCommit(cancelled)) return failed("cancelled_before_commit")
        if (!service.isPointOnScreen(x, y)) return failed("point_offscreen")
        return InputPreparationResult.Ready(
            GesturePreparation(request, sensitive, x.toFloat(), y.toFloat(), "tap_xy", null),
        )
    }

    private fun prepareEditor(
        request: ActionRequest,
        sensitive: Boolean,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        val input = service.resolveNode(request.target) ?: return failed("node_missing")
        if (!service.isEditable(input)) return failed("editor_target_not_editable")
        if (!service.settleBeforeCommit(cancelled)) return failed("cancelled_before_commit")
        val deadline = SystemClock.uptimeMillis() + 2200L
        while (SystemClock.uptimeMillis() <= deadline) {
            if (cancelled()) return failed("cancelled_before_commit")
            val key = service.findImeActionNode()
            if (key != null) {
                val bounds = service.boundsOf(key)
                if (service.isOnScreen(bounds)) {
                    return InputPreparationResult.Ready(
                        GesturePreparation(
                            request = request,
                            sensitive = sensitive,
                            x = bounds.exactCenterX(),
                            y = bounds.exactCenterY(),
                            kind = "ime-key",
                            fallbackNode = null,
                        ),
                    )
                }
            }
            Thread.sleep(100)
        }
        return failed("ime_action_unavailable")
    }

    override fun commit(
        preparation: InputPreparation,
        policy: InputPolicy,
        guard: () -> Boolean,
    ): InputCommit {
        if (!guard()) {
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_at_commit"))
        }
        return when (val prep = preparation as AndroidPreparation) {
            is GesturePreparation -> enqueueGesture(prep)
            is TextPreparation -> {
                val ok = service.setText(prep.node, prep.text)
                if (ok) service.recordPhysicalEvent(prep.request, "set_text", sensitive = false)
                ImmediateCommit(
                    if (ok) ActionResult(ActionStatus.COMPLETED, "set_text")
                    else ActionResult(ActionStatus.NOT_DISPATCHED, "set_text_failed"),
                )
            }

            is ScrollPreparation -> {
                val ok = prep.node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                if (ok) service.recordPhysicalEvent(prep.request, "scroll", sensitive = false)
                ImmediateCommit(
                    if (ok) ActionResult(ActionStatus.COMPLETED, "scrolled")
                    else ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed"),
                )
            }
        }
    }

    private fun enqueueGesture(prep: GesturePreparation): InputCommit {
        val sent = service.dispatchGestureAt(prep.x, prep.y)
        if (sent) {
            service.recordPhysicalEvent(prep.request, prep.kind, prep.sensitive)
            return object : InputCommit {
                override fun awaitResult(): ActionResult {
                    val completed = service.awaitGesture(prep.kind)
                    val result = if (completed) {
                        ActionResult(ActionStatus.COMPLETED, "gesture_completed")
                    } else {
                        ActionResult(ActionStatus.UNKNOWN, "gesture_ack_missing")
                    }
                    if (BuildConfig.DEBUG && prep.sensitive && result.status != ActionStatus.NOT_DISPATCHED) {
                        Thread.sleep(300)
                        FaultHooks.afterDispatch(prep.request.actionId)
                    }
                    return result
                }
            }
        }
        if (!prep.sensitive && prep.fallbackNode != null) {
            val clicked = prep.fallbackNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (clicked) {
                service.recordPhysicalEvent(prep.request, "action_click", prep.sensitive)
                return ImmediateCommit(ActionResult(ActionStatus.COMPLETED, "action_click"))
            }
        }
        return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "gesture_not_enqueued"))
    }

    private class ImmediateCommit(private val result: ActionResult) : InputCommit {
        override fun awaitResult(): ActionResult = result
    }

    private fun failed(reason: String): InputPreparationResult =
        InputPreparationResult.Failed(ActionResult(ActionStatus.NOT_DISPATCHED, reason))
}
