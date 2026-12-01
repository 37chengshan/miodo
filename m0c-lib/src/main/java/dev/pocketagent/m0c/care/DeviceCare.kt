/*
 * Portions derived from wangzan101/mika (Apache-2.0) — the wiring of the pieces above onto a live service.
 *
 *   Source:   https://github.com/wangzan101/mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    app/src/main/java/com/wangzan101/mika/cap/phone/setup/BuiltinShellRecovery.kt (the shape)
 *   Licence:  Apache-2.0 — full text at third_party/mika/LICENSE, see also NOTICE.
 *
 * This file is the *only* place that knows about Android power, keyguard, appops and settings at once. Everything
 * it delegates to is pure and unit-tested; what is here is the wiring, and it is kept thin for that reason.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.pocketagent.m0c.care

import android.content.Context
import dev.pocketagent.m0c.display.ShellTransport
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * The per-run handle the agent session holds: the CPU lock, the unlock gate and the muter.
 *
 * The screen lock is **not** held here: the session already holds Mika's `KeepAwake` for every task and every
 * scheduled run (`EngineSession.keepAwake`), and that is the single copy. What this adds is the CPU lock (a ROM
 * may sleep past the screen lock), the gate that suspends on a locked phone, and the mute ledger.
 *
 * Every way out of a task must call [close]; it is idempotent, so a path that already ended costs nothing.
 */
class RunCare internal constructor(
    private val cpu: CpuWakeLock,
    val gate: DeviceGate,
    private val muter: AppMuter,
    private val ownPackage: String,
) {
    @Volatile
    private var closed = false

    /** The run is alive and working: take the CPU lock. */
    fun begin() {
        if (closed) return
        runCatching { cpu.acquire() }.onFailure { Log.w(TAG, "cpu wake lock refused: ${it.javaClass.simpleName}") }
    }

    /** Before the target is launched, so its first moment is silent. Our own package is never touched. */
    fun muteBeforeOpen(packageName: String) {
        if (packageName != ownPackage) muter.beforeOpen(packageName)
    }

    /** The task's app appeared on the agent's screen. */
    fun muted(packageName: String) {
        if (packageName != ownPackage) muter.opened(packageName)
    }

    /** The launch was refused: undo any early mute. */
    fun notOpened(packageName: String) {
        if (packageName != ownPackage) muter.notOpened(packageName)
    }

    /** Keys this run holds muted. */
    fun mutedApps(): Set<String> = muter.held()

    fun unmute(packageName: String): Boolean = muter.unmute(packageName)

    /** Temporarily unmute during human takeover without marking [packageName] permanently user-unmuted. */
    fun unmuteForTakeover(packageName: String, user: Int? = null): Boolean =
        if (packageName == ownPackage) true else muter.release(packageName, user)

    /** Re-mute after human takeover ends and the task returns to the virtual display. */
    fun remuteAfterTakeover(packageName: String, user: Int? = null) {
        if (packageName != ownPackage) muter.opened(packageName, user)
    }

    /**
     * Every way out of a run calls this: done, failed, asked, stopped, thrown.
     *
     * The sound comes back first (a silent app outliving the task is the bug the ledger exists to prevent), then
     * the CPU lock is dropped.
     */
    fun close() {
        if (closed) return
        closed = true
        onClosed()
        runCatching { muter.releaseAll() }.onFailure { Log.w(TAG, "mute release failed: ${it.javaClass.simpleName}") }
        runCatching { cpu.release() }
    }

    internal var onClosed: () -> Unit = {}

    private companion object {
        const val TAG = "RunCare"
    }
}

/**
 * The app-side owner of everything this port needs: preferences, the watcher, the shell runner, the mute ledger.
 *
 * One instance per process ([install] is idempotent). The session asks it for a [TaskKeepAlive] per run, so the
 * locks and the muter are per run while the watcher and the ledger are per process — which is exactly the split
 * the ledger needs (a ledger is alive across runs; a mute belongs to one).
 */
class DeviceCare private constructor(
    private val context: Context,
    /** The shell channel the app currently has; null when there is no pairing. */
    private val shell: () -> ShellTransport?,
    /** The app's own package, so it is never muted or repaired as somebody else's. */
    val packageName: String,
    /** The accessibility service class this app registers, for the list commands. */
    private val serviceClass: String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The phone's usable state; shared by every run and by the UI's banner. */
    val device: DeviceStateWatcher by lazy { DeviceStateWatcher(context) }

    /** The accessibility switch the settings page writes. */
    val accessibilityConsent: AccessibilityConsentPrefs by lazy { AccessibilityConsentPrefs(context) }

    /** The wireless debugging auto-recovery switch the settings page writes. */
    val wirelessConsent: WirelessDebuggingConsentPrefs by lazy { WirelessDebuggingConsentPrefs(context) }

    /** What the last repair attempt did, for the settings page. */
    private val _lastRepair = MutableStateFlow<RepairOutcome?>(null)
    val lastRepair: StateFlow<RepairOutcome?> = _lastRepair.asStateFlow()

    /** The accessibility service's state, published by the service itself (see [publishAccessibility]). */
    private val _accessibility = MutableStateFlow(AccessibilityObservation(listed = false, connected = false))
    val accessibility: StateFlow<AccessibilityObservation> = _accessibility.asStateFlow()

    /**
     * The owner's two device-care switches.
     *
     * Standalone rather than only members of this class: the session reads the keep-awake switch on every lock
     * acquisition, and that path must not depend on this facade having been installed first — a switch that
     * silently does nothing because of a wiring order is worse than no switch.
     */
    val settings get() = CareSettings(context)

    /** True when the owner turned the mute-during-task setting on. Read live. */
    var muteEnabled: Boolean
        get() = CareSettings(context).muteEnabled
        set(value) { CareSettings(context).muteEnabled = value }

    /** "Keep the screen awake while a task runs". On by default: an off screen silently drops every touch. */
    var keepAwakeEnabled: Boolean
        get() = CareSettings(context).keepAwakeEnabled
        set(value) { CareSettings(context).keepAwakeEnabled = value }

    private val ledgerFile: File = MuteLedgerFile.of(context)

    /** What the accessibility repair does when the owner has allowed it. */
    private val repair: AccessibilityRepair by lazy {
        AccessibilityRepair(
            runner = {
                inProcessSecureSettingsRunner()
                    ?: shell()?.let { transport -> shellRunner(transport, 12_000) }
            },
            component = AccessibilityCommands.component(packageName, serviceClass),
        )
    }

    /**
     * 当用户已授予 `WRITE_SECURE_SETTINGS` 时，直接走进程内 `ContentResolver` 读写无障碍设置，
     * 无需依赖外置无线调试 ADB shell 通道。
     */
    private fun inProcessSecureSettingsRunner(): ShellRunner? {
        if (!canWriteSecureSettings) return null
        val resolver = context.applicationContext.contentResolver
        return object : ShellRunner {
            override fun exec(command: String): String = run(command).text

            override fun run(command: String): ShellOutput {
                return runCatching {
                    val trimmed = command.trim()
                    when {
                        trimmed == AccessibilityCommands.READ -> {
                            val raw = android.provider.Settings.Secure.getString(
                                resolver,
                                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            ) ?: "null"
                            ShellOutput(raw, 0)
                        }
                        trimmed == "settings delete secure enabled_accessibility_services" -> {
                            val ok = android.provider.Settings.Secure.putString(
                                resolver,
                                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                                null,
                            )
                            ShellOutput("", if (ok) 0 else 1)
                        }
                        trimmed.startsWith("settings put secure enabled_accessibility_services ") -> {
                            val rawArg = trimmed
                                .removePrefix("settings put secure enabled_accessibility_services ")
                                .trim()
                            val unquoted = unquoteShellArg(rawArg)
                            val ok = android.provider.Settings.Secure.putString(
                                resolver,
                                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                                unquoted,
                            )
                            ShellOutput("", if (ok) 0 else 1)
                        }
                        trimmed == "settings put secure accessibility_enabled 0" -> {
                            val ok = android.provider.Settings.Secure.putInt(
                                resolver,
                                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                                0,
                            )
                            ShellOutput("", if (ok) 0 else 1)
                        }
                        trimmed == "settings put secure accessibility_enabled 1" -> {
                            val ok = android.provider.Settings.Secure.putInt(
                                resolver,
                                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                                1,
                            )
                            ShellOutput("", if (ok) 0 else 1)
                        }
                        else -> ShellOutput("unsupported_in_process_cmd", 1)
                    }
                }.getOrElse {
                    ShellOutput(it.javaClass.simpleName, 1)
                }
            }
        }
    }

    private fun unquoteShellArg(arg: String): String {
        if (arg.length >= 2 && arg.startsWith("'") && arg.endsWith("'")) {
            return arg.substring(1, arg.length - 1).replace("'\\''", "'")
        }
        return arg
    }

    private val audio: ShellAudio by lazy {
        ShellAudio(runner = { shell()?.let { transport -> shellRunner(transport, 10_000) } })
    }

    /**
     * The care classes' view of one transport.
     *
     * [ShellRunner.run] keeps the protocol's exit status; the `exec` half is the same command without it, kept for
     * the one-method fakes. Before this, every care command had to append `; echo __pa_exit=$?` and parse the
     * marker back out, and a reply the channel cut short looked exactly like an unrecognised command (G4).
     */
    private fun shellRunner(transport: ShellTransport, timeoutMs: Int): ShellRunner =
        object : ShellRunner {
            override fun exec(command: String): String = transport.exec(command, timeoutMs)
            override fun run(command: String): dev.pocketagent.m0c.care.ShellOutput {
                val result = transport.execResult(command, timeoutMs)
                val status = result.exitCode
                return dev.pocketagent.m0c.care.ShellOutput(result.text, status.takeIf { it >= 0 })
            }
        }

    /** Mutes and unmutes through a ledger on disk; one ledger per run (see [forRun]). */
    private val newLedger: AudioMuteLedger get() = AudioMuteLedger(ledgerFile)

    /**
     * A handle for one run.
     *
     * [onOwnerScreen] answers "is this app visible on the owner's own screen", which is what stops us muting an
     * app the owner is using. [onMuteOutcome] is called once per attempt with what became of it (see
     * [MuteOutcome]) and the package it was about, so the card can say the app may make noise when it does and
     * stay quiet when the owner's own copy was skipped. Every attempt also gets one line in the device log: the
     * outcome and the command's exit code, never anything from a screen.
     */
    private val activeRuns = java.util.concurrent.CopyOnWriteArrayList<RunCare>()

    fun forRun(
        onOwnerScreen: (String) -> Boolean = { false },
        onMuteOutcome: (MuteOutcome, String) -> Unit = { _, _ -> },
    ): RunCare {
        val watcher = device
        val gate = DeviceGate(
            locked = watcher.locked,
            refresh = { watcher.refresh() },
        )
        val muter = AppMuter(
            audio = audio,
            ledger = newLedger,
            enabled = { muteEnabled },
            onOwnerScreen = onOwnerScreen,
            onOutcome = onMuteOutcome,
            log = { line -> Log.i("M0C", line) },
        )
        val run = RunCare(
            cpu = CpuWakeLock(context),
            gate = gate,
            muter = muter,
            ownPackage = packageName,
        )
        activeRuns.add(run)
        run.onClosed = { activeRuns.remove(run) }
        return run
    }

    /** Temporarily unmute [targetPackage] across active runs when moved to the main display for human takeover. */
    fun unmutePackageForTakeover(targetPackage: String, user: Int? = null): Boolean {
        if (targetPackage == packageName) return true
        val runs = activeRuns.toList()
        if (runs.isEmpty()) {
            val key = AppAudioKey.of(targetPackage, user)
            return newLedger.restoreAll { k, mode ->
                if (k != key) false
                else audio.writeMode(targetPackage, user, mode).failure == null
            }
        }
        return runs.all { it.unmuteForTakeover(targetPackage, user) }
    }

    /** Re-mute [targetPackage] across active runs when returned to the virtual display after takeover. */
    fun remutePackageAfterTakeover(targetPackage: String, user: Int? = null) {
        if (targetPackage == packageName) return
        activeRuns.forEach { it.remuteAfterTakeover(targetPackage, user) }
    }

    /**
     * Gives back the sound of everything a killed process muted, then reports what it could not restore.
     *
     * Called at start-up and whenever a shell becomes available: a phone that was rebooted while muted has a
     * ledger full of entries and no memory of writing them.
     */
    fun recoverMutedApps(): List<String> {
        if (shell() == null) return newLedger.keys()
        val recovery = MuteRecovery(audio, newLedger)
        runCatching { recovery.recover() }
        return recovery.pending()
    }

    /** Called by the service when its own instance state changes. */
    fun publishAccessibility(listed: Boolean, connected: Boolean) {
        _accessibility.value = AccessibilityObservation(listed, connected)
        if (listed && connected) _lastRepair.value = null
    }

    /** True when the platform says this app may write `Settings.Secure` itself (granted once over adb). */
    val canWriteSecureSettings: Boolean
        get() = context.applicationContext.checkSelfPermission(
            "android.permission.WRITE_SECURE_SETTINGS",
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * One repair attempt, subject to [AccessibilityRepairPolicy.mayRepair].
     *
     * Returns null when nothing was attempted, including when the owner has not allowed repair: **that is the
     * default path**, and the caller's job is then to show the prompt rather than to call this.
     */
    fun repairAccessibilityIfAllowed(
        userUnlocked: Boolean = true,
        attemptsSoFar: Int = 0,
    ): RepairOutcome? {
        val observation = _accessibility.value
        val loss = observation.loss ?: return null
        if (!AccessibilityRepairPolicy.mayRepair(
                consent = accessibilityConsent.consent,
                loss = loss,
                shellAvailable = canWriteSecureSettings || shell() != null,
                userUnlocked = userUnlocked,
                attemptsSoFar = attemptsSoFar,
            )
        ) {
            return null
        }
        // An 8-second grace was measured as enough for a well-behaved bind, and the delay is real time in a
        // repair loop the caller cannot cancel mid-write.
        Thread.sleep(AccessibilityRepairPolicy.GRACE_MS)
        val result = repair.run(AccessibilityRepairPolicy.gapMs(attemptsSoFar + 1), observation)
        val outcome = RepairOutcome(
            loss = loss,
            restarted = result == RepairResult.Repaired,
            attempts = attemptsSoFar + 1,
            atMillis = System.currentTimeMillis(),
        )
        _lastRepair.value = outcome
        return outcome
    }

    /**
     * Looks at the accessibility service and, only when the owner has allowed it, restarts it.
     *
     * This is the whole owner-facing contract of the port in one call: the default answer is
     * [AccessibilityNotice.AskToRepair] — nothing was written — and the UI (or the session's one chat line) asks.
     * With consent it repairs and reports what happened, and a failed repair is reported with the same weight as
     * a successful one, because "it is still off" is the thing the owner has to act on.
     */
    fun noticeAndMaybeRepair(userUnlocked: Boolean = true): AccessibilityNotice {
        val observation = accessibilityFromPlatform()
        _accessibility.value = observation
        val loss = observation.loss ?: return AccessibilityNotice.None
        if (accessibilityConsent.consent == RepairConsent.AskFirst) return AccessibilityNotice.AskToRepair(loss)
        if (!canWriteSecureSettings && shell() == null) return AccessibilityNotice.NoChannel
        val outcome = repairAccessibilityIfAllowed(userUnlocked = userUnlocked)
            ?: return AccessibilityNotice.AskToRepair(loss)
        return if (outcome.restarted) AccessibilityNotice.Repaired else AccessibilityNotice.RepairFailed(loss)
    }

    /**
     * 在获得配对 shell 且用户允许自动恢复开关时，执行一次性的 `WRITE_SECURE_SETTINGS` 与电池白名单授权。
     */
    fun grantRecoveryPermissionsIfAllowed(): RecoveryPermissions.GrantOutcome {
        val consentAllowed =
            accessibilityConsent.consent == RepairConsent.Allowed || wirelessConsent.allowed
        val runner = shell()?.let { transport -> shellRunner(transport, 10_000) }
        return RecoveryPermissions.ensureInitialPermissions(
            packageName = packageName,
            alreadyGranted = canWriteSecureSettings,
            consentAllowed = consentAllowed,
            shell = runner,
            verifyGranted = { canWriteSecureSettings },
        )
    }

    /**
     * 若用户允许，通过 `WRITE_SECURE_SETTINGS` 进程内直写或 shell 拉起无线调试，并做 3s 回读防踢回确认。
     */
    fun turnOnWirelessDebuggingIfAllowed(): SwitchResult {
        val allowed = wirelessConsent.allowed
        if (!allowed) return SwitchResult.NoChannel
        if (canWriteSecureSettings) {
            return WirelessDebuggingAutoOn.ensureOnInProcess(
                context = context,
                consentAllowed = true,
                canWriteSecureSettings = true,
            )
        }
        val runner = shell()?.let { transport -> shellRunner(transport, 10_000) }
            ?: return SwitchResult.NoChannel
        return WirelessDebuggingAutoOn.ensureOn(
            consentAllowed = true,
            hasChannel = true,
            readSetting = { runner.exec(WirelessDebuggingSetting.READ) },
            writeSetting = {
                WirelessDebuggingSetting.TURN_ON.all { cmd ->
                    val out = runner.run(cmd)
                    out.exitCode == 0
                }
            },
        )
    }

    /** Records that the UI asked the owner, so it does not ask again on every launch. */
    fun markRepairAsked() {
        accessibilityConsent.asked = true
    }

    fun close() {
        scope.cancel()
        device.close()
    }

    companion object {
        @Volatile
        private var instance: DeviceCare? = null

        /** The process-wide instance; null until [install] has been called with a shell source. */
        fun current(): DeviceCare? = instance

        /**
         * Creates (once) and returns the process-wide instance.
         *
         * [shell] is a *function* rather than a transport because the channel comes and goes: the pairing can
         * reconnect, and a captured null would make the mute and repair paths permanently dead.
         */
        fun install(
            context: Context,
            packageName: String,
            serviceClass: String,
            shell: () -> ShellTransport?,
        ): DeviceCare = instance ?: synchronized(this) {
            instance ?: DeviceCare(context.applicationContext, shell, packageName, serviceClass).also {
                instance = it
            }
        }

        /**
         * The instance for the app's own start-up, before (or instead of) the accessibility service connecting.
         *
         * This is the path that makes detection possible at all: when the system has switched the service off it
         * never connects, so [M0cService.onServiceConnected] never runs and nothing would ever notice. The app
         * calls this, then reads [accessibilityFromPlatform] to see whether the service is still listed.
         */
        fun installForApp(context: Context): DeviceCare = install(
            context = context,
            packageName = context.packageName,
            serviceClass = DEFAULT_SERVICE_CLASS,
            shell = { dev.pocketagent.m0c.M0cService.instance?.shell() },
        )

        /**
         * This app's accessibility service class, as the platform names it.
         *
         * A constant rather than a reference to the class: the care package must stay testable on a plain JVM, and
         * a class literal here would drag in the platform's AccessibilityService.
         */
        const val DEFAULT_SERVICE_CLASS = "dev.pocketagent.m0c.M0cService"
    }

    /**
     * What the platform says about our accessibility service, without needing the service to be running.
     *
     * The connect-time [publishAccessibility] is authoritative while the service is up; this is what the app can
     * ask when it is not — which is exactly the state the owner has to be told about.
     */
    fun accessibilityFromPlatform(): AccessibilityObservation {
        val listed = runCatching {
            val enabled = android.provider.Settings.Secure.getInt(
                context.contentResolver,
                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                0,
            ) == 1
            if (!enabled) return@runCatching false
            val raw = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
            AccessibilityList.contains(raw, AccessibilityCommands.component(packageName, serviceClass))
        }.getOrDefault(false)
        return AccessibilityObservation(listed = listed, connected = _accessibility.value.connected)
    }
}

/**
 * The two switches under Settings › Tasks, and nothing else.
 *
 * On by default, both of them, for the same reason: a screen that goes dark while a task runs silently drops every
 * injected touch, and an app that beeps in a meeting reads as a task that failed. Off is a real choice the owner
 * can make, and it is honoured live — the session and the muter read these on every decision, never once at start.
 */
class CareSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE)

    /** "Mute the app being driven". Default true. */
    var muteEnabled: Boolean
        get() = prefs.getBoolean(MUTE_KEY, true)
        set(value) { prefs.edit().putBoolean(MUTE_KEY, value).apply() }

    /** "Keep the screen on while a task runs". Default true. */
    var keepAwakeEnabled: Boolean
        get() = prefs.getBoolean(KEEP_AWAKE_KEY, true)
        set(value) { prefs.edit().putBoolean(KEEP_AWAKE_KEY, value).apply() }

    /** 是否允许无障碍在系统设置配对弹窗出现时自动读取 6 位配对码。默认 true。 */
    var autoReadPairingCodeEnabled: Boolean
        get() = dev.pocketagent.m0c.display.PairingCodeConsentPrefs.isEnabled(appContext)
        set(value) { dev.pocketagent.m0c.display.PairingCodeConsentPrefs.setEnabled(appContext, value) }

    private val appContext = context.applicationContext

    companion object {
        /** A task that beeps in a meeting is a task that failed. */
        const val MUTE_KEY = "mute_task_app"

        /** An off screen silently drops every touch, so this defaults to on. */
        const val KEEP_AWAKE_KEY = "keep_awake"
    }
}

/** What looking at the accessibility service produced, in the owner's terms. */
sealed interface AccessibilityNotice {
    /** The service is running; nothing to say. */
    data object None : AccessibilityNotice

    /**
     * The service is off and the owner has not allowed a repair. **The default.** Nothing was written; the UI
     * asks, and the answer is the switch in Settings.
     */
    data class AskToRepair(val loss: AccessibilityLoss) : AccessibilityNotice

    /** The owner allowed it and it worked. */
    data object Repaired : AccessibilityNotice

    /** The owner allowed it and it did not work: they have to open it themselves. */
    data class RepairFailed(val loss: AccessibilityLoss) : AccessibilityNotice

    /** The owner allowed it, but this phone has no paired channel to write the setting through. */
    data object NoChannel : AccessibilityNotice
}
