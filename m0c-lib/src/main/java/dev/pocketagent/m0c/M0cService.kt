package dev.pocketagent.m0c

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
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
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.CredentialFields
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.engine.AdmissionHooks
import dev.pocketagent.engine.ContentVersionTracker
import dev.pocketagent.engine.EngineHooks
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.ServiceFlight
import dev.pocketagent.engine.TaskState
import dev.pocketagent.m0c.display.ArmPolicy
import dev.pocketagent.m0c.display.OemLaunchLanding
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
    object WallClock : Clock {
        override fun now(): Long = System.currentTimeMillis()
        override fun elapsedRealtime(): Long = android.os.SystemClock.elapsedRealtime()
    }

    companion object {
        const val TAG = "M0C"
        private val LET_THROUGH = Any()
        private const val LET_THROUGH_MS = 6_500L

        /** A lost answer ends the run, so a slow phone gets time to give it: 2.5 s was not enough on a busy 5560. */
        private const val GESTURE_ACK_MS = 5_000L
        private const val LET_THROUGH_SETTLE_MS = 34L

        /**
         * The platform's minimum between two screenshots (`ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`, API 34).
         *
         * Measured behaviour is "a second shot inside the interval is refused, not queued". One retry after a little
         * more than the documented second is bounded: a run that needs two pictures in one step pays for it once, and
         * a platform that refuses everything is not turned into a retry loop.
         */
        private const val SCREENSHOT_RETRY_MS = 1_100L

        /**
         * How long an API 33 display screenshot waits after the capsule is hidden.
         *
         * A visibility change reaches the window in the next traversal; two vsyncs at 60 Hz are ~34 ms, and this
         * leaves room for a janky frame. Hiding and shooting in the same breath is how a picture of the ball came
         * back on the old path.
         */
        private const val BALL_HIDE_SETTLE_MS = 120L
        const val TARGET_PKG = "dev.pocketagent.m0target"
        const val INBOX_ACTIVITY = ".inbox.InboxActivity"
        /** In the merged Miodo APK the inbox lives in our own package but a separate process/task. */
        const val TARGET_PROCESS = "dev.pocketagent.appui.proto:inbox"
        const val ACTION_CMD = "dev.pocketagent.m0c.CMD"
        const val OWN_PKG = "dev.pocketagent.m0c"

        /** Where the helper dex is pushed. A path the shell can read and a task cannot race us on. */
        const val HELPER_JAR_PATH = "/data/local/tmp/pa-helper.jar"
        /** The same helper dex, pushed for the atms launch path. */
        const val LAUNCH_ASSET = "pa-helper.jar"
        /** How long a cold start may take to show up in the platform's own front-window report. */
        /** The one refusal that is not a failure: the owner has the app in front of them. */
        const val LAUNCH_IN_USE_ON_MAIN = "in_use_on_main"

        const val LANDING_DEADLINE_MS = 8_000L
        private const val OEM_PROMPT_GRACE_MS = 10_000L

        /** One read of the front window costs a dump; 250 ms turns eight of them into a patient wait. */
        const val LANDING_POLL_MS = 250L

        /** One cheap round trip to ask "is this shell still there". */
        const val PROBE_TIMEOUT_MS = 3_000

        /** The helper dex inside our own assets; built by `:m0c-lib:buildHelperDex`. */
        const val HELPER_ASSET = "pa-helper.jar"

        /** A tap: long enough for the platform to see a touch, short enough never to be a hold. */
        const val TAP_MS = 60L

        /**
         * A long press: above the platform's ~500 ms long-press timeout, and inside its 60 s gesture ceiling.
         *
         * 900 ms: measurable above the timeout on a loaded phone, and short enough that a self-check does not feel
         * like a hang.
         */
        const val LONG_PRESS_MS = 900L

        /** Gap between the two strokes of a double-tap: well inside Android's 300 ms double-tap window. */
        const val DOUBLE_TAP_GAP_MS = 120L

        private const val MIN_MS = 1L
        private const val MAX_MS = 60_000L

        /**
         * The range a swipe's own duration must sit in.
         *
         * Below [SWIPE_MIN_MS] the platform delivers the stroke as a tap (its own tap timeout is ~100 ms), and above
         * [SWIPE_MAX_MS] the app under the finger sees a long press instead of a move. Both would silently be a
         * different gesture from the one the model asked for, which is exactly what a clamp should prevent.
         */
        /** How many nodes one scroll-fallback scan may visit: a page, not a pathological tree. */
        private const val SCROLL_SCAN_LIMIT = 4_000

        private const val SWIPE_MIN_MS = 120L
        private const val SWIPE_MAX_MS = 3_000L

        @Volatile
        var instance: M0cService? = null
            private set

    }

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var agentPackage: String? = null
    private val contentVersions = ContentVersionTracker()
    val eventHub = dev.pocketagent.engine.AccessibilityEventHub()
    private val windowDisplayIds = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile
    private var foregroundStateChangedNanos: Long = 0L

    /**
     * When this service last connected, in elapsed-realtime nanos.
     *
     * The window list is empty for a moment after a reconnect — the platform has not pushed anything yet — and a
     * diagnostic that says "empty" without saying "connected 200 ms ago" sends the reader looking for the wrong
     * bug. That distinction cost a whole device session on 2026-11-20.
     */
    @Volatile
    private var connectedAtNanos: Long = 0L

    /**
     * Whether the platform had handed over the service configuration when `onServiceConnected` ran.
     *
     * On the device (5560, 2026-11-21 02:19) the answer was no: the service was connected (`connected=75815ms`)
     * and every read was empty with `flags=-1`, because `serviceInfo` was null at that moment — and `windows` is
     * empty without it. `AccessibilityService.getServiceInfo()` is allowed to be null that early; keeping the
     * null forever is what turned a moment into a dead instance.
     */
    @Volatile
    private var configSeen = false
    @Volatile
    private var authReturnedNanos: Long = 0L
    val serviceSessionId: String = java.util.UUID.randomUUID().toString()
    val serviceFlight = ServiceFlight()
    lateinit var paths: M0Paths
        private set
    lateinit var recorder: E2eRecorder

    /**
     * The journal the running engine writes, kept here so the self-approval can record that it happened.
     *
     * Same instance the engine holds, so an `approval_auto` line lands in order with the gate's own lines instead
     * of in a second file. Replaced together with the engine at every scenario start.
     */
    @Volatile
    private var journalStore: JournalStore? = null
    fun journal(): JournalStore? = journalStore

    lateinit var capsuleUi: BallApprovalUi
        private set
    val capsuleHost: dev.pocketagent.m0c.ui.CapsuleHostBridge
        get() = capsuleUi.bridge
    private val lastAppPackageByDisplay = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val escapedSingleTaskPackages = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val takeoverPackagesByTaskId = java.util.concurrent.ConcurrentHashMap<Int, Pair<String, Int>>()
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
    private var obsPauseAt = 0
    private var obsCallCount = 0
    private var obsPauseAfterAuthArmed = false
    private var authReturnedForPause = false
    private var obsPauseLatch: java.util.concurrent.CountDownLatch? = null

    override fun onCreate() {
        super.onCreate()
        paths = M0Paths(this)
        recorder = E2eRecorder(paths.e2e)
        capsuleUi = BallApprovalUi(this)
        authenticator = AndroidAuthenticator(this, capsuleUi)
        // F2: the raw→filtered→prompt alignment is a debug artefact, exactly like `model-trace.jsonl`: it holds every
        // node of every screen the agent read, which is private screen content and must not exist in a build the
        // owner installs. A non-debuggable app keeps the null sink and writes nothing.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            observeTrace = ObserveTrace(java.io.File(filesDir, ObserveTraceRecord.FILE_NAME))
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(
            TAG,
            "svc-connected pkg=$packageName pid=${android.os.Process.myPid()} " +
                "canRetrieve=${serviceInfo?.canRetrieveWindowContent} flags=${serviceInfo?.flags}",
        )
        connectedAtNanos = android.os.SystemClock.elapsedRealtimeNanos()
        contentVersions.onReceivedEvent("SERVICE_CONNECTED", null, windowKnown = false)
        // Subscribe the frozen K04 event families at runtime as well as in XML;
        // the platform config is authoritative but this keeps the two in sync.
        configSeen = serviceInfo != null
        // `?.apply` on a null receiver returns null, so this used to *assign* null over whatever was there and
        // make `serviceFlags()` -1 for the life of the process. Only touch it when it exists.
        serviceInfo?.apply {
            eventTypes = eventTypes or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_SELECTED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED or
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
        }
        recorder.record("svc-connected", mapOf("pid" to android.os.Process.myPid()))
        // VD-PROD-B: a pairing made in an earlier session is armed from here, on a worker thread. With no key
        // this does nothing at all, which is what keeps an unpaired phone quiet instead of logging failures.
        runCatching {
            dev.pocketagent.m0c.display.VdPairing.observeWith { event, fields -> recorder.record(event, fields) }
            dev.pocketagent.m0c.display.VdPairing.attachService(this)
        }
        // W1d: this connect is itself the evidence that the service is running, and it is the first moment a
        // repair's outcome can be checked. The care facade then owns the locks, the unlock gate and the mute
        // ledger for every run that follows.
        care = dev.pocketagent.m0c.care.DeviceCare.install(
            context = this,
            packageName = packageName,
            serviceClass = javaClass.name,
            shell = { shellTransport },
        ).also { it.publishAccessibility(listed = accessibilityListed(), connected = true) }
        Thread({ recoverIfNeeded() }, "m0c-recovery").start()
    }

    private fun resolveEventDisplayId(event: AccessibilityEvent): Int? {
        val winId = event.windowId
        if (winId >= 0) {
            windowDisplayIds[winId]?.let { return it }
        }
        val fromSource = runCatching { event.source?.window?.displayId }.getOrNull()
        if (fromSource != null && fromSource >= 0) {
            if (winId >= 0) windowDisplayIds[winId] = fromSource
            return fromSource
        }
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return MAIN_DISPLAY_ID
        return if (winId >= 0) MAIN_DISPLAY_ID else null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val event = event ?: return
        val receivedNanos = android.os.SystemClock.elapsedRealtimeNanos()
        val eventDisplayId = resolveEventDisplayId(event)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            foregroundStateChangedNanos = receivedNanos
        }
        val version = contentVersions.onReceivedEvent(
            type = event.eventType.toString(),
            packageName = event.packageName?.toString(),
            windowKnown = event.windowId >= 0,
            displayId = eventDisplayId,
        )
        recorder.record(
            "invalidation",
            mapOf(
                "type" to event.eventType,
                "pkg" to event.packageName?.toString(),
                "windowKnown" to (event.windowId >= 0),
                "displayId" to eventDisplayId,
                "contentVersion" to version,
                "receivedNanos" to receivedNanos,
                "publishedNanos" to android.os.SystemClock.elapsedRealtimeNanos(),
            ),
        )
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (event.packageName?.toString() == packageName) {
                noteOwnWindowActivity(event.windowId, event.className?.toString())
            }
            Log.i(TAG, "fg-event pkg=${event.packageName} cls=${event.className}")
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            runCatching { dev.pocketagent.m0c.display.PairingCodeReader.onAccessibilityEvent(this, event, eventDisplayId) }
        }
        if (eventHub.subscriberCount() > 0) {
            val kind = when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_WINDOWS_CHANGED -> dev.pocketagent.engine.AccessibilityEventHub.KIND_WINDOW
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> dev.pocketagent.engine.AccessibilityEventHub.KIND_NOTIFICATION
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                AccessibilityEvent.TYPE_VIEW_SCROLLED,
                AccessibilityEvent.TYPE_VIEW_FOCUSED,
                AccessibilityEvent.TYPE_VIEW_SELECTED,
                AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> dev.pocketagent.engine.AccessibilityEventHub.KIND_CONTENT
                else -> null
            }
            if (kind != null) {
                val pkg = event.packageName?.toString()
                val secret = event.isPassword || (pkg != null && dev.pocketagent.engine.AppBlocklist.blocked(pkg))
                val text = if (secret) {
                    null
                } else {
                    event.text
                        ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                        ?.joinToString(" ")
                        ?.takeIf(String::isNotEmpty)
                        ?: event.contentDescription?.toString()?.trim()?.takeIf(String::isNotEmpty)
                }?.take(512)
                eventHub.publish(
                    dev.pocketagent.engine.AccessibilitySignal(
                        kind = kind,
                        type = AccessibilityEvent.eventTypeToString(event.eventType),
                        packageName = pkg,
                        text = text,
                        atMs = System.currentTimeMillis(),
                        displayId = eventDisplayId,
                    ),
                )
            }
        }
    }

    override fun onInterrupt() {
        contentVersions.onReceivedEvent("INTERRUPT", null, windowKnown = false)
        Log.i(TAG, "svc-interrupt")
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        contentVersions.onReceivedEvent("CONFIGURATION", null, windowKnown = false)
        super.onConfigurationChanged(newConfig)
    }

    fun currentContentVersion(): Long = contentVersions.current()

    fun currentContentVersion(displayId: Int): Long = contentVersions.currentForDisplay(displayId)

    /**
     * After a foreground window transition, require observed geometry to remain
     * unchanged for a short stability window before admitting it. This covers
     * the approval activity -> target slide transition; it is an observation
     * requirement, not a fixed delay before dispatch.
     */
    fun displayWidth(): Int = realDisplaySize().first

    fun displayHeight(): Int = realDisplaySize().second

    private fun realDisplaySize(): Pair<Int, Int> {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay
            .getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    fun observationStabilityMillis(): Long = 0L

    /** Target is the inbox ACTIVITY, not merely a package: our own chat/settings are never targets. */
    /** The target package: the standalone test app, or our own package when the inbox is bundled. */
    val targetPackage: String
        get() = if (inboxActivityClass() != null) packageName else TARGET_PKG

    /** The bundled inbox activity's real class name (its namespace differs from the app id). */
    fun inboxActivityClass(): String? = runCatching {
        packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_ACTIVITIES)
            .activities
            ?.map { it.name }
            ?.firstOrNull { it.endsWith(".inbox.InboxActivity") }
    }.getOrNull()

    /** Fully qualified component of the bundled inbox activity, or null when absent. */
    fun inboxComponent(): String? {
        val cls = inboxActivityClass() ?: return null
        return "$packageName/$cls"
    }

    /**
     * The inbox activity must declare its own task affinity (a dedicated one, not the
     * app default). Without it the inbox is not separable from our other tasks and the
     * engine keeps treating every own window as own UI.
     */
    fun inboxAffinityOk(): Boolean {
        val cls = inboxActivityClass() ?: return false
        val info = runCatching {
            packageManager.getActivityInfo(android.content.ComponentName(packageName, cls), 0)
        }.getOrNull() ?: return false
        val affinity = info.taskAffinity?.toString().orEmpty()
        return affinity.isNotBlank() && affinity != packageName
    }

    /**
     * Accessibility window id -> activity class for OUR windows, learned from
     * TYPE_WINDOW_STATE_CHANGED. This is the only reliable way to attribute one of our
     * windows to an activity: the window root is a FrameLayout and the window title is
     * the app label for every activity of the app.
     */
    private val ownWindowActivities = java.util.concurrent.ConcurrentHashMap<Int, String>()

    private fun noteOwnWindowActivity(windowId: Int, className: String?) {
        if (windowId < 0 || className.isNullOrBlank()) return
        // Store the fully qualified component: the whitelist is compared against
        // `pkg/cls`, while accessibility events carry the bare class name.
        val normalized = if (className.contains('/')) className else "$packageName/$className"
        ownWindowActivities[windowId] = normalized
    }

    /** Activity class attributed to one of our windows, or null when unknown (own UI). */
    private fun ownWindowActivity(windowId: Int): String? = ownWindowActivities[windowId]

    /**
     * Top activity of our own topmost task, as a component string. Used only as a fallback
     * attribution for the single *active* own window: bringing a task back to the front
     * (REORDER_TO_FRONT) does not always emit a new WINDOW_STATE_CHANGED, so the
     * event-learned map can lag behind. Non-active own windows are never attributed this
     * way, so background chat/settings windows stay own UI.
     */
    private fun ownTopTaskActivity(): String? = runCatching {
        val am = getSystemService(android.app.ActivityManager::class.java)
        am.appTasks.firstOrNull()?.taskInfo?.topActivity?.let {
            "${it.packageName}/${it.className}"
        }
    }.getOrNull()

    /** Resolve the activity of one of our windows; null means unknown (treated as own UI). */
    private fun resolveOwnWindowActivity(window: AccessibilityWindowInfo, active: Boolean): String? {
        ownWindowActivity(window.id)?.let { return it }
        if (!active) return null
        val top = ownTopTaskActivity() ?: return null
        val inbox = inboxComponent() ?: return null
        return if (top == inbox) top else null
    }


    fun isTargetForeground(): Boolean = captureAppWindows().any {
        it.active && (it.pkg == TARGET_PKG || (it.pkg == packageName && it.inboxWindow))
    }

    fun noteAuthReturned() {
        synchronized(this) { authReturnedForPause = true }
    }

    /**
     * Whether an authentication has returned at least once since the last pause.
     *
     * Read-only, for tests: the "pause between app and IME" scenario arms on this flag, so a hands-off run that
     * forgot to set it would silently skip that scenario instead of failing it.
     */
    fun authReturnedSeen(): Boolean = synchronized(this) { authReturnedForPause }

    fun pauseBetweenAppAndIme() {
        val shouldPause: Boolean
        synchronized(this) {
            obsCallCount++
            shouldPause = (obsPauseAfterAuthArmed && authReturnedForPause) ||
                (obsPauseAt > 0 && obsCallCount == obsPauseAt)
            if (shouldPause) {
                obsPauseAfterAuthArmed = false
                authReturnedForPause = false
            }
        }
        if (shouldPause) {
            recorder.record("obs-bracket-held", mapOf("scenario" to currentScenario))
            Log.i(TAG, "observation-bracket-held call=$obsCallCount")
            synchronized(this) { obsPauseLatch }?.await(20, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "svc-destroy")
        // W1d: the service going away is the most common way the owner loses "the app can see the screen";
        // recording it here is what lets the next launch say "it was switched off" instead of showing NO_VIEW.
        runCatching { care?.publishAccessibility(listed = accessibilityListed(), connected = false) }
        runCatching { care?.close() }
        care = null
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

    /**
     * S3: the app windows of ONE display. `windows` is the current display only, which is why a virtual display's
     * inbox was invisible to the engine; `windowsOnAllDisplays[displayId]` is what a VD backend has to read.
     * Returning an empty list is the fail-closed answer for a display that is gone or has no windows — the caller
     * turns that into "not observable" rather than into an empty-looking screen.
     */
    /**
     * S3: the accessibility windows of one display. `windows` is the current display only, which is why a virtual
     * display was invisible to both the observation and the node lookup; `windowsOnAllDisplays[displayId]` is what
     * a virtual-display path has to read. A display that is gone reads as empty (fail-closed).
     */
    /**
     * The accessibility windows of one display, from whichever of the three sources has anything to say.
     *
     * `windows` is the platform's list for the display the service is *interacting with*, and it is empty in
     * states that look identical to "there is no screen": just after the service reconnects, and while the
     * display the service is attached to is not the one being asked about. The device run behind this change had
     * `windows=` (empty) on every read for eight seconds while `uiautomator` could see the whole tree, and the
     * run reported "I cannot read the screen" on a phone whose accessibility service was bound and working.
     *
     * So: try the direct list, then the per-display map the platform pushes, and — for the owner's own display
     * only — the active window's own root. The last one is a single window rather than a list, which is exactly
     * right: "what is in front on the owner's screen" is one window, and it is the one an action would target.
     */
    private fun windowsForDisplay(displayId: Int): List<AccessibilityWindowInfo> {
        // A connected service whose configuration has not arrived yet reads nothing — and *will* read once it
        // has. Ask the platform again rather than trusting the value captured at connect time.
        if (!configSeen && dev.pocketagent.engine.ServiceReadiness.of(
                connected = connectedAtNanos != 0L,
                hasServiceInfo = serviceInfo != null,
            ) == dev.pocketagent.engine.ServiceReadiness.State.WAITING_FOR_CONFIG
        ) {
            // Re-reading `serviceInfo` is the whole point: the field is a snapshot from `onServiceConnected`.
            runCatching { refreshServiceInfo() }
        }
        val direct = runCatching { windows }.getOrNull().orEmpty()
        val perDisplay = runCatching { windowsOnAllDisplays }.getOrNull()
        val pushed = runCatching { perDisplay?.get(displayId) }.getOrNull().orEmpty()
        if (perDisplay != null) {
            for (i in 0 until perDisplay.size()) {
                val dId = perDisplay.keyAt(i)
                perDisplay.valueAt(i)?.forEach { info -> windowDisplayIds[info.id] = dId }
            }
        } else {
            direct.forEach { info -> windowDisplayIds[info.id] = MAIN_DISPLAY_ID }
        }
        // The order is a value, not an `if` ladder spread through this method: the bug was that only the first
        // source existed, and it answers "empty" in states that look exactly like "no screen".
        val order = dev.pocketagent.engine.WindowSources.pick(
            mainDisplay = displayId == MAIN_DISPLAY_ID,
            direct = direct.size,
            perDisplay = pushed.size,
            activeRootMatched = displayId == MAIN_DISPLAY_ID &&
                runCatching { rootInActiveWindow }.getOrNull() != null,
        )
        lastWindowSource = order.wire
        when (order) {
            dev.pocketagent.engine.WindowSource.DIRECT -> return direct
            dev.pocketagent.engine.WindowSource.PER_DISPLAY -> return pushed
            dev.pocketagent.engine.WindowSource.NONE -> return emptyList()
            dev.pocketagent.engine.WindowSource.ACTIVE_ROOT -> Unit
        }
        // Last resort on the owner's screen: the platform's own answer to "what is in front".
        val active = runCatching { rootInActiveWindow }.getOrNull() ?: run {
            lastWindowSource = "none"
            return emptyList()
        }
        lastWindowSource = "rootInActiveWindow"
        val matched = runCatching { windowsOnAllDisplays }.getOrNull()
            ?.let { all -> (0 until all.size()).flatMap { all.valueAt(it).orEmpty() } }
            ?.firstOrNull { info -> runCatching { info.root === active }.getOrDefault(false) }
            ?.let { listOf(it) }
            .orEmpty()
        if (matched.isEmpty()) lastWindowSource = "rootInActiveWindow-unmatched"
        return matched
    }

    /** Milliseconds since the service connected, for the one diagnostic line ("is this a fresh reconnect"). */
    fun sinceConnectedMs(): Long =
        if (connectedAtNanos == 0L) -1L
        else (android.os.SystemClock.elapsedRealtimeNanos() - connectedAtNanos) / 1_000_000

    /** The service's own accessibility flags, for the one diagnostic line ("is it allowed to see windows"). */
    /**
     * Asks the platform for the service configuration again.
     *
     * `serviceInfo` is a snapshot taken when the service connected, and on the device that snapshot was null —
     * the platform had not handed the configuration over yet. Assigning the system's own
     * `AccessibilityServiceInfo` back is how a connected service recovers, without waiting for another connect
     * (which only happens when the owner toggles accessibility off and on).
     */
    private fun refreshServiceInfo() {
        val fromSystem = runCatching {
            val manager = getSystemService(ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
            manager?.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK,
            )?.firstOrNull { it.resolveInfo?.serviceInfo?.packageName == packageName }
        }.getOrNull() ?: return
        serviceInfo = fromSystem
        configSeen = true
    }

    fun serviceFlags(): Int = dev.pocketagent.engine.ServiceReadiness.flags(
        hasServiceInfo = configSeen || serviceInfo != null,
        reported = runCatching { serviceInfo?.flags ?: 0 }.getOrDefault(0),
    )

    /**
     * Whether this service can be believed yet: ready, still receiving its configuration, or not connected.
     *
     * Read on every observation instead of once at connect time, because "connected" and "configured" arrive at
     * different moments and only the second one makes a read meaningful.
     */
    fun readiness(): dev.pocketagent.engine.ServiceReadiness.State =
        dev.pocketagent.engine.ServiceReadiness.of(
            connected = connectedAtNanos != 0L,
            hasServiceInfo = serviceInfo != null,
        )

    /** Which source the last [windowsForDisplay] call answered from, for the one diagnostic line. */
    @Volatile
    var lastWindowSource: String = "windows"
        private set

    /**
     * What the accessibility service currently knows about each display, for the one log line that answers
     * "the app is on screen but we read nothing".
     *
     * `windowsOnAllDisplays` is filled by the platform's own pushes, so a display that stops appearing here is
     * a display this service is no longer told about — a different failure from "the window has no elements",
     * and the two were indistinguishable in the logs from the device run.
     */
    /**
     * b16: whether the platform still has this display at all.
     *
     * The one source of truth for "that screen is gone". The old test was "the lease no longer resolves to it", but a
     * display removed by the system (wireless debugging turned off kills the helper) never unregisters its lease, so
     * that test answered false forever and the run waited eight seconds per read on a screen that no longer existed.
     *
     * `currentTaskDisplay()` keeps its own meaning: this asks the platform, not the lease book.
     */
    fun displayExists(displayId: Int): Boolean = try {
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        dm?.getDisplay(displayId) != null
    } catch (t: Throwable) {
        // A platform that will not answer is not evidence that the display is gone: say "exists" and let the
        // observation's own empty-read rule decide, which is what it did before this check existed.
        Log.w(TAG, "displayExists display=$displayId unknown; assuming it exists", t)
        true
    }

    fun displayInventory(): String {
        val perDisplay: android.util.SparseArray<List<AccessibilityWindowInfo>>? =
            runCatching { windowsOnAllDisplays }.getOrNull()
        if (perDisplay == null) return "unavailable"
        if (perDisplay.size() == 0) return "none"
        val parts = mutableListOf<String>()
        for (i in 0 until perDisplay.size()) {
            val id = perDisplay.keyAt(i)
            val list = perDisplay.valueAt(i).orEmpty()
            val windows = list.joinToString(" ") { window ->
                val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull() ?: "-"
                "w${window.id}=$pkg/${window.type}"
            }
            parts += "$id:[$windows]"
        }
        return parts.joinToString(",")
    }

    fun captureAppWindowsOn(displayId: Int): List<CapturedWindow> =
        onMain { captureFrom(windowsForDisplay(displayId), displayId) }

    /**
     * [captureAppWindowsOn], empty when the read itself failed, and the failure named in [lastCaptureNote].
     *
     * It used to be swallowed: the log said `capture=ok` (the read before) about a screen that threw on every read.
     */
    fun tryCaptureAppWindowsOn(displayId: Int): List<CapturedWindow> =
        runCatching { captureAppWindowsOn(displayId) }.getOrElse {
            val note = "failed=${it.javaClass.simpleName}:${it.message?.take(60)}"
            if (note != lastCaptureNote) Log.w(TAG, "capture display=$displayId $note", it)
            lastCaptureNote = note
            emptyList()
        }

    /**
     * Single lightweight snapshot on [displayId] without multi-frame stability polling, for fast `waitFor` polls.
     */
    fun observeLightOn(displayId: Int, taskId: String = "light"): dev.pocketagent.contracts.Observation {
        val captured = tryCaptureAppWindowsOn(displayId)
        val blocked = captured.any { dev.pocketagent.engine.AppBlocklist.blocked(it.pkg) }
        val appWindows = captured.map {
            dev.pocketagent.contracts.Window(
                pkg = it.pkg,
                type = dev.pocketagent.contracts.WindowType.APPLICATION,
                ownedByUs = it.pkg == packageName,
                activity = it.activity,
                windowId = it.windowId,
                displayId = displayId,
                bounds = Bounds.orNull(it.rootLeft, it.rootTop, it.rootRight, it.rootBottom),
            )
        }
        val windows = appWindows + captureInputMethodWindowsOn(displayId)
        val elements = if (blocked) emptyList() else captured.flatMap { it.elements }
        return dev.pocketagent.contracts.Observation(
            taskId = taskId,
            epoch = 0L,
            capturedAt = System.currentTimeMillis(),
            generation = 0L,
            contentVersion = currentContentVersion(displayId),
            displayId = displayId,
            windows = windows,
            elements = elements,
            blockedApp = blocked,
        )
    }

    /**
     * The package of the window on top of the **owner's** screen, as `pkg/class`, or null when unreadable.
     *
     * For the self-check's "the owner's screen did not move" item (W5e): the check works on a hidden display, so the
     * one thing worth proving afterwards is that the owner's own screen never changed because of it. A package name
     * rather than the full tree on purpose — this value is compared with itself a few seconds later and nothing
     * else, so reading it cheaply and often beats capturing the owner's elements at all.
     */
    fun ownerScreenTop(): String? = runCatching {
        onMain {
            // The active window is the platform's own answer to "what is in front", which is exactly the fact the
            // check compares; `windows` order is by layer and would also move when a system overlay appears.
            val active = rootInActiveWindow
            val pkg = active?.packageName?.toString()
            if (pkg != null) {
                val cls = runCatching { active.className?.toString() }.getOrNull().orEmpty()
                return@onMain if (cls.isEmpty()) pkg else "$pkg/$cls"
            }
            // No active window (the owner's screen is asleep or the service is between windows): fall back to the
            // topmost application window on display 0.
            windowsForDisplay(MAIN_DISPLAY_ID)
                .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.let { window ->
                    val root = runCatching { window.root }.getOrNull() ?: return@let null
                    val rootPkg = root.packageName?.toString() ?: return@let null
                    val cls = runCatching { root.className?.toString() }.getOrNull().orEmpty()
                    if (cls.isEmpty()) rootPkg else "$rootPkg/$cls"
                }
        }
    }.getOrNull()

    fun captureAppWindows(): List<CapturedWindow> = captureAppWindowsOn(0)

    /**
     * Why the last capture on a display came back the way it did, for the one log line that answers "the app is
     * on screen but we read nothing".
     *
     * The case this exists for: a window that is plainly on the display (`TYPE_APPLICATION`, visible) answers
     * `root == null` for a moment after an activity change. Dropping it silently made that look exactly like an
     * empty display, and the run reported "I cannot read the screen" while the page was loaded.
     */
    @Volatile
    var lastCaptureNote: String = ""
        private set

    /**
     * Whether the last capture met a content window whose root the service was not handed.
     *
     * Kept apart from [lastCaptureNote] because the backend needs a boolean to decide whether waiting can help.
     * `wNNN=no_root` is the platform saying "the window exists, its content is withheld"; that is a cause, not an
     * empty display, and the eight-second empty-capture wait cannot change it.
     */
    @Volatile
    var lastCaptureRootless: Boolean = false
        private set

    private fun captureFrom(all: List<android.view.accessibility.AccessibilityWindowInfo>, displayId: Int): List<CapturedWindow> =
        onMain {
            val result = mutableListOf<CapturedWindow>()
            val skipped = mutableListOf<String>()
            lastCaptureRootless = false
            // F2: the raw side of this read, when this build records it. One trace per capture, and only while a debug
            // build is writing them: `traceEnabled` is false in a release build, so nothing below is allocated.
            val tracing = observeTrace.enabled
            val reads = if (tracing) mutableListOf<TraceCapture>() else null
            for (window in all.sortedBy { it.layer }) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = runCatching { window.root }.getOrNull()
                if (root == null) {
                    // Not "nothing to see": a window whose root the service has not been given yet. The caller
                    // waits and asks again; this note is what says so in a log.
                    skipped += "w${window.id}=no_root"
                    continue
                }
                val pkg = root.packageName?.toString() ?: run { skipped += "w${window.id}=no_pkg"; continue }
                // Whitelist, not a blacklist: only a window attributed to the bundled inbox
                // activity (and only when that activity declares its own task affinity) may be
                // observed. Every other own window — chat, settings, approval — is own UI and
                // must never enter a snapshot.
                val activity = if (pkg == packageName) {
                    resolveOwnWindowActivity(window, window.isActive || window.isFocused)
                } else {
                    null
                }
                val isInbox = pkg == packageName && inboxAffinityOk() &&
                    activity != null && activity == inboxComponent()
                if (pkg == packageName && !isInbox) continue
                if (pkg != packageName) {
                    lastAppPackageByDisplay[displayId] = pkg
                }
                val rootBounds = android.graphics.Rect()
                root.getBoundsInScreen(rootBounds)
                val collected = collectWindow(root, window.id, pkg, allowOwnPkg = isInbox, record = tracing)
                if (reads != null) {
                    reads += TraceCapture(
                        displayId = displayId,
                        windowId = window.id,
                        pkg = pkg,
                        windowSource = lastWindowSource,
                        captureNote = "pending",
                        windowInventory = all.map { "w${it.id}" },
                        nodes = collected.nodes.map { it.toTraceNode() },
                        elements = collected.elements,
                        truncated = collected.truncated,
                    )
                }
                result += CapturedWindow(
                    pkg = pkg,
                    activity = activity,
                    windowId = window.id,
                    layer = window.layer,
                    active = window.isActive || window.isFocused,
                    focused = window.isFocused,
                    inboxWindow = isInbox,
                    rootLeft = rootBounds.left,
                    rootTop = rootBounds.top,
                    rootRight = rootBounds.right,
                    rootBottom = rootBounds.bottom,
                    elements = collected.elements,
                    displayId = displayId,
                )
            }
            lastCaptureNote = if (skipped.isEmpty()) "ok" else skipped.joinToString(",")
            lastCaptureRootless = skipped.any { it.endsWith("=no_root") }
            if (reads != null) {
                // The note and the inventory are facts about the whole read, so they are filled in once it is done.
                pendingTrace.set(
                    reads.map {
                        it.copy(
                            captureNote = lastCaptureNote,
                            windowInventory = reads.map { read -> "w${read.windowId}:${read.pkg}" },
                        )
                    },
                )
            }
            result
        }

    /**
     * F07: captures application windows whose node tree is withheld (`root == null`) when the platform still
     * provides screen bounds and a resolvable package name, allowing OCR fallback to read protected pages.
     */
    fun captureRootlessAppWindowsOn(displayId: Int, fallbackPkg: String? = null): List<CapturedWindow> =
        onMain {
            val all = windowsForDisplay(displayId)
            val fallback = fallbackPkg?.takeIf { it.isNotBlank() && it != packageName }
            all.sortedBy { it.layer }.mapNotNull { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
                val rect = Rect()
                val hasBounds = runCatching { window.getBoundsInScreen(rect) }.isSuccess &&
                    rect.right > rect.left && rect.bottom > rect.top
                if (!hasBounds) return@mapNotNull null
                val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() && it != packageName }
                    ?: lastAppPackageByDisplay[displayId]
                    ?: fallback
                    ?: return@mapNotNull null
                CapturedWindow(
                    pkg = pkg,
                    activity = null,
                    windowId = window.id,
                    layer = window.layer,
                    active = window.isActive || window.isFocused,
                    focused = window.isFocused,
                    inboxWindow = false,
                    rootLeft = rect.left,
                    rootTop = rect.top,
                    rootRight = rect.right,
                    rootBottom = rect.bottom,
                    elements = emptyList(),
                    displayId = displayId,
                    rootless = true,
                )
            }
        }

    /**
     * M1 contract: captures active soft-keyboard windows with non-empty screen bounds so the engine can compute
     * `resolveImeTop` and per-bounds target occlusion accurately.
     */
    fun captureInputMethodWindowsOn(displayId: Int): List<dev.pocketagent.contracts.Window> =
        onMain {
            val all = windowsForDisplay(displayId)
            all.sortedBy { it.layer }.mapNotNull { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@mapNotNull null
                val rect = Rect()
                val hasBounds = runCatching { window.getBoundsInScreen(rect) }.isSuccess &&
                    rect.right > rect.left && rect.bottom > rect.top
                if (!hasBounds) return@mapNotNull null
                val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: "android.inputmethod"
                dev.pocketagent.contracts.Window(
                    pkg = pkg,
                    type = WindowType.INPUT_METHOD,
                    ownedByUs = false,
                    activity = null,
                    windowId = window.id,
                    displayId = displayId,
                    bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom),
                )
            }
        }

    /**
     * The last capture's raw record, for the observation that is about to send its table to a model.
     *
     * One-shot on purpose: a prompt is rendered once from one table, and a record left behind would be aligned with
     * the *next* turn's table — the exact confusion this file exists to prevent. Null when tracing is off or when
     * nothing has been captured since the last take.
     */
    private val pendingTrace = java.util.concurrent.atomic.AtomicReference<List<TraceCapture>>(emptyList())

    /** The last capture's raw records, one per readable window; empty when tracing is off or already taken. */
    fun takeTrace(): List<TraceCapture> = pendingTrace.getAndSet(emptyList())

    /**
     * The trace sink. A debug build points it at `files/observe-trace.jsonl` ([onCreate]); a release build leaves it
     * null and pays nothing at all for a file it would never write.
     */
    @Volatile
    var observeTrace: ObserveTrace = ObserveTrace(null)
        private set

    /** Writes one aligned observation record. A no-op when this build does not trace. */
    fun writeObserveTrace(record: ObserveTraceRecord) = observeTrace.write(record)

    /**
     * Every window that can cover a point — the input to [dev.pocketagent.engine.HitTest].
     *
     * Deliberately **all** windows, not just application ones: the whole point is to find what is
     * actually drawn at the pixel, and that is often a system dialog, the notification shade, the
     * IME, or one of our own overlays.
     *
     * A window with an unreadable root is **kept**, not skipped. Secure windows, the keyguard and
     * some system overlays hide their root, and those are precisely the ones a tap must not slip
     * through; the package becomes [dev.pocketagent.engine.OcclusionWindow.UNKNOWN_PKG]. Only a
     * window with no geometry at all is unusable, and then the whole capture returns empty, which
     * [dev.pocketagent.engine.HitTest.test] treats as a refusal.
     *
     * No `recycle()`: `minSdk` is 34, and `AccessibilityNodeInfo.recycle()` has been a no-op since
     * API 33.
     */
    /**
     * The windows that can cover a point **on one display**.
     *
     * FIX3: this read the owner's screen for every action, so a tap on a virtual display was hit-tested against
     * the windows of a different screen — the task's own app looked occluded by whatever was on the phone, and
     * every action was refused as `occluded_by_window`. Hit-testing only means something within one display.
     */
    fun captureOcclusionWindowsOn(displayId: Int): List<dev.pocketagent.engine.OcclusionWindow> =
        onMain {
            val all = if (displayId == MAIN_DISPLAY_ID) {
                runCatching { windows }.getOrNull().orEmpty()
            } else {
                runCatching { windowsOnAllDisplays?.get(displayId) }.getOrNull().orEmpty()
            }
            val mapped = all.filterNot { ::capsuleUi.isInitialized && capsuleUi.lets(it) }.map { window ->
                val rect = android.graphics.Rect()
                val hasBounds = runCatching { window.getBoundsInScreen(rect) }.isSuccess &&
                    !rect.isEmpty
                val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
                dev.pocketagent.engine.OcclusionWindow.fromPlatform(
                    windowId = window.id,
                    platformType = window.type,
                    layer = window.layer,
                    bounds = if (hasBounds) {
                        Bounds(rect.left, rect.top, rect.right, rect.bottom)
                    } else {
                        null
                    },
                    rootPkg = pkg,
                )
            }
            dev.pocketagent.engine.OcclusionWindow.capture(mapped)
        }

    /**
     * The elements the model may see on this window, from the rules in [ElementCollect].
     *
     * This used to be the walk itself, and the walk was the bug (F2, 2026-11-27): a node entered the table only when
     * it was visible **and** had a resource id, some text or an edit role, so on the JD home page the unnamed
     * clickable container around the search suggestions — the thing a tap has to land on — was not in the table at
     * all, and the only row near the search bar was the non-actionable `搜索栏` label. The rule now lives in a pure
     * JVM object with a test that runs the same tree, and this function is only the platform adapter.
     */
    private fun collectElements(
        root: AccessibilityNodeInfo,
        windowId: Int,
        rootPkg: String,
        allowOwnPkg: Boolean = false,
    ): List<Element> = collectWindow(root, windowId, rootPkg, allowOwnPkg).elements

    /**
     * [collectElements], plus the record of every node and its verdict when [record] is asked for.
     *
     * Separate from [collectElements] because the record is a debug build's cost: it keeps a row per visited node
     * (451 on the JD home page) and a release build must not pay for a file it will never write.
     */
    private fun collectWindow(
        root: AccessibilityNodeInfo,
        windowId: Int,
        rootPkg: String,
        allowOwnPkg: Boolean = false,
        record: Boolean = false,
    ): CollectResult {
        val trustedChat = rootPkg == packageName || (rootPkg == "dev.pocketagent.m0target" &&
            packageManager.checkSignatures(packageName, rootPkg) == android.content.pm.PackageManager.SIGNATURE_MATCH)
        val adapter = NodeAdapter(root, path = "", depth = 0, rootPkg = rootPkg, trustedChat = trustedChat)
        return ElementCollect.collect(
            root = adapter,
            windowId = windowId,
            ownPackage = packageName,
            allowOwnPackage = allowOwnPkg,
            record = record,
        )
    }

    /**
     * One platform node, as [ElementCollect] reads it.
     *
     * Every platform read is guarded: an `AccessibilityNodeInfo` throws `IllegalStateException` once its window is
     * gone, and a read that throws halfway through an observation used to lose the whole screen.
     */
    private inner class NodeAdapter(
        private val node: AccessibilityNodeInfo,
        override val path: String,
        override val depth: Int,
        private val rootPkg: String,
        private val trustedChat: Boolean,
    ) : ScreenNode {
        override val pkg: String = runCatching { node.packageName?.toString() }.getOrNull() ?: rootPkg
        override val viewId: String? = runCatching { node.viewIdResourceName }.getOrNull()
        override val className: String? = runCatching { node.className?.toString() }.getOrNull()
        override val role: ElementRole = roleOf(node)
        override val text: String? = runCatching { node.text?.toString() }.getOrNull()?.takeIf { it.isNotEmpty() }
        override val contentDescription: String? =
            runCatching { node.contentDescription?.toString() }.getOrNull()?.takeIf { it.isNotEmpty() }
        override val hint: String? = runCatching { node.hintText?.toString() }.getOrNull()?.takeIf { it.isNotEmpty() }
        override val visible: Boolean = runCatching { node.isVisibleToUser }.getOrDefault(false)
        override val bounds: Bounds? = runCatching {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            Bounds.orNull(rect.left, rect.top, rect.right, rect.bottom)
        }.getOrNull()
        override val clickable: Boolean = runCatching { node.isClickable }.getOrDefault(false)
        override val editable: Boolean = runCatching { node.isEditable }.getOrDefault(false)
        override val scrollable: Boolean = runCatching { node.isScrollable }.getOrDefault(false)
        override val enabled: Boolean = runCatching { node.isEnabled }.getOrDefault(true)
        override val childCount: Int = runCatching { node.childCount }.getOrDefault(0)
        override val focused: Boolean = runCatching { node.isFocused }.getOrDefault(false)
        override val password: Boolean = runCatching { node.isPassword }.getOrDefault(false)

        /**
         * The credential answer, computed only when a rule asks.
         *
         * It reads `inputType` and the resource id, so it is not free; the collector asks only for nodes it keeps.
         */
        override val credential: Boolean by lazy {
            val editor = role == ElementRole.EDIT_TEXT || editable
            editor && isCredentialNode(node)
        }

        /** The control's state, computed only for a kept node (the walk inside it costs up to 40 child reads). */
        override val state: ControlState by lazy {
            if (credential) ControlState.NONE else ControlState.of(LiveState(node))
        }

        override val chatEvidence: String? by lazy {
            if (trustedChat && pkg == rootPkg && !password) {
                runCatching { TrustedChatEvidence.read(node.extras) }.getOrNull()
            } else {
                null
            }
        }

        /**
         * The children in order, each with its **platform** index in its path.
         *
         * A child that is no longer reachable (its window changed mid-walk) is skipped rather than aborting the read:
         * the rest of the screen is still a screen. Its index is not reused, so a path still names the same node the
         * next read would.
         */
        override val children: Sequence<ScreenNode>
            get() = (0 until runCatching { node.childCount }.getOrDefault(0)).asSequence()
                .mapNotNull { index ->
                    runCatching { node.getChild(index) }.getOrNull()?.let { index to it }
                }
                .map { (index, child) ->
                    NodeAdapter(
                        node = child,
                        path = if (path.isEmpty()) index.toString() else "$path.$index",
                        depth = depth + 1,
                        rootPkg = rootPkg,
                        trustedChat = trustedChat,
                    )
                }
    }

    /**
     * One node's credential-field answer, from the signals an `AccessibilityNodeInfo` has.
     *
     * Shared by the element projection and the parent-label aggregation so the two can never
     * disagree about what counts as a secret.
     */
    private fun isCredentialNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val editable = node.className?.toString()?.let { it.contains("EditText") } == true ||
            node.isEditable
        if (!editable) return false
        return CredentialFields.isCredentialField(
            isPassword = false,
            hint = node.hintText?.toString()?.takeIf { it.isNotEmpty() },
            resourceId = node.viewIdResourceName,
            inputType = runCatching { node.inputType }.getOrNull(),
        )
    }

    /** A live node as [ControlState] reads it. */
    private inner class LiveState(private val node: AccessibilityNodeInfo) : StateNode {
        override val checkable get() = node.isCheckable
        override val checked: Boolean? get() = if (android.os.Build.VERSION.SDK_INT >= 36) {
            when (node.checked) {
                AccessibilityNodeInfo.CHECKED_STATE_TRUE -> true
                AccessibilityNodeInfo.CHECKED_STATE_PARTIAL -> null
                else -> false
            }
        } else {
            @Suppress("DEPRECATION") node.isChecked
        }
        override val selected get() = node.isSelected
        override val description: String?
            get() {
                val stateDesc = runCatching { node.stateDescription?.toString() }.getOrNull()
                val range = runCatching { node.rangeInfo }.getOrNull()
                return if (range != null) {
                    RangeStateFormatter.format(
                        rangeType = range.type,
                        min = range.min,
                        max = range.max,
                        current = range.current,
                        existingStateDescription = stateDesc,
                    )
                } else {
                    stateDesc
                }
            }
        override val actionable get() = node.isClickable || node.isEditable
        override val credential get() = isCredentialNode(node)
        override fun children() = (0 until node.childCount).asSequence().mapNotNull { node.getChild(it) }.map(::LiveState)
    }

    /** Aggregates descendant text/description onto an unlabeled clickable parent. */
    private fun aggregateChildText(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 8) return null
        val parts = mutableListOf<String>()
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            // A credential child's text is a secret — an OTP's digits as much as a password's
            // dots — so the same classifier that masks the element masks it here too. Matching
            // only `isPassword` would have let `smsOtpCode` children through.
            if (isCredentialNode(child)) continue
            child.text?.toString()?.takeIf { it.isNotEmpty() }?.let { parts += it }
            child.contentDescription?.toString()?.takeIf { it.isNotEmpty() }?.let { parts += it }
            if (parts.size < 4) aggregateChildText(child, depth + 1)?.let { parts += it }
        }
        return parts.joinToString(" ").takeIf { it.isNotEmpty() }
    }

    fun roleOfNode(node: AccessibilityNodeInfo): ElementRole = roleOf(node)

    fun labelOfNode(node: AccessibilityNodeInfo): String? {
        val hint = node.hintText?.toString()?.takeIf { it.isNotEmpty() }
        val raw = node.text?.toString()?.takeIf { it.isNotEmpty() && it != hint }
        val own = raw ?: node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }
        // The same rule the observation names elements by (collectElements): a clickable container with no text
        // of its own is named by its children. Without it the label the owner approved ("发送") and the label
        // checked at click time (none) were two different strings, and every send behind such a button was refused.
        return own ?: if (node.isClickable && roleOf(node) != ElementRole.EDIT_TEXT) aggregateChildText(node, depth = 0) else null
    }

    /**
     * The one class→role rule, in `m0c-core` so it can be tested where the `AccessibilityNodeInfo` cannot.
     *
     * CAP-2: `isEditable` matters as much as the class name — Messages' recipient box and Chrome's URL bar are
     * `MultiAutoCompleteTextView`/`AutoCompleteTextView`, which the old class-name check called `text`.
     */
    private fun roleOf(node: AccessibilityNodeInfo): ElementRole =
        dev.pocketagent.engine.ElementRoles.of(node.className?.toString(), node.isEditable)

    /**
     * Every scrollable node on [displayId], as (description, live node) (TOOLS-1124 c11).
     *
     * Used only by the scroll preparation's fallback: the node the model named cannot scroll, and this is what the
     * page actually offers. The description is the same shape `prepareScroll` gives the named node, so the pure
     * [dev.pocketagent.m0c.ScrollTarget] choice and the handle lookup cannot disagree about identity.
     */
    fun scrollableNodesOn(
        named: AccessibilityNodeInfo,
        displayId: Int,
    ): List<Pair<dev.pocketagent.m0c.ScrollTarget.Node, AccessibilityNodeInfo>> =
        onMain {
            // c12 S1: **only the named node's own window, in its own app.** The first version scanned every
            // APPLICATION window on the display and called it "the window"; on a split screen, in picture-in-picture or
            // under a dialog's own window, the largest scrollable container on that display can belong to another app
            // — and scrolling it would move a screen this task may not touch. A named node that cannot tell us its
            // window gets no fallback at all (the caller then only has the named node and its ancestors).
            val namedPkg = runCatching { named.packageName?.toString().orEmpty() }.getOrDefault("")
            val namedWindowId = runCatching { named.windowId }.getOrDefault(0)
            if (namedWindowId == 0 || namedPkg.isEmpty()) return@onMain emptyList()
            val out = mutableListOf<Pair<dev.pocketagent.m0c.ScrollTarget.Node, AccessibilityNodeInfo>>()
            windowsForDisplay(displayId).forEach { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@forEach
                if (window.id != namedWindowId) return@forEach
                val root = runCatching { window.root }.getOrNull() ?: return@forEach
                if (runCatching { root.packageName?.toString() }.getOrNull() != namedPkg) return@forEach
                val stack = ArrayDeque<androidx.core.view.accessibility.AccessibilityNodeInfoCompat?>().also {
                    it.addLast(androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(root))
                }
                var visited = 0
                while (stack.isNotEmpty() && visited++ < SCROLL_SCAN_LIMIT) {
                    val wrapped = stack.removeLast() ?: continue
                    val node = wrapped.unwrap()
                    if (node.isScrollable && node.isVisibleToUser) {
                        val rect = Rect().also { node.getBoundsInScreen(it) }
                        out += dev.pocketagent.m0c.ScrollTarget.Node(
                            id = "${node.viewIdResourceName ?: node.className}#${node.windowId}",
                            scrollable = true,
                            visible = true,
                            width = rect.width(),
                            height = rect.height(),
                            // Same window and package as the named node by construction; carried so the decision can
                            // re-check it rather than trust the scan.
                            windowId = node.windowId,
                            pkg = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault(""),
                        ) to node
                    }
                    for (index in node.childCount - 1 downTo 0) {
                        node.getChild(index)?.let {
                            stack.addLast(androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(it))
                        }
                    }
                }
            }
            out
        }

    fun resolveNode(target: dev.pocketagent.contracts.ActionTarget): AccessibilityNodeInfo? =
        onMain {
            // S3: a node is resolved on the display the target names. `windows` is the current display only, so a
            // ref on a virtual screen was looked up on the wrong one (and, worse, could match a same-ref element
            // there). Same display→windows rule as captureAppWindowsOn, kept in one helper.
            val all = windowsForDisplay(target.displayId)
            for (window in all) {
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    // fall through to the resolution below
                } else {
                    continue
                }
                val root = runCatching { window.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString() ?: continue
                // Whitelist: an own window is resolvable only when it is attributed to the
                // bundled inbox activity AND the request names that same activity.
                val ownWindowAllowed = pkg == packageName &&
                    target.pkg == packageName &&
                    inboxAffinityOk() &&
                    resolveOwnWindowActivity(window, window.isActive || window.isFocused) == inboxComponent() &&
                    target.activity == inboxComponent()
                if (pkg == packageName && !ownWindowAllowed) continue
                val rootBounds = android.graphics.Rect()
                root.getBoundsInScreen(rootBounds)
                if (pkg != target.pkg) continue
                if (target.windowId > 0 && window.id != target.windowId) continue
                if (dev.pocketagent.engine.TargetRefs.isPath(target.ref)) {
                    val parts = target.ref.split(":", limit = 3)
                    if (parts.size == 3 && window.id.toString() != parts[1]) continue
                    resolvePath(root, parts.getOrNull(2).orEmpty())?.let { return@onMain it }
                } else if (dev.pocketagent.engine.TargetRefs.usableAsViewId(target.ref)) {
                    root.findAccessibilityNodeInfosByViewId(target.ref)
                        .firstOrNull { it.isVisibleToUser }
                        ?.let { return@onMain it }
                } else {
                    // CAP-2, Android 17: a bare Compose id ("ContactSearchField"). The platform's finder only
                    // accepts qualified ids, so match the node's own advertised id; the focused copy wins when
                    // the id appears more than once (the recipient field is focused by definition).
                    resolveByAdvertisedId(root, target.ref)?.let { return@onMain it }
                }
            }
            null
        }

    /**
     * Walk the window for a node whose own `viewIdResourceName` equals [ref] (CAP-2).
     *
     * A Compose app can advertise a bare id that `findAccessibilityNodeInfosByViewId` cannot resolve, and the
     * collector keeps the platform's string verbatim. Bounded, and the focused match is preferred: the recipient
     * field on Messages' "New chat" is focused, and a duplicate bare id elsewhere in the window is not it.
     */
    private fun resolveByAdvertisedId(root: AccessibilityNodeInfo, ref: String): AccessibilityNodeInfo? {
        var focused: AccessibilityNodeInfo? = null
        var found: AccessibilityNodeInfo? = null
        var budget = 1500
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (budget <= 0 || depth > 24 || (focused != null && found != null)) return
            budget--
            if (runCatching { node.viewIdResourceName }.getOrNull() == ref && runCatching { node.isVisibleToUser }.getOrDefault(false)) {
                if (runCatching { node.isFocused }.getOrDefault(false)) focused = node else if (found == null) found = node
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return focused ?: found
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

    /** Cancellable preparation delay; no target input happens here. */
    fun settleBeforeCommit(cancelled: () -> Boolean): Boolean {
        repeat(3) {
            if (cancelled()) return false
            Thread.sleep(30)
        }
        return !cancelled()
    }

    fun boundsOf(node: AccessibilityNodeInfo): Rect = Rect().also { node.getBoundsInScreen(it) }

    /**
     * Nearest enabled, clickable ancestor-or-self within the same window and package (max 8 levels up).
     * Used by non-sensitive tap's ACTION_CLICK-first path before falling back to a touch gesture.
     */
    fun clickableAncestorOrSelf(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val pkg = runCatching { node.packageName?.toString() }.getOrNull()
        val winId = node.windowId
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth <= 8) {
            val sameOwner = (pkg == null || runCatching { current.packageName?.toString() }.getOrNull() == pkg) &&
                (winId <= 0 || current.windowId == winId)
            if (!sameOwner) break
            val clickable = runCatching {
                current.isEnabled &&
                    (current.isClickable || current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
            }.getOrDefault(false)
            if (clickable) return current
            current = runCatching { current.parent }.getOrNull()
            depth++
        }
        return null
    }

    fun isOnScreen(bounds: Rect): Boolean {
        val screen = windowManager.currentWindowMetrics.bounds
        return bounds.width() > 0 &&
            bounds.height() > 0 &&
            bounds.left >= screen.left &&
            bounds.top >= screen.top &&
            bounds.right <= screen.right &&
            bounds.bottom <= screen.bottom
    }

    fun isPointOnScreen(x: Int, y: Int): Boolean = isOnScreen(Rect(x, y, x + 1, y + 1))

    /**
     * Debug crash tests need the target to have persisted its effect before the
     * process is killed. Poll the observed editor until the app cleared it (the
     * send handler ran), instead of extending a fixed sleep.
     */
    fun awaitInputCleared(ref: String, timeoutMillis: Long): Boolean {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMillis
        while (android.os.SystemClock.uptimeMillis() <= deadline) {
            val node = resolveNode(
                dev.pocketagent.contracts.ActionTarget(
                    ref = ref,
                    pkg = targetPackage,
                    windowId = 0,
                    windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
                ),
            )
            val text = node?.text?.toString().orEmpty()
            if (node == null || text.isEmpty()) return true
            Thread.sleep(20)
        }
        return false
    }

    fun ownedByUs(pkg: String): Boolean = pkg == packageName

    fun isEditable(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || node.className?.toString().orEmpty().contains("EditText")

    fun recordPhysicalEvent(request: ActionRequest, kind: String, sensitive: Boolean) {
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

    /**
     * `ACTION_SET_TEXT`, and then the truth: does the field actually hold [text] now?
     *
     * The action's `true` only means "accepted". WebView editors and custom IME controls accept it
     * and keep their old content, and the engine would then report a write that never happened and
     * press send on the old text. So the write is verified by reading the node back.
     *
     * **No IME fallback.** An earlier version retried through
     * `AccessibilityInputConnection.commitText`; it was removed because `getInputMethod()` is null
     * unless the service declares `flagInputMethodEditor`, which this service does not, so that
     * branch was dead code. Adding the flag would also subscribe us to IME callbacks for no benefit
     * today. If a real editor ever refuses `ACTION_SET_TEXT`, the honest answer — verified failure
     * and the owner writes it — is better than a second path that cannot run.
     *
     * The read-back text is never returned, logged or journaled; only the verdict and a length are.
     */
    fun setTextVerified(target: dev.pocketagent.contracts.ActionTarget, node: AccessibilityNodeInfo, text: String): TextWrite {
        // CAP-2: the window's words *before* the write. An app that replaces its field (Chrome's new-tab search
        // box becomes a suggestion view the moment it has text) has no node left to read back, so the proof is a
        // **new** exact occurrence of the words — compared against this list, which is the fail-closed part.
        val before = windowTexts(target)
        noteDisplayMutation(target.displayId)
        val accepted = setText(node, text)
        // A refused action is not automatically a failure: read the field before deciding, because
        // some editors apply the text and still return false.
        val readBack = readBack(target, node)
        if (dev.pocketagent.engine.TextLanded.landed(text, readBack)) {
            return TextWrite(acceptedByAction = accepted, landed = true, readLength = readBack?.length)
        }
        // The node can be gone while the words are on screen. Give the app a bounded moment to render them, and
        // only accept an *exact* new occurrence; if nothing new shows up it is still not landed.
        var lastWindow = before
        repeat(TEXT_REPLACEMENT_RETRIES) {
            Thread.sleep(TEXT_REPLACEMENT_WAIT_MS)
            lastWindow = windowTexts(target)
            if (dev.pocketagent.engine.TextLanded.appearedAfterReplacement(text, before, lastWindow)) {
                recorder.record(
                    "text-landed",
                    mapOf("landed" to "true", "via" to "replacement", "length" to text.length.toString()),
                )
                return TextWrite(acceptedByAction = accepted, landed = true, readLength = text.length)
            }
        }
        val landed = dev.pocketagent.engine.TextLanded.appearedAfterReplacement(text, before, lastWindow)
        return TextWrite(acceptedByAction = accepted, landed = landed, readLength = readBack?.length)
    }

    /**
     * Every text and description string in the target's own window (CAP-2).
     *
     * Bounded: a page tree can be large, and this is a read-back helper, not an observation. The window is fixed
     * by the action's own target, so the list cannot pick up another app's words.
     */
    private fun windowTexts(target: dev.pocketagent.contracts.ActionTarget): List<String> = onMain {
        val out = mutableListOf<String>()
        var budget = TEXT_SCAN_NODE_BUDGET
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (budget <= 0 || depth > TEXT_SCAN_MAX_DEPTH) return
            budget--
            node.text?.toString()?.takeIf { it.isNotEmpty() }?.let { out += it }
            node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }?.let { out += it }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { visit(it, depth + 1) }
            }
        }
        for (window in windowsForDisplay(target.displayId)) {
            if (target.windowId > 0 && window.id != target.windowId) continue
            val root = runCatching { window.root }.getOrNull() ?: continue
            val pkg = root.packageName?.toString() ?: continue
            if (target.pkg.isNotEmpty() && pkg != target.pkg) continue
            visit(root, 0)
        }
        out
    }

    /** CAP-2: how long the read-back waits for a replaced field's words to appear, and how many exact matches. */
    private val TEXT_REPLACEMENT_RETRIES = 4
    private val TEXT_REPLACEMENT_WAIT_MS = 250L
    private val TEXT_SCAN_NODE_BUDGET = 1500
    private val TEXT_SCAN_MAX_DEPTH = 40

    /** What one verified write produced. Length only — never the text. */
    data class TextWrite(
        val acceptedByAction: Boolean,
        val landed: Boolean,
        val readLength: Int?,
    )

    /**
     * The field's current text after refreshing the node, with the platform's hint answer applied.
     *
     * CAP-2 addendum (G1 gap #2): an empty editor renders its `hintText` as `text`, so a cleared search box read
     * "Search settings" and `TextLanded.compare("", …)` called every clear `text_not_landed`. The rule is pure and
     * tested in `TextLanded.fieldText`; this only hands it the three facts the platform exposes.
     */
    private fun readBack(target: dev.pocketagent.contracts.ActionTarget, fallback: AccessibilityNodeInfo): String? =
        onMain {
            val fresh = resolveNode(target) ?: fallback
            // refresh() picks up the change without re-walking every window when the node is live.
            runCatching { fresh.refresh() }
            val text = runCatching { fresh.text?.toString() }.getOrNull()
            val hint = runCatching { fresh.hintText?.toString() }.getOrNull()
            val showing = runCatching { fresh.isShowingHintText }.getOrDefault(false)
            dev.pocketagent.engine.TextLanded.fieldText(text, hint, showing)
        }

    /**
     * Type [text] into a field that has no accessibility node: tap its point, put the text on the clipboard, and
     * send PASTE.
     *
     * This is the typing path for an OCR-only screen (WeChat's self-drawn chat page). `ACTION_SET_TEXT` needs a
     * node, and the platform has none; the focused editor after the tap is the only handle. The clipboard is the
     * mechanism that carries Chinese text (shell `input text` cannot). The caller reads the frame back and the
     * send proof refuses unless the draft is visible.
     */
    fun pasteTextAt(x: Float, y: Float, text: String, displayId: Int): Boolean {
        val clipboard = runCatching { getSystemService(android.content.ClipboardManager::class.java) }.getOrNull()
            ?: return false
        runCatching { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("pocket-agent", text)) }
            .getOrElse { return false }
        val gestureId = dispatchGestureAt(x, y, displayId)
        if (gestureId < 0L || !awaitGesture("ocr_text_tap", gestureId)) return false
        // Let the tap move focus and the IME become ready; PASTE has nowhere to go before that.
        Thread.sleep(180)
        return pressKeyOnDisplay(android.view.KeyEvent.KEYCODE_PASTE, displayId)
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun captureImeKeyElement(): Element? = onMain {
        val node = findImeActionNode() ?: return@onMain null
        val bounds = boundsOf(node).let { Bounds.orNull(it.left, it.top, it.right, it.bottom) } ?: return@onMain null
        val pkg = node.packageName?.toString() ?: return@onMain null
        Element(
            ref = node.viewIdResourceName ?: "ime-action-key",
            role = ElementRole.OTHER,
            label = node.contentDescription?.toString() ?: node.text?.toString(),
            value = null,
            sensitive = false,
            pkg = pkg,
            windowId = node.windowId,
            bounds = bounds,
            visible = true,
            actionable = true,
        )
    }

    /** CAP-2 diagnostics: print the IME window's node tree so a not-found action key says what it saw. */
    fun debugImeTree() {
        onMain {
            var budget = 120
            fun walk(node: AccessibilityNodeInfo, depth: Int) {
                if (budget <= 0 || depth > 14) return
                budget--
                Log.i(
                    TAG,
                    "ime-node d=$depth id=${node.viewIdResourceName} label=${node.contentDescription ?: node.text} " +
                        "cls=${node.className} clickable=${node.isClickable}",
                )
                for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
            }
            for (window in runCatching { windows }.getOrNull().orEmpty()) {
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val root = runCatching { window.root }.getOrNull() ?: continue
                walk(root, 0)
            }
        }
    }

    fun findImeActionNode(): AccessibilityNodeInfo? =
        onMain {
            for (window in runCatching { windows }.getOrNull().orEmpty()) {
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val root = runCatching { window.root }.getOrNull() ?: continue
                findImeActionIn(root, 0)?.let { return@onMain it }
            }
            null
        }

    private fun findImeActionIn(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        // CAP-2: Gboard's action key sits at depth 14 in the real IME tree (measured 20261129-1134xx); the old cap
        // of 12 made findImeActionNode answer "no key" while the key was on screen and clickable.
        if (depth > 20) return null
        val viewId = node.viewIdResourceName.orEmpty()
        val label = (node.contentDescription?.toString() ?: node.text?.toString()).orEmpty()
        val normalized = label.trim().lowercase()
        val gboardActionKey = viewId.endsWith(":id/key_pos_ime_action")
        val looksLikeSend = gboardActionKey ||
            normalized in setOf("send", "发送", "search", "搜索", "done", "完成", "go", "前往", "next", "下一步")
        if (looksLikeSend) {
            // Gboard's key is a FrameLayout the a11y tree can report as not-clickable while a touch still presses
            // it; the resource id is the platform's own name for that key, and a coordinate tap needs no ACTION_CLICK.
            if (node.isClickable || gboardActionKey) return node
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findImeActionIn(child, depth + 1)?.let { return it }
        }
        return null
    }

    private val gestureCompletion = dev.pocketagent.engine.GestureCompletionRegistry()

    /** Enqueues exactly one physical gesture; no waits or retries. */
    /**
     * Presses the system back key once.
     *
     * Back is not sensitive: it carries no target and no text, so it cannot be used to reach an element the model
     * was not shown, and it cannot submit anything. It still goes through the same gate as every other action —
     * this is only the physical injection.
     */
    fun pressBack(displayId: Int = MAIN_DISPLAY_ID): Boolean {
        if (displayId == MAIN_DISPLAY_ID) {
            return runCatching {
                performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            }.getOrDefault(false)
        }
        // A global action goes to the focused display, which is the owner's: pressed for a task on a virtual
        // display it would back out of whatever the owner is looking at. The key has to be injected on the task's
        // display, and only that display's lease shell may do it.
        val transport = displayLeases[displayId]?.transport ?: return false
        noteDisplayMutation(displayId)
        val output = runCatching { transport.exec("input -d $displayId keyevent 4", timeoutMs = 3_000) }
            .getOrElse { return false }
        return !output.contains("Error") && !output.contains("Exception")
    }

    /**
     * Presses one key on [displayId] (TOOLS-1124 §2).
     *
     * The display argument is the whole point, exactly as it is for [pressBack]: `input keyevent` with no `-d` goes
     * to the *focused* display, which is the owner's, so an unqualified Enter lands in whatever they are doing. Goes
     * through the lease's shell for the same reason every other virtual-display launch does — the app cannot inject on
     * another display from its own uid.
     *
     * False when there is no shell for that display, or the command reported an error: the caller reports
     * `NOT_DISPATCHED`, and there is deliberately no fallback to the main display.
     */
    fun pressKeyOnDisplay(keyCode: Int, displayId: Int = MAIN_DISPLAY_ID): Boolean {
        if (displayId == MAIN_DISPLAY_ID) {
            // On the owner's own screen the accessibility service can send a small set of global actions; the rest of
            // the vocabulary has no service-level form. Only Back is answered: it is the one key in [KeySpec], and a
            // branch for a key the vocabulary does not contain is an entry point for the next accidental Home press
            // (which leaves the app the task is working in).
            if (keyCode != android.view.KeyEvent.KEYCODE_BACK) return false
            return runCatching {
                performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            }.getOrDefault(false)
        }
        val transport = displayLeases[displayId]?.transport ?: return false
        noteDisplayMutation(displayId)
        val output = runCatching { transport.exec("input -d $displayId keyevent $keyCode", timeoutMs = 3_000) }
            .getOrElse { return false }
        return !output.contains("Error") && !output.contains("Exception")
    }

    /**
     * Taps at ([x], [y]) on [displayId]. Without the display id the platform injects on the default display, so a
     * tap meant for a virtual display lands on the owner's screen at the same coordinates.
     */
    /**
     * One touch at a point on a display.
     *
     * [holdMs] is the press duration: 60 ms is a tap, and the self-check's long press asks for [LONG_PRESS_MS].
     * The platform's own long-press timeout is ~500 ms, so anything below that is a tap no matter what the caller
     * calls it — which is why the duration is a parameter here rather than a label on the action: a hold that is
     * too short would report "long press delivered" while having been a tap.
     */
    fun dispatchGestureAt(x: Float, y: Float, displayId: Int = MAIN_DISPLAY_ID, holdMs: Long = TAP_MS): Long {
        val gestureId = gestureCompletion.begin()
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, holdMs.coerceIn(MIN_MS, MAX_MS)))
            .setDisplayId(displayId)
            .build()
        noteDisplayMutation(displayId)
        val sent = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    val delay = FaultHooks.gestureCallbackDelayMs
                    if (delay > 0L) {
                        mainHandler.postDelayed({ gestureCompletion.completed(gestureId) }, delay)
                    } else {
                        gestureCompletion.completed(gestureId)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gestureCompletion.cancelled(gestureId)
                }
            },
            mainHandler,
        )
        recorder.record(
            "gesture-enqueue",
            mapOf(
                "x" to x,
                "y" to y,
                "sent" to sent,
                "scenario" to currentScenario,
                "nanos" to android.os.SystemClock.elapsedRealtimeNanos(),
            ),
        )
        Log.i(TAG, "gesture-enqueue x=$x y=$y display=$displayId sent=$sent")
        if (!sent) gestureCompletion.cancelled(gestureId)
        return if (sent) gestureId else -1L
    }

    /**
     * Two rapid touches at ([x], [y]) on [displayId] in a single [GestureDescription] so the inter-tap gap stays
     * within Android's 300 ms double-tap timeout (two separate dispatches can miss the window on callback latency).
     */
    fun dispatchDoubleTapAt(
        x: Float,
        y: Float,
        displayId: Int = MAIN_DISPLAY_ID,
        holdMs: Long = TAP_MS,
        gapMs: Long = DOUBLE_TAP_GAP_MS,
    ): Long {
        val gestureId = gestureCompletion.begin()
        val press = holdMs.coerceIn(MIN_MS, MAX_MS)
        val gap = gapMs.coerceIn(MIN_MS, 250L)
        val firstPath = Path().apply { moveTo(x, y) }
        val secondPath = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(firstPath, 0L, press))
            .addStroke(GestureDescription.StrokeDescription(secondPath, press + gap, press))
            .setDisplayId(displayId)
            .build()
        noteDisplayMutation(displayId)
        val sent = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    val delay = FaultHooks.gestureCallbackDelayMs
                    if (delay > 0L) {
                        mainHandler.postDelayed({ gestureCompletion.completed(gestureId) }, delay)
                    } else {
                        gestureCompletion.completed(gestureId)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gestureCompletion.cancelled(gestureId)
                }
            },
            mainHandler,
        )
        recorder.record(
            "double-tap-enqueue",
            mapOf(
                "x" to x,
                "y" to y,
                "display" to displayId,
                "sent" to sent,
                "nanos" to android.os.SystemClock.elapsedRealtimeNanos(),
            ),
        )
        Log.i(TAG, "double-tap-enqueue x=$x y=$y display=$displayId sent=$sent")
        if (!sent) gestureCompletion.cancelled(gestureId)
        return if (sent) gestureId else -1L
    }

    /**
     * One swipe from ([x1],[y1]) to ([x2],[y2]) on [displayId] (TOOLS-1124 §2).
     *
     * A separate entry point rather than an overload of [dispatchGestureAt] because the shape of the gesture differs,
     * not just its duration: a stroke needs a real end point, and building it from two points is the one thing that
     * must not be got wrong. Same display rule as a tap: without the id the platform injects on the default display,
     * so a swipe meant for a virtual screen would move the owner's own screen.
     *
     * The duration is clamped to a range where the platform still reports a swipe: below it the stroke is delivered
     * as a tap, above it the screen looks frozen and the app's own long-press detector fires instead.
     */
    fun dispatchSwipeAt(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        displayId: Int = MAIN_DISPLAY_ID,
        durationMs: Long = dev.pocketagent.contracts.DEFAULT_SWIPE_MS,
    ): Long {
        val gestureId = gestureCompletion.begin()
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(SWIPE_MIN_MS, SWIPE_MAX_MS)),
            )
            .setDisplayId(displayId)
            .build()
        noteDisplayMutation(displayId)
        val sent = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    val delay = FaultHooks.gestureCallbackDelayMs
                    if (delay > 0L) {
                        mainHandler.postDelayed({ gestureCompletion.completed(gestureId) }, delay)
                    } else {
                        gestureCompletion.completed(gestureId)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gestureCompletion.cancelled(gestureId)
                }
            },
            mainHandler,
        )
        recorder.record(
            "swipe-enqueue",
            mapOf(
                "x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2,
                "display" to displayId, "durationMs" to durationMs,
                "sent" to sent,
                "nanos" to android.os.SystemClock.elapsedRealtimeNanos(),
            ),
        )
        Log.i(TAG, "swipe-enqueue ($x1,$y1)->($x2,$y2) display=$displayId sent=$sent")
        if (!sent) gestureCompletion.cancelled(gestureId)
        return if (sent) gestureId else -1L
    }

    /**
     * Our own step bubble steps out of the way of a gesture on the owner's screen. The answer puts it back; it is
     * also put back by the clock, so a caller that never gets there cannot leave Stop untouchable.
     */
    /**
     * Lets one gesture of ours reach the screen under our step bubble, and returns the way to put it back.
     *
     * Reference-counted, not a single token. The first version keyed the timeout on one message: a second gesture
     * arriving before the first finished removed the first one's timeout, and then the first `putBack` ran while the
     * second gesture was still down — the bubble became touchable mid-gesture and could eat the tap the loop meant for
     * the page. That is the overlap the review asked about, and it was real.
     *
     * Every call holds one count; the bubble is restored when the last holder returns, or when the timeout fires with
     * no holders left. A `putBack` that is never called (an `awaitResult` a caller skips) cannot leak: the timer's
     * restore is unconditional once the count is zero.
     */
    fun letGestureThrough(displayId: Int): () -> Unit {
        if (displayId != MAIN_DISPLAY_ID || !::capsuleUi.isInitialized) return {}
        // E3: the flag and the hold change in one Main task (GesturePassThroughGate). The old three-step version could
        // be interleaved by another gesture's put-back and leave a holder with the flag off.
        val opened = onMain {
            letThroughGate.switchOn()
        }
        if (opened !is dev.pocketagent.m0c.ui.GesturePassThroughGate.Opened.Held) return {}
        val token = opened.token
        mainHandler.removeCallbacksAndMessages(LET_THROUGH)
        mainHandler.postDelayed(
            Runnable { letThroughGate.expire() },
            LET_THROUGH,
            LET_THROUGH_MS,
        )
        // The input side learns of a window's flags a frame after the window manager does.
        Thread.sleep(LET_THROUGH_SETTLE_MS)
        // Every count is taken and released on Main: the worker only posts.
        return { mainHandler.post { letThroughGate.close(token) } }
    }

    /** The step bubble's pass-through, switched and counted in one Main task (VD-1124 E3). */
    private val letThroughGate by lazy {
        dev.pocketagent.m0c.ui.GesturePassThroughGate(setFlag = { on -> capsuleUi.letThrough(on) })
    }



    fun awaitGesture(kind: String, gestureId: Long): Boolean {
        val completed = gestureCompletion.await(gestureId, GESTURE_ACK_MS)
        Log.i(TAG, "gesture-await kind=$kind completed=$completed")
        return completed
    }

    // ---------------------------------------------------------------- lifecycle

    /**
     * VD-MB-S3 round 2: the one place a virtual display is registered with the engine.
     *
     * A lease comes in (from the S2 helper, via the display port), is registered here, and from then on the engine
     * both *sees* that display (`DisplayObservationBackend`, whose windows come from `windowsOnAllDisplays`) and
     * *accepts* actions on it (`EngineConfig.displayBindings`). Unregistering is the same call with the lease, and
     * a lease that is not current cannot unregister a replacement.
     */
    private val displayLeases = java.util.concurrent.ConcurrentHashMap<Int, LeaseBinding>()

    /**
     * The shell this process may drive, when the S2/S12 device layer has established one.
     *
     * It is the *only* channel a virtual-display launch is allowed to use. Null means no pairing or no bridge, in
     * which case launches onto a virtual display are refused rather than quietly happening on the main one.
     */
    @Volatile
    private var shellTransport: dev.pocketagent.m0c.display.ShellTransport? = null

    /**
     * The device that owns the current task's display, when one was made.
     *
     * The screen's *picture* is captured through it (`capturePreviewPng`), which is the same frame the step
     * screenshots use: a second screencap mechanism would be a second thing to keep working.
     */
    @Volatile
    private var taskDevice: dev.pocketagent.m0c.display.LeaseVirtualDisplayDevice? = null

    /**
     * Every device that still owns a lease, by lease id.
     *
     * H4: there used to be one `taskDevice` field, overwritten by each new display. A run that reused a lingering
     * screen — or a second task in the same session — then asked the *newest* device to start a stream for the
     * *older* lease, and `liveLease` correctly answered "not mine": `live-stream start failed port=null` in about a
     * second, while the display was perfectly alive. The map is the identity the lease itself carries.
     */
    private val devicesByLease =
        java.util.concurrent.ConcurrentHashMap<String, dev.pocketagent.m0c.display.LeaseVirtualDisplayDevice>()

    /** The device that owns [lease], or null when this process has none for it. */
    private fun deviceFor(lease: dev.pocketagent.m0c.display.VirtualDisplayLease) =
        devicesByLease[lease.leaseId] ?: taskDevice?.takeIf { it.holds(lease) }

    /**
     * Why the last capture returned nothing, or `none`.
     *
     * Read by the fallback's log line so `outcome=no_capture` names a cause instead of only a failure.
     */
    private data class CaptureRefusalRecord(val reason: String, val windowId: Int?)

    @Volatile
    private var lastTaskFrameRefusal: String = "none"

    private val captureRefusals = java.util.concurrent.ConcurrentHashMap<Int, CaptureRefusalRecord>()
    private val displayMutationAtMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    internal fun noteDisplayMutation(displayId: Int) {
        if (displayId > MAIN_DISPLAY_ID) {
            displayMutationAtMs[displayId] = android.os.SystemClock.uptimeMillis()
        }
    }

    private fun recordCaptureRefusal(reason: String, displayId: Int, windowId: Int? = null) {
        lastTaskFrameRefusal = reason
        captureRefusals[displayId] = CaptureRefusalRecord(reason, windowId)
    }

    /**
     * Whether the last failed capture failed because the platform refused to photograph the window.
     *
     * `screenshot_secure` is FLAG_SECURE: the page exists, the owner can see it, and the run must hand it back as a
     * protected screen rather than report "no picture" — the two are different answers to the owner ("your app hides
     * itself from screenshots" vs "I could not look"). Read immediately after a null frame, next to
     * [taskFrameRefusal].
     */
    fun lastCaptureWasProtected(): Boolean = lastTaskFrameRefusal == "screenshot_secure"

    /** Scoped to the display and window the refusal came from so a prior window's FLAG_SECURE never sticks. */
    fun lastCaptureWasProtected(displayId: Int, windowId: Int? = null): Boolean {
        val rec = captureRefusals[displayId] ?: return false
        if (rec.reason != "screenshot_secure") return false
        if (windowId != null && rec.windowId != null && rec.windowId != windowId) return false
        return true
    }

    /**
     * The screen as a picture, for the text fallback and the OCR pass.
     *
     * Two sources, and the order is the point:
     *
     *  - **a virtual display asks the helper first.** That path needs the lease's shell, is the *whole* display
     *    (origin 0,0), and is what actually works for a display with no system-drawn content — a system screenshot of
     *    an empty virtual display comes back as a 0-byte file (measured on emulator-5554: `screencap -d 13` wrote
     *    nothing). Routing OCR past it on a virtual display was a regression: the only remaining path would be an
     *    accessibility screenshot, which cannot see those pixels at all.
     *  - **falling back is the window screenshot**, which is what a main-screen run uses and what a virtual display
     *    uses only after its own still failed twice. Its picture is one window, so its origin is carried.
     *
     * [allowed] is the run's packages *as they are now* (`allowedPackages.current()`): the set grows as evidence
     * arrives, so a capture that took it once and kept it would photograph a window the run is no longer driving.
     */
    suspend fun captureScreenFrame(
        displayId: Int,
        allowed: Set<String>,
    ): dev.pocketagent.m0c.display.CapturedFrame? {
        if (displayId == MAIN_DISPLAY_ID) return captureScreenPng(displayId, allowed = allowed)
        return dev.pocketagent.m0c.display.captureVirtualFrame(
            still = { captureDisplayStill(displayId) },
            refusal = { taskFrameRefusal(displayId) },
            verifiedWindow = { captureScreenPng(displayId, allowed = allowed, requireFresh = true) },
        )
    }

    /**
     * A current still of the lease's whole display, origin (0,0), with no window attribution.
     *
     * H1: this is the helper's still. It has no window-screenshot
     * fallback: a window shot is a crop, and a caller that receives bare bytes has nowhere to put its origin — so it
     * would be shown as if it were the whole screen. The crop path is [captureScreenFrame], which returns a
     * [dev.pocketagent.m0c.display.CapturedFrame] with its origin attached.
     *
     * A run on the owner's own screen has no lease by design, and its picture comes from this service's own
     * `takeScreenshot` instead (F4), so there is nothing here to answer for it: the window path does.
     */
    private suspend fun captureDisplayStill(displayId: Int): ByteArray? {
        if (displayId == MAIN_DISPLAY_ID) return null
        val lease = displayLeases[displayId]
        if (lease == null) {
            recordCaptureRefusal("no_lease_for_display", displayId)
            return null
        }
        if (lease.binding.displayId != displayId) {
            recordCaptureRefusal("stale_lease_binding", displayId)
            return null
        }
        val identity = dev.pocketagent.m0c.display.VirtualDisplayLease(
            displayId = displayId,
            leaseId = lease.leaseId,
            connection = dev.pocketagent.m0c.display.DebugConnectionId(lease.leaseId),
        )
        val device = deviceFor(identity)
        if (device == null) {
            recordCaptureRefusal("no_task_device", displayId)
            return null
        }
        val frame = device.captureInlinePng(
            identity,
            timeoutMs = 4_000L,
            requireFresh = true,
            lastMutationAtMs = displayMutationAtMs[displayId],
        )
        if (frame != null) {
            recordCaptureRefusal("none", displayId)
            return frame
        }
        recordCaptureRefusal(device.lastCaptureRefusal, displayId)
        // No window fallback here: a cropped picture returned as bare bytes loses the origin that makes its points
        // tappable. The caller that wants a window shot asks captureScreenFrame, which carries it (H1).
        return null
    }


    /**
     * A picture of [displayId] taken by this accessibility service.
     *
     * VD-1124 §4: the same route is the fallback for a *virtual* display whose still capture failed (`frame` timed
     * out while the stream was fine). `AccessibilityService.takeScreenshot` can address a display, and the service
     * is granted that capability by its config, so this is a second, independent image source rather than a second
     * policy: the bytes still go through the caller's `FrameSample` judgement.
     */
    /**
     * E1: a picture of one window — never the whole screen, so our own overlay cannot appear in it.
     *
     * The previous version captured the display and hid the ball first. Three things were wrong with that, and each
     * was a device report waiting to happen: a Compose view was touched from the loop's thread (it throws), the
     * picture could be taken before the platform composited the hidden view, and the owner watched the ball blink on
     * every step. `takeScreenshotOfWindow` has none of those properties: the window is the subject, our overlay is a
     * different window, and nothing changes on screen.
     *
     * Coordinates: the picture is cropped to the window, so a recognised point has to be moved by the window's origin
     * before it can be tapped ([dev.pocketagent.m0c.display.CapturedFrame]). A full-screen window needs no shift.
     */
    suspend fun captureScreenPng(
        displayId: Int,
        timeoutMs: Long = 3_000,
        allowed: Set<String> = emptySet(),
        requireFresh: Boolean = false,
    ): dev.pocketagent.m0c.display.CapturedFrame? {
        val ball = ::capsuleUi.isInitialized
        val reviewUp = ball && capsuleUi.reviewCardVisible()
        val candidates = windowCandidates(displayId)
        val chosen = dev.pocketagent.m0c.display.CaptureWindow.choose(candidates, allowed)
        if (chosen == null) {
            recordCaptureRefusal("no_target_window", displayId)
            return null
        }
        // Re-read the windows immediately before the shot: a window can close, or its id be reused by another app,
        // between the observation the caller saw and this moment.
        val refusal = dev.pocketagent.m0c.display.CaptureWindow.verify(
            chosen = chosen,
            fresh = windowCandidates(displayId),
            allowed = allowed,
            cardVisible = reviewUp,
        )
        if (refusal != null) {
            recordCaptureRefusal(refusal.name.lowercase(), displayId, chosen.windowId)
            return null
        }
        // No bounds, no picture: a cropped image whose origin is unknown cannot be tapped on, and neither can one
        // whose window size is unknown (the picture may be scaled). Null means "the platform would not say"; a
        // negative coordinate is a real place and is accepted (VD-1124 J5).
        val bounds = chosen.bounds
        if (bounds == null || bounds.width <= 0 || bounds.height <= 0) {
            recordCaptureRefusal("no_bounds", displayId, chosen.windowId)
            return null
        }
        // E1 on API 34+: `takeScreenshotOfWindow` photographs the target window, so our overlay is a different
        // window and nothing has to be hidden. API 33 has no window screenshot; the display capture below includes
        // our capsule, so it steps aside for the shot (and only for it). The two platforms otherwise share the
        // same verification, bounds and origin rules.
        val legacyDisplayShot = Build.VERSION.SDK_INT < 34
        val hideBall = legacyDisplayShot && displayId == MAIN_DISPLAY_ID && ball
        val hidden = if (hideBall) {
            runCatching { onMain { capsuleUi.hideForScreenshot() } }
                .getOrElse {
                    recordCaptureRefusal("ball_hide_failed", displayId, chosen.windowId)
                    return null
                }
        } else {
            false
        }
        if (hideBall && !hidden && onMain { capsuleUi.reviewCardVisible() }) {
            recordCaptureRefusal("card_visible", displayId, chosen.windowId)
            return null
        }
        if (hidden) kotlinx.coroutines.delay(BALL_HIDE_SETTLE_MS)
        val shot = try {
            windowShot(chosen.windowId, displayId, bounds, timeoutMs, requireFresh)
        } finally {
            if (hidden) runCatching { onMain { capsuleUi.restoreAfterScreenshot() } }
        }
        if (shot == null) {
            if (taskFrameRefusal(displayId) == "none") recordCaptureRefusal("screenshot_unavailable", displayId, chosen.windowId)
            return null
        }
        // The window can move while it is being photographed (a dialog being dismissed, the IME appearing). The bytes
        // are cropped to where it was; if it is not there now, the origin does not describe this picture.
        val after = liveWindows(displayId).firstOrNull { it.windowId == chosen.windowId }?.bounds
        if (after == null || after != bounds) {
            recordCaptureRefusal("window_moved", displayId, chosen.windowId)
            return null
        }
        // H5: the approval card is read once more, *after* the shot. Read only at the start, a card that came up
        // during the capture would be in the picture — the owner's own question, cropped to the target window, given
        // to the model as the page.
        if (ball && capsuleUi.reviewCardVisible()) {
            recordCaptureRefusal("card_visible", displayId, chosen.windowId)
            return null
        }
        recordCaptureRefusal("none", displayId, chosen.windowId)
        return dev.pocketagent.m0c.display.CapturedFrame(
            png = shot,
            originX = bounds.left,
            originY = bounds.top,
            windowId = chosen.windowId,
            // The window's size on screen: the scale from the picture to the screen is this over the picture's own
            // size (J1). Without it a scaled picture's point cannot be placed.
            windowWidth = bounds.width,
            windowHeight = bounds.height,
        )
    }

    /**
     * The accessibility windows on [displayId], as capture candidates.
     *
     * Order is the platform's list order, which is bottom-to-top for windows; the same ordering the tree view relies
     * on (`lastOrNull { APPLICATION }`). Root is read only for the package, and a window whose root is gone is kept
     * with a null package so [dev.pocketagent.m0c.display.CaptureWindow.choose] skips it rather than us guessing.
     */
    private fun windowCandidates(displayId: Int): List<dev.pocketagent.m0c.display.CaptureWindow.Candidate> =
        liveWindows(displayId)

    /**
     * The windows on [displayId], whichever list has them.
     *
     * `windows` is the current display's list and only that one; a virtual display's windows are in
     * `windowsOnAllDisplays[displayId]`. Reading the wrong list is how the origin used to be silently (0,0) for every
     * virtual display — and a tap on an OCR point then landed somewhere else entirely. Both `choose` and the origin
     * come from this one function so they cannot describe different lists.
     */
    /** Exact observed app bounds, excluding the IME, for pixel-derived input regions. */
    fun observedWindowBounds(displayId: Int, windowId: Int): dev.pocketagent.contracts.Bounds? =
        liveWindows(displayId).firstOrNull { it.windowId == windowId && it.isApplication }?.bounds?.let {
            dev.pocketagent.contracts.Bounds(it.left, it.top, it.right, it.bottom)
        }

    private fun liveWindows(displayId: Int): List<dev.pocketagent.m0c.display.CaptureWindow.Candidate> = onMain {
        val windows = if (displayId == MAIN_DISPLAY_ID) {
            runCatching { windows }.getOrNull().orEmpty()
        } else {
            runCatching { windowsOnAllDisplays?.get(displayId) }.getOrNull().orEmpty()
        }
        windows.mapIndexed { index, window ->
            val rect = android.graphics.Rect()
            val bounds = if (runCatching { window.getBoundsInScreen(rect) }.isSuccess) {
                dev.pocketagent.m0c.display.CaptureWindow.Bounds(
                    left = rect.left,
                    top = rect.top,
                    width = rect.width(),
                    height = rect.height(),
                )
            } else {
                null
            }
            dev.pocketagent.m0c.display.CaptureWindow.Candidate(
                windowId = window.id,
                pkg = runCatching { window.root?.packageName?.toString() }.getOrNull(),
                isApplication = window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
                index = index,
                bounds = bounds,
            )
        }
    }

    /**
     * The window's own picture.
     *
     * API 34 photographs the window itself (`takeScreenshotOfWindow`), the only route that leaves our overlay and
     * the approval card out without hiding anything. Below 34 the same bytes are cut from a display screenshot by
     * [cropToWindow], and the caller has hidden the capsule for that shot. FLAG_SECURE on 34+ comes back as the
     * platform's own error code and is reported as `screenshot_secure`; on 33 a protected window is baked into the
     * display image as blank content, so the caller's blank-frame judgement refuses it as before.
     *
     * [bounds] describes the legacy (<34) crop; it is unused on 34+.
     */
    private suspend fun windowShot(
        windowId: Int,
        displayId: Int,
        bounds: dev.pocketagent.m0c.display.CaptureWindow.Bounds,
        timeoutMs: Long,
        requireFresh: Boolean,
    ): ByteArray? {
        // The platform rate-limits screenshots (ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT): two steps in quick
        // succession get the second refused. One bounded retry after the platform's own interval, and only for that
        // code — a secure window must not be retried, and a real failure must not be masked by a second attempt.
        val first = windowShotOnce(windowId, displayId, bounds, timeoutMs, requireFresh)
        if (first != null) return first
        if (taskFrameRefusal(displayId) != "screenshot_interval") return null
        kotlinx.coroutines.delay(SCREENSHOT_RETRY_MS)
        recordCaptureRefusal("none", displayId, windowId)
        val second = windowShotOnce(windowId, displayId, bounds, timeoutMs, requireFresh)
        if (second == null && taskFrameRefusal(displayId) == "none") recordCaptureRefusal("screenshot_interval", displayId, windowId)
        return second
    }

    /** One attempt; the platform's own reason is recorded in [captureRefusals] when it fails. */
    private suspend fun windowShotOnce(
        windowId: Int,
        displayId: Int,
        bounds: dev.pocketagent.m0c.display.CaptureWindow.Bounds,
        timeoutMs: Long,
        requireFresh: Boolean,
    ): ByteArray? {
        val legacyDisplayShot = Build.VERSION.SDK_INT < 34
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
        val timestamp = java.util.concurrent.atomic.AtomicLong()
        val reason = java.util.concurrent.atomic.AtomicReference("timeout")
        val attempts = screenshotAttempts.computeIfAbsent(displayId) { java.util.concurrent.atomic.AtomicLong() }
        val mine = attempts.incrementAndGet()
        val callback = object : TakeScreenshotCallback {
            override fun onSuccess(result0: ScreenshotResult) {
                timestamp.set(result0.timestamp)
                val png = runCatching {
                    result0.hardwareBuffer.use { buffer ->
                        val hardware = android.graphics.Bitmap.wrapHardwareBuffer(buffer, result0.colorSpace)
                            ?: return@runCatching null
                        val software = hardware.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        hardware.recycle()
                        val picture = if (legacyDisplayShot) cropToWindow(software, bounds) else software
                        if (picture !== software) software.recycle()
                        val out = java.io.ByteArrayOutputStream()
                        picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                        picture.recycle()
                        out.toByteArray()
                    }
                }.getOrNull()
                if (png == null) reason.set("screenshot_decode_failed") else result.set(png)
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                reason.set(
                    when (errorCode) {
                        // ERROR_TAKE_SCREENSHOT_SECURE_WINDOW is API 34; its value is 6 and that is the code a
                        // protected window reports. The display route on 33 never produces it.
                        6 -> "screenshot_secure"
                        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "screenshot_interval"
                        else -> "screenshot_error_$errorCode"
                    },
                )
                latch.countDown()
            }
        }
        val requestedAt = android.os.SystemClock.uptimeMillis()
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                takeScreenshotOfWindow(windowId, mainExecutor, callback)
            } else {
                takeScreenshot(displayId, mainExecutor, callback)
            }
        }.onFailure { reason.set("screenshot_unavailable") }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        var png = result.get()
        if (png != null && requireFresh &&
            !dev.pocketagent.m0c.display.freshWindowTimestamp(timestamp.get(), requestedAt, android.os.SystemClock.uptimeMillis())
        ) {
            png = null
            reason.set("vd_frame_stale")
        }
        if (screenshotAttempts[displayId] === attempts && attempts.get() == mine) {
            if (png == null) recordCaptureRefusal(reason.get(), displayId, windowId)
        }
        return png
    }

    /**
     * Cuts [bounds] out of a display screenshot while keeping the picture's coordinate frame.
     *
     * The result is window-sized even when the window hangs off the display: returning a smaller bitmap for that
     * case would change `windowWidth / pictureWidth`, the scale a caller uses to turn a picture point into a screen
     * point. A fully on-screen window takes the cheap direct copy instead.
     */
    private fun cropToWindow(
        source: android.graphics.Bitmap,
        bounds: dev.pocketagent.m0c.display.CaptureWindow.Bounds,
    ): android.graphics.Bitmap {
        val fits = bounds.left >= 0 && bounds.top >= 0 &&
            bounds.right <= source.width && bounds.bottom <= source.height
        if (fits) {
            return android.graphics.Bitmap.createBitmap(source, bounds.left, bounds.top, bounds.width, bounds.height)
        }
        val out = android.graphics.Bitmap.createBitmap(bounds.width, bounds.height, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(out).drawBitmap(source, -bounds.left.toFloat(), -bounds.top.toFloat(), null)
        return out
    }

    /** The newest screenshot attempt; a late callback from an older one is ignored when it publishes its verdict. */
    private val screenshotAttempts = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicLong>()

    /**
     * The reason the last fallback capture had no picture, for the OCR fallback's log line.
     *
     * `none` when a picture was produced (or when no attempt has been made yet).
     */
    fun taskFrameRefusal(): String = lastTaskFrameRefusal

    fun taskFrameRefusal(displayId: Int): String =
        captureRefusals[displayId]?.reason ?: "none"

    /**
     * The package set the fallback must photograph, as the run knows it *now*.
     *
     * A3: the set grows on evidence (Settings -> settings.intelligence after one tap), so a capture that took it once
     * at wiring time would keep refusing the window the run is actually driving. The run installs the reader here
     * before the loop starts and clears it after; a capture with no run behind it gets an empty set, which photographs
     * nothing rather than guessing a package.
     */
    @Volatile
    var allowedForCapture: (() -> Set<String>)? = null

    /** The run's current packages, or empty when no run installed a reader. */
    fun currentAllowedForCapture(): Set<String> =
        runCatching { allowedForCapture?.invoke() }.getOrNull().orEmpty()

    /**
     * Whether a lease is still a live display that can be observed.
     *
     * G6's health check, asked at the two moments a kept screen matters: when it is kept (a helper that died during
     * the last step) and when it is handed to the next task (a helper that died while the phone sat idle). It is
     * answered from a fresh observation of the display, not from a remembered flag, because a remembered flag is
     * exactly what is stale in both cases.
     */
    fun virtualDisplayHealthy(lease: dev.pocketagent.m0c.display.VirtualDisplayLease): Boolean {
        if (deviceFor(lease) == null) return false
        val current = displayLeases[lease.displayId] ?: return false
        if (current.leaseId != lease.leaseId) return false
        val observation = runCatching { observeStageDisplay(lease.displayId, "health", 0L) }.getOrNull() ?: return false
        // Negative generations are the backend's own "I could not read this display" (see DisplayObservationBackend).
        return observation.generation >= 0
    }

    /** The package in front of [displayId] right now, or null when nothing of ours can say. */
    fun frontPackageOnDisplay(displayId: Int): String? {
        val observation = runCatching { observeStageDisplay(displayId, "front-check", 0L) }.getOrNull()
            ?: return null
        return dev.pocketagent.engine.ObservationFacts.foregroundWindow(observation)?.pkg
    }

    /** True when any virtual display is currently registered, whatever display the caller resolved. */
    fun hasAnyVirtualDisplay(): Boolean = displayLeases.isNotEmpty()

    /**
     * M01c: one short-deadline still of the task display, accepting any whole PNG.
     *
     * Used only for the live window's first picture, which is usually the display before the target has drawn. Shares
     * the helper's capture channel; the run calls it before the loop starts, so it cannot race an OCR step capture.
     */
    suspend fun captureTaskFrameAny(displayId: Int, timeoutMs: Long = 2_000): ByteArray? {
        val lease = displayLeases[displayId] ?: return null
        if (lease.binding.displayId != displayId) return null
        val identity = dev.pocketagent.m0c.display.VirtualDisplayLease(
            displayId = displayId,
            leaseId = lease.leaseId,
            connection = dev.pocketagent.m0c.display.DebugConnectionId(lease.leaseId),
        )
        val device = deviceFor(identity) ?: return null
        return device.captureAnyPng(identity, timeoutMs = timeoutMs)
    }

    /**
     * M01b: starts the helper's H.264 encoder for the current task display.
     *
     * The session calls this after the display exists. Returns the loopback port, or null when there is no task
     * display or the helper refused; the null must reach the owner as "no live picture", never as a blank stream.
     */
    suspend fun startTaskStream(
        lease: dev.pocketagent.m0c.display.VirtualDisplayLease?,
        fps: Int,
    ): Int? = lease?.let { deviceFor(it)?.startStream(it, fps) }

    /** M01b: the owner changed the frame rate; the helper caps it at the panel and encoder. */
    suspend fun setTaskStreamFps(
        lease: dev.pocketagent.m0c.display.VirtualDisplayLease?,
        fps: Int,
    ): Int? = lease?.let { deviceFor(it)?.setStreamFps(it, fps) }

    /** M01b: asks for an immediate key frame after a UI surface attached. */
    suspend fun requestTaskKeyFrame(lease: dev.pocketagent.m0c.display.VirtualDisplayLease?): Boolean =
        lease?.let { deviceFor(it)?.requestKeyFrame(it) } ?: false

    /** M01b: tells the encoder to stop; fire-and-forget, the display release closes the helper anyway. */
    fun sendTaskStreamStop(lease: dev.pocketagent.m0c.display.VirtualDisplayLease?) {
        lease?.let { deviceFor(it)?.sendStreamStop(it) }
    }

    /**
     * M01b: one journal line when the live stream could not start.
     *
     * A failed stream is not a failed task: the run continues with step screenshots. The line carries the reason and
     * the lease only — never screen content, and never a promise that there is a picture.
     */
    fun recordLiveStream(line: String) {
        Log.w(TAG, line)
        recorder.record("live-stream", mapOf("line" to line))
    }

    /** The shell this process has, or null when there is no pairing. Read by the care facade. */
    fun shell(): dev.pocketagent.m0c.display.ShellTransport? = shellTransport

    /**
     * Drops the installed shell because its channel is gone, and publishes that.
     *
     * One place for "the transport is not the truth any more": pairing loss, a failed probe, a disconnect and forget
     * all have to leave the same state, or one of them will keep answering Ready for a dead link (F10).
     */
    fun clearShellTransport(why: String) {
        val had = shellTransport
        shellTransport = null
        if (had != null) Log.i(TAG, "shell cleared reason=$why")
        recorder.record("transport-cleared", mapOf("reason" to why))
        // The link reports itself, too: the pages and the notifications read the same state.
        runCatching {
            dev.pocketagent.m0c.display.VdPairing.current()?.onDisconnected(
                dev.pocketagent.m0c.display.DebugDisconnectReason.LINK_FAILED,
            )
        }
    }

    /** Installs the shell a virtual display may be launched through. Null disarms every later launch. */
    fun setShellTransport(transport: dev.pocketagent.m0c.display.ShellTransport?) {
        shellTransport = transport
        // The mute ledger and the accessibility repair both need a channel. A phone that was rebooted while an
        // app was muted has entries on disk and no memory of writing them, so this is where they are given back.
        if (transport == null) return
        val care = care ?: return
        Thread({
            val pending = runCatching { care.recoverMutedApps() }.getOrDefault(emptyList())
            if (pending.isNotEmpty()) Log.w(TAG, "muted apps still to restore: ${pending.size}")
            runCatching { care.grantRecoveryPermissionsIfAllowed() }
            runCatching { care.publishAccessibility(listed = accessibilityListed(), connected = instance != null) }
        }, "m0c-care-recover").start()
    }

    /**
     * W1d: the device-care facade — locks, the unlock gate, the mute ledger and the accessibility repair.
     *
     * Null until the service is connected, which is also when the session can first be asked to run anything.
     */
    @Volatile
    var care: dev.pocketagent.m0c.care.DeviceCare? = null
        private set

    /**
     * Whether [pkg] has a visible window on the owner's own screen right now.
     *
     * The mute decision needs this: `PLAY_AUDIO` is set per package, so muting an app the owner is using in
     * their hands silences it for them. A window whose root cannot be read counts as "not the owner's app":
     * guessing the other way would leave an app audible in a task, which is the smaller failure.
     */
    fun visibleOnMainScreen(pkg: String): Boolean = runCatching {
        captureOcclusionWindowsOn(MAIN_DISPLAY_ID).any { it.pkg == pkg }
    }.getOrDefault(false)

    /**
     * Whether the platform's accessibility list still contains this app's service.
     *
     * A `settings get`-free read: the platform's own list is the authority, and reading it needs no shell.
     */
    fun accessibilityListed(): Boolean = runCatching {
        val enabled = android.provider.Settings.Secure.getInt(
            contentResolver,
            android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
            0,
        ) == 1
        if (!enabled) return false
        val raw = android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        dev.pocketagent.m0c.care.AccessibilityList.contains(
            raw,
            dev.pocketagent.m0c.care.AccessibilityCommands.component(packageName, javaClass.name),
        )
    }.getOrDefault(false)

    /**
     * The arming attempt in flight, or null when there is none.
     *
     * Counting attempts was never the real limit: one attempt is an mDNS lookup plus a walk of the whole
     * ephemeral port range, measured at 27–44 seconds on the emulator. And on the run that produced
     * AUTO-STALL there were **two** chains at once — the task display's own arm and the pairing link's
     * auto-rearm — so the same scan was done twice, interleaved, and the task sat on its first step for
     * 124 seconds.
     *
     * A second caller **waits on the same attempt** rather than starting a competing scan or being told no:
     * a task that arrives while the app is already arming is asking the same question, and the honest answer
     * is that attempt's result. Its own budget still bounds the wait, so a caller cannot be held past the
     * point where it must decide.
     */
    private class ArmAttempt(val startedAtMs: Long) {
        val done = java.util.concurrent.CountDownLatch(1)
        @Volatile
        var result: Boolean = false
    }

    @Volatile
    private var armAttempt: ArmAttempt? = null

    /**
     * F6: the last attempt found no ADB port at all.
     *
     * `discoverAdbPort` answering null is not "adbd is still coming up" — there is nowhere to connect, and the next
     * attempt would run the same mDNS lookup plus port walk again. The old behaviour spent the whole 8 s budget
     * (three attempts and two 2 s pauses) on it; this fact lets [ArmPolicy.hopeless] stop after the first.
     */
    @Volatile
    private var armNoAdbPort: Boolean = false

    /**
     * Builds the shell a virtual display may be launched through, from the pairing this owner already made.
     *
     * The product path: the app talks to its own adbd over TLS with the key its pairing produced, so no
     * host bridge and no root is involved. The endpoint is found through mDNS and the port scan because
     * `service.adb.tls.port` is not readable by an app, and the peer is refused unless it is loopback
     * with the certificate the pairing pinned.
     *
     * Returns false when there is nothing to build from — no pairing, no endpoint, or no port. The caller
     * then has no shell, and every virtual-display launch fails closed.
     *
     * [budgetMs] is a wall-clock limit, not an attempt count: the task that asks for a display must know
     * within it whether it has one, whether or not another caller is already arming.
     */
    fun armPairingTransport(budgetMs: Long = dev.pocketagent.m0c.display.ArmPolicy.BUDGET_MS): Boolean {
        // Arming is a TLS handshake plus a shell round trip. On Main that is NetworkOnMainThreadException
        // at best and an ANR at worst, both of which have happened, so a caller on Main is told no and
        // the reason is recorded instead of being left to look like "this phone has no adbd".
        if (ArmPolicy.isMainThread(android.os.Looper.myLooper(), android.os.Looper.getMainLooper())) {
            Log.w(TAG, "transport-arm refused reason=main_thread")
            recorder.record("transport-arm", mapOf("ok" to false, "reason" to "main_thread"))
            return false
        }
        val now = System.currentTimeMillis()
        // A shell that is already installed is *probed*, not trusted because the object is non-null.
        //
        // F10: the owner typed a wrong pairing code, the app said "paired", and the status bar said it was not.
        // The object outlives the connection it was built on, so "there is a transport" answered "yes" long after
        // the channel was dead. One cheap command is the only evidence that counts; a failed probe drops the
        // object and falls through to a fresh attempt, which is the reconnect the review asked for.
        val installed = shellTransport
        if (installed != null) {
            val alive = runCatching { installed.exec("id", timeoutMs = PROBE_TIMEOUT_MS) }
                .getOrNull()
                ?.let { dev.pocketagent.m0c.display.ArmPolicy.isShellIdentity(it) } == true
            if (alive) return true
            Log.w(TAG, "transport-arm installed shell is dead; dropping it and reconnecting")
            recorder.record("transport-arm", mapOf("ok" to false, "reason" to "installed_shell_dead"))
            clearShellTransport("probe_failed")
        }
        val mine = ArmAttempt(now)
        val existing = synchronized(this) {
            armAttempt ?: mine.also { armAttempt = it }
        }
        if (existing !== mine) {
            // Wait for the attempt that is already running, but only for what is left of *this* caller's budget:
            // the joiner has its own deadline to meet, and it is usually later than the attempt's start.
            val left = (existing.startedAtMs + budgetMs - now).coerceAtLeast(0)
            val waited = runCatching { existing.done.await(left, java.util.concurrent.TimeUnit.MILLISECONDS) }
                .getOrDefault(false)
            val ok = waited && existing.result
            Log.i(TAG, "transport-arm joined attempt inFlightMs=${now - existing.startedAtMs} ok=$ok")
            recorder.record(
                "transport-arm",
                mapOf(
                    "ok" to ok,
                    "reason" to if (waited) "joined" else "joined_timeout",
                    "alreadyMs" to (now - existing.startedAtMs),
                ),
            )
            return ok
        }
        val deadlineAt = now + budgetMs
        try {
            val ok = ArmPolicy.retrying(
                arm = { armOnce(deadlineAt) },
                onAttempt = { attempt, ok ->
                    recorder.record("transport-arm-attempt", mapOf("attempt" to attempt, "ok" to ok))
                },
                deadlineAtMs = deadlineAt,
                // A port that does not exist cannot appear by sleeping; wireless debugging off is the same kind of
                // fact. Both stop the retries instead of spending the rest of the 8 s budget.
                hopeless = { ArmPolicy.hopeless(armNoAdbPort, wirelessDebuggingOn()) },
            )
            mine.result = ok
            recorder.record(
                "transport-arm-budget",
                mapOf("ok" to ok, "budgetMs" to budgetMs, "spentMs" to (System.currentTimeMillis() - now)),
            )
            return ok
        } finally {
            synchronized(this) { if (armAttempt === mine) armAttempt = null }
            mine.done.countDown()
        }
    }

    /** The phone's own switch; unreadable counts as on. */
    private fun wirelessDebuggingOn(): Boolean =
        dev.pocketagent.m0c.display.AndroidPairingEnvironment(this).debuggingEnabled()

    /** One arming attempt: find the port, build the shell, and prove it with `id`. */
    private fun armOnce(deadlineAtMs: Long): Boolean {
        val dir = pairingStoreDir()
        armNoAdbPort = false
        val port = discoverAdbPort(deadlineAtMs)
        if (port == null) {
            armNoAdbPort = true
            Log.w(TAG, "transport-arm refused reason=no_adb_port")
            recorder.record("transport-arm", mapOf("ok" to false, "reason" to "no_adb_port"))
            return false
        }
        val (certPem, keyPem) = runCatching { dev.pocketagent.m0c.display.pairing.Pairing.credentials(dir) }
            .getOrElse {
                Log.w(TAG, "transport-arm refused reason=no_identity", it)
                recorder.record("transport-arm", mapOf("ok" to false, "reason" to "no_identity"))
                return false
            }
        // The proof gate is what makes this channel trustworthy: an unproven leaf must deliver a
        // nonce only a shell can send (see ShellProofGate) before any command of ours may run.
        val gate = dev.pocketagent.m0c.display.ShellProofGate(
            receiver = "$packageName/${dev.pocketagent.m0c.display.ShellProof.RECEIVER_CLASS}",
        )
        val transport = dev.pocketagent.m0c.display.PairingShellTransport(
            certPem = certPem,
            keyPem = keyPem,
            host = "127.0.0.1",
            port = port,
            storeDir = dir,
            proof = gate,
        )
        // Success is the shell's own identity, not "the socket answered": a loopback listener can
        // finish a TLS handshake and still be nothing. Only uid 2000 is this phone's adbd.
        // The probe is part of the same budget: an 8 s handshake after the deadline is a task already late.
        val probeBudget = (deadlineAtMs - System.currentTimeMillis()).coerceIn(1_000L, 8_000L).toInt()
        val probe = runCatching { transport.exec("id", timeoutMs = probeBudget) }
        val output = probe.getOrNull()
        if (output == null || !ArmPolicy.isShellIdentity(output)) {
            val cause = probe.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message?.take(160)}" }
            Log.w(TAG, "transport-arm refused reason=not_shell port=$port cause=$cause output=${output?.take(80)}")
            recorder.record(
                "transport-arm",
                mapOf(
                    "ok" to false,
                    "reason" to if (output == null) "unreachable" else "not_shell",
                    "port" to port,
                    "cause" to cause,
                ),
            )
            return false
        }
        shellTransport = transport
        Log.i(TAG, "transport-arm ok port=$port")
        dev.pocketagent.m0c.display.VdPairing.current()?.onShellInstalled()
        recorder.record("transport-arm", mapOf("ok" to true, "port" to port))
        return true
    }

    /**
     * The port adbd listens on, mDNS first and the scan as a fallback.
     *
     * mDNS is the cheap answer when the record is fresh, and the scan is the one that still works
     * when it is not: the record outlives a toggle and has been seen naming a port that was already
     * gone. [MdnsAdbFinder.findLivePort] refuses both a foreign address and a port nobody listens on,
     * so a stale record costs one discovery rather than a wrong connection.
     *
     * Everything here is bounded by [deadlineAtMs] (AUTO-STALL): waiting for a record nobody advertises
     * used to cost 27–44 seconds per attempt, which is how a task ended up frozen on its first step.
     */
    private fun discoverAdbPort(deadlineAtMs: Long): Int? {
        val remaining = deadlineAtMs - System.currentTimeMillis()
        if (remaining <= 0) return null
        // F6: with wireless debugging off there is no port to look for, and a task was told so only after eight
        // seconds of looking. The port that worked last is still tried: an answer there outranks the switch.
        if (!wirelessDebuggingOn()) {
            val cached = runCatching { dev.pocketagent.m0c.display.AdbPortScanner.cached(this) }.getOrNull()
            Log.i(TAG, "adb-port source=cached port=$cached reason=wireless_debugging_off")
            recorder.record("adb-port", mapOf("source" to "cached", "port" to cached, "reason" to "wireless_debugging_off"))
            return cached
        }
        val advertised = runCatching {
            dev.pocketagent.m0c.display.MdnsAdbFinder.findLivePort(this, timeoutMs = minOf(remaining, 2_000))
        }.getOrNull()
        if (advertised != null) {
            Log.i(TAG, "adb-port source=mdns port=$advertised")
            recorder.record("adb-port", mapOf("source" to "mdns", "port" to advertised))
            return advertised
        }
        val scanned = runCatching {
            dev.pocketagent.m0c.display.AdbPortScanner.discover(this, deadlineAtMs = deadlineAtMs)
        }.getOrNull()
        if (scanned != null) {
            Log.i(TAG, "adb-port source=scan port=$scanned")
            recorder.record("adb-port", mapOf("source" to "scan", "port" to scanned))
        }
        return scanned
    }

    /** The main screen's size and density, which is what a task display copies (the spec says so). */
    fun mainDisplaySpec(): dev.pocketagent.m0c.display.DisplaySpec {
        val density = resources.displayMetrics.densityDpi
        val (width, height) = realDisplaySize()
        return dev.pocketagent.m0c.display.DisplaySpec(width, height, density)
    }

    /**
     * Builds the thing that gives a task its display.
     *
     * One constructor for both the production loop and `vd-selftest`, so the self-test cannot pass on
     * a path the product does not take (which is the whole reason it exists).
     */
    fun taskDisplay(mode: dev.pocketagent.m0c.display.DisplayMode): dev.pocketagent.m0c.display.TaskDisplay =
        dev.pocketagent.m0c.display.TaskDisplay(
            mode = mode,
            armTransport = { armPairingTransport() },
            currentTransport = { shellTransport },
            newDevice = { transport ->
                dev.pocketagent.m0c.display.LeaseVirtualDisplayDevice(
                    transport = transport,
                    helperJarPath = HELPER_JAR_PATH,
                    helperJarProvider = { helperJarBytes() },
                    displaySpec = mainDisplaySpec(),
                    log = { line -> android.util.Log.i("M0C", line) },
                    captureClock = android.os.SystemClock::uptimeMillis,
                    taggedCaptureReplies = true,
                ).also { device ->
                    taskDevice = device
                    // Registered per lease when the display is created; the closure only exposes the instance.
                    device.onLeaseCreated = { lease -> devicesByLease[lease.leaseId] = device }
                }
            },
            register = { displayId, leaseId, transport ->
                registerVirtualDisplay(displayId, leaseId, transport)
            },
            unregister = { displayId, leaseId -> unregisterVirtualDisplay(displayId, leaseId) },
            spec = mainDisplaySpec(),
            log = { line -> Log.i(TAG, line); recorder.record("task-display", mapOf("line" to line)) },
            removeTasks = { displayId, transport ->
                // Through the shell that made the display: the tasks on it belong to it, and the app
                // itself may not remove another display's tasks.
                val result = dev.pocketagent.m0c.display.DisplayTaskRemoval.removeAllOn(displayId) { command ->
                    transport.exec(command, 8_000)
                }
                Log.i(TAG, "display-tasks-release $result")
                recorder.record(
                    "display-tasks-release",
                    mapOf("display" to result.displayId, "removed" to result.removed.size, "error" to result.error),
                )
            },
            reap = { transport ->
                // Orphans only exist when a previous task died without its finally (a process kill), so
                // this is the one place that can find them: the shell is armed, and nothing is created
                // for this task yet.
                val left = dev.pocketagent.m0c.display.OrphanReaper.reap { command -> transport.exec(command, 5_000) }
                Log.i(TAG, "helper-reap killed=${left == 0} remaining=$left")
                recorder.record("helper-reap", mapOf("remaining" to left))
                check(left == 0) { "helpers left: $left" }
            },
        )

    /**
     * The helper dex, straight out of our own assets.
     *
     * It is a build output (see `m0c-lib/build.gradle.kts`), so a missing one is a broken build rather
     * than something to work around: the caller gets an exception and the create fails closed.
     */
    fun helperJarBytes(): ByteArray = assets.open(HELPER_ASSET).use { it.readBytes() }

    /**
     * Pushes the small atms launch helper once per shell.
     *
     * The same dex the display helper runs from, copied to its own path so a launch never depends on a display
     * having been made. A failed push is not fatal: the caller falls back to `am start --display`, and the log says
     * which route answered.
     */
    /** Where an atms launch ended up, as far as this shell can see before its deadline. */
    private enum class Landing { Visible, OnMain, Unknown }

    /**
     * Waits for the launched task to appear on [display], up to [LANDING_DEADLINE_MS].
     *
     * Reads the platform's own per-display front window. A task that appears on the owner's display is reported as
     * such — the caller must not relaunch, because a second `am start` is a second launch of the same app (and, on
     * the phone measured, a second chance to land in front of the owner).
     */
    private fun pollLanding(
        transport: dev.pocketagent.m0c.display.ShellTransport,
        display: Int,
        pkg: String,
    ): Landing {
        val deadline = System.currentTimeMillis() + LANDING_DEADLINE_MS
        while (System.currentTimeMillis() < deadline) {
            val roots = listRootTasks()
            if (roots?.any { it.displayId == display && it.pkg == pkg } == true) return Landing.Visible
            if (launchForegroundPackage(display) == pkg) return Landing.Visible
            if (launchForegroundPackage(MAIN_DISPLAY_ID) == pkg) return Landing.OnMain
            val dump = runCatching { transport.exec("dumpsys activity activities", 4_000) }.getOrNull()
            if (dump != null) {
                val here = dev.pocketagent.m0c.display.MainScreenUse.frontOnMain(dump, display)
                if (here == pkg) return Landing.Visible
                val owner = dev.pocketagent.m0c.display.MainScreenUse.frontOnMain(dump, MAIN_DISPLAY_ID)
                if (owner == pkg) return Landing.OnMain
            }
            Thread.sleep(LANDING_POLL_MS)
        }
        return Landing.Unknown
    }

    /**
     * Makes sure the launch helper for this build is on the shell, and returns its path.
     *
     * The path names the content hash: two builds that happen to have the same byte size are still two versions, and
     * the old size check would have kept the previous dex forever (§2 review). A file that is already there is the
     * same build by definition, so the push is skipped — but the *name* is what decides that, never a stat of a
     * fixed path.
     */
    private fun ensureLaunchHelper(transport: dev.pocketagent.m0c.display.ShellTransport): String? {
        val bytes = runCatching { assets.open(LAUNCH_ASSET).use { it.readBytes() } }.getOrNull() ?: return null
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val path = dev.pocketagent.m0c.display.LeaseLaunch.probeJarPathFor(hash)
        val present = runCatching {
            transport.exec("stat -c %s $path 2>/dev/null", 3_000).trim().toLongOrNull()
        }.getOrNull()
        if (present == bytes.size.toLong()) return path
        runCatching { transport.exec("rm -f /data/local/tmp/pa-launch-*.jar 2>/dev/null", 3_000) }
        return runCatching {
            transport.pushFile(path, bytes, timeoutMs = 20_000)
            path
        }.onFailure { Log.w(TAG, "launch-helper push failed: ${it.javaClass.simpleName}") }.getOrNull()
    }

    /** Where [dev.pocketagent.m0c.display.pairing.Pairing] keeps the key and certificate it must present again. */
    private fun pairingStoreDir(): String =
        java.io.File(filesDir, "pairing").apply { mkdirs() }.absolutePath

    private data class LeaseBinding(
        val leaseId: String,
        val backend: DisplayObservationBackend,
        val binding: dev.pocketagent.contracts.DisplayBinding,
        /** The live shell that created this display; the only channel allowed to launch onto it. */
        val transport: dev.pocketagent.m0c.display.ShellTransport?,
    )

    fun registerVirtualDisplay(displayId: Int, leaseId: String): Boolean =
        registerVirtualDisplay(displayId, leaseId, shellTransport)

    /**
     * Registers a virtual display together with the shell that owns it.
     *
     * The transport is not optional in the sense that matters: a display registered without one still observes,
     * but every launch onto it is refused instead of falling back to the main display. That is deliberate — the
     * app cannot start an activity on another display itself (`ActivityOptions.setLaunchDisplayId` throws
     * `SecurityException`), and a silent fallback is exactly how a task ends up looking at the wrong screen.
     */
    fun registerVirtualDisplay(
        displayId: Int,
        leaseId: String,
        transport: dev.pocketagent.m0c.display.ShellTransport?,
    ): Boolean {
        if (displayId <= dev.pocketagent.contracts.MAIN_DISPLAY_ID || leaseId.isBlank()) return false
        displayLeases[displayId]?.backend?.close()
        val backend = DisplayObservationBackend(this, displayId, leaseId, targetPackage)
        displayLeases[displayId] = LeaseBinding(
            leaseId = leaseId,
            backend = backend,
            binding = dev.pocketagent.contracts.DisplayBinding(displayId, leaseId, backend.incarnation),
            transport = transport,
        )
        noteDisplayMutation(displayId)
        Log.i(TAG, "vd-register display=$displayId lease=$leaseId incarnation=${backend.incarnation}")
        return true
    }

    /** Unregister only the lease that is current: a stale close must not free a replacement display. */
    fun unregisterVirtualDisplay(displayId: Int, leaseId: String): Boolean {
        val current = displayLeases[displayId] ?: return false
        if (current.leaseId != leaseId) return false
        current.backend.close()
        displayLeases.remove(displayId)
        captureRefusals.remove(displayId)
        displayMutationAtMs.remove(displayId)
        screenshotAttempts.remove(displayId)
        Log.i(TAG, "vd-unregister display=$displayId lease=$leaseId")
        return true
    }

    /**
     * The display a newly started task runs on: the single registered virtual display, or the main display.
     *
     * VD-MB-S3 round 2: a task started while a lease is registered belongs to that screen — that is what makes the
     * VD path actually used instead of silently falling back to the current-display backend.
     */
    private fun taskDisplayId(): Int = displayLeases.keys.minOrNull() ?: MAIN_DISPLAY_ID

    /**
     * The display a task started *now* would run on.
     *
     * It has to be answered from the live leases, not from a value recorded when the engine starts: the session
     * opens the target **before** it sends the start command, so a value set later would still be the main display
     * and the target would be launched — and left — on the wrong screen.
     */
    fun currentTaskDisplay(): Int = taskDisplayId()

    /**
     * Opens [activity] of [pkg] on the display the current task is bound to.
     *
     * Only the shell that created the display may launch onto it, so the command goes through that lease's
     * [dev.pocketagent.m0c.display.ShellTransport]. The app cannot do this itself: `ActivityOptions.setLaunchDisplayId`
     * throws `SecurityException`, and `am start` from the app's own process is refused because it runs as the app's
     * uid rather than as the shell.
     *
     * Fail-closed by contract. A display with no transport, a component outside the whitelist, or a failed command
     * all return false — the caller hands the task back with `launch_refused`. There is deliberately no fallback to
     * starting on the main display: that is how a task silently ends up observing a screen it never launched on.
     */
    /**
     * The reason the last [launchOnTaskDisplay] refused, or null when it launched.
     *
     * §2 review: "the owner is using it" kept collapsing into `false`, which every caller read as "could not open".
     * The service already knows which refusal it made; this is that answer, and the session turns it into the
     * structured [dev.pocketagent.agent.DegradeCause.IN_USE_ON_MAIN] notice.
     */
    @Volatile
    private var lastLaunchRefusal: String? = null

    /** Why the last launch did not happen, in the service's own words; null when it did. */
    fun launchRefusal(): String? = lastLaunchRefusal

    /**
     * The display the task currently resolves to.
     *
     * Still used by the self-check, the scripted plan and the single-app fallback path; a *staged* run binds the
     * display it was given instead (see the overload below), because re-resolving here was how a stage could open on
     * a different screen from the one it observes.
     */
    fun launchOnTaskDisplay(pkg: String, activity: String): Boolean = launchOnTaskDisplay(pkg, activity, taskDisplayId())

    /**
     * V-04 / H17: the app's own `ActivityOptions.setLaunchDisplayId` attempt.
     *
     * The measured OriginOS failure was a background start that was refused here, or accepted and then landed the
     * task on display 0. A successful start must be followed by proof of landing on the requested display.
     */
    fun launchOnTaskDisplayFromApp(
        pkg: String,
        activity: String,
        display: Int,
        cold: Boolean = false,
        timeoutMs: Long = LANDING_DEADLINE_MS,
        pullBackIfLandedOnMain: Boolean = false,
    ): Boolean {
        lastLaunchRefusal = null
        if (display == MAIN_DISPLAY_ID) {
            lastLaunchRefusal = "main_display"
            return false
        }
        val lease = displayLeases[display]
        if (lease == null || lease.binding.displayId != display) {
            lastLaunchRefusal = "no_lease"
            Log.w(TAG, "launch-app-options refused display=$display reason=no_lease")
            return false
        }
        val initialRoots = listRootTasks()
        val initialFront = launchForegroundPackage(MAIN_DISPLAY_ID)
        if (pkg != packageName && initialFront == pkg) {
            lastLaunchRefusal = LAUNCH_IN_USE_ON_MAIN
            return false
        }
        val landing = OemLaunchLanding(packageName, pkg, initialFront, initialRoots)
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .setClassName(pkg, activity)
            .addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    (if (cold) android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK else 0),
            )
        val options = android.app.ActivityOptions.makeBasic().apply {
            setLaunchDisplayId(display)
        }
        noteDisplayMutation(display)
        runCatching { startActivity(intent, options.toBundle()) }.getOrElse { e ->
            lastLaunchRefusal = "app_options_refused"
            Log.w(TAG, "launch-app-options display=$display pkg=$pkg refused ${e.javaClass.simpleName}")
            return false
        }
        Log.i(TAG, "launch-app-options display=$display pkg=$pkg accepted")
        return waitForTaskOnDisplay(display, pkg, timeoutMs, pullBackIfLandedOnMain, landing)
    }

    /** Reads the focused window, including our own UI and the OEM prompt, without waiting for an app tree. */
    private fun launchForegroundPackage(display: Int): String? = onMain {
        windowsForDisplay(display)
            .filter {
                it.displayId == display && (display != MAIN_DISPLAY_ID || it.isFocused || it.isActive) &&
                    (it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM)
            }
            .maxByOrNull { it.layer }
            ?.let { runCatching { it.root?.packageName?.toString() }.getOrNull() }
    }

    private fun waitForTaskOnDisplay(
        display: Int,
        pkg: String,
        timeoutMs: Long,
        pullBackIfLandedOnMain: Boolean,
        landing: OemLaunchLanding,
    ): Boolean {
        var deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var sawPrompt = false
        do {
            val mainFront = launchForegroundPackage(MAIN_DISPLAY_ID)
            if (landing.observe(mainFront)) {
                sawPrompt = true
                deadline = maxOf(deadline, android.os.SystemClock.elapsedRealtime() + OEM_PROMPT_GRACE_MS)
                Log.i(TAG, "launch-oem-prompt display=$display pkg=$pkg prompt=$mainFront")
            }
            val roots = listRootTasks()
            if (roots?.any { it.displayId == display && it.pkg == pkg } == true ||
                launchForegroundPackage(display) == pkg
            ) return true

            if (pkg != packageName && mainFront == pkg) {
                // Recheck current foreground after the task listing. An owner switch must win over a pending move.
                val currentFront = launchForegroundPackage(MAIN_DISPLAY_ID)
                landing.observe(currentFront)
                when (landing.mainLanding(currentFront, roots)) {
                    OemLaunchLanding.MainLanding.ForegroundChanged -> {
                        lastLaunchRefusal = "main_foreground_changed"
                        return false
                    }
                    OemLaunchLanding.MainLanding.Unverified -> {
                        lastLaunchRefusal = "main_landing_unverified"
                        return false
                    }
                    OemLaunchLanding.MainLanding.Movable -> Unit
                }
                if (pullBackIfLandedOnMain) {
                    val escaped = checkNotNull(landing.escapedTask(currentFront, roots))
                    val move = moveTask(escaped.id, display) { currentRoots ->
                        val front = launchForegroundPackage(MAIN_DISPLAY_ID)
                        landing.observe(front)
                        landing.escapedTask(front, currentRoots)?.id == escaped.id
                    }
                    if (move.ok) {
                        Log.i(TAG, "launch landing display=$display pkg=$pkg result=pulled_back_from_main")
                        return true
                    }
                    if (move.error == "main_foreground_changed") {
                        lastLaunchRefusal = move.error
                        return false
                    }
                }
                lastLaunchRefusal = "landed_on_main"
                return false
            }
            Thread.sleep(LANDING_POLL_MS)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        lastLaunchRefusal = if (sawPrompt) "oem_prompt_unresolved" else "landing_unknown"
        return false
    }

    fun mayRetryTaskDisplayLaunch(): Boolean =
        lastLaunchRefusal !in setOf(
            LAUNCH_IN_USE_ON_MAIN, "landed_on_main", "main_landing_unverified", "oem_prompt_unresolved", "main_foreground_changed",
        )

    /** The lease shell's `am start --display <id> -n <component>`, without the atms helper ahead of it. */
    fun launchOnTaskDisplayShell(
        pkg: String,
        activity: String,
        display: Int,
        expectedLeaseId: String? = null,
        pullBackIfLandedOnMain: Boolean = true,
    ): Boolean = launchOnTaskDisplay(
        pkg = pkg,
        activity = activity,
        display = display,
        expectedLeaseId = expectedLeaseId,
        viaAtms = false,
        pullBackIfLandedOnMain = pullBackIfLandedOnMain,
    )

    /**
     * b17 item 5: the same launch on the display the caller was given, not "the smallest registered one".
     *
     * A staged run is bound to the display `startTaskDisplay` handed it. Re-resolving `taskDisplayId()` at launch time
     * meant a run could open its app on a *different* display (a second lease, a stale registration) while every
     * observation and the engine still pointed at the original one. [expectedLeaseId] makes the binding checkable:
     * a lease that no longer matches is a refusal, not a silent re-target.
     */
    fun launchOnTaskDisplay(
        pkg: String,
        activity: String,
        display: Int,
        expectedLeaseId: String? = null,
        /** True keeps the old atms-helper-then-shell order; false runs the lease shell's `am start` directly. */
        viaAtms: Boolean = true,
        /** Whether an escaped landing on main should be pulled back to [display] automatically. */
        pullBackIfLandedOnMain: Boolean = true,
    ): Boolean {
        lastLaunchRefusal = null
        if (display == MAIN_DISPLAY_ID) return false
        if (expectedLeaseId != null && displayLeases[display]?.leaseId != expectedLeaseId) {
            lastLaunchRefusal = "lease_changed"
            Log.w(TAG, "launch-refused display=$display reason=lease_changed")
            return false
        }
        val lease = displayLeases[display]
        val (command, refusal) = dev.pocketagent.m0c.display.LeaseLaunch.command(
            displayId = display,
            mainDisplayId = MAIN_DISPLAY_ID,
            leaseDisplayId = lease?.binding?.displayId,
            hasTransport = lease?.transport != null,
            pkg = pkg,
            activity = activity,
            ownPackage = packageName,
        )
        if (refusal != null) {
            lastLaunchRefusal = refusal.name.lowercase()
            Log.w(TAG, "launch-refused display=$display reason=$refusal")
            recorder.record("launch-refused", mapOf("display" to display, "reason" to refusal.name.lowercase()))
            return false
        }
        val transport = lease!!.transport!!
        // The owner using this app in front of them is not a launch to interrupt (Mika inUseOnMainScreen).
        // Asked of the owner's display's focused window — a field that means what it says — rather than of the
        // order of a task list, which AOSP has printed both ways.
        val ownerFront = launchForegroundPackage(MAIN_DISPLAY_ID) ?: runCatching {
            transport.exec("dumpsys activity activities", 8_000)
        }.getOrNull()?.let { dev.pocketagent.m0c.display.MainScreenUse.frontOnMain(it, MAIN_DISPLAY_ID) }
        if (pkg != packageName && dev.pocketagent.m0c.display.MainScreenUse.judge(ownerFront, pkg) ==
            dev.pocketagent.m0c.display.MainScreenUse.Verdict.IN_USE
        ) {
            lastLaunchRefusal = LAUNCH_IN_USE_ON_MAIN
            Log.i(TAG, "launch-refused display=$display pkg=$pkg reason=in_use_on_main")
            recorder.record("launch-refused", mapOf("display" to display, "reason" to "in_use_on_main"))
            return false
        }
        if (pkg in escapedSingleTaskPackages && pullBackIfLandedOnMain) {
            val pulledExisting = runCatching {
                val roots = listRootTasks() ?: return@runCatching false
                val existing = dev.pocketagent.m0c.display.SingleTaskEscape.findTaskToPull(roots, pkg, display)
                    ?: return@runCatching false
                moveTask(existing.id, display).ok
            }.getOrDefault(false)
            if (pulledExisting) {
                Log.i(TAG, "launch display=$display via=pull-existing pkg=$pkg")
                recorder.record("launch", mapOf("display" to display, "via" to "pull-existing"))
                return true
            }
        }
        val resolvedUserId = resolvePackageUserId(pkg)
        noteDisplayMutation(display)
        // atms first: `am start --display` exits 0 on some builds while printing "Error:", and on vivo a cold
        // launch through it landed on the owner's screen. The helper prints exactly one LAUNCH line.
        if (viaAtms) {
            val helperPath = runCatching { ensureLaunchHelper(transport) }.getOrNull()
            val atmsOutput = if (helperPath == null) null else runCatching {
                transport.exec(
                    dev.pocketagent.m0c.display.LeaseLaunch.atmsCommand(
                        displayId = display,
                        pkg = pkg,
                        activity = activity,
                        jarPath = helperPath,
                        userId = resolvedUserId,
                    ),
                    20_000,
                )
            }.getOrNull()
            if (atmsOutput != null && atmsOutput.contains("LAUNCH result=")) {
                val code = atmsOutput.substringAfter("LAUNCH result=").takeWhile { it.isDigit() || it == '-' }.toIntOrNull()
                Log.i(TAG, "launch display=$display via=atms code=$code pkg=$pkg user=${resolvedUserId ?: 0}")
                recorder.record("launch", mapOf("display" to display, "via" to "atms", "code" to code))
                if (code != null && code >= 0) {
                    val landing = pollLanding(transport, display, pkg)
                    recorder.record(
                        "launch",
                        mapOf("display" to display, "via" to "atms", "landing" to landing.toString()),
                    )
                    when (landing) {
                        Landing.Visible -> return true
                        Landing.OnMain -> {
                            escapedSingleTaskPackages.add(pkg)
                            if (pullBackIfLandedOnMain && pullBackEscapedTask(display, pkg)) {
                                Log.i(TAG, "launch display=$display pulled back singleTask from main pkg=$pkg")
                                recorder.record("launch", mapOf("display" to display, "via" to "atms", "landing" to "pulled_back"))
                                return true
                            }
                            lastLaunchRefusal = if (pullBackIfLandedOnMain) "landed_on_main" else LAUNCH_IN_USE_ON_MAIN
                            Log.w(TAG, "launch display=$display atms landed on the owner's screen and pull-back failed")
                            recorder.record("launch-refused", mapOf("display" to display, "reason" to "landed_on_main"))
                            return false
                        }
                        Landing.Unknown -> {
                            Log.w(TAG, "launch display=$display atms unconfirmed before deadline; not relaunching")
                            recorder.record("launch", mapOf("display" to display, "via" to "atms", "landing" to "unconfirmed"))
                            return true
                        }
                    }
                }
            } else {
                Log.i(TAG, "launch display=$display via=atms unavailable ${atmsOutput?.take(120)?.replace('\n', ' ')}")
            }
        } else {
            Log.i(TAG, "launch display=$display via=atms skipped (shell_only)")
        }
        val userFlag = resolvedUserId?.let { " --user $it" }.orEmpty()
        val output = runCatching {
            dev.pocketagent.m0c.display.ShellRetry.run({ displayExists(display) }) {
                transport.exec("$command$userFlag", timeoutMs = 20_000)
            }
        }.getOrElse {
            Log.w(TAG, "launch-refused display=$display reason=shell_failed", it)
            recorder.record("launch-refused", mapOf("display" to display, "reason" to "shell_failed"))
            return false
        }
        // `am start` reports "Error:" / "Exception" and still exits 0 on some builds, so the text is what counts.
        val refused = output.contains("Error:") || output.contains("Exception")
        Log.i(TAG, "launch display=$display refused=$refused output=${output.take(160).replace('\n', ' ')}")
        if (refused) {
            recorder.record("launch-refused", mapOf("display" to display, "reason" to "shell_refused"))
            return false
        }
        return when (pollLanding(transport, display, pkg)) {
            Landing.Visible -> true
            Landing.OnMain -> {
                escapedSingleTaskPackages.add(pkg)
                if (pullBackIfLandedOnMain && pullBackEscapedTask(display, pkg)) {
                    Log.i(TAG, "launch display=$display shell launch pulled back singleTask from main pkg=$pkg")
                    return true
                }
                lastLaunchRefusal = if (pullBackIfLandedOnMain) "landed_on_main" else LAUNCH_IN_USE_ON_MAIN
                recorder.record("launch-refused", mapOf("display" to display, "reason" to "landed_on_main"))
                false
            }
            Landing.Unknown -> {
                lastLaunchRefusal = "landing_unknown"
                false
            }
        }
    }

    private fun pullBackEscapedTask(display: Int, pkg: String): Boolean {
        val roots = listRootTasks() ?: return false
        val escaped = dev.pocketagent.m0c.display.SingleTaskEscape.findEscapedOnMain(roots, pkg, MAIN_DISPLAY_ID)
            ?: return false
        return moveTask(escaped.id, display).ok
    }

    /** Resolves secondary/twin user profile id (e.g. vivo clone user 999) when [pkg] is installed there. */
    private fun resolvePackageUserId(pkg: String): Int? = runCatching {
        val launcherApps = getSystemService(android.content.pm.LauncherApps::class.java) ?: return@runCatching null
        val profiles = launcherApps.profiles
        if (profiles.size <= 1) return@runCatching null
        val primary = android.os.Process.myUserHandle()
        val hasPrimary = launcherApps.getActivityList(pkg, primary).isNotEmpty()
        if (hasPrimary) return@runCatching null
        for (profile in profiles) {
            if (profile == primary) continue
            if (launcherApps.getActivityList(pkg, profile).isNotEmpty()) {
                val id = Regex("""UserHandle\{(\d+)\}""").find(profile.toString())?.groupValues?.get(1)?.toIntOrNull()
                if (id != null && id > 0) return@runCatching id
            }
        }
        null
    }.getOrNull()



    /**
     * Runs one shell command on the task's display lease, or returns null when there is no lease to run it on.
     *
     * The lease's shell is the only channel with the privileges these commands need (`am display move-stack`
     * requires MOVE_TASKS in the caller's uid); the app's own process cannot do it. Null is the honest answer for a
     * task on the owner's screen too: there is no lease, and nothing to move.
     */
    fun runOnTaskDisplay(command: String, timeoutMs: Int = 15_000): String? {
        val display = taskDisplayId()
        if (display == MAIN_DISPLAY_ID) return null
        val transport = displayLeases[display]?.transport ?: return null
        return runCatching { transport.exec(command, timeoutMs) }.getOrNull()
    }

    /**
     * Moves the root task [rootTaskId] to [toDisplayId] and proves it landed there.
     *
     * `am display move-stack` is unverified on API 37 and on OEM builds (VD-INTEGRATION S2 says the same), so this
     * is built to fail: a refusal, a throw, or a listing that still shows the task where it was all answer false,
     * and the caller keeps the task where it is rather than believing it moved.
     *
     * The command and its verification live in [dev.pocketagent.m0c.display.TaskMove] so they are testable without
     * a device; this method is only the wiring.
     */
    private fun binderDeviceForDisplay(displayId: Int): dev.pocketagent.m0c.display.LeaseVirtualDisplayDevice? =
        displayLeases[displayId]?.leaseId?.let { devicesByLease[it] }
            ?: displayLeases[taskDisplayId()]?.leaseId?.let { devicesByLease[it] }
            ?: taskDevice

    fun moveTask(rootTaskId: Int, toDisplayId: Int): dev.pocketagent.m0c.display.TaskMove.MoveOutcome =
        moveTask(rootTaskId, toDisplayId, canMove = null)

    private fun moveTask(
        rootTaskId: Int,
        toDisplayId: Int,
        canMove: ((List<dev.pocketagent.m0c.display.TaskMove.RootTask>?) -> Boolean)?,
    ): dev.pocketagent.m0c.display.TaskMove.MoveOutcome {
        val currentRoots = listRootTasks()
        if (canMove?.invoke(currentRoots) == false) {
            return dev.pocketagent.m0c.display.TaskMove.MoveOutcome(
                rootTaskId, toDisplayId, refused = true, verified = false, error = "main_foreground_changed",
            )
        }
        if (toDisplayId == MAIN_DISPLAY_ID) {
            val targetTask = currentRoots?.firstOrNull { it.id == rootTaskId }
            if (targetTask?.pkg != null) {
                takeoverPackagesByTaskId[rootTaskId] = targetTask.pkg to targetTask.userId
            }
        } else if (currentRoots != null &&
            dev.pocketagent.m0c.display.SingleTaskEscape.isTakeoverTaskGone(currentRoots, rootTaskId)
        ) {
            // Takeover sub-stack already closed itself while on main display: treat hand-back as complete and re-mute.
            takeoverPackagesByTaskId.remove(rootTaskId)?.let { (pkg, userId) ->
                runCatching { care?.remutePackageAfterTakeover(pkg, userId.takeIf { it > 0 }) }
            }
            return dev.pocketagent.m0c.display.TaskMove.MoveOutcome(
                taskId = rootTaskId,
                toDisplayId = toDisplayId,
                refused = false,
                verified = true,
                error = "already_closed",
            )
        }

        currentRoots?.firstOrNull { it.id == rootTaskId }?.displayId?.let(::noteDisplayMutation)
        noteDisplayMutation(toDisplayId)
        val binderOutcome = runCatching {
            val devDisplay = if (toDisplayId > MAIN_DISPLAY_ID) toDisplayId else taskDisplayId()
            binderDeviceForDisplay(devDisplay)?.moveTaskBinder(rootTaskId, toDisplayId)
        }.getOrNull()

        val outcome = if (binderOutcome != null) {
            binderOutcome
        } else {
            val transport = displayLeases[toDisplayId]?.transport ?: displayLeases[taskDisplayId()]?.transport
            val run: (String) -> String = { command ->
                if (transport == null) throw IllegalStateException("no_lease_shell")
                transport.exec(command, timeoutMs = 20_000)
            }
            dev.pocketagent.m0c.display.TaskMove.move(rootTaskId, toDisplayId, run)
        }

        if (outcome.ok) {
            if (toDisplayId == MAIN_DISPLAY_ID) {
                takeoverPackagesByTaskId[rootTaskId]?.let { (pkg, userId) ->
                    runCatching { care?.unmutePackageForTakeover(pkg, userId.takeIf { it > 0 }) }
                }
            } else {
                takeoverPackagesByTaskId.remove(rootTaskId)?.let { (pkg, userId) ->
                    runCatching { care?.remutePackageAfterTakeover(pkg, userId.takeIf { it > 0 }) }
                }
            }
        }
        return outcome
    }

    /** Every root task, preferring the live helper's Binder query and falling back to shell listing. */
    fun listRootTasks(): List<dev.pocketagent.m0c.display.TaskMove.RootTask>? {
        val display = taskDisplayId()
        if (display != MAIN_DISPLAY_ID) {
            binderDeviceForDisplay(display)?.listRootTasksBinder()?.let { return it }
        }
        val listing = runOnTaskDisplay(dev.pocketagent.m0c.display.TaskMove.listCommand()) ?: return null
        return dev.pocketagent.m0c.display.TaskMove.rootTasks(listing)
    }

    /**
     * M07b: a read of whatever is in front of [displayId], for the staged runner's per-stage verification.
     *
     * The engine's own observation backend is bound to one target; a cross-app switch needs an observation that
     * reports the *new* front window before the next stage's engine is created. This does not replace the engine's
     * backend: the stage's engine still gets its own bound one after the front package is proven.
     */
    fun observeStageDisplay(displayId: Int, taskId: String, epoch: Long): dev.pocketagent.contracts.Observation =
        // b13b H9: the owner's screen has no lease, so the lease backend's `leaseId` was the empty string and its
        // window listing was never the one the main screen actually answers. MAIN goes through the same
        // DeviceObservationBackend the single-app main-screen path uses.
        if (displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID) {
            DeviceObservationBackend(this, targetPackage, waitForTarget = true).observe(taskId, epoch)
        } else {
            DisplayObservationBackend(this, displayId, displayLeases[displayId]?.leaseId.orEmpty(), targetPackage)
                .observe(taskId, epoch)
        }

    /** The live binding source the engine reads at precheck, after auth and before the commit. */
    private val displayBindings = dev.pocketagent.contracts.DisplayBindings { displayId ->
        displayLeases[displayId]?.binding
    }

    /** The backend for the display the task is bound to, or null for the hands-off path. */
    private fun defaultSmsPackageOrNull(): String? = runCatching {
        android.provider.Telephony.Sms.getDefaultSmsPackage(this)
    }.getOrNull()

    private fun observationBackendFor(displayId: Int, pkg: String = targetPackage): ObservationBackend {
        val base = displayId.takeIf { it != dev.pocketagent.contracts.MAIN_DISPLAY_ID }
            ?.let { displayLeases[it]?.backend }
            ?: DeviceObservationBackend(this, pkg, waitForTarget = true)
        val defaultSmsPkg = defaultSmsPackageOrNull()
        val isSmsTarget = dev.pocketagent.engine.SmsObservationEvidence.isSmsPackage(pkg, defaultSmsPkg) ||
            dev.pocketagent.engine.SmsObservationEvidence.isKnownSmsPackage(pkg)
        return if (isSmsTarget) {
            val adapterDefault = if (pkg == defaultSmsPkg) defaultSmsPkg else null
            SmsEvidenceObservationBackend(base, adapterDefault)
        } else {
            base
        }
    }

    /** Delegates every backend member, wrapping [observe] with the SMS recipient/body evidence. */
    private class SmsEvidenceObservationBackend(
        private val delegate: ObservationBackend,
        private val defaultSmsPkg: String?,
    ) : ObservationBackend by delegate {
        override fun observe(taskId: String, epoch: Long): Observation =
            dev.pocketagent.engine.SmsObservationEvidence.withEvidence(delegate.observe(taskId, epoch), defaultSmsPkg)
    }

    /**
     * The conversation-title ref this app's engine asks for (M08b).
     *
     * The approval event carries it so the send guard can re-read "the same conversation" from a fresh screen;
     * one accessor, so the engine's config and the event cannot drift.
     */
    fun recipientRef(): String? = recipientRefFor(targetPackage)

    /**
     * The ref the engine uses to re-read a conversation title.
     *
     * WeChat's page has no platform nodes; its OCR adapter gives the top line the fixed ref `ocr:title`, so the
     * same accessor can name it without knowing the current OCR generation.
     */
    private fun recipientRefFor(pkg: String): String? =
        if (pkg == "com.tencent.mm") "ocr:title" else "$pkg:id/title"

    fun newEngine(
        taskId: String,
        waitForTarget: Boolean = true,
        displayId: Int = dev.pocketagent.contracts.MAIN_DISPLAY_ID,
        /**
         * M08b: the send guard the gate asks before a send is prepared.
         *
         * The app layer supplies it (the approved-draft book lives with the session); [SendGuard.NONE] keeps every
         * host that has no send path exactly as it was — the self-check, the debug send, the m0-target script.
         */
        sendGuard: dev.pocketagent.engine.SendGuard = dev.pocketagent.engine.SendGuard.NONE,
        /**
         * M07b: the app this stage drives, when it differs from the service's own target.
         *
         * A staged run opens several apps on one display; each stage's engine must gate, name and observe that
         * stage's package, never the session's first one. Null keeps every existing caller unchanged.
         */
        targetPackageOverride: String? = null,
    ): ApprovalEngine {
        val stageTarget = targetPackageOverride?.takeIf { it.isNotBlank() } ?: targetPackage
        val config = EngineConfig(
            taskId = taskId,
            ownPackage = packageName,
            targetPackage = stageTarget,
            epoch = 1L,
            approvalTtlMillis = 120_000L,
            recipientRef = when {
                dev.pocketagent.engine.SmsObservationEvidence.isSmsPackage(stageTarget, defaultSmsPackageOrNull()) ||
                    dev.pocketagent.engine.SmsObservationEvidence.isKnownSmsPackage(stageTarget) ->
                    dev.pocketagent.engine.SmsObservationEvidence.RECIPIENT_REF
                stageTarget == "com.tencent.mm" -> "ocr:title"
                else -> "$stageTarget:id/title"
            },
            targetActivity = if (stageTarget == packageName) inboxComponent() else null,
            serviceSessionId = serviceSessionId,
            displayBindings = displayBindings,
            // M11: who would receive a system intent, asked before the owner is. A phone with no clock app then
            // refuses an alarm instead of putting a card up for one it cannot set.
            intentHandlers = PackageManagerIntentHandlers(this),
            sendGuard = sendGuard,
        )
        val store: JournalStore = HookedJournalStore(JsonlJournalStore(paths.journal))
        journalStore = store
        // The engine is this task's from here: its approval events go to the session (single APK, our package),
        // and stop / endEngineFor find it. A loop run reaches here without startScenario, which is what left the
        // approval unannounced in the chat and the capsule's Stop pointing at nothing.
        currentTaskId = taskId
        if (agentPackage == null) agentPackage = packageName
        return ApprovalEngine(
            config = config,
            observationBackend = observationBackendFor(displayId, stageTarget),
            inputBackend = DeviceInputBackend(this),
            authenticator = authenticator,
            clock = WallClock,
            store = store,
            hooks = EngineHooks { _, actionId -> FaultHooks.afterPreparation(actionId) },
            admissionHooks = AdmissionHooks { _, actionId -> FaultHooks.afterFinalObservation(actionId) },
            serviceFlight = serviceFlight,
        ).also { currentEngine = it }
    }

    /**
     * Starts one of our own activities, always on the owner's display.
     *
     * FIX2: after `am start --display N` the virtual display can become where new activities land by default, so
     * an approval card would open on top of the very window the loop is reading — and the loop would then report
     * the target as unobservable. Pinning to [dev.pocketagent.engine.OwnUiDisplay.OWNER] is the whole fix; the
     * display is never taken from a caller.
     */
    private fun startOwnUi(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val options = android.app.ActivityOptions.makeBasic().apply {
            setLaunchDisplayId(dev.pocketagent.engine.OwnUiDisplay.forOwnUi())
        }
        startActivity(intent, options.toBundle())
    }

    fun startApprovalActivity(approval: Approval) {
        val intent = Intent(this, ApprovalActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra("approvalId", approval.approvalId)
            putExtra("recipient", approval.effectDigest.recipient)
            putExtra("body", approval.effectDigest.body)
            putExtra("targetPkg", approval.action.target.pkg)
        }
        // FIX2: the approval card is our UI, so it opens on the owner's display. On a lease it would cover the
        // very screen the loop is reading, and the run would report the target as unobservable.
        onMain { startOwnUi(intent) }
    }

    fun startDemoActivity() {
        val intent = Intent(this, ApprovalActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra("approvalId", "demo")
            putExtra("demo", true)
        }
        Log.i(TAG, "uidemo-start-activity")
        startOwnUi(intent)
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
                targetPackage = targetPackage,
                epoch = 1L,
                approvalTtlMillis = 120_000L,
                recipientRef = "$targetPackage:id/title",
                targetActivity = if (targetPackage == packageName) inboxComponent() else null,
                serviceSessionId = serviceSessionId,
            ),
            observationBackend = DeviceObservationBackend(this, targetPackage, waitForTarget = true),
            inputBackend = DeviceInputBackend(this),
            authenticator = stubAuth,
            clock = WallClock,
            store = HookedJournalStore(JsonlJournalStore(paths.journal)),
            hooks = EngineHooks.NONE,
            serviceFlight = serviceFlight,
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
        pauseFinal: Boolean = false,
        pauseAdmission: Boolean = false,
        pauseObsAt: Int = 0,
        pauseObsAfterAuth: Boolean = false,
        plannedBody: String? = null,
        agentPackageName: String? = null,
        requestedRunId: String? = null,
    ) {
        if (planThread?.isAlive == true) {
            recorder.record("command-rejected", mapOf("reason" to "plan_running"))
            Log.i(TAG, "agent-rejected runId=$requestedRunId reason=plan_running")
            if (agentPackageName != null) {
                agentEvent(
                    "rejected",
                    mapOf("reason" to "plan_running"),
                    pkg = agentPackageName,
                    runId = requestedRunId ?: "",
                )
            }
            return
        }
        FaultHooks.clear()
        agentPackage = agentPackageName
        synchronized(this) {
            obsPauseAt = pauseObsAt
            obsCallCount = 0
            obsPauseAfterAuthArmed = pauseObsAfterAuth
            authReturnedForPause = false
            obsPauseLatch = if (pauseObsAt > 0 || pauseObsAfterAuth) {
                java.util.concurrent.CountDownLatch(1)
            } else {
                null
            }
        }
        paths.truncateJournal()
        paths.truncateE2e()
        recorder.reset()
        e11FlowRecorded = false
        val taskId = requestedRunId ?: "t5b-$scenario-$nonce"
        val barrierAction = if (scenario.contains("ime")) {
            "$scenario-ime-$nonce"
        } else {
            "$scenario-send-$nonce"
        }
        FaultHooks.configure(
            fault,
            barrier,
            delayGestureMs,
            barrierAction,
            pauseFinal = pauseFinal,
            pauseAdmission = pauseAdmission,
        )
        FaultHooks.onBarrier = {
            recorder.record("claim-held", mapOf("scenario" to scenario))
        }
        FaultHooks.onPause = { stage ->
            recorder.record(
                if (stage == "admission") "admission-held" else "after-final-held",
                mapOf("scenario" to scenario, "nanos" to android.os.SystemClock.elapsedRealtimeNanos()),
            )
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
        val engine = newEngine(taskId, displayId = taskDisplayId())
        currentEngine = engine
        agentEvent("scenario-start", mapOf("scenario" to scenario, "taskId" to taskId))
        val plan = ScriptedPlan(this, engine, scenario, nonce, taskId, plannedBody, displayId = taskDisplayId())
        planThread = Thread({ plan.run() }, "m0c-plan-$scenario").apply { start() }
        Log.i(TAG, "scenario-started $scenario nonce=$nonce fault=$fault")
    }

    /**
     * Ends the engine a task was using, whoever ended it.
     *
     * FIX1 P1-7: a task that finishes (Done, handed back, refused, or an exception in the loop) must stop the
     * engine it created. `ApprovalEngine` holds the observation backend, the flight slot and the pending
     * approval — leaving one behind means a later task reuses state that belongs to a finished run, and an
     * approval still waiting on the old engine can be answered into a world that has moved on.
     *
     * The display lease is deliberately *not* closed here: it outlives a task by design (the helper owns it, and
     * the owner may run another task on the same screen). It is released by `unregisterVirtualDisplay` or by the
     * helper exiting, which is the rule S2 established.
     */
    fun endEngineFor(taskId: String) {
        if (currentTaskId != taskId) return
        runCatching { currentEngine?.stop() }
        currentEngine = null
        currentTaskId = null
        authenticator.abortPending()
        finishApprovalActivity()
        capsuleUi.hide()
        Log.i(TAG, "engine-ended task=$taskId")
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
            targetPkg = targetPackage,
            waitForTarget = false,
            timeoutMillis = 0,
        ).observe("debug-${System.currentTimeMillis()}", 1L)
        val windows = JSONArray()
        observation.windows.forEach { window ->
            windows.put(
                JSONObject()
                    .put("pkg", window.pkg)
                    .put("type", window.type.name)
                    .put("ownedByUs", window.ownedByUs)
                    .put("activity", window.activity)
                    .put("windowId", window.windowId),
            )
        }
        val elements = JSONArray()
        observation.elements.forEach { element ->
            elements.put(
                JSONObject()
                    .put("ref", element.ref)
                    .put("role", element.role.name)
                    .put("label", element.label)
                    .put("pkg", element.pkg)
                    .put("windowId", element.windowId),
            )
        }
        // Own UI = every window of our package except the whitelisted inbox activity. The
        // observation backend already drops the rest, so anything of ours here is a leak.
        val targetComponent = inboxComponent()
        val ownWindows = observation.windows.filter { window ->
            window.pkg == packageName &&
                (targetComponent == null || window.activity != targetComponent)
        }
        val ownElements = observation.elements.filter { element ->
            element.pkg == packageName && ownWindows.any { it.windowId == element.windowId }
        }
        val ownPresent = ownWindows.isNotEmpty() || ownElements.isNotEmpty()
        recorder.record(
            "observation",
            mapOf(
                "windows" to windows,
                "elements" to elements,
                "elementCount" to observation.elements.size,
                "ownUiPresent" to ownPresent,
                "ownWindows" to ownWindows.size,
                "ownElements" to ownElements.size,
                "ownPkg" to packageName,
                "targetPkg" to targetPackage,
                "targetActivity" to targetComponent,
            ),
        )
        Log.i(TAG, "debug-observe windows=${windows.length()} elements=${elements.length()} ownUiPresent=$ownPresent")
    }

    /** CAP-2 diagnostics: which windows the service can see right now (type:package). */
    fun windowTypesForDiagnostics(): List<String> = runCatching {
        windows.orEmpty().mapNotNull { window ->
            val root = runCatching { window.root }.getOrNull()
            "${window.type}:${root?.packageName?.toString() ?: "?"}"
        }
    }.getOrDefault(emptyList())

    fun debugWindows(displayId: Int = MAIN_DISPLAY_ID) {
        val rows = JSONArray()
        onMain {
            for (window in windowsForDisplay(displayId)) {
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
                        .put("id", window.id)
                        .put("layer", window.layer)
                        .put("rootNull", root == null)
                        .put("active", window.isActive)
                        .put("focused", window.isFocused)
                        .put("elements", elements),
                )
            }
        }
        recorder.record("windows-dump", mapOf("windows" to rows))
        Log.i(TAG, "windows-dump display=$displayId windows=${rows.length()}")
        rows.toString().chunked(900).forEach { Log.i(TAG, "windows-dump-row $it") }
    }

    fun debugOwnUi() {
        val taskId = "ownui-${System.currentTimeMillis()}"
        val throwingObservation = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation =
                error("own-ui must be rejected before observation")
        }
        val noDispatch = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: dev.pocketagent.contracts.InputPolicy,
                cancelled: () -> Boolean,
            ): dev.pocketagent.contracts.InputPreparationResult =
                dev.pocketagent.contracts.InputPreparationResult.Failed(
                    ActionResult(ActionStatus.UNKNOWN, "must_not_dispatch"),
                )

            override fun commit(
                preparation: dev.pocketagent.contracts.InputPreparation,
                policy: dev.pocketagent.contracts.InputPolicy,
                guard: () -> Boolean,
            ): dev.pocketagent.contracts.InputCommit =
                object : dev.pocketagent.contracts.InputCommit {
                    override fun awaitResult(): ActionResult =
                        ActionResult(ActionStatus.UNKNOWN, "must_not_dispatch")
                }
        }
        val stubAuth = object : Authenticator {
            override fun requestAuth(approval: Approval): AuthResult = AuthResult.CANCEL
        }
        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = taskId,
                ownPackage = packageName,
                targetPackage = targetPackage,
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
        synchronized(this) {
            obsPauseAt = 0
            obsCallCount = 0
            obsPauseAfterAuthArmed = false
            authReturnedForPause = false
            obsPauseLatch = null
        }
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

    fun agentEvent(
        event: String,
        fields: Map<String, Any?>,
        pkg: String? = null,
        runId: String? = null,
    ) {
        val targetPackage = pkg ?: agentPackage ?: return
        val payload = org.json.JSONObject()
        payload.put("runId", runId ?: currentTaskId ?: "")
        fields.forEach { (k, v) -> payload.put(k, v) }
        val intent = Intent("dev.pocketagent.m0c.AGENT_EVENT")
            .setPackage(targetPackage)
            .putExtra("event", event)
            .putExtra("payload", payload.toString())
        sendBroadcast(intent, "dev.pocketagent.agent.permission.AGENT_EVENT")
    }

    /**
     * The device self-test for a task display: create, launch, observe, release — the product path.
     *
     * It calls [taskDisplay] rather than building a lease itself, so a green self-test is evidence about
     * the code the loop runs, not about a parallel copy of it. Every step is recorded separately, so a
     * failure names the step instead of the whole run (a "display did not work" tells nobody whether the
     * push, the helper, the launch or the observation was the problem).
     *
     * Runs on its own thread: every step is a shell round trip, and on Main that is a network exception.
     */
    fun vdSelfTest(component: String?, requestedRunId: String?) {
        Thread({
            val results = org.json.JSONArray()
            fun step(name: String, ok: Boolean, detail: String = "") {
                results.put(org.json.JSONObject().put("step", name).put("ok", ok).put("detail", detail.take(200)))
                Log.i(TAG, "vd-selftest $name ok=$ok ${detail.take(160)}")
            }
            var release: (suspend () -> Unit)? = null
            try {
                val display = kotlinx.coroutines.runBlocking {
                    taskDisplay(dev.pocketagent.m0c.display.DisplayMode.VirtualOnly).start()
                }
                if (display !is dev.pocketagent.m0c.display.TaskDisplayStart.OnVirtual) {
                    step("create", false, display.toString())
                    recorder.record("vd-selftest", mapOf("ok" to false, "results" to results.toString()))
                    return@Thread
                }
                release = display.release
                step("create", true, "display=${display.lease.displayId} lease=${display.lease.leaseId}")

                val target = component ?: "${targetPackage}/${inboxActivityClass() ?: ".MainActivity"}"
                val pkg = target.substringBefore('/')
                val activity = target.substringAfter('/')
                val launched = launchOnTaskDisplay(pkg, activity)
                step("launch", launched, target)
                Thread.sleep(600)

                val displayId = display.lease.displayId
                val windows = windowsForDisplay(displayId)
                val apps = windows.count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                step(
                    "observe",
                    apps > 0,
                    "display=$displayId appWindows=$apps resumed=${windows.firstOrNull()?.let { runCatching { it.root?.packageName }.getOrNull() }}",
                )
                // The spec's own acceptance line: the activity must be on a display that is not 0.
                val settingsOk = runCatching {
                    transportOf(display.lease)?.exec("am start --display $displayId -a android.settings.SETTINGS", 20_000)
                }.getOrNull()
                step("am-start-settings", settingsOk != null, settingsOk?.take(120).orEmpty())
            } catch (t: Throwable) {
                step("exception", false, "${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { kotlinx.coroutines.runBlocking { release?.invoke() } }
                val released = runCatching { hasAnyVirtualDisplay() }.getOrDefault(true).not()
                step("release", released, "anyVirtualDisplay=${!released}")
                recorder.record(
                    "vd-selftest",
                    mapOf("ok" to results.let { list -> (0 until list.length()).all { list.getJSONObject(it).getBoolean("ok") } },
                        "results" to results.toString(), "runId" to requestedRunId),
                )
            }
        }, "m0c-vd-selftest").start()
    }

    /** Builds a system intent from a debug command's extras, or null for an unknown kind. */
    private fun systemIntentFor(
        kind: String,
        extras: android.content.Intent,
    ): dev.pocketagent.sysintent.SystemIntent? = when (kind) {
        "alarm" -> dev.pocketagent.sysintent.SystemIntent.SetAlarm(
            hour = extras.getStringExtra("hour")?.toIntOrNull() ?: 7,
            minute = extras.getStringExtra("minute")?.toIntOrNull() ?: 30,
            label = extras.getStringExtra("label"),
            skipUi = extras.getStringExtra("skipUi") != "false",
        )
        "timer" -> dev.pocketagent.sysintent.SystemIntent.SetTimer(
            seconds = extras.getStringExtra("seconds")?.toIntOrNull() ?: 60,
            label = extras.getStringExtra("label"),
        )
        // M11: an unknown page is refused rather than snapped to the nearest one. Silently opening WIFI when the
        // caller asked for something this phone does not whitelist is the kind of "close enough" that makes a
        // debug leg lie about what it tested.
        "settings" -> dev.pocketagent.sysintent.SettingsPage.fromWire(extras.getStringExtra("page"))
            ?.let { dev.pocketagent.sysintent.SystemIntent.OpenSettings(it) }
        "event" -> dev.pocketagent.sysintent.SystemIntent.AddEvent(
            title = extras.getStringExtra("title") ?: "自检日程",
            beginMs = System.currentTimeMillis() + 3_600_000L,
        )
        else -> null
    }

    /**
     * Sends [built] through the real input backend, and reports the display it was aimed at plus the outcome.
     *
     * The same backend the engine dispatches to, so what a device leg exercises is the actual route — the lease
     * shell for a virtual display, `startActivity` for the owner's screen — and not a second implementation that
     * could disagree with it.
     */
    private fun sendIntentOn(
        built: dev.pocketagent.sysintent.SystemIntent,
        displayId: Int,
    ): Pair<Int, ActionResult> {
        val target = dev.pocketagent.sysintent.SystemIntents.targetDisplay(built, displayId)
        val backend = DeviceInputBackend(this)
        val request = ActionRequest(
            actionId = "arms-intent",
            toolCallId = "arms-intent",
            observationGeneration = 0,
            target = ActionTarget("", targetPackage, 0, WindowType.APPLICATION, null, null)
                .copy(displayId = displayId),
            params = ActionParams.System(built),
            deadline = System.currentTimeMillis() + 60_000L,
        )
        val outcome = runCatching {
            val prep = backend.prepare(
                request = request,
                sensitive = false,
                policy = dev.pocketagent.contracts.InputPolicy(),
                cancelled = { false },
            )
            when (prep) {
                is dev.pocketagent.contracts.InputPreparationResult.Ready ->
                    backend.commit(prep.preparation).awaitResult()
                is dev.pocketagent.contracts.InputPreparationResult.Failed -> prep.result
            }
        }.getOrElse {
            ActionResult(ActionStatus.NOT_DISPATCHED, "exception:" + it.javaClass.simpleName)
        }
        return target to outcome
    }

    /** The transport of a registered lease, for the self-test's own launch. */
    private fun transportOf(lease: dev.pocketagent.m0c.display.VirtualDisplayLease) =
        displayLeases[lease.displayId]?.transport

    fun handleDebugCommand(command: String?, intent: Intent) {
        when (command) {
            // 完全放手: the E2E has to be able to turn the switch on for one run and off again. Same store the
            // settings page writes, read live per request, so this is the exact path a person would take.
            "hands-off" -> HandsOffPref.set(this, intent.getStringExtra("on") == "true")
            "start" -> startScenario(
                scenario = intent.getStringExtra("scenario") ?: "E1-happy-button",
                nonce = intent.getStringExtra("nonce") ?: System.currentTimeMillis().toString(),
                fault = intent.getStringExtra("fault"),
                barrier = intent.getBooleanExtra("barrier", false) ||
                    intent.getStringExtra("barrier") == "dispatched",
                delayGestureMs = intent.getStringExtra("delayGesture")?.toLongOrNull() ?: 0L,
                pauseFinal = intent.getStringExtra("pauseFinal") == "true",
                pauseAdmission = intent.getStringExtra("pauseAdmission") == "true",
                pauseObsAt = intent.getStringExtra("pauseObsAt")?.toIntOrNull() ?: 0,
                pauseObsAfterAuth = intent.getStringExtra("pauseObsAfterAuth") == "true",
                plannedBody = intent.getStringExtra("body"),
                agentPackageName = intent.getStringExtra("agentPackage"),
                requestedRunId = intent.getStringExtra("runId"),
            )

            "stop" -> debugStop()
            "release" -> FaultHooks.releaseBarrier()
            "release-final" -> FaultHooks.releaseFinalObservation()
            "release-admission" -> FaultHooks.releaseAdmission()
            "mark-c3" -> recorder.record("c3-mark", mapOf("nanos" to android.os.SystemClock.elapsedRealtimeNanos()))
            "busy-main" -> {
                val duration = intent.getStringExtra("ms")?.toLongOrNull()?.coerceIn(1L, 5000L) ?: 200L
                recorder.record("busy-main-request", mapOf("ms" to duration))
                mainHandler.post {
                    val until = android.os.SystemClock.uptimeMillis() + duration
                    while (android.os.SystemClock.uptimeMillis() < until) {
                        // deliberate main-looper load for C3 measurements
                    }
                    recorder.record("busy-main-done", mapOf("ms" to duration))
                }
            }
            "release-observe" -> {
                synchronized(this) {
                    obsPauseLatch?.countDown()
                    obsPauseLatch = null
                }
            }
            "observe" -> debugObserve()
            "ime" -> {
                val node = findImeActionNode()
                Log.i(
                    TAG,
                    "debug-ime found=${node != null} id=${node?.viewIdResourceName} " +
                        "label=${node?.contentDescription ?: node?.text} clickable=${node?.isClickable}",
                )
                debugImeTree()
            }
            "windows" -> debugWindows(intent.getIntExtra("display", MAIN_DISPLAY_ID))
            "ownui" -> debugOwnUi()
            "uidemo" -> debugUiDemo()
            "clear" -> debugClear()
            "metrics" -> recordStopMetrics("manual")
            "allow" -> authenticator.allow()
            "deny" -> {
                authenticator.deny()
                recorder.record("harness-approval", mapOf("answer" to "deny"))
            }
            // CAP-2: the E2E harness stands in for the owner. It completes the request the gate already made —
            // nothing about the action is skipped; a card that was never asked cannot be answered.
            "approve" -> ApprovalSession.pendingApprovalId()?.let { id ->
                recorder.record("harness-approval", mapOf("approvalId" to id, "answer" to "allow"))
                ApprovalSession.deliver(id, AuthResult.SUCCESS)
            }
            "finish-activity" -> finishApprovalActivity()
            "status" -> recorder.record(
                "status",
                mapOf(
                    "service" to (instance != null),
                    "scenario" to currentScenario,
                    "state" to currentEngine?.state?.name,
                ),
            )

            // VD-MB-S3: the acceptance run registers and releases a virtual display by its lease.
            // Off the main thread: the probe is a TLS round trip, and on Main it dies as NetworkOnMainThreadException.
            "transport-arm" -> Thread({ armPairingTransport() }, "m0c-arm").start()
            // Emulator-only: drive the shell through the host's adb when the pairing path cannot be exercised
            // there. Same gate as HostAdbInjection, so a release build and a disarmed debug build both refuse.
            "transport-arm-host" -> {
                val ok = dev.pocketagent.m0c.display.HostAdbInjection.setEnabled(true)
                if (ok) setShellTransport(dev.pocketagent.m0c.display.HostAdbShellTransport())
                Log.i(TAG, "transport-arm-host armed=$ok")
                recorder.record("transport-arm", mapOf("ok" to ok, "channel" to "host"))
            }
            // VD-MB-S3 A: the owner's pairing, driven by the harness. Runs off the main thread because the
            // handshake takes seconds, and records every outcome so a refusal is never silent.
            "pair" -> {
                val port = intent.getIntExtra("port", -1)
                val code = intent.getStringExtra("code").orEmpty()
                Thread({
                    val result = runCatching {
                        dev.pocketagent.m0c.display.pairing.Pairing.pair(
                            host = "127.0.0.1",
                            port = port,
                            code = code,
                            storeDir = pairingStoreDir(),
                        )
                    }.getOrElse { dev.pocketagent.m0c.display.pairing.Pairing.Result(false, it.toString()) }
                    recorder.record(
                        "pair",
                        mapOf("port" to port, "ok" to result.ok, "detail" to result.detail.take(120)),
                    )
                    Log.i(TAG, "pair ok=${result.ok} port=$port detail=${result.detail.take(120)}")
                }, "m0c-pair").start()
            }
            // W5b FIX3 device legs: create a virtual display, send one system intent **on it**, then release — all in
            // one lifecycle. A separate entry point from `vd-selftest` because that one releases in `finally`, so a
            // lease never outlives the call and an intent sent afterwards would have no transport to go through. Doing
            // both here is what lets a device run prove the shell route rather than assume it.
            "vd-intent-on-display" -> {
                val kind = intent.getStringExtra("kind").orEmpty()
                val built = systemIntentFor(kind, intent)
                Thread({
                    var release: (suspend () -> Unit)? = null
                    try {
                        if (built == null) {
                            recorder.record("vd-intent", mapOf("ok" to false, "reason" to "unknown_kind", "kind" to kind))
                            return@Thread
                        }
                        val display = kotlinx.coroutines.runBlocking {
                            taskDisplay(dev.pocketagent.m0c.display.DisplayMode.VirtualOnly).start()
                        }
                        if (display !is dev.pocketagent.m0c.display.TaskDisplayStart.OnVirtual) {
                            recorder.record(
                                "vd-intent",
                                mapOf("kind" to kind, "ok" to false, "reason" to "no_display", "detail" to display.toString()),
                            )
                            return@Thread
                        }
                        release = display.release
                        val displayId = display.lease.displayId
                        val outcome = sendIntentOn(built, displayId)
                        recorder.record(
                            "vd-intent",
                            mapOf(
                                "kind" to kind,
                                "requestedDisplay" to displayId,
                                "targetDisplay" to outcome.first,
                                "status" to outcome.second.status.name,
                                "reason" to outcome.second.reason,
                            ),
                        )
                    } catch (t: Throwable) {
                        recorder.record(
                            "vd-intent",
                            mapOf("kind" to kind, "ok" to false, "reason" to "exception:" + t.javaClass.simpleName),
                        )
                    } finally {
                        runCatching { kotlinx.coroutines.runBlocking { release?.invoke() } }
                    }
                }, "m0c-vd-intent").start()
            }
            // W5b FIX3 device legs: drive a system intent through the same path the loop uses, so the journal's
            // `intent` record (display, ok, result, droppedText) is real evidence rather than a claim. This is a
            // debug entry point like `pair` and `vd-register`: it submits through the engine, so the gate and the
            // approval card are in the path exactly as they are for a task.
            // Sends one intent on whatever display the service is currently bound to — the owner's when no lease
            // exists, which is the calendar's own case. Uses the same helpers as the entry point above.
            "vd-intent" -> {
                val kind = intent.getStringExtra("kind").orEmpty()
                val built = systemIntentFor(kind, intent)
                if (built == null) {
                    recorder.record("vd-intent", mapOf("ok" to false, "reason" to "unknown_kind", "kind" to kind))
                } else {
                    Thread({
                        val displayId = taskDisplayId()
                        val (target, result) = sendIntentOn(built, displayId)
                        recorder.record(
                            "vd-intent",
                            mapOf(
                                "kind" to kind,
                                "requestedDisplay" to displayId,
                                "targetDisplay" to target,
                                "status" to result.status.name,
                                "reason" to result.reason,
                            ),
                        )
                    }, "vd-intent").start()
                }
            }
            // VD-PROD-A item 5: the same create → launch → observe → release sequence the loop runs.
            "vd-selftest" -> vdSelfTest(
                intent.getStringExtra("component"),
                intent.getStringExtra("runId"),
            )
            // VD-PROD-B device legs: drive beginPairing / cancelPairing / reconnect / forget without the UI,
            // which the coordinator owns this round. Same entry points the settings page will call.
            "vd-pair-begin" -> {
                val link = dev.pocketagent.m0c.display.VdPairing.install(this)
                recorder.record("vd-pair-begin", mapOf("state" to link.state.value.toString()))
                link.beginPairing()
            }
            "vd-pair-cancel" -> dev.pocketagent.m0c.display.VdPairing.current()?.cancelPairing()
            "vd-pair-reconnect" -> Thread({
                val link = dev.pocketagent.m0c.display.VdPairing.install(this)
                kotlinx.coroutines.runBlocking { link.reconnect() }
            }, "vd-pair-reconnect").start()
            "vd-pair-forget" -> Thread({
                val link = dev.pocketagent.m0c.display.VdPairing.install(this)
                kotlinx.coroutines.runBlocking { link.forget() }
                recorder.record("vd-pair-forget", mapOf("state" to link.state.value.toString()))
            }, "vd-pair-forget").start()
            "vd-pair-state" -> recorder.record(
                "vd-pair-state",
                mapOf(
                    "state" to (dev.pocketagent.m0c.display.VdPairing.current()?.state?.value?.toString() ?: "none"),
                    "key" to dev.pocketagent.m0c.display.VdPairing.current()?.hasPairingKey().toString(),
                ),
            )
            "vd-register" -> {
                val displayId = intent.getIntExtra("display", -1)
                val leaseId = intent.getStringExtra("lease").orEmpty()
                // Off the caller's thread: this handler runs on Main, where arming is a network round trip
                // and arming it by hand from a test used to be the ANR the product path was fixed for.
                Thread({
                    // A launch needs a shell, so bring one up before the display is registered: registering
                    // first would leave a window where the display is live and every launch on it is refused.
                    if (shellTransport == null) armPairingTransport()
                    val ok = registerVirtualDisplay(displayId, leaseId)
                    recorder.record("vd-register", mapOf("display" to displayId, "lease" to leaseId, "ok" to ok))
                }, "m0c-vd-register").start()
            }
            "vd-unregister" -> {
                val displayId = intent.getIntExtra("display", -1)
                val leaseId = intent.getStringExtra("lease").orEmpty()
                val ok = unregisterVirtualDisplay(displayId, leaseId)
                recorder.record("vd-unregister", mapOf("display" to displayId, "lease" to leaseId, "ok" to ok))
            }

            else -> Log.i(TAG, "cmd-unknown command=$command")
        }
    }
}
