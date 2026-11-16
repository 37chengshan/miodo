package dev.pocketagent.m0c

import android.os.SystemClock
import android.util.Log
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Capability
import dev.pocketagent.contracts.CapabilityStatus
import dev.pocketagent.contracts.Evidence
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.kind

/** One accessibility window after node traversal, with no live node references. */
data class CapturedWindow(
    val pkg: String,
    val windowId: Int,
    val layer: Int,
    val active: Boolean,
    val elements: List<dev.pocketagent.contracts.Element>,
)

/**
 * Observation backend: active non-own application windows only. Own windows and
 * system UI are excluded. After auth observe polls briefly for the target app.
 */
class DeviceObservationBackend(
    private val service: M0cService,
    private val targetPkg: String,
    private val waitForTarget: Boolean = true,
    private val timeoutMillis: Long = 5000L,
) : ObservationBackend {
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
            windows = captured.map { Window(it.pkg, WindowType.APPLICATION, ownedByUs = false) },
            elements = active?.elements.orEmpty(),
            capabilities = listOf(
                Capability("accessibility", CapabilityStatus.AVAILABLE),
                Capability("gestures", CapabilityStatus.AVAILABLE),
            ),
        ).also {
            Log.i(
                M0cService.TAG,
                "observation gen=$generation active=${active?.pkg} windows=" +
                    it.windows.joinToString(",") { w -> w.pkg } + " elements=${it.elements.size}",
            )
        }
    }
}

/**
 * Input backend with a single-injection policy for sensitive actions.
 *
 * Bounds/layout preparation is cancellable and happens before the event. Once a
 * sensitive gesture is enqueued, a missing or late acknowledgement yields UNKNOWN
 * and is never retried (no gesture retry, ACTION_CLICK or IME_ENTER fallback).
 */
class DeviceInputBackend(private val service: M0cService) : InputBackend {
    override fun dispatch(
        request: ActionRequest,
        sensitive: Boolean,
        policy: InputPolicy,
        canEnqueue: () -> Boolean,
    ): ActionResult {
        val result = try {
            when (val params = request.params) {
                ActionParams.Tap -> {
                    val node = service.resolveNode(request.target)
                    if (node == null) {
                        ActionResult(ActionStatus.NOT_DISPATCHED, "node_missing")
                    } else {
                        service.performTap(
                            node = node,
                            request = request,
                            sensitive = sensitive,
                            canEnqueue = canEnqueue,
                            kind = "tap",
                        )
                    }
                }

                is ActionParams.TapAt -> service.performTapAt(
                    x = params.x,
                    y = params.y,
                    request = request,
                    sensitive = sensitive,
                    canEnqueue = canEnqueue,
                )

                is ActionParams.SetText -> {
                    val node = service.resolveNode(request.target)
                    if (node == null) {
                        ActionResult(ActionStatus.NOT_DISPATCHED, "node_missing")
                    } else if (!service.setText(node, params.text)) {
                        ActionResult(ActionStatus.NOT_DISPATCHED, "set_text_failed")
                    } else {
                        ActionResult(ActionStatus.COMPLETED, "set_text")
                    }
                }

                is ActionParams.EditorAction -> {
                    val node = service.resolveNode(request.target)
                    if (node == null) {
                        ActionResult(ActionStatus.NOT_DISPATCHED, "node_missing")
                    } else {
                        service.performEditorAction(
                            node = node,
                            request = request,
                            sensitive = sensitive,
                            canEnqueue = canEnqueue,
                        )
                    }
                }

                is ActionParams.Scroll -> {
                    val node = service.resolveNode(request.target)
                    if (node != null &&
                        node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    ) {
                        ActionResult(ActionStatus.COMPLETED, "scrolled")
                    } else {
                        ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed")
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(M0cService.TAG, "input-exception ref=${request.target.ref}", t)
            ActionResult(ActionStatus.UNKNOWN, "input_exception")
        }

        Log.i(
            M0cService.TAG,
            "input action=${request.params.kind} ref=${request.target.ref} sensitive=$sensitive " +
                "status=${result.status} reason=${result.reason}",
        )
        if (BuildConfig.DEBUG && sensitive && result.status != ActionStatus.NOT_DISPATCHED) {
            // The oracle's `dispatched` fault means "after the physical send".
            Thread.sleep(300)
            FaultHooks.afterDispatch(request.actionId)
        }
        return result
    }
}
