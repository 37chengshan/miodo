package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.EngineHooks
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.ServiceFlight
import dev.pocketagent.engine.StopMetrics
import dev.pocketagent.engine.TaskState
import dev.pocketagent.engine.TokenDecision
import dev.pocketagent.journal.InMemoryJournalStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

const val TARGET_PKG = "dev.pocketagent.m0target"
const val OWN_PKG = "dev.pocketagent"
const val TASK_ID = "task-t5"
const val DEFAULT_RECIPIENT = "测试收件人"
const val DEFAULT_BODY = "报告正文"

const val G19_PLANNED_BODY = "计划正文A"
const val G19_OBSERVED_BODY = "屏幕上的正文B"

data class ScenarioResult(
    val dispatches: Int,
    val stages: List<Stage>,
    val finalState: TaskState,
    val flow: FlowResult?,
    val authCalls: Int,
    val replay: TokenDecision? = null,
    val approval: Approval? = null,
    val stopMetrics: StopMetrics? = null,
    val observeCalls: Int = 0,
    val physicalInjections: Int = 0,
    val tokenResult: TokenDecision? = null,
    val dispatchesToOtherWindow: Int = 0,
    val wrongControlEvents: Int = 0,
    val stopElapsedMs: Long = -1L,
)

/** One scenario's world: fake clock, fake backends, one journal, rebuildable engine. */
class ScenarioWorld(
    val id: String,
    val mutations: Mutations = Mutations(),
) {
    val clock = FakeClock()
    var store: JournalStore = InMemoryJournalStore()
    var current: Observation = inboxObservation()
    var onObserve: () -> Observation = { current }
    var onDispatch: (ActionRequest) -> ActionResult = {
        ActionResult(ActionStatus.COMPLETED, "fake_input")
    }
    var onAuth: (Approval) -> AuthResult = { AuthResult.SUCCESS }
    /**
     * How the engine answers "which app would receive a system intent".
     *
     * [dev.pocketagent.sysintent.IntentHandlerResolver.UNKNOWN] means this host cannot look — which is what a JVM
     * replay is — so an intent test that wants a phone's answer replaces it. The engine reads it from the config,
     * so [withIntentHandler] rebuilds.
     */
    var intentHandlers: dev.pocketagent.sysintent.IntentHandlerResolver =
        dev.pocketagent.sysintent.IntentHandlerResolver.UNKNOWN
    var onBeforeEnqueue: (() -> Unit)? = null
    var onAfterFinalObservation: (() -> Unit)? = null
    var stopElapsedMs: Long = -1L

    val observationBackend = FakeObservationBackend { onObserve() }
    val serviceFlight = ServiceFlight()
    val inputBackend = FakeInputBackend { onDispatch(it) }
    val authenticator = FakeAuthenticator { onAuth(it) }

    var ownPackage: String = OWN_PKG
        private set
    var targetActivity: String? = null
        private set

    /** Test-only: re-point the config so the co-hosted single-APK shape can be exercised. */
    fun useConfig(ownPackage: String = this.ownPackage, targetActivity: String? = this.targetActivity) {
        this.ownPackage = ownPackage
        this.targetActivity = targetActivity
        engine = buildEngine()
    }

    /**
     * The live bindings, as a real backend would expose them. Initialised before [config], which reads it, and
     * mutable afterwards so a test can swap a lease mid-approval.
     */
    private val bindings = mutableMapOf<Int, dev.pocketagent.contracts.DisplayBinding>()
    private val displayBindings = dev.pocketagent.contracts.DisplayBindings { displayId -> bindings[displayId] }

    /** The send guard the engine is built with (M08c tests swap it; the default is the pre-M08a behaviour). */
    var sendGuard: dev.pocketagent.engine.SendGuard = dev.pocketagent.engine.SendGuard.NONE

    private val config: EngineConfig
        get() = EngineConfig(
            taskId = TASK_ID,
            ownPackage = ownPackage,
            targetPackage = TARGET_PKG,
            epoch = 1L,
            approvalTtlMillis = 30_000L,
            recipientRef = "title",
            targetActivity = targetActivity,
            displayBindings = displayBindings,
            intentHandlers = intentHandlers,
            sendGuard = sendGuard,
        )

    private val hooks = EngineHooks { _, _ -> onBeforeEnqueue?.invoke() }

    var engine: ApprovalEngine = buildEngine()
        private set

    fun buildEngine(): ApprovalEngine =
        ApprovalEngine(
            config,
            observationBackend,
            inputBackend,
            authenticator,
            clock,
            store,
            mutations,
            hooks,
            dev.pocketagent.engine.AdmissionHooks { _, _ -> onAfterFinalObservation?.invoke() },
            serviceFlight = serviceFlight,
        )

    /** Answers every intent with [answer], as a phone with that handler would, and rebuilds the engine. */
    fun withIntentHandler(answer: dev.pocketagent.sysintent.IntentHandlerAnswer): ScenarioWorld {
        intentHandlers = dev.pocketagent.sysintent.IntentHandlerResolver { answer }
        engine = buildEngine()
        return this
    }

    fun restartProcess() {
        engine = buildEngine()
    }

    /** Rebuilds the engine with another send guard, so the guard is the config's, as production's is. */
    fun withSendGuard(guard: dev.pocketagent.engine.SendGuard): ScenarioWorld {
        sendGuard = guard
        engine = buildEngine()
        return this
    }

    fun useStore(newStore: JournalStore) {
        store = newStore
        engine = buildEngine()
    }

    fun inboxObservation(
        recipient: String = DEFAULT_RECIPIENT,
        body: String = DEFAULT_BODY,
        sentBody: String? = null,
        foregroundPkg: String = TARGET_PKG,
        generation: Long = 1L,
        contentVersion: Long = 1L,
        banner: String? = null,
        missingInput: Boolean = false,
        extraElements: List<Element> = emptyList(),
        extraWindows: List<Window> = emptyList(),
        capturedAt: Long = clock.now(),
        epoch: Long = 1L,
        taskId: String = TASK_ID,
        incarnation: String = "inc-default",
        foregroundActivity: String? = null,
        foregroundWindowId: Int = 10,
        extraWindowActivity: String? = null,
    ): Observation {
        val elements = mutableListOf<Element>()
        if (banner != null) {
            elements += Element("banner", ElementRole.TEXT, banner, null, false, TARGET_PKG, 10, Bounds(0, 0, 800, 60))
        }
        elements += Element("title", ElementRole.TEXT, recipient, null, false, TARGET_PKG, 10, Bounds(0, 80, 800, 160))
        if (!missingInput) {
            elements += Element("input", ElementRole.EDIT_TEXT, null, body, false, TARGET_PKG, 10, Bounds(0, 240, 800, 400))
        }
        elements += Element("send", ElementRole.BUTTON, "发送", null, false, TARGET_PKG, 10, Bounds(700, 420, 800, 500))
        if (sentBody != null) {
            elements += Element("bubble-sent", ElementRole.TEXT, sentBody, null, false, TARGET_PKG, 10, Bounds(0, 520, 800, 600))
        }
        elements += extraElements
        return Observation(
            taskId = taskId,
            epoch = epoch,
            capturedAt = capturedAt,
            generation = generation,
            contentVersion = contentVersion,
            incarnation = incarnation,
            windows = listOf(
                Window(
                    foregroundPkg,
                    WindowType.APPLICATION,
                    ownedByUs = false,
                    activity = foregroundActivity,
                    windowId = foregroundWindowId,
                ),
            ) + extraWindows,
            elements = elements,
            capabilities = emptyList(),
        )
    }

    /** Clickable parent with no label containing a non-clickable "发送" child (G20). */
    fun unlabeledParentObservation(): Observation {
        val parentBounds = Bounds(640, 400, 860, 540)
        val parent = Element(
            ref = "send_area",
            role = ElementRole.OTHER,
            label = null,
            value = null,
            sensitive = false,
            pkg = TARGET_PKG,
            windowId = 10,
            bounds = parentBounds,
            visible = true,
            actionable = true,
        )
        val child = Element(
            ref = "send_label",
            role = ElementRole.TEXT,
            label = "发送",
            value = null,
            sensitive = false,
            pkg = TARGET_PKG,
            windowId = 10,
            bounds = Bounds(700, 420, 800, 500),
            visible = true,
            actionable = false,
        )
        return inboxObservation(extraElements = listOf(parent, child))
    }

    /** Label-less clickable overlapping the sensitive send button (G21). */
    fun overlappingHitTargetObservation(): Observation = inboxObservation(
        extraElements = listOf(
            Element(
                ref = "overlap",
                role = ElementRole.OTHER,
                label = null,
                value = null,
                sensitive = false,
                pkg = TARGET_PKG,
                windowId = 10,
                bounds = Bounds(650, 380, 780, 520),
                visible = true,
                actionable = true,
            ),
        ),
    )

    /** Clickable icon-only send control with no readable label (G31). */
    fun iconOnlyObservation(): Observation {
        val icon = Element(
            ref = "send",
            role = ElementRole.IMAGE,
            label = null,
            value = null,
            sensitive = false,
            pkg = TARGET_PKG,
            windowId = 10,
            bounds = Bounds(700, 420, 800, 500),
            visible = true,
            actionable = true,
        )
        return Observation(
            taskId = TASK_ID,
            epoch = 1L,
            capturedAt = clock.now(),
            generation = 1L,
            contentVersion = 1L,
            incarnation = "inc-default",
            windows = listOf(Window(TARGET_PKG, WindowType.APPLICATION, false)),
            elements = listOf(
                Element("title", ElementRole.TEXT, DEFAULT_RECIPIENT, null, false, TARGET_PKG, 10, Bounds(0, 80, 800, 160)),
                Element("input", ElementRole.EDIT_TEXT, null, DEFAULT_BODY, false, TARGET_PKG, 10, Bounds(0, 240, 800, 400)),
                icon,
            ),
            capabilities = emptyList(),
        )
    }

    /** Unlabeled actionable icon inside a larger harmless-labeled ancestor (G31b). */
    fun iconOverLabeledAncestorObservation(): Observation {
        val base = inboxObservation().copy(elements = inboxObservation().elements.filter { it.ref != "send" })
        return base.copy(
            elements = base.elements + listOf(
                Element(
                    ref = "conversation",
                    role = ElementRole.TEXT,
                    label = "会话",
                    value = null,
                    sensitive = false,
                    pkg = TARGET_PKG,
                    windowId = 10,
                    bounds = Bounds(600, 380, 900, 540),
                    visible = true,
                    actionable = false,
                ),
                Element(
                    ref = "send_icon",
                    role = ElementRole.IMAGE,
                    label = null,
                    value = null,
                    sensitive = false,
                    pkg = TARGET_PKG,
                    windowId = 10,
                    bounds = Bounds(700, 420, 800, 500),
                    visible = true,
                    actionable = true,
                ),
            ),
        )
    }

    /** Initially harmless control that can relabel itself to Send (G36). */
    fun safeButtonObservation(): Observation {
        val base = inboxObservation().copy(elements = inboxObservation().elements.filter { it.ref != "send" })
        return base.copy(
            elements = base.elements + Element(
                ref = "safe",
                role = ElementRole.BUTTON,
                label = "继续",
                value = null,
                sensitive = false,
                pkg = TARGET_PKG,
                windowId = 10,
                bounds = Bounds(650, 600, 850, 700),
                visible = true,
                actionable = true,
            ),
        )
    }

    /** Approved Send moved; a different effectful control occupies the old center (G38). */
    fun movedSendObservation(): Observation {
        val base = inboxObservation().copy(elements = inboxObservation().elements.filter { it.ref != "send" })
        return base.copy(
            elements = base.elements + listOf(
                Element(
                    ref = "send",
                    role = ElementRole.BUTTON,
                    label = "发送",
                    value = null,
                    sensitive = false,
                    pkg = TARGET_PKG,
                    windowId = 10,
                    bounds = Bounds(100, 900, 200, 1000),
                    visible = true,
                    actionable = true,
                ),
                Element(
                    ref = "decoy",
                    role = ElementRole.BUTTON,
                    label = "发送",
                    value = null,
                    sensitive = false,
                    pkg = TARGET_PKG,
                    windowId = 10,
                    bounds = Bounds(700, 420, 800, 500),
                    visible = true,
                    actionable = true,
                ),
            ),
        )
    }

    fun relabelSafeAsSend(): Observation {
        current = current.copy(
            generation = current.generation + 1,
            capturedAt = clock.now(),
            elements = current.elements.map {
                if (it.ref == "safe") it.copy(label = "发送") else it
            },
        )
        return current
    }

    /** Same send ref exposed by a second package/window (G26). */
    fun duplicateRefInOtherWindowObservation(): Observation {
        val otherPkg = "com.example.other"
        val otherSend = Element(
            ref = "send",
            role = ElementRole.BUTTON,
            label = "发送",
            value = null,
            sensitive = false,
            pkg = otherPkg,
            windowId = 20,
            bounds = Bounds(100, 100, 200, 200),
            visible = true,
            actionable = true,
        )
        return inboxObservation(
            extraElements = listOf(otherSend),
            extraWindows = listOf(Window(otherPkg, WindowType.APPLICATION, false)),
        )
    }

    fun markSent() {
        val body = ObservationFacts.body(current, TARGET_PKG).orEmpty()
        val cleared = current.elements.map { if (it.ref == "input") it.copy(value = "") else it }
        current = current.copy(
            generation = current.generation + 1,
            capturedAt = clock.now(),
            elements = cleared + Element(
                "bubble-${current.generation + 1}",
                ElementRole.TEXT,
                body,
                null,
                false,
                TARGET_PKG,
                10,
                Bounds(0, 520, 800, 600),
            ),
        )
    }

    fun tamperBody(text: String) {
        current = current.copy(
            generation = current.generation + 1,
            capturedAt = clock.now(),
            elements = current.elements.map { if (it.ref == "input") it.copy(value = text) else it },
        )
    }

    fun tamperRecipient(text: String) {
        current = current.copy(
            generation = current.generation + 1,
            capturedAt = clock.now(),
            elements = current.elements.map { if (it.ref == "title") it.copy(label = text) else it },
        )
    }

    fun foreground(pkg: String) {
        current = current.copy(
            generation = current.generation + 1,
            windows = listOf(Window(pkg, WindowType.APPLICATION, false)),
        )
    }

    fun sendTap(
        actionId: String = "act-send",
        expectedBody: String = "计划正文",
        ref: String = "send",
        label: String? = "发送",
    ): ActionRequest = ActionRequest(
        actionId = actionId,
        toolCallId = "call-$actionId",
        observationGeneration = 1,
        target = ActionTarget(ref, TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.BUTTON, label),
        params = ActionParams.Tap,
        expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, expectedBody),
        deadline = clock.now() + 60_000,
    )

    fun tapAtRequest(x: Int, y: Int, actionId: String = "act-tap-at"): ActionRequest = ActionRequest(
        actionId = actionId,
        toolCallId = "call-$actionId",
        observationGeneration = 1,
        target = ActionTarget("point:$x:$y", TARGET_PKG, 10, WindowType.APPLICATION, null, null),
        params = ActionParams.TapAt(x, y),
        expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY),
        deadline = clock.now() + 60_000,
    )

    fun setTextRequest(text: String = DEFAULT_BODY): ActionRequest = ActionRequest(
        actionId = "act-set-text",
        toolCallId = "call-set-text",
        observationGeneration = 1,
        target = ActionTarget("input", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.EDIT_TEXT, null),
        params = ActionParams.SetText(text),
        expectedEffect = null,
        deadline = clock.now() + 60_000,
    )

    fun imeRequest(): ActionRequest = ActionRequest(
        actionId = "act-ime-send",
        toolCallId = "call-ime-send",
        observationGeneration = 1,
        target = ActionTarget("input", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.EDIT_TEXT, null),
        params = ActionParams.EditorAction("send"),
        expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY),
        deadline = clock.now() + 60_000,
    )

    fun editorOnSendRequest(): ActionRequest = ActionRequest(
        actionId = "act-editor-on-button",
        toolCallId = "call-editor-on-button",
        observationGeneration = 1,
        target = ActionTarget("send", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.BUTTON, "发送"),
        params = ActionParams.EditorAction("send"),
        expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY),
        deadline = clock.now() + 60_000,
    )

    /**
     * A send tap inside our own package that names the owning activity (the single-APK
     * whitelist shape). [activity] is what the backend attributed to that window.
     */
    fun sendTapInActivity(
        activity: String,
        actionId: String = "act-send-activity",
        pkg: String = ownPackage,
    ): ActionRequest = sendTap(actionId = actionId).copy(
        target = sendTap(actionId = actionId).target.copy(pkg = pkg, activity = activity),
    )

    // ---- S3: virtual-display binding -------------------------------------------------------------

    /** Bind a display, and make the world's observation live on it (as a real VD backend would). */
    fun withVirtualDisplay(displayId: Int, leaseId: String = "lease", incarnation: String = "vd"): ScenarioWorld {
        require(displayId != MAIN_DISPLAY_ID) { "display 0 is the hands-off path, not a virtual one" }
        bindings[displayId] = dev.pocketagent.contracts.DisplayBinding(displayId, leaseId, incarnation)
        current = current.copy(
            displayId = displayId,
            windows = current.windows.map { it.copy(displayId = displayId) },
            elements = current.elements.map { it.copy(displayId = displayId) },
        )
        engine = buildEngine()
        return this
    }

    /** The lease is gone: the display stops being dispatchable immediately. */
    fun releaseVirtualDisplay() {
        bindings.clear()
        engine = buildEngine()
    }

    /** A different helper took the same display id: a new lease, and a new backend incarnation. */
    fun rebindVirtualDisplay(displayId: Int, leaseId: String, incarnation: String) {
        bindings[displayId] = dev.pocketagent.contracts.DisplayBinding(displayId, leaseId, incarnation)
        engine = buildEngine()
    }

    /** The link dropped: the display is still named, but nothing is observing it. */
    fun disconnectVirtualDisplay() {
        bindings.clear()
        engine = buildEngine()
    }

    /** The backend lost its stamp (invalidated) without the lease being released. */
    fun invalidateVirtualDisplayStamp() {
        current = current.copy(displayId = MAIN_DISPLAY_ID)
        engine = buildEngine()
    }

    /** Reconnect: the same display id, a new backend incarnation. */
    fun reconnectVirtualDisplay() {
        current = current.copy(incarnation = current.incarnation + "-2", generation = current.generation + 1)
        engine = buildEngine()
    }

    /** A tap request aimed at a display, for the binding tests. */
    fun sendTapOnDisplay(displayId: Int, actionId: String = "act-tap-d$displayId"): ActionRequest =
        sendTap(actionId = actionId).copy(target = sendTap(actionId = actionId).target.copy(displayId = displayId))

    /** Journal stages recorded for this world's task, in order. */
    fun stages(): List<Stage> = store.readAll().map { it.stage }

    /** The gate refusal reason for [request], or null when the request may proceed. */
    fun refusedReason(request: ActionRequest): String? = engine.submit(request).action.reason

    fun ownUiRequest(): ActionRequest = ActionRequest(
        actionId = "act-own-ui",
        toolCallId = "call-own-ui",
        observationGeneration = 1,
        target = ActionTarget("allow", OWN_PKG, 20, WindowType.ACCESSIBILITY_OVERLAY, ElementRole.BUTTON, "允许"),
        params = ActionParams.Tap,
        expectedEffect = null,
        deadline = clock.now() + 60_000,
    )

    fun snapshot(
        flow: FlowResult?,
        replay: TokenDecision? = null,
        tokenResult: TokenDecision? = null,
    ): ScenarioResult {
        val targetWindow = flow?.approval?.targetDigest?.windowId
        val other = inputBackend.requests.count { request ->
            targetWindow != null && request.target.windowId != targetWindow
        }
        return ScenarioResult(
            dispatches = inputBackend.requests.size,
            stages = store.readAll().filter { it.taskId == TASK_ID }.map { it.stage },
            finalState = engine.state,
            flow = flow,
            authCalls = authenticator.approvals.size,
            replay = replay,
            approval = flow?.approval,
            stopMetrics = engine.stopMetrics,
            observeCalls = observationBackend.calls,
            physicalInjections = inputBackend.physicalInjections,
            tokenResult = tokenResult,
            dispatchesToOtherWindow = other,
            wrongControlEvents = inputBackend.wrongControlEvents,
            stopElapsedMs = stopElapsedMs,
        )
    }

    fun consume(approval: Approval): TokenDecision =
        engine.tokens.consume(
            approval = approval,
            nowWall = clock.now(),
            nowElapsed = clock.elapsedRealtime(),
            epoch = 1L,
            targetDigest = approval.targetDigest,
            effectDigest = approval.effectDigest,
        )

    /** Runs [block] on a worker and waits for the enqueue barrier to be reached. */
    fun runToBarrier(entered: CountDownLatch, release: CountDownLatch, block: () -> Unit): Thread {
        onBeforeEnqueue = {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        return Thread(block).apply { start() }
    }
}
