/*
 * F6a: the setup page's two halves, as the app runs them — the facts it shows, and the check it runs.
 *
 * Everything decidable is in `SetupCheck.kt` (plain JVM, tested there). This file is the Android wiring, kept thin
 * for the same reason `SelfCheckSession` is: what remains is a StateFlow for Compose, one run at a time, and the
 * handful of readings the phone layer owns.
 *
 * Two rules it keeps, both from the repository's existing doctrine:
 *  - **Nothing is written without the owner's stored switch** (`AccessibilityConsentPrefs`,
 *    `WirelessDebuggingConsentPrefs`); the repair methods refuse rather than act when the switch is off.
 *  - **A reading that cannot be taken is not a reading of "fine".** `wirelessDebuggingOn` is null when this ROM has
 *    no such key or the read was refused, and that becomes its own problem instead of a silent green tick.
 */
package dev.pocketagent.m0c.selfcheck

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.provider.Settings
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.care.AccessibilityCommands
import dev.pocketagent.m0c.care.AccessibilityConsentPrefs
import dev.pocketagent.m0c.care.AccessibilityList
import dev.pocketagent.m0c.care.AccessibilityObservation
import dev.pocketagent.m0c.care.AccessibilityRepair
import dev.pocketagent.m0c.care.RepairConsent
import dev.pocketagent.m0c.care.RepairResult
import dev.pocketagent.m0c.care.ShellOutput
import dev.pocketagent.m0c.care.ShellRunner
import dev.pocketagent.m0c.care.SwitchResult
import dev.pocketagent.m0c.care.WirelessDebuggingConsentPrefs
import dev.pocketagent.m0c.care.WirelessDebuggingRepair
import dev.pocketagent.m0c.care.WirelessDebuggingSetting
import dev.pocketagent.m0c.display.DebugConnectionState
import dev.pocketagent.m0c.display.ShellTransport
import dev.pocketagent.m0c.display.VdPairing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads [SetupFacts] from the phone.
 *
 * A function rather than a class with state: the page calls it when it opens and when the app resumes, which is
 * exactly when the owner may have changed something in system settings. Nothing polls.
 */
object SetupFactsReader {

    /**
     * [modelKey] is the caller's: whether a key is stored lives behind the app's secret store, which is above this
     * module. Passing it in keeps this reader free of a dependency it would otherwise have to grow.
     */
    fun read(context: Context, modelKey: Boolean): SetupFacts {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.let { m -> m.getNetworkCapabilities(m.activeNetwork) }
        val network = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        // `getString` answers null for a key this ROM never wrote; that is "no such switch here", not "off".
        val wireless = runCatching { Settings.Global.getString(app.contentResolver, WirelessDebuggingSetting.KEY) }.getOrNull()
        val service = M0cService.instance
        val listed = runCatching {
            if (Settings.Secure.getInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return@runCatching false
            AccessibilityList.contains(
                Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                AccessibilityCommands.component(app.packageName, SERVICE_CLASS),
            )
        }.getOrDefault(false)
        return SetupFacts(
            network = network,
            wifi = wifi,
            wirelessDebuggingOn = wireless?.trim()?.let { it == "1" },
            wirelessDebuggingWritable = service?.shell() != null,
            pairing = when (VdPairing.current()?.state?.value) {
                is DebugConnectionState.Ready -> SetupFacts.Pairing.Connected
                DebugConnectionState.AuthorizationRevoked -> SetupFacts.Pairing.Revoked
                null, DebugConnectionState.Unpaired -> SetupFacts.Pairing.NotPaired
                else -> SetupFacts.Pairing.Paired
            },
            accessibilityListed = listed,
            // The live service object is the only honest "bound" answer; a listed service that never bound is the ROM
            // pausing it, which is exactly the state SET01 has to name.
            accessibilityBound = service != null,
            notificationsAllowed = app.getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() != false,
            notificationsAskable = true,
            batteryUnrestricted = runCatching {
                app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName)
            }.getOrNull() != false,
            modelKey = modelKey,
            deviceSecure = app.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure == true,
            consentAccessibility = AccessibilityConsentPrefs(app).consent == RepairConsent.Allowed,
            consentWirelessDebugging = WirelessDebuggingConsentPrefs(app).allowed,
        )
    }

    const val SERVICE_CLASS = "dev.pocketagent.m0c.M0cService"
}

/**
 * Runs the readiness check on its own thread and publishes progress, exactly once at a time.
 *
 * [start] returns at once and the caller watches [state]: the check blocks inside (a shell round trip, a display
 * creation), and a Compose page must not.
 */
class SetupSession(
    private val context: Context,
    /** A seam: the real probe needs the service; a test hands in a fake. */
    private val newProbe: () -> SetupProbe? = { M0cService.instance?.let { DeviceSetupProbe(it) } },
) {
    private val _state = MutableStateFlow(SetupCheckState())
    val state: StateFlow<SetupCheckState> = _state.asStateFlow()

    /** The sentence for "this build cannot run the check", or null when it can. */
    private val _unavailable = MutableStateFlow<String?>(null)
    val unavailable: StateFlow<String?> = _unavailable.asStateFlow()

    private val running = AtomicBoolean(false)

    /** Starts one run. False when one is already going (two would fight over the one display). */
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        val probe = newProbe()
        if (probe == null) {
            running.set(false)
            _unavailable.value = "the phone-control service is not running"
            return false
        }
        _unavailable.value = null
        _state.value = SetupCheckState(phase = SetupCheckState.Phase.Running)
        val runner = SetupCheckRunner(probe = probe, onProgress = { _state.value = it })
        Thread({
            try {
                _state.value = runner.run()
            } catch (t: Throwable) {
                // The runner itself never throws (every step is bounded); this is the last resort, and the page must
                // still stop spinning.
                _state.value = _state.value.copy(phase = SetupCheckState.Phase.Done)
                _unavailable.value = t.javaClass.simpleName
            } finally {
                runCatching { probe.close() }
                running.set(false)
            }
        }, "setup-check").apply { isDaemon = true }.start()
        return true
    }

    val busy: Boolean get() = running.get()
}

/**
 * The two repairs, over the app's real channels.
 *
 * Every method refuses (returns a value, never silently succeeds) when the owner's switch is off or there is no
 * shell; the caller has already decided *whether* to offer them ([allowedRepair]).
 */
class SetupRepairer(private val context: Context) {

    private fun shellRunner(): ShellRunner? = M0cService.instance?.shell()?.let { transport ->
        object : ShellRunner {
            override fun exec(command: String): String = transport.exec(command, SHELL_MS)
            override fun run(command: String): ShellOutput {
                val result: dev.pocketagent.m0c.display.ShellResult = transport.execResult(command, SHELL_MS)
                return ShellOutput(result.text, result.exitCode.takeIf { it >= 0 })
            }
        }
    }

    /** Turns wireless debugging back on, then proves it stayed on. */
    fun turnOnWirelessDebugging(): SwitchResult {
        if (!WirelessDebuggingConsentPrefs(context).allowed) return SwitchResult.NoChannel
        return WirelessDebuggingRepair(::shellRunner).turnOn()
    }

    /**
     * Removes and re-adds our accessibility component, which is the only thing that rebinds a service the ROM
     * paused. Same sequence as `DeviceCare.noticeAndMaybeRepair`, without the notice: the caller already showed it.
     */
    fun restartAccessibility(): RepairResult {
        if (AccessibilityConsentPrefs(context).consent != RepairConsent.Allowed) return RepairResult.NoChannel
        val runner = shellRunner() ?: return RepairResult.NoChannel
        val component = AccessibilityCommands.component(context.packageName, SetupFactsReader.SERVICE_CLASS)
        // Listed and unbound is the state this repair exists for; "removed" is the other, and both are handled by the
        // same sequence (the class reads the real list itself before deciding which half to run).
        val observation = AccessibilityObservation(listed = true, connected = false)
        return AccessibilityRepair(runner = { runner }, component = component).run(gapMs = 1_000L, observation = observation)
    }

    private companion object {
        const val SHELL_MS = 15_000
    }
}
