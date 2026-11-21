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
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Capability
import dev.pocketagent.contracts.CapabilityStatus
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.observedElement
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationStability
import dev.pocketagent.engine.SemanticClickPolicy
import dev.pocketagent.engine.SemanticIdentity
import dev.pocketagent.engine.TapPrimitive
import java.util.UUID

data class CapturedWindow(
    val pkg: String,
    /** Activity component owning this window when known; null means attributable-unknown. */
    val activity: String? = null,
    val windowId: Int,
    val layer: Int,
    val active: Boolean,
    val focused: Boolean,
    val inboxWindow: Boolean = false,
    val rootLeft: Int,
    val rootTop: Int,
    val rootRight: Int,
    val rootBottom: Int,
    val elements: List<Element>,
    /** S3: the display this window was read from. 0 is the main display (the hands-off path). */
    val displayId: Int = 0,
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
    private val timeoutMillis: Long = 8000L,
) : dev.pocketagent.contracts.DisplayObservationBackend {
    private val incarnation = UUID.randomUUID().toString()

    // The display loop asks "has the screen moved since this view?" by peeking at the backend's stamp before it
    // plans. A backend that cannot answer gives null, and null never equals the view's stamp, so on the owner's
    // own screen every turn was "the screen moved, read again": the model was never asked and the run ended
    // STRANDED 0.4 s after opening Settings (5560, 11-21). The stamp is the one of the last capture.
    override val displayId: Int = dev.pocketagent.contracts.MAIN_DISPLAY_ID

    @Volatile
    private var stamp: dev.pocketagent.contracts.ObservationStamp? = null

    override fun currentStamp(): dev.pocketagent.contracts.ObservationStamp? = stamp

    private fun geometrySignature(captured: List<CapturedWindow>, imeKey: Element?): String {
        val windows = captured.joinToString("|") { window ->
            val elements = window.elements.joinToString(",") { element ->
                "${element.ref}:${element.bounds.left},${element.bounds.top},${element.bounds.right},${element.bounds.bottom}:${element.visible}"
            }
            "${window.pkg}:${window.windowId}:${window.layer}:${window.active}:${window.focused}:" +
                "${window.rootLeft},${window.rootTop},${window.rootRight},${window.rootBottom}:$elements"
        }
        val ime = imeKey?.let {
            "${it.ref}:${it.bounds.left},${it.bounds.top},${it.bounds.right},${it.bounds.bottom}"
        }.orEmpty()
        return "$windows|ime=$ime"
    }

    @Volatile
    private var generation = 0L
    @Volatile
    private var contentVersion: Long = 0L

    override fun observe(taskId: String, epoch: Long): Observation {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        var captured: List<CapturedWindow> = emptyList()
        val stability = ObservationStability()
        var lastContentVersion = service.currentContentVersion()
        /** The last capture line logged, so an unchanged poll does not write a hundred identical lines. */
        var lastCaptureLine: String? = null
        /** The same, for the admission verdict. */
        var lastWaitLine: String? = null
        while (true) {
            val versionBefore = service.currentContentVersion()
            captured = service.captureAppWindows()
            service.pauseBetweenAppAndIme()
            // Which window is "the screen": the shared rule, not `lastOrNull { it.active }`.
            //
            // Choosing by the active flag alone was the bug behind "I cannot read the screen of 设置" on a phone
            // whose accessibility service could read it perfectly well: the main-display path can return windows
            // that the platform does not mark active (the owner's screen holds no focus while a virtual display
            // is being armed, and the flag is not always set for an app that is plainly in front). The rule is
            // the same one the virtual-display backend already used: topmost window with content, the flag only
            // breaking a tie.
            val facts = captured.map {
                dev.pocketagent.engine.WindowFacts(
                    pkg = it.pkg,
                    windowId = it.windowId,
                    layer = it.layer,
                    active = it.active,
                    focused = it.focused,
                    elements = it.elements.size,
                )
            }
            val chosen = dev.pocketagent.engine.ActiveWindowChoice.choose(facts)
            // Logged once per *distinct* capture, not once per poll: the loop asks every 25 ms while it waits for
            // a page to settle, which is right for latency and wrong for a log (a dozen identical lines per
            // second tell the reader nothing and cost the device a write each time).
            val captureLine = "source=${service.lastWindowSource} " +
                "windows=${captured.joinToString { "${it.pkg}/${it.windowId}:${it.elements.size}" + if (it.active) "*" else "" }} " +
                "chosen=${chosen?.pkg}/${chosen?.windowId} note=${service.lastCaptureNote} " +
                "flags=${service.serviceFlags()} connected=${service.sinceConnectedMs()}ms"
            if (captureLine != lastCaptureLine) {
                lastCaptureLine = captureLine
                android.util.Log.i("M0C", "main-capture $captureLine")
            }
            val active = chosen?.let { picked -> captured.firstOrNull { it.windowId == picked.windowId } }
            // IME capture is part of the same coherent bracket as the app tree.
            val imeKey = service.captureImeKeyElement()
            val versionAfter = service.currentContentVersion()
            if (versionBefore == versionAfter) {
                lastContentVersion = versionAfter
                val rootOnScreen = active != null &&
                    active.rootLeft >= 0 && active.rootTop >= 0 &&
                    active.rootRight <= service.displayWidth() &&
                    active.rootBottom <= service.displayHeight()
                val stable = stability.observe(
                    geometrySignature(captured, imeKey), versionAfter, rootOnScreen,
                )
                // Admit the screen by what it *has*, not by whose package it is.
                //
                // The old rule was `active.pkg == targetPkg`, and `targetPkg` is the bundled inbox — a concept
                // from when this app could drive one app. The loop drives any installed app now, so on the
                // owner's own screen that rule rejected every readable screen, dropped its elements, and the
                // planning layer said "I cannot read the screen". The device log that found this showed a
                // capture with 58 elements and an observation with 0.
                val verdict = dev.pocketagent.engine.ObservationAdmission.judge(
                    windowPkg = active?.pkg,
                    targetPkg = targetPkg,
                    hasElements = active?.elements?.isNotEmpty() == true,
                    waitForTarget = waitForTarget,
                )
                val admitted = stable && (
                    verdict == dev.pocketagent.engine.ObservationAdmission.Verdict.ADMITTED ||
                        verdict == dev.pocketagent.engine.ObservationAdmission.Verdict.ADMITTED_OTHER_APP
                    )
                // Only when the shape of the verdict changes: the loop asks every 25 ms while it waits for a page
                // to settle, and a dozen identical lines a second is noise that costs the device a write each.
                val waitLine = "rootOnScreen=$rootOnScreen verdict=$verdict stable=$stable admitted=$admitted " +
                    "bounds=${active?.let { "${it.rootLeft},${it.rootTop},${it.rootRight},${it.rootBottom}" }} " +
                    "screen=${service.displayWidth()}x${service.displayHeight()} pkg=${active?.pkg} want=$targetPkg"
                if (waitLine != lastWaitLine) {
                    lastWaitLine = waitLine
                    android.util.Log.i("M0C", "main-wait $waitLine")
                }
                if (admitted && active != null) {
                    if (active.pkg == targetPkg) service.noteTargetObservable()
                    return observation(taskId, epoch, captured, active, imeKey, lastContentVersion)
                }
                // Nothing worth reading yet. Before the deadline the caller waits for a page to draw; after it,
                // the read is reported as empty so the loop can say so instead of hanging.
                if (stable && SystemClock.uptimeMillis() >= deadline) {
                    return observation(taskId, epoch, captured, null, imeKey, lastContentVersion)
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                return observation(taskId, epoch, captured, null, null, -1L)
            }
            Thread.sleep(25)
        }
    }

    override fun latestGeneration(): Long? = generation

    override fun latestContentVersion(): Long? = service.currentContentVersion()

    private fun observation(
        taskId: String,
        epoch: Long,
        captured: List<CapturedWindow>,
        active: CapturedWindow?,
        imeKey: Element?,
        snapshotContentVersion: Long,
    ): Observation {
        generation++
        contentVersion = snapshotContentVersion
        service.recorder.record(
            "snapshot",
            mapOf(
                "generation" to generation,
                "contentVersion" to snapshotContentVersion,
                "nanos" to android.os.SystemClock.elapsedRealtimeNanos(),
                "active" to (active?.pkg ?: ""),
                "activeFocused" to (active?.focused ?: false),

                "stabilityMs" to service.observationStabilityMillis(),
                "elements" to active?.elements.orEmpty().map { element ->
                    mapOf(
                        "ref" to element.ref,
                        "label" to element.label,
                        "bounds" to listOf(element.bounds.left, element.bounds.top, element.bounds.right, element.bounds.bottom),
                        "visible" to element.visible,
                    )
                },
            ),
        )
        // App-blocklist: a bank, wallet or password manager is never read. The rule itself lives on the
        // observation (see withoutBlockedApp, which filters per element), so this backend only supplies what it read.
        return Observation(
            taskId = taskId,
            epoch = epoch,
            capturedAt = System.currentTimeMillis(),
            generation = generation,
            contentVersion = snapshotContentVersion,
            incarnation = incarnation,
            windows = captured.map {
                Window(it.pkg, WindowType.APPLICATION, ownedByUs = false, activity = it.activity, windowId = it.windowId)
            },
            elements = active?.elements.orEmpty(),
            imeKey = imeKey,
            capabilities = listOf(
                Capability("accessibility", CapabilityStatus.AVAILABLE),
                Capability("gestures", CapabilityStatus.AVAILABLE),
            ),
        ).withoutBlockedApp().also {
            stamp = it.stamp()
            Log.i(
                M0cService.TAG,
                "observation inc=${incarnation.take(8)} gen=$generation active=${active?.pkg} blocked=${it.blockedApp} " +
                    "windows=${it.windows.joinToString(",") { w -> w.pkg }} elements=${it.elements.size}",
            )
        }
    }
}

private sealed class AndroidPreparation : InputPreparation

private data class SemanticPreparation(
    val request: ActionRequest,
    val sensitive: Boolean,
    val role: ElementRole,
    val label: String?,
    val preparedBounds: Bounds,
    val accepted: Element? = null,
) : AndroidPreparation() {
    override val description: String = "semantic:${request.actionId}"
}

/**
 * The system back key. It resolves nothing, so there is no target to go stale and nothing to rebind: the whole
 * action is "press back once", which is why it is the one gesture that can be prepared without an element.
 */
/**
 * A system intent, ready to send.
 *
 * Nothing is resolved and nothing can be relabelled under us — there is no element. That is why [rebind] passes it
 * straight through: the thing this action names is an alarm or a page, and the phone either accepts the intent or
 * says it has nobody to hand it to.
 */
private data class IntentPreparation(
    val request: ActionRequest,
    val intent: dev.pocketagent.sysintent.SystemIntent,
) : AndroidPreparation() {
    override val description: String = "intent:${request.actionId}"
}

/**
 * The system back key. It resolves nothing, so there is no target to go stale and nothing to rebind: the whole
 * action is "press back once", which is why it is the one gesture that can be prepared without an element.
 */
private data class BackPreparation(
    val request: ActionRequest,
) : AndroidPreparation() {
    override val description: String = "back:${request.actionId}"
}

private data class GesturePreparation(
    val request: ActionRequest,
    val sensitive: Boolean,
    val x: Float,
    val y: Float,
    val kind: String,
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
                ActionParams.Tap -> when (SemanticClickPolicy.primitiveFor(sensitive, params)) {
                    TapPrimitive.SEMANTIC_CLICK -> prepareSemantic(request)
                    TapPrimitive.COORDINATE_TAP -> prepareTap(request, sensitive, cancelled)
                    TapPrimitive.NONE -> failed("tap_primitive_unavailable")
                }
                is ActionParams.TapAt -> when (SemanticClickPolicy.primitiveFor(sensitive, params)) {
                    TapPrimitive.SEMANTIC_CLICK -> failed("sensitive_point_has_no_node")
                    TapPrimitive.COORDINATE_TAP -> prepareTapAt(request, sensitive, params.x, params.y, cancelled)
                    TapPrimitive.NONE -> failed("sensitive_point_requires_semantic_target")
                }
                is ActionParams.SetText -> {
                    val node = service.resolveNode(request.target)
                        ?: return failed("node_missing")
                    InputPreparationResult.Ready(TextPreparation(request, node, params.text))
                }

                // A long press is the same coordinate path as a tap (same hit test, same occlusion refusal, same
                // display), with one rule added: it is refused entirely for a sensitive target. A held touch is a
                // second primitive the semantic-click policy has not blessed, so a sensitive act must not get it.
                ActionParams.LongPress -> when {
                    sensitive -> failed("sensitive_long_press_refused")
                    else -> prepareLongPress(request, cancelled)
                }
                is ActionParams.EditorAction -> prepareEditor(request, sensitive, cancelled)
                // Back names no element: nothing to resolve, nothing that can be relabelled under us.
                ActionParams.Back -> InputPreparationResult.Ready(BackPreparation(request))
                // A system intent names no element either, for the same reason and with the same consequence.
                is ActionParams.System -> InputPreparationResult.Ready(IntentPreparation(request, params.intent))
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
    ): InputPreparationResult {
        return when (val prep = preparation as AndroidPreparation) {
            is TextPreparation -> {
                val target = findObserved(prep.request, finalObservation)
                if (target == null) failed("target_missing_at_rebind") else InputPreparationResult.Ready(prep)
            }

            is ScrollPreparation -> {
                val target = findObserved(prep.request, finalObservation)
                if (target == null) failed("target_missing_at_rebind") else InputPreparationResult.Ready(prep)
            }

            is BackPreparation -> InputPreparationResult.Ready(prep)
            // No element to re-check: the action names an alarm, a timer or a page.
            is IntentPreparation -> InputPreparationResult.Ready(prep)

            is SemanticPreparation -> {
                val target = findObserved(prep.request, finalObservation)
                    ?: return failed("semantic_target_missing_at_rebind")
                if (!target.visible || !target.actionable ||
                    target.role != prep.role || target.label != prep.label
                ) {
                    return failed("semantic_target_identity_changed")
                }
                // A same-label actionable node with no stable view id appeared
                // since prepare: that is a new control (the moved-control decoy),
                // not a transient accessibility frame of the validated one.
                val duplicateAtOldLocation = finalObservation.elements.any { other ->
                    other !== target && other.visible && other.actionable &&
                        other.pkg == target.pkg &&
                        other.ref.startsWith("path:") &&
                        other.label == prep.label
                }
                service.recorder.record(
                    "semantic-rebind",
                    mapOf(
                        "actionId" to prep.request.actionId,
                        "prepared" to prep.preparedBounds.toString(),
                        "target" to target.bounds.toString(),
                        "duplicate" to duplicateAtOldLocation,
                    ),
                )
                if (duplicateAtOldLocation) {
                    return failed("semantic_target_duplicated_after_move")
                }
                InputPreparationResult.Ready(prep.copy(accepted = target))
            }

            is GesturePreparation -> {
                if (prep.kind == "ime-key") {
                    val input = findObserved(prep.request, finalObservation)
                    if (input == null || input.role != dev.pocketagent.contracts.ElementRole.EDIT_TEXT) {
                        return failed("ime_editor_missing_at_rebind")
                    }
                    val key = finalObservation.imeKey ?: return failed("ime_key_missing_at_rebind")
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

    /**
     * The element a SetText reads back, matched **on the target's display**.
     *
     * This used to match package+ref only, so a ref that also existed on another display could be read back from
     * there: the engine would report the *other* screen's text as this action's effect. The rule now lives on the
     * contract (`observedElement`), shared with the observation-side lookups and held by tests.
     */
    private fun findObserved(
        request: ActionRequest,
        observation: dev.pocketagent.contracts.Observation,
    ): dev.pocketagent.contracts.Element? = observation.observedElement(request.target)

    private fun prepareSemantic(request: ActionRequest): InputPreparationResult {
        val node = service.resolveNode(request.target) ?: return failed("semantic_target_missing")
        if (!node.isEnabled) return failed("semantic_target_disabled")
        val role = service.roleOfNode(node)
        val label = service.labelOfNode(node)
        if (label.isNullOrBlank()) return failed("semantic_target_unlabeled")
        val bounds = service.boundsOf(node)
        return InputPreparationResult.Ready(
            SemanticPreparation(
                request = request,
                sensitive = true,
                role = role,
                label = label,
                preparedBounds = Bounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
            ),
        )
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
                    ),
                )
            }
            Thread.sleep(100)
            node = service.resolveNode(request.target) ?: node
        }
        return failed("bounds_unavailable")
    }

    /**
     * Centre of the target, held.
     *
     * `kind` is what the commit turns into a hold: [enqueueGesture] passes it to the service, and the gesture's
     * own duration is chosen from it — one place, so the kind cannot say "tap" while the finger holds.
     */
    private fun prepareLongPress(
        request: ActionRequest,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        if (!service.settleBeforeCommit(cancelled)) return failed("cancelled_before_commit")
        val node = service.resolveNode(request.target) ?: return failed("node_missing")
        val bounds = service.boundsOf(node)
        if (!service.isOnScreen(bounds)) return failed("long_press_target_offscreen")
        return InputPreparationResult.Ready(
            GesturePreparation(request, sensitive = false, x = bounds.exactCenterX(), y = bounds.exactCenterY(), kind = "long_press"),
        )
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
            GesturePreparation(request, sensitive, x.toFloat(), y.toFloat(), "tap_xy"),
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
        val deadline = SystemClock.uptimeMillis() + 6000L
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
        val androidPreparation = preparation as AndroidPreparation
        val actionId = when (androidPreparation) {
            is SemanticPreparation -> androidPreparation.request.actionId
            is GesturePreparation -> androidPreparation.request.actionId
            is TextPreparation -> androidPreparation.request.actionId
            is ScrollPreparation -> androidPreparation.request.actionId
            is BackPreparation -> androidPreparation.request.actionId
            is IntentPreparation -> androidPreparation.request.actionId
        }
        service.recorder.record(
            "admission-entry",
            mapOf("actionId" to actionId, "nanos" to android.os.SystemClock.elapsedRealtimeNanos()),
        )
        FaultHooks.afterAdmission(actionId)
        return when (val prep = androidPreparation) {
            is BackPreparation -> {
                val pressed = service.pressBack(prep.request.target.displayId)
                service.recorder.record(
                    "back",
                    mapOf("actionId" to prep.request.actionId, "pressed" to pressed),
                )
                ImmediateCommit(
                    if (pressed) {
                        ActionResult(ActionStatus.COMPLETED, "back")
                    } else {
                        // Not pressed is not "maybe pressed": the platform refused outright, nothing happened.
                        ActionResult(ActionStatus.NOT_DISPATCHED, "back_unavailable")
                    },
                )
            }
            is IntentPreparation -> commitIntent(prep)
            is SemanticPreparation -> commitSemantic(prep)
            is GesturePreparation -> enqueueGesture(prep)
            is TextPreparation -> {
                val apiEntry = android.os.SystemClock.elapsedRealtimeNanos()
                // The action's `true` is not proof: WebView editors accept it and keep their old
                // content. Read the field back, retry once through the IME, then believe the field.
                val write = service.setTextVerified(prep.request.target, prep.node, prep.text)
                service.recorder.record(
                    "api-entry",
                    mapOf(
                        "actionId" to prep.request.actionId,
                        "kind" to "set_text",
                        "nanos" to apiEntry,
                        "ackNanos" to android.os.SystemClock.elapsedRealtimeNanos(),
                        "accepted" to write.acceptedByAction,
                        "landed" to write.landed,
                        // Length only: the text itself is the owner's, not the journal's.
                        "readLength" to write.readLength,
                    ),
                )
                if (write.landed) {
                    service.recordPhysicalEvent(prep.request, "set_text", sensitive = false)
                    ImmediateCommit(ActionResult(ActionStatus.COMPLETED, "set_text"))
                } else {
                    // Something was typed (the action was accepted), but not what was asked for.
                    // Dispatch status stays NOT_DISPATCHED so the engine never presses send on it.
                    ImmediateCommit(
                        ActionResult(
                            status = ActionStatus.NOT_DISPATCHED,
                            reason = "text_not_landed",
                            evidence = dev.pocketagent.contracts.Evidence(
                                note = "landed=false len=${write.readLength}",
                            ),
                        ),
                    )
                }
            }

            is ScrollPreparation -> {
                val apiEntry = android.os.SystemClock.elapsedRealtimeNanos()
                val ok = prep.node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                service.recorder.record(
                    "api-entry",
                    mapOf(
                        "actionId" to prep.request.actionId,
                        "kind" to "scroll",
                        "nanos" to apiEntry,
                        "ackNanos" to android.os.SystemClock.elapsedRealtimeNanos(),
                    ),
                )
                if (ok) service.recordPhysicalEvent(prep.request, "scroll", sensitive = false)
                ImmediateCommit(
                    if (ok) ActionResult(ActionStatus.COMPLETED, "scrolled")
                    else ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed"),
                )
            }
        }
    }

    private fun commitSemantic(prep: SemanticPreparation): InputCommit {
        val accepted = prep.accepted
            ?: return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "semantic_target_missing"))
        val node = service.resolveNode(prep.request.target)
            ?: return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "semantic_target_missing"))
        val bounds = service.boundsOf(node)
        val actualRef = node.viewIdResourceName ?: "path:${node.windowId}:"
        val expected = SemanticIdentity(
            accepted.pkg, accepted.windowId, accepted.ref, prep.role, prep.label,
            enabled = true, clickable = true, onScreen = true,
        )
        val actual = SemanticIdentity(
            node.packageName?.toString().orEmpty(), node.windowId, actualRef,
            service.roleOfNode(node), service.labelOfNode(node),
            enabled = node.isEnabled, clickable = node.isClickable,
            onScreen = service.isOnScreen(bounds),
        )
        if (!SemanticClickPolicy.matches(expected, actual)) {
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "semantic_target_mismatch"))
        }
        service.recorder.record(
            "semantic-click",
            mapOf(
                "actionId" to prep.request.actionId,
                "ref" to prep.request.target.ref,
                "windowId" to prep.request.target.windowId,
                "role" to prep.role.name,
                "label" to prep.label,
            ),
        )
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            return ImmediateCommit(ActionResult(SemanticClickPolicy.resultFor(false), "accessibility_click_rejected"))
        }
        service.recordPhysicalEvent(prep.request, "accessibility_click", sensitive = true)
        if (BuildConfig.DEBUG && prep.sensitive) {
            if (FaultHooks.killsAfterDispatch()) {
                service.awaitInputCleared("${prep.request.target.pkg}:id/input", 2_000L)
            }
            Thread.sleep(300)
            FaultHooks.afterDispatch(prep.request.actionId)
        }
        return ImmediateCommit(ActionResult(SemanticClickPolicy.resultFor(true), "accessibility_click"))
    }

    private fun enqueueGesture(prep: GesturePreparation): InputCommit {
        val apiEntry = android.os.SystemClock.elapsedRealtimeNanos()
        // The last question before the finger moves: what is drawn at this pixel *now*? A tap is
        // delivered by coordinate, so our own approval sheet, a system dialog or another app's
        // window can have arrived since the screen was observed, and the tap would land on it.
        hitTestRefusal(prep)?.let { return ImmediateCommit(it) }
        // The kind decides how long the finger stays down: a "long_press" gesture that used the tap duration would
        // report a hold it never made.
        val holdMs = if (prep.kind == "long_press") M0cService.LONG_PRESS_MS else M0cService.TAP_MS
        val gestureId = service.dispatchGestureAt(prep.x, prep.y, prep.request.target.displayId, holdMs)
        val sent = gestureId >= 0L
        if (sent) {
            service.recordPhysicalEvent(prep.request, prep.kind, prep.sensitive)
            return object : InputCommit {
                override fun awaitResult(): ActionResult {
                    val completed = service.awaitGesture(prep.kind, gestureId)
                    service.recorder.record(
                        "api-entry",
                        mapOf(
                            "actionId" to prep.request.actionId,
                            "kind" to prep.kind,
                            "nanos" to apiEntry,
                            "ackNanos" to android.os.SystemClock.elapsedRealtimeNanos(),
                        ),
                    )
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
        return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "gesture_not_enqueued"))
    }

    /**
     * Refuses a coordinate tap whose point is covered by anything but the target's window.
     *
     * Only taps are hit-tested: a semantic click resolves a node and the platform decides, and a
     * text set writes into a node, so neither can miss by geometry.
     */
    private fun hitTestRefusal(prep: GesturePreparation): ActionResult? {
        // The IME key is found and pressed through the IME's own window; its stored windowId is the
        // editor's, so the tap legitimately lands in a window that is not the target's. It is not a
        // coordinate guess about screen content and is excluded.
        if (prep.kind == "ime-key") return null
        // `windowId = 0` means "not filled in" (see `resolveNode`), so it is answered from the
        // element's own node. A named id is still compared strictly.
        val resolved = if (prep.request.target.windowId > 0) {
            null
        } else {
            runCatching { service.resolveNode(prep.request.target)?.windowId }.getOrNull()
                ?.takeIf { it > 0 }
        }
        // FIX3: hit-test against the display the action belongs to. The owner's screen is a different screen.
        val actionDisplay = prep.request.target.displayId
        val windows = runCatching { service.captureOcclusionWindowsOn(actionDisplay) }.getOrNull()
            ?: return ActionResult(ActionStatus.NOT_DISPATCHED, dev.pocketagent.engine.HitTest.OFF_SCREEN)
        val verdict = dev.pocketagent.engine.HitTest.test(
            x = prep.x.toInt(),
            y = prep.y.toInt(),
            targetWindowId = prep.request.target.windowId,
            windows = windows,
            resolvedTargetWindowId = resolved,
        )
        return when (verdict) {
            is dev.pocketagent.engine.HitTestResult.Clear -> null
            is dev.pocketagent.engine.HitTestResult.Occluded -> {
                service.recorder.record(
                    "occluded",
                    mapOf(
                        "actionId" to prep.request.actionId,
                        "kind" to prep.kind,
                        "windowType" to verdict.windowType.name,
                        "pkg" to verdict.pkg,
                        "layer" to verdict.layer.toString(),
                        "occluderWindowId" to verdict.windowId.toString(),
                        // 0 means the request carried no id and the node could not supply one.
                        "resolvedTargetWindowId" to (resolved ?: 0).toString(),
                    ),
                )
                // Window type and package only: no title, no text, nothing from inside it.
                Log.w(
                    M0cService.TAG,
                    "tap refused: ${verdict.reason} by ${verdict.windowType}/${verdict.pkg} " +
                        "layer=${verdict.layer} ref=${prep.request.target.ref}",
                )
                ActionResult(
                    status = ActionStatus.NOT_DISPATCHED,
                    reason = verdict.reason,
                    // The journal gets the window's kind and package, never its title or text.
                    evidence = dev.pocketagent.contracts.Evidence(
                        note = "${verdict.windowType.name}/${verdict.pkg}",
                    ),
                )
            }
            is dev.pocketagent.engine.HitTestResult.OffScreen ->
                ActionResult(ActionStatus.NOT_DISPATCHED, verdict.reason)
        }
    }

    /**
     * Sends a system intent.
     *
     * Three outcomes, and they are genuinely different for the owner: nobody accepts the intent (`NOT_SUPPORTED`,
     * so the loop should do it on the screen), the launch itself failed (`LAUNCH_FAILED`), or it was handed over
     * (`COMPLETED` — which for a silent alarm means the clock app took it, and for the calendar editor means a
     * composer is open for the owner to confirm).
     *
     * Every intent is started with `FLAG_ACTIVITY_NEW_TASK`: this runs from a service context, and without the flag
     * the platform throws rather than opening anything.
     */
    private fun commitIntent(prep: IntentPreparation): InputCommit {
        val built = runCatching { buildIntent(prep.intent) }
            .getOrElse { return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "intent_build_failed")) }
        if (built == null) {
            service.recorder.record("intent", mapOf("actionId" to prep.request.actionId, "result" to "unsupported"))
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "not_supported"))
        }
        // The display is stated, not left to the platform's default. It matters for the calendar: its editor belongs
        // to the owner, and an editor that opened on the task's display would vanish with it when the task ends —
        // the owner would never see it, save nothing, and the event they approved would never exist.
        val displayId = dev.pocketagent.sysintent.SystemIntents.targetDisplay(
            prep.intent,
            prep.request.target.displayId,
        )
        // A launch onto the virtual display CANNOT go through this process: `setLaunchDisplayId` throws
        // SecurityException for an app uid, and `am start` from here is refused for the same reason (the device layer
        // documents both — see M0cService's launch note). It must go through the lease's shell, like every other
        // virtual-display launch.
        if (displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID) {
            return commitIntentOnDisplay(prep, displayId)
        }
        // The owner's screen: this process may start there, and the calendar's editor is the case that does.
        val resolved = runCatching {
            service.packageManager.resolveActivity(built, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        if (resolved == null) {
            // Nobody accepts this intent on this phone. Distinct from a failed launch: the loop should do it on the
            // screen instead of trying again.
            service.recorder.record(
                "intent",
                mapOf("actionId" to prep.request.actionId, "action" to built.action.orEmpty(), "result" to "not_supported"),
            )
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "not_supported"))
        }
        val options = android.app.ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
        val started = runCatching { service.startActivity(built, options.toBundle()) }
        val ok = started.isSuccess
        service.recorder.record(
            "intent",
            mapOf(
                "actionId" to prep.request.actionId,
                "action" to built.action.orEmpty(),
                "display" to displayId,
                "ok" to ok,
                // The failure's class only: its message can carry the intent's extras, which are the owner's data.
                "cause" to started.exceptionOrNull()?.javaClass?.simpleName,
            ),
        )
        return ImmediateCommit(
            if (ok) ActionResult(ActionStatus.COMPLETED, "intent")
            else ActionResult(ActionStatus.NOT_DISPATCHED, "launch_failed"),
        )
    }

    /**
     * Sends an intent onto the task's virtual display, through the lease's shell.
     *
     * The only channel that can: an app uid may not start an activity on another display, and `am start` run from
     * this process is refused for the same reason. Fail-closed — no shell means no launch, never a fallback to the
     * owner's screen, because a fallback there would put a screen they did not ask for in front of them.
     *
     * Only numeric and boolean extras travel: see [dev.pocketagent.sysintent.IntentCommand] for why a model-supplied
     * label is dropped rather than quoted.
     */
    private fun commitIntentOnDisplay(prep: IntentPreparation, displayId: Int): InputCommit {
        val built = dev.pocketagent.sysintent.IntentCommand.forDisplay(
            prep.intent,
            displayId,
            ownPackage = service.packageName,
        )
        if (built == null) {
            // No shell-sendable form (the calendar is the case): it belongs on the owner's display, so reaching here
            // with a virtual display is a routing error rather than a phone that cannot do it.
            service.recorder.record("intent", mapOf("actionId" to prep.request.actionId, "result" to "no_shell_form"))
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "launch_failed"))
        }
        val transport = runCatching { service.shell() }.getOrNull()
        if (transport == null) {
            service.recorder.record(
                "intent",
                mapOf("actionId" to prep.request.actionId, "display" to displayId, "result" to "no_transport"),
            )
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "launch_failed"))
        }
        val output = runCatching { transport.exec(built.command, timeoutMs = 20_000) }.getOrElse { error ->
            service.recorder.record(
                "intent",
                mapOf(
                    "actionId" to prep.request.actionId,
                    "display" to displayId,
                    "result" to "shell_failed",
                    "cause" to error.javaClass.simpleName,
                ),
            )
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "launch_failed"))
        }
        val unsupported = dev.pocketagent.sysintent.IntentCommand.isUnresolved(output)
        val failed = !unsupported && dev.pocketagent.sysintent.IntentCommand.isFailure(output)
        service.recorder.record(
            "intent",
            mapOf(
                "actionId" to prep.request.actionId,
                "display" to displayId,
                "ok" to (!unsupported && !failed),
                "result" to when {
                    unsupported -> "not_supported"
                    failed -> "launch_failed"
                    else -> "intent"
                },
                // Which text extras the shell command had to leave out, so a missing alarm label is explained rather
                // than mysterious.
                "droppedText" to built.droppedText.joinToString(","),
            ),
        )
        return ImmediateCommit(
            when {
                unsupported -> ActionResult(ActionStatus.NOT_DISPATCHED, "not_supported")
                failed -> ActionResult(ActionStatus.NOT_DISPATCHED, "launch_failed")
                else -> ActionResult(ActionStatus.COMPLETED, "intent")
            },
        )
    }

    /** Builds the platform intent, or null when this action has no intent (which would be a programming error). */
    private fun buildIntent(intent: dev.pocketagent.sysintent.SystemIntent): android.content.Intent? {
        val base = android.content.Intent().addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return when (intent) {
            is dev.pocketagent.sysintent.SystemIntent.SetAlarm -> base.apply {
                action = android.provider.AlarmClock.ACTION_SET_ALARM
                putExtra(android.provider.AlarmClock.EXTRA_HOUR, intent.hour)
                putExtra(android.provider.AlarmClock.EXTRA_MINUTES, intent.minute)
                putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, intent.skipUi)
                putExtra(android.provider.AlarmClock.EXTRA_VIBRATE, intent.vibrate)
                intent.label?.let { putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, it) }
                if (intent.days.isNotEmpty()) {
                    putExtra(android.provider.AlarmClock.EXTRA_DAYS, ArrayList(intent.days))
                }
            }
            is dev.pocketagent.sysintent.SystemIntent.SetTimer -> base.apply {
                action = android.provider.AlarmClock.ACTION_SET_TIMER
                putExtra(android.provider.AlarmClock.EXTRA_LENGTH, intent.seconds)
                putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, intent.skipUi)
                intent.label?.let { putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, it) }
            }
            is dev.pocketagent.sysintent.SystemIntent.AddEvent -> base.apply {
                // The insert form opens the calendar's own composer, which is the confirmation this action relies on.
                action = android.content.Intent.ACTION_INSERT
                type = "vnd.android.cursor.dir/event"
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, intent.beginMs)
                intent.endMs?.let { putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, it) }
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, intent.allDay)
                putExtra(android.provider.CalendarContract.Events.TITLE, intent.title)
                intent.location?.let { putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, it) }
                intent.description?.let { putExtra(android.provider.CalendarContract.Events.DESCRIPTION, it) }
            }
            is dev.pocketagent.sysintent.SystemIntent.OpenSettings -> base.apply {
                when (intent.page) {
                    dev.pocketagent.sysintent.SettingsPage.WIFI ->
                        action = android.provider.Settings.ACTION_WIFI_SETTINGS
                    dev.pocketagent.sysintent.SettingsPage.BLUETOOTH ->
                        action = android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                    dev.pocketagent.sysintent.SettingsPage.LOCATION ->
                        action = android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
                    dev.pocketagent.sysintent.SettingsPage.NOTIFICATIONS ->
                        action = "android.settings.NOTIFICATION_SETTINGS"
                    dev.pocketagent.sysintent.SettingsPage.BATTERY ->
                        action = android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                    dev.pocketagent.sysintent.SettingsPage.DISPLAY ->
                        action = android.provider.Settings.ACTION_DISPLAY_SETTINGS
                    dev.pocketagent.sysintent.SettingsPage.SOUND ->
                        action = android.provider.Settings.ACTION_SOUND_SETTINGS
                    // The one page that needs a data URI: the settings app reads the package from it, and without
                    // one it opens its own list instead of our page.
                    dev.pocketagent.sysintent.SettingsPage.APP_DETAILS -> {
                        action = android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                        data = android.net.Uri.fromParts("package", service.packageName, null)
                    }
                }
            }
        }
    }

    private class ImmediateCommit(private val result: ActionResult) : InputCommit {
        override fun awaitResult(): ActionResult = result
    }

    private fun failed(reason: String): InputPreparationResult =
        InputPreparationResult.Failed(ActionResult(ActionStatus.NOT_DISPATCHED, reason))
}
