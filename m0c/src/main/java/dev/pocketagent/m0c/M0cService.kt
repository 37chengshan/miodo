package dev.pocketagent.m0c

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.EngineHooks
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.TaskState
import dev.pocketagent.journal.JsonlJournalStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * M0-C device glue: accessibility observation/input, capsule placeholder,
 * ApprovalActivity authenticator, scripted plan runner, journal/fault hooks.
 *
 * Engine work runs on a plan thread; UI and accessibility snapshots hop to the
 * main thread through [onMain].
 */
class M0cService : AccessibilityService() {
    private object WallClock : Clock {
        override fun now(): Long = System.currentTimeMillis()
        override fun elapsedRealtime(): Long = android.os.SystemClock.elapsedRealtime()
    }

    companion object {
        const val TAG = "M0C"
        const val TARGET_PKG = "dev.pocketagent.m0target"
        const val ACTION_CMD = "dev.pocketagent.m0c.CMD"
        const val OWN_PKG = "dev.pocketagent.m0c"

        @Volatile
        var instance: M0cService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    lateinit var paths: M0Paths
        private set
    lateinit var recorder: E2eRecorder
        private set
    lateinit var capsuleUi: CapsuleApprovalUi
        private set
    lateinit var authenticator: AndroidAuthenticator
        private set

    val windowManager: WindowManager
        get() = getSystemService(WINDOW_SERVICE) as WindowManager

    @Volatile
    var currentEngine: ApprovalEngine? = null
        private set
    @Volatile
    private var currentScenario: String? = null

    val currentScenarioName: String?
        get() = currentScenario
    @Volatile
    private var currentNonce: String? = null
    @Volatile
    var currentTaskId: String? = null
        private set
    @Volatile
    private var planThread: Thread? = null
    @Volatile
    private var e11FlowRecorded = false

    override fun onCreate() {
        super.onCreate()
        paths = M0Paths(this)
        recorder = E2eRecorder(paths.e2e)
        capsuleUi = CapsuleApprovalUi(this)
        authenticator = AndroidAuthenticator(this, capsuleUi)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(
            TAG,
            "svc-connected pkg=$packageName pid=${android.os.Process.myPid()} " +
                "canRetrieve=${serviceInfo?.canRetrieveWindowContent} flags=${serviceInfo?.flags}",
        )
        recorder.record("svc-connected", mapOf("pid" to android.os.Process.myPid()))
        Thread({ recoverIfNeeded() }, "m0c-recovery").start()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val event = event ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Log.i(TAG, "fg-event pkg=${event.packageName} cls=${event.className}")
        }
    }

    override fun onInterrupt() {
        Log.i(TAG, "svc-interrupt")
    }

    override fun onDestroy() {
        Log.i(TAG, "svc-destroy")
        authenticator.abortPending()
        ApprovalActivity.finishCurrent()
        capsuleUi.destroy()
        instance = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var value: T? = null
        var failure: Throwable? = null
        mainHandler.post {
            try {
                value = block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(8, TimeUnit.SECONDS)) {
            throw IllegalStateException("main-thread call timed out")
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    // ---------------------------------------------------------------- observation

    fun captureAppWindows(): List<CapturedWindow> =
        onMain {
            val result = mutableListOf<CapturedWindow>()
            val all = runCatching { windows }.getOrNull().orEmpty()
            for (window in all.sortedBy { it.layer }) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = runCatching { window.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString() ?: continue
                if (pkg == packageName) continue
                result += CapturedWindow(
                    pkg = pkg,
                    windowId = window.id,
                    layer = window.layer,
                    active = window.isActive || window.isFocused,
                    elements = collectElements(root, window.id, pkg),
                )
            }
            result
        }

    private fun collectElements(
        root: AccessibilityNodeInfo,
        windowId: Int,
        rootPkg: String,
    ): List<Element> {
        val out = mutableListOf<Element>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, String>>()
        stack.addLast(root to "")
        var visits = 0
        while (stack.isNotEmpty() && visits < 600) {
            val (node, path) = stack.removeLast()
            visits++
            val pkg = node.packageName?.toString() ?: rootPkg
            if (pkg == packageName) continue
            val role = roleOf(node)
            val isEditor = role == ElementRole.EDIT_TEXT
            val hint = node.hintText?.toString()?.takeIf { it.isNotEmpty() }
            val rawText = node.text?.toString()?.takeIf { it.isNotEmpty() }
            val actualText = rawText.takeUnless { it == hint }
            val ownText = rawText ?: node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }
            val text = if (isEditor) {
                actualText ?: hint
            } else if (ownText != null) {
                ownText
            } else if (node.isClickable) {
                aggregateChildText(node, depth = 0)
            } else {
                null
            }
            val viewId = node.viewIdResourceName
            val visible = node.isVisibleToUser
            val actionable = node.isClickable || node.isEditable || role == ElementRole.EDIT_TEXT
            if (visible && (viewId != null || text != null || role == ElementRole.EDIT_TEXT)) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val ref = viewId ?: "path:$windowId:$path"
                out += Element(
                    ref = ref,
                    role = role,
                    label = text,
                    value = if (isEditor) (actualText ?: "") else null,
                    sensitive = node.isPassword,
                    pkg = pkg,
                    windowId = windowId,
                    bounds = Bounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                    visible = true,
                    actionable = actionable,
                )
            }
            for (index in node.childCount - 1 downTo 0) {
                val child = node.getChild(index) ?: continue
                val childPath = if (path.isEmpty()) index.toString() else "$path.$index"
                stack.addLast(child to childPath)
            }
        }
        return out
    }

    /** Aggregates descendant text/description onto an unlabeled clickable parent. */
    private fun aggregateChildText(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 8) return null
        val parts = mutableListOf<String>()
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            child.text?.toString()?.takeIf { it.isNotEmpty() }?.let { parts += it }
            child.contentDescription?.toString()?.takeIf { it.isNotEmpty() }?.let { parts += it }
            if (parts.size < 4) aggregateChildText(child, depth + 1)?.let { parts += it }
        }
        return parts.joinToString(" ").takeIf { it.isNotEmpty() }
    }

    private fun roleOf(node: AccessibilityNodeInfo): ElementRole {
        val cls = node.className?.toString().orEmpty()
        return when {
            cls.contains("EditText") -> ElementRole.EDIT_TEXT
            cls.contains("Button") -> ElementRole.BUTTON
            cls.contains("TextView") -> ElementRole.TEXT
            cls.contains("ImageView") -> ElementRole.IMAGE
            cls.contains("CheckBox") || cls.contains("Switch") -> ElementRole.CHECKBOX
            else -> ElementRole.OTHER
        }
    }

    fun resolveNode(target: dev.pocketagent.contracts.ActionTarget): AccessibilityNodeInfo? =
        onMain {
            val all = runCatching { windows }.getOrNull().orEmpty()
            for (window in all) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = runCatching { window.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString() ?: continue
                if (pkg == packageName) continue
                if (pkg != target.pkg) continue
                if (target.windowId > 0 && window.id != target.windowId) continue
                if (target.ref.startsWith("path:")) {
                    val parts = target.ref.split(":", limit = 3)
                    if (parts.size == 3 && window.id.toString() != parts[1]) continue
                    resolvePath(root, parts.getOrNull(2).orEmpty())?.let { return@onMain it }
                } else {
                    root.findAccessibilityNodeInfosByViewId(target.ref)
                        .firstOrNull { it.isVisibleToUser }
                        ?.let { return@onMain it }
                }
            }
            null
        }

    private fun resolvePath(root: AccessibilityNodeInfo, path: String): AccessibilityNodeInfo? {
        if (path.isEmpty()) return root
        var node: AccessibilityNodeInfo = root
        for (part in path.split('.')) {
            val index = part.toIntOrNull() ?: return null
            node = node.getChild(index) ?: return null
        }
        return node
    }

    // -------------------------------------------------------------------- input

    fun performTap(
        node: AccessibilityNodeInfo,
        request: ActionRequest,
        sensitive: Boolean,
        canEnqueue: () -> Boolean,
        kind: String,
        hideIme: Boolean = true,
        refreshTarget: dev.pocketagent.contracts.ActionTarget? = request.target,
        refreshNode: (() -> AccessibilityNodeInfo?)? = null,
    ): ActionResult {
        if (hideIme && sensitive && imeVisible()) {
            Log.i(TAG, "prepare-tap hide-ime request=${request.actionId}")
            if (!canEnqueue()) return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
            onMain { performGlobalAction(GLOBAL_ACTION_BACK) }
            repeat(6) {
                if (!canEnqueue()) return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
                Thread.sleep(50)
            }
        }
        if (!settleBeforeEnqueue(canEnqueue)) {
            return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
        }
        var current = (refreshNode?.invoke() ?: refreshTarget?.let { resolveNode(it) }) ?: node
        val deadline = android.os.SystemClock.uptimeMillis() + 1800L
        var targetBounds: Rect? = null
        while (android.os.SystemClock.uptimeMillis() <= deadline) {
            if (!canEnqueue()) return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
            val bounds = Rect()
            current.getBoundsInScreen(bounds)
            Log.i(TAG, "tap-bounds request=${request.actionId} rect=$bounds")
            if (isOnScreen(bounds)) {
                targetBounds = bounds
                break
            }
            Thread.sleep(100)
            current = when {
                refreshNode != null -> refreshNode.invoke() ?: current
                refreshTarget != null -> resolveNode(refreshTarget) ?: current
                else -> current
            }
        }
        val bounds = targetBounds
            ?: return ActionResult(ActionStatus.NOT_DISPATCHED, "bounds_unavailable")
        if (!canEnqueue()) return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
        return dispatchTapAt(
            x = bounds.exactCenterX(),
            y = bounds.exactCenterY(),
            request = request,
            sensitive = sensitive,
            canEnqueue = canEnqueue,
            kind = kind,
            fallbackNode = if (sensitive) null else current,
        )
    }

    fun performTapAt(
        x: Int,
        y: Int,
        request: ActionRequest,
        sensitive: Boolean,
        canEnqueue: () -> Boolean,
    ): ActionResult {
        if (!isOnScreen(Rect(x, y, x + 1, y + 1))) {
            return ActionResult(ActionStatus.NOT_DISPATCHED, "point_offscreen")
        }
        if (!settleBeforeEnqueue(canEnqueue)) {
            return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
        }
        return dispatchTapAt(
            x = x.toFloat(),
            y = y.toFloat(),
            request = request,
            sensitive = sensitive,
            canEnqueue = canEnqueue,
            kind = "tap_xy",
            fallbackNode = null,
        )
    }

    private fun dispatchTapAt(
        x: Float,
        y: Float,
        request: ActionRequest,
        sensitive: Boolean,
        canEnqueue: () -> Boolean,
        kind: String,
        fallbackNode: AccessibilityNodeInfo?,
    ): ActionResult {
        if (!canEnqueue()) return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        val latch = CountDownLatch(1)
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val sent = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    val delay = FaultHooks.gestureCallbackDelayMs
                    if (delay > 0L) {
                        mainHandler.postDelayed({
                            completed.set(true)
                            latch.countDown()
                        }, delay)
                    } else {
                        completed.set(true)
                        latch.countDown()
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    latch.countDown()
                }
            },
            mainHandler,
        )
        Log.i(TAG, "gesture-tap request=${request.actionId} kind=$kind x=$x y=$y sent=$sent sensitive=$sensitive")
        if (sent) {
            recordPhysicalEvent(request, kind, sensitive)
            latch.await(2500, TimeUnit.MILLISECONDS)
            return if (completed.get()) {
                ActionResult(ActionStatus.COMPLETED, "gesture_completed")
            } else {
                // Event may have been accepted; never inject a second time.
                ActionResult(ActionStatus.UNKNOWN, "gesture_ack_missing")
            }
        }
        if (!sensitive && fallbackNode != null) {
            Log.i(TAG, "gesture-not-enqueued fallback ACTION_CLICK request=${request.actionId}")
            val clicked = fallbackNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (clicked) recordPhysicalEvent(request, "action_click", sensitive)
            return if (clicked) {
                ActionResult(ActionStatus.COMPLETED, "action_click")
            } else {
                ActionResult(ActionStatus.NOT_DISPATCHED, "action_click_failed")
            }
        }
        return ActionResult(ActionStatus.NOT_DISPATCHED, "gesture_not_enqueued")
    }

    private fun recordPhysicalEvent(request: ActionRequest, kind: String, sensitive: Boolean) {
        recorder.record(
            "physical-event",
            mapOf(
                "scenario" to currentScenario,
                "actionId" to request.actionId,
                "kind" to kind,
                "sensitive" to sensitive,
            ),
        )
        Log.i(TAG, "physical-event request=${request.actionId} kind=$kind sensitive=$sensitive")
    }

    /** Cancellable settle after finish()/IME resize; no physical event yet. */
    private fun settleBeforeEnqueue(canEnqueue: () -> Boolean): Boolean {
        repeat(10) {
            if (!canEnqueue()) return false
            Thread.sleep(40)
        }
        return canEnqueue()
    }

    private fun imeVisible(): Boolean = onMain {
        runCatching { windows }.getOrNull().orEmpty()
            .any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }

    private fun isOnScreen(bounds: Rect): Boolean {
        val screen = windowManager.currentWindowMetrics.bounds
        return bounds.width() > 0 &&
            bounds.height() > 0 &&
            bounds.left >= screen.left &&
            bounds.top >= screen.top &&
            bounds.right <= screen.right &&
            bounds.bottom <= screen.bottom
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        return ok
    }

    /** Hides the soft keyboard when it would cover the target view. */
    fun dismissImeIfVisible() {
        val visible = onMain {
            runCatching { windows }.getOrNull().orEmpty()
                .any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }
        if (visible) {
            Log.i(TAG, "dismiss-ime")
            onMain { performGlobalAction(GLOBAL_ACTION_BACK) }
            Thread.sleep(300)
        }
    }

    fun performEditorAction(
        node: AccessibilityNodeInfo,
        request: ActionRequest,
        sensitive: Boolean,
        canEnqueue: () -> Boolean,
    ): ActionResult {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        var imeAction: AccessibilityNodeInfo? = null
        repeat(10) {
            if (!canEnqueue()) return ActionResult(ActionStatus.NOT_DISPATCHED, "cancelled_before_enqueue")
            imeAction = findImeActionNode()
            if (imeAction == null) Thread.sleep(100)
        }
        val key = imeAction
        if (key != null) {
            val result = performTap(
                node = key,
                request = request,
                sensitive = sensitive,
                canEnqueue = canEnqueue,
                kind = "ime-key",
                hideIme = false,
                refreshTarget = null,
                refreshNode = { findImeActionNode() },
            )
            if (result.status != ActionStatus.NOT_DISPATCHED || sensitive) return result
        } else if (sensitive) {
            return ActionResult(ActionStatus.NOT_DISPATCHED, "ime_action_unavailable")
        }
        if (!sensitive) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (node.performAction(actionImeEnter)) {
                recordPhysicalEvent(request, "ime_enter", sensitive = false)
                return ActionResult(ActionStatus.COMPLETED, "ime_enter")
            }
        }
        return ActionResult(ActionStatus.NOT_DISPATCHED, "ime_action_unavailable")
    }

    private fun findImeActionNode(): AccessibilityNodeInfo? =
        onMain {
            for (window in runCatching { windows }.getOrNull().orEmpty()) {
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val root = runCatching { window.root }.getOrNull() ?: continue
                findImeActionIn(root, 0)?.let { return@onMain it }
            }
            null
        }

    private fun findImeActionIn(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 12) return null
        val viewId = node.viewIdResourceName.orEmpty()
        val label = (node.contentDescription?.toString() ?: node.text?.toString()).orEmpty()
        val normalized = label.trim().lowercase()
        val looksLikeSend = viewId.endsWith(":id/key_pos_ime_action") ||
            normalized in setOf("send", "发送", "search", "搜索", "done", "完成", "go", "前往", "next", "下一步")
        if (looksLikeSend && node.isClickable) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findImeActionIn(child, depth + 1)?.let { return it }
        }
        return null
    }

    private val actionImeEnter: Int by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java
                .getField("ACTION_IME_ENTER")
                .getInt(null)
        }.getOrDefault(0x01000000)
    }

    // ---------------------------------------------------------------- lifecycle

    fun newEngine(taskId: String, waitForTarget: Boolean = true): ApprovalEngine {
        val config = EngineConfig(
            taskId = taskId,
            ownPackage = packageName,
            targetPackage = TARGET_PKG,
            epoch = 1L,
            approvalTtlMillis = 120_000L,
            recipientRef = "$TARGET_PKG:id/title",
        )
        val store: JournalStore = HookedJournalStore(JsonlJournalStore(paths.journal))
        return ApprovalEngine(
            config = config,
            observationBackend = DeviceObservationBackend(this, TARGET_PKG, waitForTarget),
            inputBackend = DeviceInputBackend(this),
            authenticator = authenticator,
            clock = WallClock,
            store = store,
            hooks = EngineHooks.NONE,
        )
    }

    fun startApprovalActivity(approval: Approval) {
        val intent = Intent(this, ApprovalActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra("approvalId", approval.approvalId)
            putExtra("recipient", approval.effectDigest.recipient)
            putExtra("body", approval.effectDigest.body)
            putExtra("targetPkg", approval.action.target.pkg)
        }
        onMain { startActivity(intent) }
    }

    fun startDemoActivity() {
        val intent = Intent(this, ApprovalActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra("approvalId", "demo")
            putExtra("demo", true)
        }
        Log.i(TAG, "uidemo-start-activity")
        startActivity(intent)
    }

    fun finishApprovalActivity() {
        ApprovalActivity.finishCurrent()
    }

    fun noteTargetObservable() {
        val finishNanos = ApprovalSession.consumeFinishNanos() ?: return
        val latencyMs = (System.nanoTime() - finishNanos) / 1_000_000.0
        recorder.record(
            "finish-latency",
            mapOf(
                "scenario" to (currentScenario ?: "unknown"),
                "finishToTargetMs" to latencyMs,
            ),
        )
        Log.i(TAG, "finish-to-target ms=$latencyMs scenario=$currentScenario")
    }

    fun recordStopMetrics(reason: String) {
        val engine = currentEngine ?: return
        val metrics = engine.stopMetrics
        recorder.record(
            "metrics",
            mapOf(
                "scenario" to (currentScenario ?: "unknown"),
                "reason" to reason,
                "stopAcceptedLatencyMs" to metrics.acceptedLatencyMillis,
                "dispatchesAfterStop" to metrics.dispatchesAfterStop,
                "inFlightFinishMs" to metrics.inFlightFinishMillis,
            ),
        )
    }

    fun afterPlan(taskId: String, state: TaskState) {
        val active = paths.readActiveTask()
        val resolved = when (state) {
            TaskState.COMPLETED, TaskState.STOPPED, TaskState.IDLE -> true
            else -> false
        }
        if (resolved && active?.optString("taskId") == taskId) {
            paths.clearActiveTask()
        }
        recorder.record("plan-done", mapOf("taskId" to taskId, "state" to state.name, "durable" to !resolved))
    }

    // ------------------------------------------------------------------- recovery

    private fun recoverIfNeeded() {
        val active = paths.activeTask
        if (!active.exists()) return
        val activeJson = paths.readActiveTask()
        val taskId = activeJson?.optString("taskId")?.takeIf { it.isNotBlank() }
        val scenario = activeJson?.optString("scenario")?.takeIf { it.isNotBlank() }
        if (taskId.isNullOrEmpty()) return
        Log.i(TAG, "recovery-start taskId=$taskId scenario=$scenario")
        val stubAuth = object : Authenticator {
            override fun requestAuth(approval: Approval): AuthResult {
                Log.e(TAG, "recovery-unexpected-auth ${approval.approvalId}")
                return AuthResult.FAIL
            }
        }
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = taskId,
                ownPackage = packageName,
                targetPackage = TARGET_PKG,
                epoch = 1L,
                approvalTtlMillis = 120_000L,
                recipientRef = "$TARGET_PKG:id/title",
            ),
            observationBackend = DeviceObservationBackend(this, TARGET_PKG, waitForTarget = true),
            inputBackend = DeviceInputBackend(this),
            authenticator = stubAuth,
            clock = WallClock,
            store = HookedJournalStore(JsonlJournalStore(paths.journal)),
            hooks = EngineHooks.NONE,
        )
        val outcome = runCatching { engine.recover() }
        outcome.onSuccess { recovered ->
            Log.i(TAG, "recovery-done taskId=$taskId state=${recovered.state} stage=${recovered.record.stage.wire}")
            recorder.record(
                "recovery",
                mapOf(
                    "taskId" to taskId,
                    "state" to recovered.state.name,
                    "stage" to recovered.record.stage.wire,
                    "disposition" to recovered.record.disposition.name,
                ),
            )
            recorder.record(
                "flow-end",
                mapOf(
                    "scenario" to scenario,
                    "state" to recovered.state.name,
                    "status" to "RECOVERED",
                    "reason" to "recovery",
                    "taskId" to taskId,
                ),
            )
            if (recovered.state == TaskState.COMPLETED) active.delete()
        }.onFailure { failure ->
            Log.e(TAG, "recovery-failed taskId=$taskId", failure)
            recorder.record(
                "recovery-error",
                mapOf("taskId" to taskId, "message" to failure.toString()),
            )
        }
    }

    // ------------------------------------------------------------------- commands

    fun startScenario(
        scenario: String,
        nonce: String,
        fault: String?,
        barrier: Boolean = false,
        delayGestureMs: Long = 0L,
    ) {
        if (planThread?.isAlive == true) {
            recorder.record("command-rejected", mapOf("reason" to "plan_running"))
            return
        }
        FaultHooks.clear()
        paths.truncateJournal()
        paths.truncateE2e()
        recorder.reset()
        e11FlowRecorded = false
        val taskId = "t5b-$scenario-$nonce"
        val barrierAction = if (scenario.contains("ime")) {
            "$scenario-ime-$nonce"
        } else {
            "$scenario-send-$nonce"
        }
        FaultHooks.configure(fault, barrier, delayGestureMs, barrierAction)
        FaultHooks.onBarrier = {
            recorder.record("claim-held", mapOf("scenario" to scenario))
        }
        ApprovalActivity.finishCurrent()
        capsuleUi.hide()
        currentTaskId = taskId
        paths.writeActiveTask(taskId, scenario, nonce)
        currentScenario = scenario
        currentNonce = nonce
        recorder.record(
            "scenario-start",
            mapOf("scenario" to scenario, "nonce" to nonce, "fault" to fault, "taskId" to taskId),
        )
        val engine = newEngine(taskId)
        currentEngine = engine
        val plan = ScriptedPlan(this, engine, scenario, nonce, taskId)
        planThread = Thread({ plan.run() }, "m0c-plan-$scenario").apply { start() }
        Log.i(TAG, "scenario-started $scenario nonce=$nonce fault=$fault")
    }

    fun debugStop() {
        Log.i(TAG, "cmd-stop")
        currentEngine?.stop()
        authenticator.abortPending()
        finishApprovalActivity()
        capsuleUi.hide()
        recordStopMetrics("debug-stop")
        if (currentScenario == "E11-own-ui-not-observable" && !e11FlowRecorded) {
            e11FlowRecorded = true
            recorder.record(
                "flow-end",
                mapOf(
                    "scenario" to currentScenario,
                    "state" to (currentEngine?.state?.name ?: "IDLE"),
                    "status" to "STOPPED",
                    "reason" to "uidemo-stop",
                    "taskId" to currentTaskId,
                ),
            )
        }
    }

    fun debugObserve() {
        val observation = DeviceObservationBackend(
            service = this,
            targetPkg = TARGET_PKG,
            waitForTarget = false,
            timeoutMillis = 0,
        ).observe("debug-${System.currentTimeMillis()}", 1L)
        val windows = JSONArray()
        observation.windows.forEach { window ->
            windows.put(
                JSONObject()
                    .put("pkg", window.pkg)
                    .put("type", window.type.name)
                    .put("ownedByUs", window.ownedByUs),
            )
        }
        val elements = JSONArray()
        observation.elements.forEach { element ->
            elements.put(
                JSONObject()
                    .put("ref", element.ref)
                    .put("role", element.role.name)
                    .put("label", element.label)
                    .put("pkg", element.pkg),
            )
        }
        val ownPresent = observation.windows.any { it.pkg == packageName } ||
            observation.elements.any { it.pkg == packageName }
        recorder.record(
            "observation",
            mapOf(
                "windows" to windows,
                "elements" to elements,
                "elementCount" to observation.elements.size,
                "ownPkgPresent" to ownPresent,
                "ownPkg" to packageName,
            ),
        )
        Log.i(TAG, "debug-observe windows=${windows.length()} elements=${elements.length()} ownPresent=$ownPresent")
    }

    fun debugWindows() {
        val rows = JSONArray()
        onMain {
            for (window in runCatching { windows }.getOrNull().orEmpty()) {
                val root = runCatching { window.root }.getOrNull()
                val pkg = root?.packageName?.toString()
                val elements = JSONArray()
                if (root != null && pkg != null) {
                    collectElements(root, window.id, pkg).forEach { element ->
                        elements.put(
                            JSONObject()
                                .put("ref", element.ref)
                                .put("role", element.role.name)
                                .put("label", element.label)
                                .put("bounds", "${element.bounds.left},${element.bounds.top},${element.bounds.right},${element.bounds.bottom}")
                                .put("actionable", element.actionable),
                        )
                    }
                }
                rows.put(
                    JSONObject()
                        .put("type", window.type)
                        .put("pkg", pkg)
                        .put("active", window.isActive)
                        .put("focused", window.isFocused)
                        .put("elements", elements),
                )
            }
        }
        recorder.record("windows-dump", mapOf("windows" to rows))
        Log.i(TAG, "windows-dump windows=${rows.length()}")
    }

    fun debugOwnUi() {
        val taskId = "ownui-${System.currentTimeMillis()}"
        val throwingObservation = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation =
                error("own-ui must be rejected before observation")
        }
        val noDispatch = object : InputBackend {
            override fun dispatch(
                request: ActionRequest,
                sensitive: Boolean,
                policy: dev.pocketagent.contracts.InputPolicy,
                canEnqueue: () -> Boolean,
            ): ActionResult = ActionResult(ActionStatus.UNKNOWN, "must_not_dispatch")
        }
        val stubAuth = object : Authenticator {
            override fun requestAuth(approval: Approval): AuthResult = AuthResult.CANCEL
        }
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = taskId,
                ownPackage = packageName,
                targetPackage = TARGET_PKG,
                epoch = 1L,
                approvalTtlMillis = 60_000L,
            ),
            observationBackend = throwingObservation,
            inputBackend = noDispatch,
            authenticator = stubAuth,
            clock = WallClock,
            store = HookedJournalStore(JsonlJournalStore(paths.journal)),
        )
        val now = System.currentTimeMillis()
        val request = ActionRequest(
            actionId = "ownui-probe-$now",
            toolCallId = "ownui-tool-$now",
            observationGeneration = 1,
            target = ActionTarget(
                ref = "capsule-allow",
                pkg = packageName,
                windowId = 0,
                windowType = WindowType.ACCESSIBILITY_OVERLAY,
                role = ElementRole.BUTTON,
                label = "Allow",
            ),
            params = ActionParams.Tap,
            expectedEffect = EffectDigests.compute("测试收件人", "own-ui-probe"),
            deadline = now + 60_000,
        )
        val result = runCatching { engine.submit(request) }
        result.onSuccess { flow ->
            recorder.record(
                "ownui",
                mapOf(
                    "status" to flow.action.status.name,
                    "reason" to flow.action.reason,
                    "state" to flow.state.name,
                    "taskId" to taskId,
                ),
            )
            Log.i(TAG, "ownui result status=${flow.action.status} reason=${flow.action.reason}")
        }.onFailure { failure ->
            recorder.record("ownui", mapOf("error" to failure.toString()))
            Log.e(TAG, "ownui-failed", failure)
        }
    }

    fun debugUiDemo() {
        currentScenario = "E11-own-ui-not-observable"
        e11FlowRecorded = false
        recorder.record("uidemo-request")
        val actions = object : ApprovalActions {
            override fun allow() {
                Log.i(TAG, "uidemo-allow")
            }

            override fun deny() {
                Log.i(TAG, "uidemo-deny")
            }

            override fun stop() {
                Log.i(TAG, "uidemo-stop")
            }
        }
        onMain {
            capsuleUi.showDemo("demo", actions)
            startDemoActivity()
        }
    }

    fun debugClear() {
        FaultHooks.clear()
        paths.truncateJournal()
        paths.truncateE2e()
        paths.clearActiveTask()
        recorder.reset()
        currentScenario = null
        e11FlowRecorded = false
        recorder.record("cleared")
        capsuleUi.hide()
        ApprovalActivity.finishCurrent()
    }

    fun handleDebugCommand(command: String?, intent: Intent) {
        when (command) {
            "start" -> startScenario(
                scenario = intent.getStringExtra("scenario") ?: "E1-happy-button",
                nonce = intent.getStringExtra("nonce") ?: System.currentTimeMillis().toString(),
                fault = intent.getStringExtra("fault"),
                barrier = intent.getBooleanExtra("barrier", false) ||
                    intent.getStringExtra("barrier") == "dispatched",
                delayGestureMs = intent.getStringExtra("delayGesture")?.toLongOrNull() ?: 0L,
            )

            "stop" -> debugStop()
            "release" -> FaultHooks.releaseBarrier()
            "observe" -> debugObserve()
            "windows" -> debugWindows()
            "ownui" -> debugOwnUi()
            "uidemo" -> debugUiDemo()
            "clear" -> debugClear()
            "metrics" -> recordStopMetrics("manual")
            "allow" -> authenticator.allow()
            "deny" -> authenticator.deny()
            "finish-activity" -> finishApprovalActivity()
            "status" -> recorder.record(
                "status",
                mapOf(
                    "service" to (instance != null),
                    "scenario" to currentScenario,
                    "state" to currentEngine?.state?.name,
                ),
            )

            else -> Log.i(TAG, "cmd-unknown command=$command")
        }
    }
}
