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
import dev.pocketagent.sysintent.wire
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
    /** True when the platform withheld `window.root` (`accessibilityDataSensitive`) and only bounds + pkg exist. */
    val rootless: Boolean = false,
)

/**
 * Observation backend: active non-own application windows only. Generations are
 * scoped by an incarnation id so a restart is not compared against a previous
 * process' counter.
 */
class DeviceObservationBackend(
    private val initialService: M0cService,
    private val targetPkg: String,
    private val waitForTarget: Boolean = true,
    private val timeoutMillis: Long = 8000L,
) : dev.pocketagent.contracts.DisplayObservationBackend {
    /** Survives AccessibilityService reconnects (e.g. OEM restart or uiautomator dump) without pinning dead service state. */
    private val service: M0cService
        get() = M0cService.instance ?: initialService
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
        val startedAt = SystemClock.uptimeMillis()
        val deadline = startedAt + timeoutMillis
        var firstRootlessAt: Long = -1L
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
                // tt 11-30: "stable" needs three identical reads in a row, which a page that never stops moving (JD's
                // home feed, a blinking caret in a search field) never gives — every read then waited the full 8 s.
                // Past STABLE_CAP_MS the current read is good enough, as in Mika (1.5 s) and Poki (0.5 s).
                // Not mid-slide: the cap only stands in for "three identical reads", never for "root on screen".
                val settled = stable || (rootOnScreen && SystemClock.uptimeMillis() - startedAt >= STABLE_CAP_MS)
                val admitted = settled && (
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
                if (captured.isEmpty() && service.lastCaptureRootless) {
                    val nowUptime = SystemClock.uptimeMillis()
                    if (firstRootlessAt < 0L) firstRootlessAt = nowUptime
                    if (nowUptime - firstRootlessAt >= 350L || nowUptime >= deadline) {
                        val rootless = service.captureRootlessAppWindowsOn(
                            dev.pocketagent.contracts.MAIN_DISPLAY_ID,
                            targetPkg.takeIf { it.isNotBlank() },
                        )
                        if (rootless.isNotEmpty()) {
                            generation++
                            contentVersion = lastContentVersion
                            val imeWindows = service.captureInputMethodWindowsOn(dev.pocketagent.contracts.MAIN_DISPLAY_ID)
                            val built = RootlessObservation.build(
                                taskId = taskId,
                                epoch = epoch,
                                capturedAt = System.currentTimeMillis(),
                                generation = generation,
                                contentVersion = lastContentVersion,
                                incarnation = incarnation,
                                displayId = dev.pocketagent.contracts.MAIN_DISPLAY_ID,
                                rootlessApps = rootless,
                                imeWindows = imeWindows,
                                capabilities = listOf(
                                    Capability("accessibility", CapabilityStatus.AVAILABLE),
                                    Capability("gestures", CapabilityStatus.AVAILABLE),
                                ),
                            )
                            if (built != null) {
                                stamp = built.stamp()
                                Log.i(
                                    M0cService.TAG,
                                    "main-observe rootless_with_bounds windows=${built.windows.joinToString { it.pkg }}; allowing ocr",
                                )
                                return built
                            }
                        }
                    }
                } else {
                    firstRootlessAt = -1L
                }
                // When Miodo itself is stably in front on the main display (e.g. Back exited the target app's root
                // activity onto Miodo), waiting 8 s cannot produce a non-own window; return after STABLE_CAP_MS.
                if (captured.isEmpty() && stable &&
                    SystemClock.uptimeMillis() - startedAt >= STABLE_CAP_MS &&
                    runCatching { service.ownerScreenTop()?.substringBefore('/') }.getOrNull() == service.packageName
                ) {
                    return observation(taskId, epoch, captured, null, imeKey, lastContentVersion)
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
        // B1: what covers the page (the same app's tooltip or popup above it) is read with the page.
        val elements = active?.elements.orEmpty() +
            dev.pocketagent.engine.ActiveWindowChoice.sameAppAbove(captured, active) { it.pkg }.flatMap { it.elements }
        service.recorder.record(
            "snapshot",
            mapOf(
                "generation" to generation,
                "contentVersion" to snapshotContentVersion,
                "nanos" to android.os.SystemClock.elapsedRealtimeNanos(),
                "active" to (active?.pkg ?: ""),
                "activeFocused" to (active?.focused ?: false),

                "stabilityMs" to service.observationStabilityMillis(),
                "elements" to elements.map { element ->
                    mapOf(
                        "ref" to element.ref,
                        "label" to element.label,
                        "bounds" to listOf(element.bounds.left, element.bounds.top, element.bounds.right, element.bounds.bottom),
                        "visible" to element.visible,
                    )
                },
            ),
        )
        val imeWindows = service.captureInputMethodWindowsOn(dev.pocketagent.contracts.MAIN_DISPLAY_ID)
        // App-blocklist: a bank, wallet or password manager is never read. The rule itself lives on the
        // observation (see withoutBlockedApp, which filters per element), so this backend only supplies what it read.
        return Observation(
            taskId = taskId,
            epoch = epoch,
            capturedAt = System.currentTimeMillis(),
            generation = generation,
            contentVersion = snapshotContentVersion,
            incarnation = incarnation,
            windows = dev.pocketagent.engine.ActiveWindowChoice.chosenInFront(captured, active) { it.pkg }.map {
                Window(
                    pkg = it.pkg,
                    type = WindowType.APPLICATION,
                    ownedByUs = false,
                    activity = it.activity,
                    windowId = it.windowId,
                    bounds = Bounds.orNull(it.rootLeft, it.rootTop, it.rootRight, it.rootBottom),
                )
            } + imeWindows,
            elements = elements,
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

/**
 * One key press, prepared with the display it belongs to.
 *
 * [displayId] is frozen at prepare time from the request's target, because the commit happens inside the gate's lock
 * and must not read anything: the key goes to the display the action was planned against, even if the front window
 * has moved since.
 */
private const val IME_ACTION_KEY_WAIT_MS = 600L

private data class KeyPreparation(
    val request: ActionRequest,
    val keyCode: Int,
    val displayId: Int,
    val sensitive: Boolean = false,
) : AndroidPreparation() {
    override val description: String = "key:${request.actionId}"
}

/**
 * A swipe, prepared as the two points it will travel between.
 *
 * Its own class rather than a [GesturePreparation] with a second point bolted on: the hit test that refuses a tap on
 * an occluded window only makes sense for a point, and a swipe that started clear and ended on an overlay is a
 * different question — the start point is what the finger touches, and that is what gets tested.
 */
private data class SwipePreparation(
    val request: ActionRequest,
    val fromX: Float,
    val fromY: Float,
    val toX: Float,
    val toY: Float,
    val durationMs: Long,
) : AndroidPreparation() {
    override val description: String = "swipe:${request.actionId}"
}

private data class TextPreparation(
    val request: ActionRequest,
    val node: AccessibilityNodeInfo,
    val text: String,
) : AndroidPreparation() {
    override val description: String = "text:${request.actionId}"
}

/** A write into an OCR-only editor: tap the point, then paste the clipboard. No accessibility node exists. */
private data class OcrTextPreparation(
    val request: ActionRequest,
    val x: Int,
    val y: Int,
    val text: String,
) : AndroidPreparation() {
    override val description: String = "text_at:${request.actionId}"
}

private data class ScrollPreparation(
    val request: ActionRequest,
    val node: AccessibilityNodeInfo,
    /**
     * Which node was actually prepared, and how it was reached (TOOLS-1124 c11).
     *
     * The model may have named a bar that cannot scroll; this says whether the commit will move the named node, its
     * ancestor, or the window's largest scrollable container. The journal gets it, so "why did the page move when I
     * tapped the search bar" is answerable afterwards.
     */
    val chosen: ScrollTarget.Choice = ScrollTarget.Choice.Scroll("", ScrollTarget.Choice.How.NAMED, 0),
) : AndroidPreparation() {
    override val description: String = "scroll:${request.actionId}:${chosen}"
}

/**
 * Two-phase input:
 * - [prepare] resolves nodes, waits for layout/IME and computes coordinates. It
 *   performs no focus, click, gesture or IME action.
 * - [commit] is invoked by the gate inside its serialized commit lock and does
 *   exactly one physical injection.
 */
/** The clipboard entry's own label, as the paste UI shows it. Neutral on purpose: it must not describe the text. */
private const val CLIP_LABEL = "pocket-agent"

/** Longest a main-display read waits for three identical captures before it takes the current one. */
private const val STABLE_CAP_MS = 350L

class DeviceInputBackend(private val initialService: M0cService) : InputBackend {
    private val service: M0cService
        get() = M0cService.instance ?: initialService
    override fun prepare(
        request: ActionRequest,
        sensitive: Boolean,
        policy: InputPolicy,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        return try {
            when (val params = request.params) {
                ActionParams.Tap -> when (SemanticClickPolicy.primitiveFor(sensitive, params)) {
                    TapPrimitive.SEMANTIC_CLICK -> prepareSemantic(request, policy, cancelled)
                    TapPrimitive.COORDINATE_TAP -> prepareTap(request, sensitive, cancelled)
                    TapPrimitive.NONE -> failed("tap_primitive_unavailable")
                }
                is ActionParams.TapAt -> when (
                    SemanticClickPolicy.primitiveFor(sensitive, params, policy.approvedPixelSend, policy.unlabeledTapAllowed)
                ) {
                    TapPrimitive.SEMANTIC_CLICK -> failed("sensitive_point_has_no_node")
                    TapPrimitive.COORDINATE_TAP -> prepareTapAt(request, sensitive, params.x, params.y, cancelled)
                    TapPrimitive.NONE -> failed("sensitive_point_requires_semantic_target")
                }
                is ActionParams.SetText -> {
                    val node = service.resolveNode(request.target)
                        ?: return failed("node_missing")
                    InputPreparationResult.Ready(TextPreparation(request, node, params.text))
                }
                // OCR-only editors have no node: the point is the handle, and the clipboard paste is the injection.
                is ActionParams.SetTextAt -> {
                    if (!service.isPointOnScreen(params.x, params.y, request.target.displayId)) return failed("point_offscreen")
                    InputPreparationResult.Ready(OcrTextPreparation(request, params.x, params.y, params.text))
                }

                // A long press is the same coordinate path as a tap (same hit test, same occlusion refusal, same
                // display), with one rule added: it is refused entirely for a sensitive target. A held touch is a
                // second primitive the semantic-click policy has not blessed, so a sensitive act must not get it.
                ActionParams.LongPress -> when {
                    sensitive -> failed("sensitive_long_press_refused")
                    else -> prepareLongPress(request, cancelled)
                }
                // Same rule as LongPress: a sensitive target never gets a coordinate double-tap primitive.
                ActionParams.DoubleTap -> when {
                    sensitive -> failed("sensitive_double_tap_refused")
                    else -> prepareDoubleTap(request, cancelled)
                }
                is ActionParams.EditorAction -> prepareEditor(request, sensitive, cancelled)
                // Back names no element: nothing to resolve, nothing that can be relabelled under us.
                ActionParams.Back -> InputPreparationResult.Ready(BackPreparation(request))
                // A system intent names no element either, for the same reason and with the same consequence —
                // but it is judged before it is prepared. The engine already refused what it could see (the
                // numbers, the handler); this is the same judgement again at the layer that would launch it, which
                // is what stops a caller that skipped the engine from handing a prepared intent to a third-party
                // app.
                is ActionParams.System -> {
                    when (val verdict = dev.pocketagent.sysintent.SystemIntents.check(
                        params.intent,
                        SystemIntentsAndroid.answerFor(service, params.intent),
                    )) {
                        is dev.pocketagent.sysintent.SystemIntentResult.Refused ->
                            failed(verdict.code.wire)
                        // The owner's card has not been answered: this caller skipped the approval step, which is
                        // exactly what `not_approved` means. Nothing is prepared for it.
                        is dev.pocketagent.sysintent.SystemIntentResult.NeedsOwner ->
                            failed(dev.pocketagent.sysintent.Refusal.NotApproved.wire)
                        dev.pocketagent.sysintent.SystemIntentResult.Started ->
                            InputPreparationResult.Ready(IntentPreparation(request, params.intent))
                    }
                }
                // TOOLS-1124 c11: a node the model can see is not necessarily a node that scrolls. Naming the search
                // bar of a settings page (measured on 5560) produced `scroll_failed`, which the loop turned into a
                // card asking the owner to fix a gesture. The ancestor/container fallback lives here because only this
                // layer has the real AccessibilityNodeInfo tree; the *decision* is [ScrollTarget], which is pure and
                // tested. Nothing about the gate is bypassed: the request is unchanged, and the target it names is
                // still the one the gate admitted — only the physical node this layer scrolls may be a different,
                // scrollable one in the same window.
                is ActionParams.Scroll -> prepareScroll(request)
                is ActionParams.Swipe -> prepareSwipe(request, params, cancelled)
                is ActionParams.Key -> {
                    // The closed set is checked again at the layer that would inject: a caller that skipped the
                    // planner must not be able to send an arbitrary keycode through here.
                    if (dev.pocketagent.contracts.KeySpec.of(params.keyCode) == null) {
                        failed("key_not_allowed")
                    } else {
                        InputPreparationResult.Ready(
                            KeyPreparation(request, params.keyCode, request.target.displayId),
                        )
                    }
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
            is OcrTextPreparation -> {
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
            // A swipe names two points, not an element: there is nothing to look up again, and the points are the
            // gesture. Re-checking them against a new observation would be re-planning, which is the loop's job.
            is SwipePreparation -> InputPreparationResult.Ready(prep)
            // A key names no element: there is nothing to look up again.
            is KeyPreparation -> InputPreparationResult.Ready(prep)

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

    private fun prepareSemantic(request: ActionRequest, policy: InputPolicy, cancelled: () -> Boolean): InputPreparationResult {
        val node = service.resolveNode(request.target) ?: return failed("semantic_target_missing")
        if (!node.isEnabled) return failed("semantic_target_disabled")
        val role = service.roleOfNode(node)
        val label = service.labelOfNode(node)
        // tt 11-30: JD's search box has no label, so the one tap the task needed was refused outright. Only when the
        // gate found nothing sensitive on or around it (policy.unlabeledTapAllowed) is it tapped at its centre;
        // an unlabeled send or anything overlapping one keeps the refusal.
        if (label.isNullOrBlank()) {
            return if (policy.unlabeledTapAllowed) prepareTap(request, sensitive = true, cancelled = cancelled)
            else failed("semantic_target_unlabeled")
        }
        val bounds = service.boundsOf(node).let { Bounds.orNull(it.left, it.top, it.right, it.bottom) }
            ?: return failed("bounds_unavailable")
        return InputPreparationResult.Ready(
            SemanticPreparation(
                request = request,
                sensitive = true,
                role = role,
                label = label,
                preparedBounds = bounds,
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
            if (service.isOnScreen(bounds, request.target.displayId)) {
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
        if (!service.isOnScreen(bounds, request.target.displayId)) return failed("long_press_target_offscreen")
        return InputPreparationResult.Ready(
            GesturePreparation(request, sensitive = false, x = bounds.exactCenterX(), y = bounds.exactCenterY(), kind = "long_press"),
        )
    }

    private fun prepareDoubleTap(
        request: ActionRequest,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        if (!service.settleBeforeCommit(cancelled)) return failed("cancelled_before_commit")
        val node = service.resolveNode(request.target) ?: return failed("node_missing")
        val bounds = service.boundsOf(node)
        if (!service.isOnScreen(bounds, request.target.displayId)) return failed("double_tap_target_offscreen")
        return InputPreparationResult.Ready(
            GesturePreparation(request, sensitive = false, x = bounds.exactCenterX(), y = bounds.exactCenterY(), kind = "double_tap"),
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
        if (!service.isPointOnScreen(x, y, request.target.displayId)) return failed("point_offscreen")
        return InputPreparationResult.Ready(
            GesturePreparation(request, sensitive, x.toFloat(), y.toFloat(), "tap_xy"),
        )
    }

    /**
     * Resolves the node to scroll for a request whose named target may not scroll.
     *
     * Walks the real tree once: the named node (if it scrolls), its nearest scrolling ancestor, then the window's
     * largest scrollable container. [ScrollTarget] makes the choice from a plain description of the same tree, so the
     * rule is testable without an Android runtime; this function only supplies the facts and the node handles.
     *
     * `nothing_to_scroll` when the window has nothing to move: a code the model can act on (swipe instead of scroll)
     * rather than a failure the owner is asked to fix.
     */
    private fun prepareScroll(request: ActionRequest): InputPreparationResult {
        val named = service.resolveNode(request.target) ?: return failed("node_missing")
        // The ancestors are walked from the *named node itself*, so each one arrives with its own live handle. That is
        // the answer to c12 S2: an id like "class#windowId" collides for two same-class recyclers in one window, and a
        // lookup by that string can return the other one. Nothing here looks a node up again.
        val (namedNode, ancestors) = describedNamed(named)
        val window = runCatching {
            service.scrollableNodesOn(named, request.target.displayId)
        }.getOrDefault(emptyList())
        val chosen = ScrollTarget.choose(namedNode, window.map { it.first })
        return when (chosen) {
            is ScrollTarget.Choice.Nothing -> failed("nothing_to_scroll")
            is ScrollTarget.Choice.Scroll -> {
                // c13b R3: by **index**, never by id. An id is not unique (two same-class recyclers share one), and
                // resolving it again is how the first version could scroll the wrong node.
                val node = when (chosen.how) {
                    ScrollTarget.Choice.How.NAMED -> named
                    // `chosen.index` is the position in `namedNode.ancestors`, which is the same order the handles were
                    // collected in.
                    ScrollTarget.Choice.How.ANCESTOR -> ancestors.getOrNull(chosen.index)?.second
                    // `chosen.index` is the position in the caller's `window` list — the very list handed to `choose`.
                    ScrollTarget.Choice.How.LARGEST_CONTAINER -> window.getOrNull(chosen.index)?.second
                } ?: return failed("nothing_to_scroll")
                InputPreparationResult.Ready(ScrollPreparation(request, node, chosen))
            }
        }
    }

    /**
     * The facts [ScrollTarget] needs for a live node, **paired with the handles they describe**.
     *
     * Returning the handles is c12 S2: the decision names a node by a display string, and resolving that string again
     * could pick a different node with the same class and window. Here the ancestor chain is built from the parents
     * the platform handed out, so the handle that is scrolled is the one that was judged.
     *
     * The window id and package ride along too (c12 S1), which is what stops the fallback from crossing into another
     * app's window on the same display.
     */
    private fun describedNamed(node: AccessibilityNodeInfo): Pair<ScrollTarget.Node, List<Pair<ScrollTarget.Node, AccessibilityNodeInfo>>> {
        val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
        val pkg = node.packageName?.toString().orEmpty()
        val windowId = node.windowId
        val ancestors = mutableListOf<Pair<ScrollTarget.Node, AccessibilityNodeInfo>>()
        var parent = node.parent
        var guard = 0
        while (parent != null && guard++ < ANCESTOR_LIMIT) {
            val rect = android.graphics.Rect().also { parent.getBoundsInScreen(it) }
            val described = ScrollTarget.Node(
                id = "${parent.viewIdResourceName ?: parent.className}#${parent.windowId}",
                scrollable = runCatching { parent.isScrollable }.getOrDefault(false),
                visible = parent.isVisibleToUser,
                width = rect.width(),
                height = rect.height(),
                windowId = parent.windowId,
                pkg = parent.packageName?.toString().orEmpty(),
            )
            ancestors += described to parent
            parent = parent.parent
        }
        return ScrollTarget.Node(
            id = requestRef(node),
            scrollable = runCatching { node.isScrollable }.getOrDefault(false),
            visible = node.isVisibleToUser,
            width = bounds.width(),
            height = bounds.height(),
            ancestors = ancestors.map { it.first },
            windowId = windowId,
            pkg = pkg,
        ) to ancestors
    }

    /** A stable identity for a live node, matching what [M0cService.scrollableNodesOn] reports for the same node. */
    private fun requestRef(node: AccessibilityNodeInfo): String =
        "${node.viewIdResourceName ?: node.className}#${node.windowId}"

    private companion object {
        /** How far up a node's ancestry is worth walking: deeper than any real form or list nesting. */
        const val ANCESTOR_LIMIT = 12
    }

    /**
     * A swipe, with the start point checked against what is actually drawn there.
     *
     * The occlusion check is the same one a coordinate tap gets, and for the same reason: our own approval sheet or a
     * system dialog may have arrived since the screen was observed, and a gesture that starts on it is a gesture at
     * something the model never saw. Off-screen points are refused here rather than at the platform, which would
     * accept them and move nothing.
     */
    private fun prepareSwipe(
        request: ActionRequest,
        params: ActionParams.Swipe,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        if (!service.settleBeforeCommit(cancelled)) return failed("cancelled_before_commit")
        if (!service.isPointOnScreen(params.fromX, params.fromY, request.target.displayId)) return failed("point_offscreen")
        if (!service.isPointOnScreen(params.toX, params.toY, request.target.displayId)) return failed("point_offscreen")
        return InputPreparationResult.Ready(
            SwipePreparation(
                request = request,
                fromX = params.fromX.toFloat(),
                fromY = params.fromY.toFloat(),
                toX = params.toX.toFloat(),
                toY = params.toY.toFloat(),
                durationMs = params.durationMs,
            ),
        )
    }

    /**
     * CAP-2: Enter/Next is an editor action on the field, and the field does not always show a keyboard.
     *
     * `ACTION_SET_TEXT` (what the model's `phone_type_text` uses) does not raise the soft keyboard. Measured on
     * Messages' "New conversation" (20261129-095514): the recipient field held the number, `mInputShown` stayed
     * false, and the 6 s wait for an IME action key ended in `ime_action_unavailable` — the gate had approved an
     * action bound to a field, and the device layer refused to run it. Chrome's omnibox has the same shape.
     *
     * The approved action is still bound to exactly one element and the gate's checks are unchanged, so when the
     * keyboard's action key is not on screen the same press is made as a key event (the old loop's EditorAction
     * does the same thing through `KeyPreparation`). A key on a focused field is what the IME key would send.
     *
     * The wait is short on purpose: if a keyboard is going to appear it appears with focus, and six seconds of
     * `Thread.sleep` per Enter is six seconds the model waits for nothing.
     */
    private fun prepareEditor(
        request: ActionRequest,
        sensitive: Boolean,
        cancelled: () -> Boolean,
    ): InputPreparationResult {
        val input = service.resolveNode(request.target) ?: return failed("node_missing")
        if (!service.isEditable(input)) return failed("editor_target_not_editable")
        if (!service.settleBeforeCommit(cancelled)) return failed("cancelled_before_commit")
        // Focus first: a field that was never tapped has no input focus, and the IME key only appears for one
        // that has. This is not an action — the gate already approved the field.
        runCatching { input.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS) }
        fun imeKey(): InputPreparationResult? {
            val key = service.findImeActionNode(request.target.displayId) ?: return null
            val bounds = service.boundsOf(key)
            if (!service.isOnScreen(bounds, request.target.displayId)) return null
            service.recorder.record(
                "editor-action",
                mapOf("actionId" to request.actionId, "via" to "ime-key"),
            )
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
        val deadline = SystemClock.uptimeMillis() + IME_ACTION_KEY_WAIT_MS
        while (SystemClock.uptimeMillis() <= deadline) {
            if (cancelled()) return failed("cancelled_before_commit")
            imeKey()?.let { return it }
            Thread.sleep(100)
        }
        // Preparation must not inject a focus tap before the send ledger has reserved the physical action.
        android.util.Log.i(
            M0cService.TAG,
            "editor-ime-missing actionId=${request.actionId} windows=" +
                runCatching { service.windowTypesForDiagnostics() }.getOrDefault(emptyList()).joinToString(","),
        )
        // The owner's own display has no shell to inject a key with (`pressKeyOnDisplay` answers only Back on MAIN),
        // so a submit without a keyboard has no honest mechanism here: say which mechanism is missing.
        if (request.target.displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID) {
            return failed("ime_action_unavailable")
        }
        val action = (request.params as? ActionParams.EditorAction)?.action.orEmpty()
        val code = when (action) {
            "enter" -> dev.pocketagent.contracts.KeySpec.ENTER.keyCode
            "search" -> dev.pocketagent.contracts.KeySpec.SEARCH.keyCode
            else -> return failed("ime_action_unavailable")
        }
        service.recorder.record(
            "editor-action",
            mapOf("actionId" to request.actionId, "via" to "key", "keyCode" to code.toString()),
        )
        return InputPreparationResult.Ready(KeyPreparation(request, code, request.target.displayId, sensitive))
    }

    override fun commit(
        preparation: InputPreparation,
        policy: InputPolicy,
        guard: () -> Boolean,
    ): InputCommit {
        if (!guard()) {
            return refusedBeforeInput("cancelled_at_commit")
        }
        val androidPreparation = preparation as AndroidPreparation
        val actionId = when (androidPreparation) {
            is SemanticPreparation -> androidPreparation.request.actionId
            is GesturePreparation -> androidPreparation.request.actionId
            is TextPreparation -> androidPreparation.request.actionId
            is OcrTextPreparation -> androidPreparation.request.actionId
            is ScrollPreparation -> androidPreparation.request.actionId
            is BackPreparation -> androidPreparation.request.actionId
            is IntentPreparation -> androidPreparation.request.actionId
            is SwipePreparation -> androidPreparation.request.actionId
            is KeyPreparation -> androidPreparation.request.actionId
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
            is SwipePreparation -> commitSwipe(prep)
            is KeyPreparation -> commitKey(prep)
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
            is OcrTextPreparation -> {
                val sent = service.pasteTextAt(prep.x.toFloat(), prep.y.toFloat(), prep.text, prep.request.target.displayId)
                if (sent) {
                    service.recordPhysicalEvent(prep.request, "ocr_paste", sensitive = false)
                    ImmediateCommit(ActionResult(ActionStatus.COMPLETED, "ocr_paste"))
                } else {
                    ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "ocr_paste_failed"))
                }
            }

            is ScrollPreparation -> {
                val apiEntry = android.os.SystemClock.elapsedRealtimeNanos()
                service.recorder.record(
                    "scroll-target",
                    mapOf("actionId" to prep.request.actionId, "chosen" to prep.chosen.toString()),
                )
                // c12 S2: a node handle can go stale between prepare and commit (the list re-laid itself out, the row
                // was recycled). Refreshing once and checking the result is the cheap version of the same guarantee a
                // rebind gives — and a node that will not refresh is `node_missing`, which the loop treats as a
                // mechanical refusal, not something a person must fix.
                // Every choice is refreshed, the named node included (c13b R3): a handle can go stale between prepare
                // and commit regardless of how it was chosen, and a node that will not refresh is `node_missing` — a
                // mechanical refusal the loop retries, not something a person must fix.
                run {
                    val refreshed = runCatching { prep.node.refresh() }.getOrDefault(false)
                    if (!refreshed) return ImmediateCommit(
                        ActionResult(ActionStatus.NOT_DISPATCHED, "node_missing"),
                    )
                }
                val direction = (prep.request.params as ActionParams.Scroll).direction
                service.noteDisplayMutation(prep.request.target.displayId)
                val ok = prep.node.performAction(dev.pocketagent.m0c.ScrollTarget.actionFor(direction))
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

    /**
     * One swipe, dispatched on the request's own display.
     *
     * The hit test runs at the start point, like a tap's, because that is where the finger touches. A refusal there
     * is `NOT_DISPATCHED`: nothing moved, and the loop may plan again against a screen it has re-read.
     */
    private fun commitSwipe(prep: SwipePreparation): InputCommit {
        val putBack = service.letGestureThrough(prep.request.target.displayId)
        // The same "what is under the finger now" question a tap asks, at the point the gesture begins.
        val hit = hitTestRefusal(
            GesturePreparation(
                request = prep.request,
                sensitive = false,
                x = prep.fromX,
                y = prep.fromY,
                kind = "swipe",
            ),
        )
        hit?.let { putBack(); return ImmediateCommit(it) }
        val gestureId = service.dispatchSwipeAt(
            prep.fromX, prep.fromY, prep.toX, prep.toY, prep.request.target.displayId, prep.durationMs,
        )
        val sent = gestureId >= 0L
        if (!sent) { putBack(); return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "swipe_unavailable")) }
        service.recordPhysicalEvent(prep.request, "swipe", sensitive = false)
        return object : InputCommit {
            override fun awaitResult(): ActionResult {
                val completed = service.awaitGesture("swipe", gestureId)
                putBack()
                // An unacknowledged swipe is unknown, never "nothing happened": the finger may have moved the screen
                // before the callback was lost, and telling the model it did not would make it swipe again.
                return if (completed) {
                    ActionResult(ActionStatus.COMPLETED, "gesture_completed")
                } else {
                    ActionResult(ActionStatus.UNKNOWN, "gesture_ack_missing")
                }
            }
        }
    }

    /**
     * One key press, on the request's own display.
     *
     * Two channels, because the platform has two and they are not interchangeable:
     *  - Back on the owner's screen goes through the accessibility service's own global action, which is the only
     *    path that exists outside a shell (this is [M0cService.pressBack], pre-existing and unchanged);
     *  - everything else goes through the lease's shell with an explicit `-d <display>`. A bare `input keyevent` goes
     *    to the *focused* display, which is the owner's own, so an unqualified key would press Enter in whatever they
     *    are doing.
     *
     * No shell (no pairing, no lease) means the key is not sent: `NOT_DISPATCHED`, never a fallback to the main screen.
     */
    private fun commitKey(prep: KeyPreparation): InputCommit {
        if (prep.request.params is ActionParams.EditorAction && service.resolveNode(prep.request.target)?.isFocused != true) {
            return refusedBeforeInput("ime_target_changed")
        }
        val sent = if (prep.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            service.pressBack(prep.displayId)
        } else {
            service.pressKeyOnDisplay(prep.keyCode, prep.displayId)
        }
        if (sent) service.recordPhysicalEvent(prep.request, "key", sensitive = prep.sensitive)
        return ImmediateCommit(
            if (sent) ActionResult(ActionStatus.COMPLETED, "key") else ActionResult(ActionStatus.NOT_DISPATCHED, "key_unavailable"),
        )
    }

    private fun commitSemantic(prep: SemanticPreparation): InputCommit {
        val accepted = prep.accepted
            ?: return refusedBeforeInput("semantic_target_missing")
        val node = service.resolveNode(prep.request.target)
            ?: return refusedBeforeInput("semantic_target_missing")
        val bounds = service.boundsOf(node)
        val actualRef = service.verifiedTargetRef(node, prep.request.target)
        val expected = SemanticIdentity(
            accepted.pkg, accepted.windowId, accepted.ref, prep.role, prep.label,
            enabled = true, clickable = true, onScreen = true,
        )
        val actual = SemanticIdentity(
            node.packageName?.toString().orEmpty(), node.windowId, actualRef,
            service.roleOfNode(node), service.labelOfNode(node),
            enabled = node.isEnabled, clickable = node.isClickable,
            onScreen = service.isOnScreen(bounds, prep.request.target.displayId),
        )
        if (!SemanticClickPolicy.matches(expected, actual)) {
            return refusedBeforeInput("semantic_target_mismatch")
        }
        // Unlabeled path: controls have no text identity to detect horizontal sibling swaps; enforce X stability.
        if (actualRef.startsWith("path:") && prep.label.isNullOrBlank()) {
            val preparedCx = (prep.preparedBounds.left + prep.preparedBounds.right) / 2
            val maxDrift = maxOf(48, bounds.width())
            if (kotlin.math.abs(bounds.centerX() - preparedCx) > maxDrift) {
                return refusedBeforeInput("semantic_target_mismatch")
            }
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
        service.noteDisplayMutation(prep.request.target.displayId)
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
        val putBack = service.letGestureThrough(prep.request.target.displayId)
        hitTestRefusal(prep)?.let { putBack(); return ImmediateCommit(it, confirmedNoInput = true) }
        // Gap #9: for a non-sensitive element tap, try semantic ACTION_CLICK on the clickable ancestor-or-self first;
        // if the node is missing, not clickable, or ACTION_CLICK returns false, fall back to a coordinate touch.
        // Sensitive taps never reach here (they go through commitSemantic with a single ACTION_CLICK and no fallback).
        if (prep.kind == "tap" && !prep.sensitive) {
            val clickable = runCatching {
                service.resolveNode(prep.request.target)?.let(service::clickableAncestorOrSelf)
            }.getOrNull()
            val clicked = clickable != null && run {
                service.noteDisplayMutation(prep.request.target.displayId)
                runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            }
            if (clicked) {
                service.recordPhysicalEvent(prep.request, "accessibility_click", sensitive = false)
                putBack()
                return ImmediateCommit(ActionResult(ActionStatus.COMPLETED, "accessibility_click"))
            }
        }
        val gestureId = if (prep.kind == "double_tap") {
            service.dispatchDoubleTapAt(prep.x, prep.y, prep.request.target.displayId)
        } else {
            // The kind decides how long the finger stays down: a "long_press" gesture that used the tap duration would
            // report a hold it never made.
            val holdMs = if (prep.kind == "long_press") M0cService.LONG_PRESS_MS else M0cService.TAP_MS
            service.dispatchGestureAt(prep.x, prep.y, prep.request.target.displayId, holdMs)
        }
        val sent = gestureId >= 0L
        if (sent) {
            service.recordPhysicalEvent(prep.request, prep.kind, prep.sensitive)
            return object : InputCommit {
                override fun awaitResult(): ActionResult {
                    val completed = service.awaitGesture(prep.kind, gestureId)
                    putBack()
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
        putBack()
        return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, "gesture_not_enqueued"))
    }

    /**
     * Refuses a coordinate tap whose point is covered by anything but the target's window.
     *
     * Only taps are hit-tested: a semantic click resolves a node and the platform decides, and a
     * text set writes into a node, so neither can miss by geometry.
     */
    private fun hitTestRefusal(prep: GesturePreparation): ActionResult? {
        val actionDisplay = prep.request.target.displayId
        val imeWindowId = if (prep.kind == "ime-key") {
            val input = service.resolveNode(prep.request.target)
            val key = service.findImeActionNode(actionDisplay)
            if (input?.isFocused != true || key == null ||
                !service.boundsOf(key).contains(prep.x.toInt(), prep.y.toInt())) {
                return ActionResult(ActionStatus.NOT_DISPATCHED, "ime_target_changed")
            }
            key.windowId
        } else null
        // `windowId = 0` means "not filled in" (see `resolveNode`), so it is answered from the
        // element's own node. A named id is still compared strictly.
        val resolved = if (prep.request.target.windowId > 0) {
            null
        } else {
            runCatching { service.resolveNode(prep.request.target)?.windowId }.getOrNull()
                ?.takeIf { it > 0 }
        }
        // FIX3: hit-test against the display the action belongs to. The owner's screen is a different screen.
        val windows = runCatching { service.captureOcclusionWindowsOn(actionDisplay) }.getOrNull()
            ?: return ActionResult(ActionStatus.NOT_DISPATCHED, dev.pocketagent.engine.HitTest.OFF_SCREEN)
        val verdict = dev.pocketagent.engine.HitTest.test(
            x = prep.x.toInt(),
            y = prep.y.toInt(),
            targetWindowId = imeWindowId ?: prep.request.target.windowId,
            windows = windows,
            resolvedTargetWindowId = resolved,
            targetDisplayId = actionDisplay,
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
                    reason = dev.pocketagent.engine.HitTest.refusal(verdict, prep.request.target.pkg, prep.sensitive),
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
        val alarm = prep.intent as? dev.pocketagent.sysintent.SystemIntent.SetAlarm
        alarm?.let { dev.pocketagent.sysintent.SystemIntents.alarmDateRefusal(it, java.time.ZonedDateTime.now()) }
            ?.let { refusal ->
                recordIntent(prep, dev.pocketagent.sysintent.SystemIntentResult.Refused(refusal), prep.request.target.displayId)
                return ImmediateCommit(notDispatched(refusal))
            }
        // A clipboard write has no `startActivity` form: it is one platform call, and it is made here — after the
        // engine approved it, inside the commit, which is the only place an approved action may touch the phone.
        (prep.intent as? dev.pocketagent.sysintent.SystemIntent.WriteClipboard)?.let { copy ->
            val ok = runCatching {
                val clipboard = service.getSystemService(android.content.ClipboardManager::class.java)
                    ?: return@runCatching false
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(CLIP_LABEL, copy.text))
                true
            }.getOrDefault(false)
            recordIntent(
                prep,
                if (ok) dev.pocketagent.sysintent.SystemIntentResult.Started
                else dev.pocketagent.sysintent.SystemIntentResult.Refused(dev.pocketagent.sysintent.Refusal.LaunchFailed),
                displayId = dev.pocketagent.contracts.MAIN_DISPLAY_ID,
            )
            return ImmediateCommit(
                if (ok) ActionResult(ActionStatus.COMPLETED, "clipboard")
                else notDispatched(dev.pocketagent.sysintent.Refusal.LaunchFailed),
            )
        }
        val built = runCatching { SystemIntentsAndroid.build(service, prep.intent) }.getOrNull()
        if (built == null) {
            // This kind of intent has no `startActivity` form at all: a routing error, not a phone that cannot do it.
            recordIntent(prep, dev.pocketagent.sysintent.SystemIntentResult.Refused(
                dev.pocketagent.sysintent.Refusal.NotSupported,
            ), displayId = dev.pocketagent.contracts.MAIN_DISPLAY_ID)
            return ImmediateCommit(notDispatched(dev.pocketagent.sysintent.Refusal.NotSupported))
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
        if (displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID) return commitIntentOnDisplay(prep, built, displayId)
        // Who would receive it, before anything is started: an intent this app built must not be handed to a
        // third-party clock, calendar or settings app, and a handler in another profile's screens is not one this
        // task can see. V-28: `handlerOf` also prefers a system handler among duplicates and pins `built` to it,
        // so OriginOS's chooser or a vivo duplicate cannot take the intent.
        val handlerAnswer = SystemIntentsAndroid.handlerOf(service, built)
        dev.pocketagent.sysintent.SystemIntents
            .handlerRefusal(handlerAnswer)
            ?.let { refusal ->
                recordIntent(
                    prep,
                    dev.pocketagent.sysintent.SystemIntentResult.Refused(refusal),
                    displayId,
                    action = built.action.orEmpty(),
                )
                return ImmediateCommit(notDispatched(refusal))
            }
        // The owner's screen: this process may start there, and the calendar's editor is the case that does.
        val options = android.app.ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
        val started = runCatching { service.startActivity(built, options.toBundle()) }
        val result: dev.pocketagent.sysintent.SystemIntentResult =
            if (started.isSuccess) {
                dev.pocketagent.sysintent.SystemIntentResult.Started
            } else {
                dev.pocketagent.sysintent.SystemIntentResult.Refused(dev.pocketagent.sysintent.Refusal.LaunchFailed)
            }
        recordIntent(
            prep,
            result,
            displayId,
            action = built.action.orEmpty(),
            // The failure's class only: its message can carry the intent's extras, which are the owner's data.
            cause = started.exceptionOrNull()?.javaClass?.simpleName,
        )
        return ImmediateCommit(intentResult(result))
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
    private fun commitIntentOnDisplay(
        prep: IntentPreparation,
        built: android.content.Intent,
        displayId: Int,
    ): InputCommit {
        // The same handler check as the owner's-screen path, made before the command exists: `am start` resolves on
        // whoever owns that display, and asking here is what keeps a third-party clock app out of it. V-28: the
        // chosen handler is also passed into the command as `-n pkg/class`, so no chooser is possible on the shell
        // path either.
        val handlerAnswer = SystemIntentsAndroid.handlerOf(service, built)
        dev.pocketagent.sysintent.SystemIntents
            .handlerRefusal(handlerAnswer)
            ?.let { refusal ->
                recordIntent(
                    prep,
                    dev.pocketagent.sysintent.SystemIntentResult.Refused(refusal),
                    displayId,
                    action = built.action.orEmpty(),
                )
                return ImmediateCommit(notDispatched(refusal))
            }
        val handler = (handlerAnswer as? dev.pocketagent.sysintent.IntentHandlerAnswer.Found)?.handler
        val command = runCatching {
            dev.pocketagent.sysintent.IntentCommand.forDisplay(
                prep.intent,
                displayId,
                ownPackage = service.packageName,
                handler = handler,
            )
        }.getOrNull()
        if (command == null) {
            // No shell-sendable form (the calendar is the case): it belongs on the owner's display, so reaching here
            // with a virtual display is a routing error rather than a phone that cannot do it.
            recordIntent(
                prep,
                dev.pocketagent.sysintent.SystemIntentResult.Refused(dev.pocketagent.sysintent.Refusal.NotSupported),
                displayId,
                action = built.action.orEmpty(),
            )
            return ImmediateCommit(notDispatched(dev.pocketagent.sysintent.Refusal.NotSupported))
        }
        if (command.droppedText.isNotEmpty()) {
            val code = if (prep.intent is dev.pocketagent.sysintent.SystemIntent.SetTimer) {
                "timer_label_requires_ui"
            } else {
                "alarm_label_requires_ui"
            }
            return ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, code))
        }
        val transport = runCatching { service.shell() }.getOrNull()
        if (transport == null) {
            recordIntent(
                prep,
                dev.pocketagent.sysintent.SystemIntentResult.Refused(dev.pocketagent.sysintent.Refusal.NotSupported),
                displayId,
                action = built.action.orEmpty(),
                cause = "no_transport",
            )
            return ImmediateCommit(notDispatched(dev.pocketagent.sysintent.Refusal.NotSupported))
        }
        service.noteDisplayMutation(displayId)
        val output = runCatching { transport.exec(command.command, timeoutMs = 20_000) }.getOrElse { error ->
            recordIntent(
                prep,
                dev.pocketagent.sysintent.SystemIntentResult.Refused(dev.pocketagent.sysintent.Refusal.NotSupported),
                displayId,
                action = built.action.orEmpty(),
                cause = error.javaClass.simpleName,
            )
            return ImmediateCommit(notDispatched(dev.pocketagent.sysintent.Refusal.NotSupported))
        }
        // `am` prints "unable to resolve" and still exits 0, so its text is the only signal for "nobody took it" —
        // which is a different next step from "the launch failed".
        val result: dev.pocketagent.sysintent.SystemIntentResult = when {
            dev.pocketagent.sysintent.IntentCommand.isUnresolved(output) ->
                dev.pocketagent.sysintent.SystemIntentResult.Refused(dev.pocketagent.sysintent.Refusal.NoHandler)
            dev.pocketagent.sysintent.IntentCommand.isFailure(output) ->
                dev.pocketagent.sysintent.SystemIntentResult.Refused(dev.pocketagent.sysintent.Refusal.LaunchFailed)
            else -> dev.pocketagent.sysintent.SystemIntentResult.Started
        }
        recordIntent(
            prep,
            result,
            displayId,
            action = built.action.orEmpty(),
            droppedText = command.droppedText,
        )
        return ImmediateCommit(intentResult(result))
    }

    /**
     * One journal line per intent, in the standard vocabulary.
     *
     * [dev.pocketagent.sysintent.SystemIntentResult.wire] is the same name the caller gets back in
     * `ActionResult.reason`, so the log and the answer cannot describe the same attempt differently. The cause is a
     * class name only: an exception message can carry the intent's extras, which are the owner's data.
     */
    private fun recordIntent(
        prep: IntentPreparation,
        result: dev.pocketagent.sysintent.SystemIntentResult,
        displayId: Int,
        action: String = "",
        cause: String? = null,
        droppedText: List<String> = emptyList(),
    ) {
        service.recorder.record(
            "intent",
            buildMap {
                put("actionId", prep.request.actionId)
                put("action", action)
                put("display", displayId)
                put("result", result.wire)
                put("ok", result == dev.pocketagent.sysintent.SystemIntentResult.Started)
                cause?.let { put("cause", it) }
                if (droppedText.isNotEmpty()) put("droppedText", droppedText.joinToString(","))
            },
        )
    }

    /** The answer for a refusal: nothing was launched, and the code says why. */
    private fun notDispatched(refusal: dev.pocketagent.sysintent.Refusal): ActionResult =
        ActionResult(ActionStatus.NOT_DISPATCHED, refusal.wire)

    /** The answer for a result: the intent is on its way only when the system took it. */
    private fun intentResult(result: dev.pocketagent.sysintent.SystemIntentResult): ActionResult =
        ActionResult(
            if (result == dev.pocketagent.sysintent.SystemIntentResult.Started) {
                ActionStatus.COMPLETED
            } else {
                ActionStatus.NOT_DISPATCHED
            },
            result.wire,
        )
    private fun refusedBeforeInput(reason: String): InputCommit =
        ImmediateCommit(ActionResult(ActionStatus.NOT_DISPATCHED, reason), confirmedNoInput = true)

    private class ImmediateCommit(
        private val result: ActionResult,
        override val confirmedNoInput: Boolean = false,
    ) : InputCommit {
        override fun awaitResult(): ActionResult = result
    }

    private fun failed(reason: String): InputPreparationResult =
        InputPreparationResult.Failed(ActionResult(ActionStatus.NOT_DISPATCHED, reason))
}
