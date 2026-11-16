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
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.InputBackend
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
    val elements: List<Element>,
)

/**
 * Observation backend over the accessibility service. Only active, non-own
 * application windows are returned; own windows (capsule, ApprovalActivity) and
 * system UI are excluded by construction. After auth, observe polls briefly for
 * the target app to become active again (finish() -> target observable).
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
        val observation = Observation(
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
        )
        Log.i(
            M0cService.TAG,
            "observation gen=$generation active=${active?.pkg} windows=" +
                observation.windows.joinToString(",") { it.pkg } +
                " elements=${observation.elements.size}",
        )
        return observation
    }
}

/** Input backend: gesture tap at element center, ACTION_SET_TEXT, ACTION_IME_ENTER. */
class DeviceInputBackend(private val service: M0cService) : InputBackend {
    override fun dispatch(request: ActionRequest): ActionResult {
        val node = service.resolveNode(request.target.ref)
        if (node == null) {
            Log.i(M0cService.TAG, "input node-missing ref=${request.target.ref}")
            return ActionResult(ActionStatus.NOT_DISPATCHED, "node_missing")
        }
        val ok = try {
            when (val params = request.params) {
                ActionParams.Tap -> {
                    // Let the foreground transition after finish() settle; a
                    // gesture injected into a moving window is silently dropped.
                    Thread.sleep(250)
                    service.tapCenter(node, request.target.ref)
                }
                is ActionParams.SetText -> service.setText(node, params.text)
                is ActionParams.EditorAction -> service.editorAction(node, params.action)
                is ActionParams.Scroll -> node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
        } catch (t: Throwable) {
            Log.e(M0cService.TAG, "input-exception ref=${request.target.ref}", t)
            false
        }
        Log.i(
            M0cService.TAG,
            "input action=${request.params.kind} ref=${request.target.ref} ok=$ok",
        )
        if (!ok) return ActionResult(ActionStatus.UNKNOWN, "input_action_failed")
        if (BuildConfig.DEBUG) {
            // The oracle's `dispatched` fault means "after the click was performed".
            Thread.sleep(300)
            FaultHooks.afterDispatch(request.actionId)
        }
        return ActionResult(
            ActionStatus.COMPLETED,
            reason = "device_action",
            evidence = Evidence(note = "ref=${request.target.ref}"),
        )
    }
}
