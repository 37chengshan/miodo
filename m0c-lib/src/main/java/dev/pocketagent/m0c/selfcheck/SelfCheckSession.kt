/*
 * W5e: the self-check as the app runs it — a StateFlow the page draws and the diagnostics facts.
 *
 * The runner itself is `m0c-core/.../selfcheck/SelfCheck.kt` (ported from wangzan101/Mika, Apache-2.0 — see NOTICE):
 * ordering, dependency skips, per-item timeouts, the total budget and `release()` on every way out are all theirs.
 * This file adds only what the pure module cannot have:
 *
 *  - the **port over the device layer** (`DeviceSelfCheckPort`), which is what this task existed for;
 *  - a **StateFlow**, because `onProgress` is a callback and the UI is Compose;
 *  - **one run at a time**, because two self-checks would fight over the single virtual display;
 *  - the **facts** the diagnostics report is built from, gathered from the layers that already own them rather
 *    than probed again here.
 */
package dev.pocketagent.m0c.selfcheck

import android.content.Context
import dev.pocketagent.diagnostics.Diagnostics
import dev.pocketagent.engine.RunRecord
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.display.VdPairing
import dev.pocketagent.selfcheck.SelfCheckPort
import dev.pocketagent.selfcheck.SelfCheckRunner
import dev.pocketagent.selfcheck.SelfCheckState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the self-check on its own thread and publishes progress.
 *
 * Blocking inside, non-blocking outside: [start] returns at once and the caller watches [state]. That split is what
 * lets a Compose page start a check without freezing, while the runner stays a plain blocking API whose timeouts are
 * real (`future.get(timeout)` on a worker thread — a coroutine cannot abandon a blocked shell call).
 */
class SelfCheckSession(
    private val context: Context,
    /** Where the port comes from. A seam: the real one needs the service, a shell and a display. */
    private val newPort: () -> SelfCheckPort? = {
        M0cService.instance?.let { service ->
            DeviceSelfCheckPort(service, ocr = dev.pocketagent.m0c.selfcheck.Ocr.of(context))
        }
    },
    /** The text the report is rendered in. */
    private val language: () -> String = { "zh" },
) {
    private val _state = MutableStateFlow(SelfCheckState())
    val state: StateFlow<SelfCheckState> = _state.asStateFlow()

    private val _report = MutableStateFlow<String?>(null)
    val report: StateFlow<String?> = _report.asStateFlow()

    /** The sentence for "this build cannot run the check", or null when it can. */
    private val _unavailable = MutableStateFlow<String?>(null)
    val unavailable: StateFlow<String?> = _unavailable.asStateFlow()

    private val running = AtomicBoolean(false)
    private var runner: SelfCheckRunner? = null

    @Volatile
    private var thread: Thread? = null

    /**
     * Starts one run.
     *
     * Returns false when a run is already going: two checks would each create a virtual display, and the second
     * would either fail or — worse — fight the first over the same lease.
     */
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        val port = newPort()
        if (port == null) {
            running.set(false)
            _unavailable.value = "the phone-control service is not running"
            return false
        }
        _unavailable.value = null
        _report.value = null
        _state.value = SelfCheckState(phase = SelfCheckState.Phase.Running)
        val runner = SelfCheckRunner(
            port = port,
            onProgress = { state -> _state.value = state },
        )
        this.runner = runner
        thread = Thread({
            try {
                val finished = runner.run()
                _state.value = finished
                _report.value = runCatching { runner.report(language()) }.getOrNull()
            } catch (t: Throwable) {
                // The runner itself never throws (every item is bounded and reported); this is the last resort, and
                // the state must still say the check is over rather than leave a page spinning.
                _state.value = _state.value.copy(phase = SelfCheckState.Phase.Done)
                _unavailable.value = t.javaClass.simpleName
            } finally {
                // release() was already called by the runner's own finally; the port's is idempotent, and this is the
                // belt for a port whose release only the caller would have run.
                runCatching { port.release() }
                running.set(false)
                runnerRef.set(null)
            }
        }, "selfcheck-run").apply { isDaemon = true }
        runnerRef.set(runner)
        thread!!.start()
        return true
    }

    /** Stops between items. The item in flight finishes or hits its own timeout. */
    fun cancel() {
        runner?.cancel()
    }

    /** True while a run is going, for a button that must not be pressed twice. */
    val busy: Boolean get() = running.get()

    private companion object {
        /** The runner of the current run, for [cancel]. */
        val runnerRef = java.util.concurrent.atomic.AtomicReference<SelfCheckRunner?>(null)
    }
}

/**
 * Text recognition, when this build has it.
 *
 * A separate object with one function because the answer is a fact about the build, not about the check: the runner
 * turns `null` into `skipped`, which is the honest outcome for a build without OCR. Wrapping the lookup in one place
 * means the report's "text recognition is not built into this build" sentence stays true by construction.
 */
object Ocr {
    /**
     * A reader for screenshots of the agent's display, or null when none is built in.
     *
     * Currently always null: this repository has no on-device OCR in `m0c-lib` (the OCR work is W0's, in the
     * observation layer, and it is not merged here). The seam exists so that when it lands, wiring it is one line
     * and the self-check starts proving the screenshot path instead of skipping it.
     */
    @Suppress("UNUSED_PARAMETER")
    fun of(context: Context): (() -> String?)? = null
}

/**
 * The facts the diagnostics report is built from.
 *
 * Every value comes from a layer that already owns it — the service's own state, the pairing link, `DeviceCare`,
 * and the run records — and **nothing is probed here**. That is Mika's rule for the collector and it is also what
 * makes this testable: a gatherer that reached for a shell could not be tested, and this is the artefact that must
 * not leak.
 *
 * A fact that cannot be read is left at its empty value, and the report says so by omission; guessing one would
 * make the report lie in the direction of looking healthy.
 */
object DiagnosticsFacts {

    /**
     * Builds the facts as of now.
     *
     * [recentErrors] is the caller's: the errors worth reporting are the ones the session showed, and it already
     * reduces them to one line each.
     */
    fun gather(
        context: Context,
        service: M0cService?,
        recentErrors: List<String> = emptyList(),
        /**
         * Where run records live. The default is the service's own directory when it is running; null keeps the
         * report's "no runs recorded" line for a host without one.
         */
        runRecordDir: File? = service?.paths?.runRecords,
        recentRuns: Int = 5,
    ): Diagnostics.Facts {
        val app = context.applicationContext
        val packageInfo = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        val metrics = app.resources.displayMetrics
        val pairing = VdPairing.current()
        return Diagnostics.Facts(
            appVersion = packageInfo?.versionName.orEmpty(),
            deviceModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
            androidVersion = "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})",
            rom = listOfNotNull(
                android.os.Build.DISPLAY?.takeIf { it.isNotBlank() },
                android.os.Build.VERSION.INCREMENTAL?.takeIf { it.isNotBlank() },
            ).joinToString(" / "),
            abi = android.os.Build.SUPPORTED_ABIS.joinToString(","),
            screen = "${metrics.widthPixels}x${metrics.heightPixels} @${metrics.densityDpi}dpi",
            // "On" and "bound" are different failures: a service listed but not connected is what a ROM that kills
            // background services produces, and a service not listed is what vivo's cleaner produces.
            accessibilityOn = service?.accessibilityListed() ?: false,
            accessibilityBound = service != null,
            notificationsAllowed = app.getSystemService(android.app.NotificationManager::class.java)
                ?.areNotificationsEnabled() ?: false,
            pairingState = pairing?.state?.value?.let { it.javaClass.simpleName + summarise(it) }.orEmpty(),
            hasPairingKey = pairing?.hasPairingKey() ?: false,
            // The last self-check's own verdict is the only honest answer here: a display that could be created
            // once is not proof it can be created now.
            virtualDisplayOk = service?.hasAnyVirtualDisplay() ?: false,
            virtualDisplayDetail = if (service == null) "the service is not running" else "",
            recentRuns = recentRuns(runRecordDir, recentRuns),
            recentErrors = recentErrors,
        )
    }

    /**
     * The most recent stored runs, newest first.
     *
     * Empty when the directory is null or unreadable — **and empty is also the honest answer on a build that does
     * not write records yet**, which is the current state: `RunRecord` has no production writer. The report says
     * "no runs recorded" in that case rather than showing a zero that looks like "no runs happened".
     */
    fun recentRuns(dir: File?, count: Int): List<Diagnostics.RunSummary> {
        if (dir == null || !dir.isDirectory) return emptyList()
        return RunRecord.sessions(dir).take(count).mapNotNull { session ->
            val record = RunRecord.load(dir, session) ?: return@mapNotNull null
            // `Diagnostics.summarise` owns the reduction (including "usage unknown rather than low" and the
            // failover count), so this gathers files and nothing else.
            val timeline = record.timeline()
            val duration = (timeline.lastOrNull()?.let { step -> step.atMs } ?: 0L) -
                (timeline.firstOrNull()?.let { step -> step.atMs } ?: 0L)
            Diagnostics.summarise(
                id = session.take(8),
                record = record,
                outcome = timeline.lastOrNull()?.effect ?: "unknown",
                durationMs = duration.coerceAtLeast(0L),
            )
        }
    }

    private fun summarise(state: dev.pocketagent.m0c.display.DebugConnectionState): String = when (state) {
        is dev.pocketagent.m0c.display.DebugConnectionState.Ready -> ""
        is dev.pocketagent.m0c.display.DebugConnectionState.Disconnected -> "(${state.reason.name.lowercase()})"
        else -> ""
    }
}
