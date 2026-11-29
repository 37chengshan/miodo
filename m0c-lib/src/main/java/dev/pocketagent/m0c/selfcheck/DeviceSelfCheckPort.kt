/*
 * W5e / SC: the compatibility self-check, wired to this device layer.
 *
 * The runner, its ordering, dependency skips and 90-second budget are `m0c-core/.../selfcheck/` (ported from
 * wangzan101/Mika, Apache-2.0 — see NOTICE). This file is the port: it observes facts and performs the few actions
 * the check needs, and [dev.pocketagent.selfcheck.SelfCheckJudge] decides every verdict.
 *
 * Two invariants shape everything here:
 *
 *  1. **Every action goes through `ApprovalEngine.submit`.** The port never injects a touch or a key directly. That
 *     is what makes the self-check evidence about the *real* path (gate, hit test, occlusion, display binding) rather
 *     than about a second, untested one.
 *  2. **`release()` runs on every way out.** The runner calls it in a `finally`; this class makes it idempotent and
 *     also reachable by the caller, because a display left behind is worse than a check that did not run.
 *
 * The target is this APK's own inbox (`InboxActivity`), opened onto the virtual display through the lease shell.
 * While a self-check is running the inbox draws a small test surface (see `SelfCheckTarget`), which is what gives
 * every action an observable effect and gives STAYS_ALIVE a page that really changes.
 */
package dev.pocketagent.m0c.selfcheck

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.kind
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.TaskState
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.LaunchVerify
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.m0c.display.TaskDisplayStart
import dev.pocketagent.m0c.display.VdPairing
import dev.pocketagent.selfcheck.AccessibilityBinding
import dev.pocketagent.selfcheck.ActionFacts
import dev.pocketagent.selfcheck.AppLaunchFacts
import dev.pocketagent.selfcheck.DeviceFacts
import dev.pocketagent.selfcheck.DisplayFacts
import dev.pocketagent.selfcheck.FrameMath
import dev.pocketagent.selfcheck.HelperFacts
import dev.pocketagent.selfcheck.ModelFacts
import dev.pocketagent.selfcheck.PermissionFacts
import dev.pocketagent.selfcheck.SelfCheckElements
import dev.pocketagent.selfcheck.SelfCheckPort
import dev.pocketagent.selfcheck.SelfCheckTarget
import dev.pocketagent.selfcheck.ScreenReadingFacts
import dev.pocketagent.selfcheck.SettingsPlace
import dev.pocketagent.selfcheck.StaysAliveFacts
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * [SelfCheckPort] over one real virtual display.
 *
 * One instance is one run: the display and the engine are created by [displayFacts] (or [ensureDisplay]) and
 * destroyed by [release]. Creating either in the constructor would make a check that never started still cost a
 * display.
 *
 * [launchTarget] is a seam rather than a direct call because the launch is the one step whose *destination* is the
 * whole point: the product's launch path refuses to put a target on the owner's screen, and a test can replace it.
 */
class DeviceSelfCheckPort(
    private val context: Context,
    private val service: M0cService? = M0cService.instance,
    /** The planner the task loop will use; null means this build has no probe and MODEL is skipped, not passed. */
    private val planner: PlannerProbe? = null,
    /** Opens the bundled inbox onto the task display. False when it could not be opened there at all. */
    private val launchTarget: (() -> Boolean)? = null,
    /** The owner's own screen's top activity, for the never-touched check. */
    private val ownerTop: () -> String? = { service?.ownerScreenTop() },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : SelfCheckPort {

    private val app: Context = context.applicationContext
    private val released = AtomicBoolean(false)
    private var display: TaskDisplay? = null
    private var start: TaskDisplayStart.OnVirtual? = null
    private var engine: ApprovalEngine? = null
    private var displayId: Int = MAIN_DISPLAY_ID
    private var actionId = 0

    // ---- facts ----------------------------------------------------------------------------------------

    override fun deviceFacts(): DeviceFacts {
        val am = app.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { info -> am?.getMemoryInfo(info) }
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        app.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?.getRealMetrics(metrics)
        val wireless = runCatching {
            Settings.Global.getString(app.contentResolver, ADB_WIFI_ENABLED) != null
        }.getOrNull()
        val developerPage = runCatching {
            app.packageManager.resolveActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addCategory(Intent.CATEGORY_DEFAULT),
                PackageManager.MATCH_DEFAULT_ONLY,
            ) != null
        }.getOrNull()
        val version = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        return DeviceFacts(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdk = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS.toList(),
            ramBytes = memory?.totalMem ?: 0L,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            wirelessDebugging = wireless,
            developerOptionsPage = developerPage,
            appVersion = version,
        )
    }

    override fun permissionFacts(): PermissionFacts {
        val facts = SetupFactsReader.read(app, modelKey = false)
        val accessibility = when {
            facts.accessibilityBound -> AccessibilityBinding.Bound
            facts.accessibilityListed -> AccessibilityBinding.EnabledNotBound
            else -> AccessibilityBinding.Off
        }
        return PermissionFacts(
            accessibility = accessibility,
            notificationsAllowed = facts.notificationsAllowed,
            batteryUnrestricted = facts.batteryUnrestricted,
        )
    }

    /**
     * The shell's own answers. A shell that already exists is probed; a paired phone whose shell is down gets one
     * bounded arm attempt of ten seconds, and the arm's own recorded `no_adb_port` reason is carried through.
     */
    override fun helperFacts(): HelperFacts {
        val svc = service ?: return HelperFacts(
            reachable = false,
            problem = "the phone-control service is not running (accessibility may be off)",
        )
        val pairing = VdPairing.current()
        val paired = runCatching { pairing?.hasPairingKey() == true }.getOrDefault(false)

        var shell = svc.shell()
        if (shell == null && !paired) {
            return HelperFacts(reachable = false, problem = "not paired; there is no shell to read")
        }
        if (shell == null) {
            val e2eStart = e2eLength(svc)
            val armed = runCatching { svc.armPairingTransport(HELPER_WAIT_MS) }.getOrDefault(false)
            val reason = if (armed) null else armReason(svc, e2eStart)
            shell = svc.shell()
            if (shell == null) {
                val noAdb = reason == "no_adb_port"
                val problem = when (reason) {
                    "no_adb_port" -> "paired, but no adbd port was found (no_adb_port)"
                    "no_identity" -> "the pairing credential is missing; pair again"
                    null -> "paired, but the shell did not come up within ${HELPER_WAIT_MS / 1000} s"
                    else -> "the shell did not come up ($reason)"
                }
                return HelperFacts(reachable = false, noAdbPort = noAdb, problem = problem)
            }
        }

        val usableShell = shell ?: return HelperFacts(
            reachable = false,
            problem = "the shell did not come up",
        )
        val uid = runCatching { usableShell.exec("id -u", PROBE_MS).trim().toIntOrNull() }.getOrNull()
        if (uid == null) {
            // A transport object that cannot answer is not a connection; one more bounded arm is the repair.
            val e2eStart = e2eLength(svc)
            val armed = runCatching { svc.armPairingTransport(HELPER_WAIT_MS) }.getOrDefault(false)
            val reason = if (armed) null else armReason(svc, e2eStart)
            val retried = svc.shell()
            val retriedUid = retried?.let {
                runCatching { it.exec("id -u", PROBE_MS).trim().toIntOrNull() }.getOrNull()
            }
            if (retried == null || retriedUid == null) {
                val noAdb = reason == "no_adb_port"
                return HelperFacts(
                    reachable = false,
                    noAdbPort = noAdb,
                    problem = if (noAdb) "paired, but no adbd port was found (no_adb_port)"
                    else "the shell exists but did not answer id -u",
                )
            }
            return helperRoundTrips(retried, retriedUid, paired)
        }
        return helperRoundTrips(usableShell, uid, paired)
    }

    private fun helperRoundTrips(
        shell: dev.pocketagent.m0c.display.ShellTransport,
        uid: Int,
        paired: Boolean,
    ): HelperFacts {
        val times = ArrayList<Long>(LATENCY_CALLS)
        repeat(LATENCY_CALLS) {
            val t0 = SystemClock.elapsedRealtimeNanos()
            val result = runCatching { shell.exec("id -u", PROBE_MS) }.getOrNull() ?: return HelperFacts(
                reachable = false,
                uid = uid,
                problem = "the shell stopped answering during the round-trip measurement",
            )
            if (result.isBlank()) {
                return HelperFacts(reachable = false, uid = uid, problem = "the shell returned no output")
            }
            times += (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000
        }
        times.sort()
        val median = times[times.size / 2]
        val via = when {
            uid == 0 -> "root"
            paired -> "paired wireless debugging"
            else -> "started from a computer (USB)"
        }
        log("helper uid=$uid via=$via median=${median}ms")
        return HelperFacts(
            reachable = true,
            uid = uid,
            startedVia = via,
            medianRoundTripMs = median,
        )
    }

    /** Reads the arm's own `no_adb_port` line from the evidence file, without ever reading a key or a credential. */
    private fun armReason(svc: M0cService, fromOffset: Long): String? = runCatching {
        val file = svc.paths.e2e
        if (!file.isFile || file.length() <= fromOffset) return null
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(fromOffset)
            var line = raf.readLine() ?: return null
            var last: String? = null
            while (line != null) {
                if (line.contains("\"event\":\"transport-arm\"")) last = line
                line = raf.readLine()
            }
            last?.let { Regex("\"reason\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
        }
    }.getOrNull()

    private fun e2eLength(svc: M0cService): Long =
        runCatching { svc.paths.e2e.length() }.getOrDefault(0L)

    // ---- display --------------------------------------------------------------------------------------

    // ---- setup primitives (the three-step readiness page) --------------------------------------------

    /** Creates the display for the setup probe. Idempotent; the runner itself creates it through [displayFacts]. */
    fun ensureDisplay() {
        ensureDisplayInternal()
    }

    /** The target tree in the model's shape, for the setup probe's TREE step. */
    fun treeForSetup(): List<String> = elements().map { element ->
        "${element.role.name.lowercase()}: ${element.label.orEmpty()}"
    }

    /** A tap through the gate, for the setup probe's ACT step. Throws when the gate refuses. */
    fun tapForSetup(label: String) = tap(label)

    /** Whether an editable field on the display owns the platform's focus flag; the setup ACT step's effect. */
    fun focusedFieldNow(): Boolean = SelfCheckElements.focusedField(elements(), displayId)

    override fun displayFacts(): DisplayFacts {
        runCatching { ensureDisplayInternal() }
            .getOrElse {
                return DisplayFacts(
                    created = false,
                    sdk = Build.VERSION.SDK_INT,
                    problem = "the virtual display could not be created: ${describe(it)}",
                )
            }
        val metrics = app.resources.displayMetrics
        val flags = runCatching {
            app.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)?.flags
        }.getOrNull()
        val ownFlag = displayFlag("FLAG_OWN_FOCUS") ?: OWN_FOCUS_FALLBACK
        val trustedFlag = displayFlag("FLAG_TRUSTED")
        val own = flags?.let { (it and ownFlag) != 0 }
        val trusted = trustedFlag?.let { flags != null && (flags and it) != 0 }
        log("display=$displayId ownFocus=$own trusted=$trusted")
        return DisplayFacts(
            created = true,
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            ownFocus = own,
            trusted = trusted,
            sdk = Build.VERSION.SDK_INT,
        )
    }

    /** The virtual display's flags are hidden constants; ask the platform by name and fall back to Mika's value. */
    private fun displayFlag(name: String): Int? =
        runCatching { Display::class.java.getField(name).getInt(null) }.getOrNull()

    /**
     * Creates the display and its engine once.
     *
     * The display is [DisplayMode.VirtualOnly]: a self-check that fell back to the owner's screen would tap on their
     * phone, and "did the owner's screen stay put" would then be a check that failed because of the check itself.
     */
    private fun ensureDisplayInternal(): TaskDisplayStart.OnVirtual {
        start?.let { return it }
        val svc = service ?: throw IllegalStateException("the phone-control service is not running")
        val taskDisplay = svc.taskDisplay(DisplayMode.VirtualOnly)
        display = taskDisplay
        val started = runCatching { runBlockingStart(taskDisplay) }.getOrElse { error ->
            display = null
            throw error
        }
        val onVirtual = started as? TaskDisplayStart.OnVirtual
            ?: run {
                display = null
                throw IllegalStateException("no virtual display: ${started.refusalName()}")
            }
        start = onVirtual
        displayId = onVirtual.lease.displayId
        log("selfcheck display=$displayId")
        SelfCheckTarget.enable(app.filesDir, displayId)
        val built = runCatching {
            svc.newEngine(SELF_CHECK_TASK, waitForTarget = false, displayId = displayId)
        }.getOrElse { error ->
            runCatching { runBlockingRelease(onVirtual) }
            start = null
            display = null
            throw error
        }
        engine = built
        return onVirtual
    }

    private fun runBlockingStart(taskDisplay: TaskDisplay): TaskDisplayStart =
        kotlinx.coroutines.runBlocking { taskDisplay.start() }

    private fun runBlockingRelease(started: TaskDisplayStart.OnVirtual): Unit =
        kotlinx.coroutines.runBlocking { started.release() }

    private fun TaskDisplayStart.refusalName(): String = when (this) {
        is TaskDisplayStart.OnVirtual -> "on virtual"
        is TaskDisplayStart.FellBackToMain -> "fell back to the main screen: ${reason.name.lowercase()}"
        is TaskDisplayStart.HandedBack -> "handed back: ${reason.name.lowercase()}"
        TaskDisplayStart.OnMain -> "the main screen"
    }

    // ---- app launch -----------------------------------------------------------------------------------

    override fun appLaunchFacts(): AppLaunchFacts {
        val svc = service ?: return AppLaunchFacts(problem = "the phone-control service is not running")
        runCatching { ensureDisplay() }.getOrElse {
            return AppLaunchFacts(problem = "the virtual display does not exist: ${describe(it)}")
        }
        SelfCheckTarget.enable(app.filesDir, displayId)
        val opened = runCatching { openTarget() }.getOrElse { error ->
            val dump = activityDump()
            val onMain = dump?.let { LaunchVerify.frontOnDisplay(it, MAIN_DISPLAY_ID) } == svc.packageName
            return AppLaunchFacts(
                targetOnDisplay = false,
                targetOnMain = onMain,
                settings = SettingsPlace.Unconfirmed,
                targetReopened = false,
                problem = "our target did not open on the display: ${describe(error)}",
            )
        }
        if (!opened) {
            return AppLaunchFacts(
                targetOnDisplay = false,
                settings = SettingsPlace.Unconfirmed,
                targetReopened = false,
                problem = "our target did not reach the display",
            )
        }

        val settings = settingsComponent()
        val place = when {
            settings == null -> SettingsPlace.NoSettings
            else -> openSettings(svc, settings)
        }

        val reopened = runCatching { openTarget() }.getOrElse { error ->
            return AppLaunchFacts(
                targetOnDisplay = true,
                settings = place,
                targetReopened = false,
                problem = "the target did not reopen after Settings: ${describe(error)}",
            )
        }
        return AppLaunchFacts(
            targetOnDisplay = true,
            settings = place,
            targetReopened = reopened,
            problem = if (reopened) null else "the target did not reopen after Settings",
        )
    }

    /**
     * The product launch path, then wait until the target's window really is the foreground window on **this**
     * display. `am start` accepting a command is not evidence that the window arrived.
     */
    fun openTarget(): Boolean {
        val svc = service ?: throw IllegalStateException("the phone-control service is not running")
        SelfCheckTarget.enable(app.filesDir, displayId)
        val launched = launchTarget?.invoke()
            ?: run {
                val inbox = svc.inboxActivityClass() ?: M0cService.INBOX_ACTIVITY
                svc.launchOnTaskDisplay(svc.packageName, inbox)
            }
        if (!launched) {
            throw IllegalStateException(
                "the target launch was refused: ${svc.launchRefusal() ?: "unknown"}",
            )
        }
        val until = System.currentTimeMillis() + OPEN_TIMEOUT_MS
        while (System.currentTimeMillis() < until) {
            val window = runCatching { observe(requireEngine()) }
                .getOrNull()
                ?.let(ObservationFacts::foregroundWindow)
            if (window?.pkg == svc.packageName && window.displayId == displayId) return true
            Thread.sleep(POLL_MS)
        }
        return false
    }

    private fun settingsComponent(): ComponentName? = runCatching {
        val intent = Intent(Settings.ACTION_SETTINGS).addCategory(Intent.CATEGORY_DEFAULT)
        val info = app.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            ?: return null
        ComponentName(info.packageName, info.name)
    }.getOrNull()

    /**
     * Opens Settings on the task display. The product launch refuses when the owner is using Settings on their own
     * screen; that is a limitation (partial), while Settings actually appearing on the owner's display is a failure.
     */
    private fun openSettings(svc: M0cService, component: ComponentName): SettingsPlace {
        val activity = component.className
        val launched = runCatching { svc.launchOnTaskDisplay(component.packageName, activity) }.getOrDefault(false)
        if (!launched) {
            return if (svc.launchRefusal() == M0cService.LAUNCH_IN_USE_ON_MAIN) {
                SettingsPlace.InUseOnMain
            } else {
                SettingsPlace.NotLaunched
            }
        }
        val until = System.currentTimeMillis() + SETTINGS_WAIT_MS
        while (System.currentTimeMillis() < until) {
            val dump = activityDump() ?: return SettingsPlace.Unconfirmed
            if (LaunchVerify.frontOnDisplay(dump, MAIN_DISPLAY_ID) == component.packageName) {
                return SettingsPlace.OpenedOnMain
            }
            if (LaunchVerify.frontOnDisplay(dump, displayId) == component.packageName) {
                return SettingsPlace.OpenedOnDisplay
            }
            Thread.sleep(POLL_MS)
        }
        return SettingsPlace.Unconfirmed
    }

    // ---- screen reading ------------------------------------------------------------------------------

    override fun screenReadingFacts(): ScreenReadingFacts {
        val current = engine ?: return ScreenReadingFacts(problem = "the virtual display does not exist")
        val observation = runCatching { observe(current) }.getOrElse {
            return ScreenReadingFacts(problem = "the target's tree could not be read: ${describe(it)}")
        }
        val elements = observation.elements.filter { it.displayId == displayId && it.visible }
        val missing = SelfCheckTarget.EXPECTED.filter { wanted ->
            elements.none { SelfCheckElements.matches(it, wanted) }
        }
        val frame = captureFrame()
        return ScreenReadingFacts(
            elementCount = elements.size,
            missing = missing,
            framePresent = frame != null,
            frameWidth = frame?.width ?: 0,
            frameHeight = frame?.height ?: 0,
            frameBlack = frame?.black ?: false,
            frameBlank = frame?.blank ?: false,
            frameHasMarker = frame?.hasMarker ?: false,
        )
    }

    private data class FrameCheck(
        val width: Int,
        val height: Int,
        val black: Boolean,
        val blank: Boolean,
        val hasMarker: Boolean,
    )

    private data class Pixels(val width: Int, val height: Int, val pixels: IntArray)

    private fun capturePixels(): Pixels? {
        val svc = service ?: return null
        val png = runCatching {
            kotlinx.coroutines.runBlocking { svc.captureTaskFrameAny(displayId, timeoutMs = FRAME_TIMEOUT_MS) }
        }.getOrNull() ?: return null
        val bitmap = runCatching { BitmapFactory.decodeByteArray(png, 0, png.size) }.getOrNull() ?: return null
        return try {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return null
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            Pixels(w, h, pixels)
        } finally {
            bitmap.recycle()
        }
    }

    /** One still of the display, decoded once; every rule reads the same pixel array. */
    private fun captureFrame(): FrameCheck? {
        val frame = capturePixels() ?: return null
        val read = { x: Int, y: Int -> frame.pixels[y * frame.width + x] }
        return FrameCheck(
            width = frame.width,
            height = frame.height,
            black = FrameMath.isBlack(frame.width, frame.height, read),
            blank = FrameMath.isBlank(frame.width, frame.height, read),
            hasMarker = FrameMath.containsColor(frame.width, frame.height, SelfCheckTarget.MARKER_COLOR, pixel = read),
        )
    }

    // ---- actions -------------------------------------------------------------------------------------

    override fun actionFacts(): ActionFacts {
        val problems = mutableListOf<String>()
        fun attempt(name: String, block: () -> Boolean): Boolean = runCatching(block).getOrElse { error ->
            problems += "$name: ${describe(error)}"
            false
        }

        if (!isTargetTop()) {
            val opened = runCatching { openTarget() }.getOrElse { error ->
                return ActionFacts(problem = "the target is not open: ${describe(error)}")
            }
            if (!opened) return ActionFacts(problem = "the target is not open on the display")
        }

        val tapOk = attempt("tap") { tapChangesCount() }
        val longPressOk = attempt("long press") { longPressShowsItsEffect() }
        val typeLatinOk = attempt("type ASCII") { typeAndRead(ASCII_TEXT) }
        val typeCjkOk = attempt("type Chinese") { typeAndRead(CJK_TEXT) }
        val scrollOk = attempt("scroll") { scrollChangesRows() }
        val back = runCatching { backUntilLeft() }.getOrElse { error ->
            problems += "back: ${describe(error)}"
            BackResult(ok = false, presses = 0, ignored = 0)
        }

        return ActionFacts(
            tapOk = tapOk,
            longPressOk = longPressOk,
            typeLatinOk = typeLatinOk,
            typeCjkOk = typeCjkOk,
            scrollOk = scrollOk,
            backOk = back.ok,
            backPresses = back.presses,
            keyboardPressesIgnored = back.ignored,
            problem = problems.joinToString("; ").takeIf { it.isNotBlank() },
        )
    }

    private fun tapChangesCount(): Boolean {
        val before = elements().let { SelfCheckElements.numberAfter(it, SelfCheckTarget.COUNT_PREFIX, displayId) }
            ?: return false
        tap(SelfCheckTarget.BUTTON_LABEL)
        return poll {
            val after = SelfCheckElements.numberAfter(elements(), SelfCheckTarget.COUNT_PREFIX, displayId)
            after != null && after > before
        }
    }

    private fun longPressShowsItsEffect(): Boolean {
        longPress(SelfCheckTarget.LONG_PRESS_LABEL)
        return poll {
            elements().any { element ->
                element.displayId == displayId && element.visible &&
                    element.label.orEmpty().contains(SelfCheckTarget.LONG_PRESS_EFFECT)
            }
        }
    }

    private fun typeAndRead(text: String): Boolean {
        val observation = observe(requireEngine())
        val field = SelfCheckElements.input(observation.elements, displayId)
            ?: throw IllegalStateException("no editable field on the display")
        submit(
            ActionRequest(
                actionId = nextActionId(),
                toolCallId = "selfcheck-type",
                observationGeneration = observation.generation,
                target = targetFor(field, observation),
                params = ActionParams.SetText(text),
                deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
            ),
        )
        return poll {
            val fresh = observe(requireEngine())
            val readBack = SelfCheckElements.input(fresh.elements, displayId)?.value
            SelfCheckElements.textLanded(text, readBack)
        }
    }

    private fun scrollChangesRows(): Boolean {
        val before = rowSignature() ?: return false
        val observation = observe(requireEngine())
        val scrollable = SelfCheckElements.scrollable(observation.elements, displayId)
            ?: throw IllegalStateException("no scrollable control on the display")
        submit(
            ActionRequest(
                actionId = nextActionId(),
                toolCallId = "selfcheck-scroll",
                observationGeneration = observation.generation,
                target = targetFor(scrollable, observation),
                params = ActionParams.Scroll("forward"),
                deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
            ),
        )
        return poll {
            val after = rowSignature()
            after != null && after != before
        }
    }

    /**
     * The visible row labels and their vertical positions.
     *
     * Labels alone are not enough when accessibility keeps off-screen rows in the tree: those would look identical
     * after a scroll even though the page moved. Bounds are re-minted per observation but the *layout* position of a
     * row is exactly what scrolling changes, and the ticker does not touch these rows.
     */
    private fun rowSignature(): String? = elements()
        .filter { it.displayId == displayId && it.visible && it.label.orEmpty().startsWith(SelfCheckTarget.ROW_PREFIX) }
        .sortedBy { it.bounds.top }
        .take(8)
        .joinToString("|") { "${it.label}@${it.bounds.top}" }
        .takeIf { it.isNotBlank() }

    private data class BackResult(val ok: Boolean, val presses: Int, val ignored: Int)

    /**
     * Mika's keyboard allowance: a back press while the IME is up only closes the keyboard and does not count
     * against the two real tries. The page has left when it is no longer the top window on this display.
     */
    private fun backUntilLeft(): BackResult {
        var counted = 0
        var presses = 0
        var ignored = 0
        while (counted < BACK_TRIES && presses < BACK_MAX_PRESSES) {
            val keyboard = keyboardUp()
            back()
            presses++
            if (targetLeft()) return BackResult(ok = true, presses = presses, ignored = ignored)
            if (keyboard) ignored++ else counted++
        }
        return BackResult(ok = false, presses = presses, ignored = ignored)
    }

    private fun keyboardUp(): Boolean {
        val shell = service?.shell() ?: return false
        val dump = runCatching { shell.exec("dumpsys input_method", KEYBOARD_PROBE_MS) }.getOrNull() ?: return false
        return dump.contains("mInputShown=true") || dump.contains("mInputShown: true")
    }

    private fun targetLeft(): Boolean {
        val svc = service ?: return true
        val until = System.currentTimeMillis() + VERIFY_MS
        while (System.currentTimeMillis() < until) {
            val windows = runCatching { svc.tryCaptureAppWindowsOn(displayId) }.getOrNull()
            if (windows != null && windows.isNotEmpty()) {
                return windows.last().pkg != svc.packageName
            }
            val front = frontOn(displayId)
            if (front != null) return front != svc.packageName
            Thread.sleep(POLL_MS)
        }
        // The display answered with no app window for the whole confirmation window: the page is gone.
        return true
    }

    private fun isTargetTop(): Boolean {
        val svc = service ?: return false
        val windows = runCatching { svc.tryCaptureAppWindowsOn(displayId) }.getOrNull()
        if (windows != null) return windows.lastOrNull()?.pkg == svc.packageName
        return frontOn(displayId) == svc.packageName
    }

    private fun tap(label: String) {
        val observation = observe(requireEngine())
        val element = SelfCheckElements.find(observation.elements, label, displayId)
            ?: throw IllegalStateException("nothing on the display is called $label")
        submit(
            ActionRequest(
                actionId = nextActionId(),
                toolCallId = "selfcheck-tap",
                observationGeneration = observation.generation,
                target = targetFor(element, observation),
                params = ActionParams.Tap,
                deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
            ),
        )
    }

    private fun longPress(label: String) {
        val observation = observe(requireEngine())
        val element = SelfCheckElements.find(observation.elements, label, displayId)
            ?: throw IllegalStateException("nothing on the display is called $label")
        submit(
            ActionRequest(
                actionId = nextActionId(),
                toolCallId = "selfcheck-long-press",
                observationGeneration = observation.generation,
                target = targetFor(element, observation),
                params = ActionParams.LongPress,
                deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
            ),
        )
    }

    private fun back() {
        val observation = observe(requireEngine())
        val window = ObservationFacts.foregroundWindow(observation)
            ?: throw IllegalStateException("nothing is on the display to go back from")
        submit(
            ActionRequest(
                actionId = nextActionId(),
                toolCallId = "selfcheck-back",
                observationGeneration = observation.generation,
                target = ActionTarget(
                    ref = "",
                    pkg = window.pkg,
                    windowId = window.windowId,
                    windowType = WindowType.APPLICATION,
                    activity = window.activity ?: inboxActivity(),
                    displayId = displayId,
                ),
                params = ActionParams.Back,
                deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
            ),
        )
    }

    // ---- stays alive ---------------------------------------------------------------------------------

    override fun staysAliveFacts(): StaysAliveFacts {
        if (!isTargetTop()) {
            val opened = runCatching { openTarget() }.getOrElse { error ->
                return StaysAliveFacts(problem = "the target did not reopen: ${describe(error)}")
            }
            if (!opened) return StaysAliveFacts(problem = "the target did not reopen for the alive check")
        }
        val start = SystemClock.elapsedRealtime()
        var lastFrameAt = start
        var framesSeen = 0
        var maxFrameGap = 0L
        var previous: IntArray? = null
        var lastTreeAt = start
        var treeSeen = 0
        var maxTreeGap = 0L
        var lastTick: Int? = null
        var tickSeen = false

        while (SystemClock.elapsedRealtime() - start < ALIVE_MS) {
            val now = SystemClock.elapsedRealtime()
            val grid = runCatching { captureGrid() }.getOrNull()
            if (grid != null) {
                if (previous != null && FrameMath.differs(previous, grid)) {
                    framesSeen++
                    maxFrameGap = max(maxFrameGap, now - lastFrameAt)
                    lastFrameAt = now
                }
                previous = grid
            }
            val tick = runCatching {
                SelfCheckElements.numberAfter(elements(), SelfCheckTarget.TICK_PREFIX, displayId)
            }.getOrNull()
            if (tick != null && (!tickSeen || tick != lastTick)) {
                if (tickSeen) {
                    treeSeen++
                    maxTreeGap = max(maxTreeGap, now - lastTreeAt)
                }
                tickSeen = true
                lastTick = tick
                lastTreeAt = now
            }
            Thread.sleep(ALIVE_STEP_MS)
        }

        val end = SystemClock.elapsedRealtime()
        val frameGap = if (framesSeen == 0) null else max(maxFrameGap, end - lastFrameAt)
        val treeGap = if (!tickSeen) null else max(maxTreeGap, end - lastTreeAt)
        return StaysAliveFacts(
            durationMs = end - start,
            framesSeen = framesSeen,
            frameStallMs = frameGap,
            treeSeen = treeSeen,
            treeStallMs = treeGap,
        )
    }

    private fun captureGrid(): IntArray? {
        val frame = capturePixels() ?: return null
        return FrameMath.lumaGrid(frame.width, frame.height) { x, y -> frame.pixels[y * frame.width + x] }
    }

    // ---- model / main screen / release ---------------------------------------------------------------

    override fun modelFacts(): ModelFacts = planner?.facts() ?: ModelFacts(probeAvailable = false)

    override fun mainScreenTop(): String? = runCatching { ownerTop() }.getOrNull()

    /**
     * Ends the display, once, and removes the self-check marker so the inbox returns to being an inbox.
     *
     * Idempotent because the runner's `finally` and a caller tearing down after cancellation both call it.
     */
    override fun release() {
        if (!released.compareAndSet(false, true)) return
        SelfCheckTarget.disable(app.filesDir)
        engine?.let { runCatching { service?.endEngineFor(SELF_CHECK_TASK) } }
        engine = null
        val started = start
        start = null
        display = null
        if (started != null) {
            runCatching { runBlockingRelease(started) }
                .onFailure { log("selfcheck release failed: ${it.javaClass.simpleName}") }
        }
    }

    // ---- the gate ------------------------------------------------------------------------------------

    private fun submit(request: ActionRequest): FlowResult {
        val result = requireEngine().submit(request)
        if (result.state != TaskState.COMPLETED) {
            throw IllegalStateException(
                "${request.params.kind.name.lowercase()} was not carried out: ${result.state.name.lowercase()} " +
                    "(${result.action.reason.orEmpty()})",
            )
        }
        return result
    }

    private fun observe(engine: ApprovalEngine): Observation = engine.observeForLoop()

    private fun elements(): List<Element> =
        observe(requireEngine()).elements.filter { it.displayId == displayId && it.visible }

    /** The target's own component, for windows whose activity the observation backend could not name. */
    private fun inboxActivity(): String? = service?.inboxComponent()

    /**
     * The action target for one observed element, with the window's activity attached.
     *
     * Without [ActionTarget.activity], the gate classifies every window of our own package as own UI and refuses the
     * action. That field is the whitelist; a self-check that omitted it could never tap its own target.
     */
    private fun targetFor(element: Element, observation: Observation): ActionTarget {
        val window = observation.windows.firstOrNull {
            it.displayId == displayId && it.windowId == element.windowId
        }
        val activity = window?.activity ?: if (element.pkg == service?.packageName) inboxActivity() else null
        return ActionTarget(
            ref = element.ref,
            pkg = element.pkg,
            windowId = element.windowId,
            windowType = WindowType.APPLICATION,
            role = element.role,
            label = element.label,
            activity = activity,
            displayId = displayId,
        )
    }

    private fun requireEngine(): ApprovalEngine =
        engine ?: throw IllegalStateException("the virtual display does not exist")

    private fun nextActionId(): String = "selfcheck-${++actionId}"

    // ---- small helpers -------------------------------------------------------------------------------

    private fun activityDump(): String? {
        val transport = start?.transport ?: return null
        return runCatching { transport.exec("dumpsys activity activities", DUMP_TIMEOUT_MS) }.getOrNull()
    }

    private fun frontOn(display: Int): String? =
        activityDump()?.let { LaunchVerify.frontOnDisplay(it, display) }

    private fun poll(timeoutMs: Long = VERIFY_MS, block: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (block()) return true
            Thread.sleep(POLL_MS)
        }
        return block()
    }

    private fun describe(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}"

    private companion object {
        const val TAG = "MiodoSelfCheck"
        const val SELF_CHECK_TASK = "selfcheck"
        const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        const val OWN_FOCUS_FALLBACK = 1 shl 11
        const val HELPER_WAIT_MS = 10_000L
        const val LATENCY_CALLS = 5
        const val PROBE_MS = 3_000
        const val OPEN_TIMEOUT_MS = 15_000L
        const val SETTINGS_WAIT_MS = 5_000L
        const val DUMP_TIMEOUT_MS = 4_000
        const val KEYBOARD_PROBE_MS = 2_000
        const val FRAME_TIMEOUT_MS = 5_000L
        const val POLL_MS = 200L
        const val VERIFY_MS = 2_000L
        const val ACTION_TIMEOUT_MS = 15_000L
        const val ALIVE_MS = 15_000L
        const val ALIVE_STEP_MS = 600L
        const val BACK_TRIES = 2
        const val BACK_MAX_PRESSES = 5
        const val ASCII_TEXT = "Agent self check"
        const val CJK_TEXT = "自检通过"
    }
}
