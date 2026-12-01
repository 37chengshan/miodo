/*
 * F6a: the two things Mika's helper does for the owner after a pairing, ported onto this repository's shell seam.
 *
 *   Source: https://github.com/wangzan101/Mika
 *   Commit: 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:  app/src/main/java/com/wangzan101/mika/cap/phone/setup/DeveloperSettings.kt
 *             (ADB_WIFI_ENABLED, turnOnWirelessDebugging)
 *           app/src/main/java/com/wangzan101/mika/cap/phone/setup/BuiltinShellRecovery.kt
 *             (restoreAfterBoot: write, then re-read; a switch the system puts back means this ROM/network
 *              cannot be turned on for us)
 *   Licence: Apache-2.0 — full text at third_party/mika/LICENSE, see also NOTICE.
 *
 * Rewritten onto [ShellRunner]; the *accessibility* half of the same Mika flow is already ported next door
 * (`Accessibility.kt`: AccessibilityRepair and its consent gate) and is reused, not duplicated.
 *
 * Two deliberate differences, both this repository's existing rules:
 *
 *  - **Consent is a stored switch, off by default, never silent.** Mika defaults both on; vivo's phone manager
 *    treats an app that turns its own switches back on as suspicious (INV-MIKA-CORE #6), so the write happens only
 *    after the owner turned it on in Settings, and the page still says what was done.
 *  - **The read-back decides.** `settings put` returning 0 does not mean the switch stayed on: on a Wi-Fi the
 *    system has not been told to trust, Android flips it straight back. The caller gets [SwitchResult.TurnedBack]
 *    instead of a success it would have to apologise for later.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.pocketagent.m0c.care

import android.content.Context
import android.content.SharedPreferences

/** `Settings.Global.adb_wifi_enabled`: the switch Android's own Wireless debugging row writes. */
object WirelessDebuggingSetting {
    /** Not a public constant upstream either; the platform reads and writes it by name. */
    const val KEY = "adb_wifi_enabled"

    const val READ = "settings get global $KEY"

    /** Writing a global setting from the shell is what `adb shell settings put` does; no app permission needed. */
    val TURN_ON: List<String> = listOf("settings put global $KEY 1")

    /** `settings get` answers `null` for a key never written; that is "off", not "unknown". */
    fun isOn(raw: String?): Boolean = raw?.trim() == "1"
}

/** What one attempt at a system switch did. */
sealed interface SwitchResult {
    /** Written, read back, and it stayed. */
    data object Done : SwitchResult

    /** Already on: nothing was written. */
    data object AlreadyOn : SwitchResult

    /** No shell to run the command through. Not a failure of the phone. */
    data object NoChannel : SwitchResult

    /**
     * Written, but the read-back is not 1.
     *
     * The system drops wireless debugging on a Wi-Fi it has not been told to allow; the owner clears this by
     * opening the switch once by hand and ticking "always allow on this network" (Mika's setup guide, "第一次到一个
     * 新的 Wi-Fi"). [readBack] is whatever the setting said afterwards, for the log and the page.
     */
    data class TurnedBack(val readBack: String?) : SwitchResult

    /** A command failed or the reply carried no status. [detail] names the command. */
    data class Failed(val detail: String) : SwitchResult
}

/**
 * Turns the wireless-debugging switch back on through the paired shell, then proves it stayed on.
 *
 * Reconnection itself is not attempted here: arming is `PairingWirelessDebugging.reconnect`'s job, and doing it from
 * this class would mean two state machines deciding when to connect.
 */
class WirelessDebuggingRepair(
    private val runner: () -> ShellRunner?,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {

    fun turnOn(settleMs: Long = 0L): SwitchResult {
        val shell = runner() ?: return SwitchResult.NoChannel
        val before = runCatching { shell.exec(WirelessDebuggingSetting.READ) }.getOrElse {
            return SwitchResult.Failed("read: ${it.javaClass.simpleName}")
        }
        if (WirelessDebuggingSetting.isOn(before)) return SwitchResult.AlreadyOn
        for (command in WirelessDebuggingSetting.TURN_ON) {
            val result = shell.run(command)
            val status = result.exitCode
            // The status the protocol carried, not "did it print an error": a reply cut short has neither.
            if (status == null) return SwitchResult.Failed("$command: no status")
            if (status != 0) return SwitchResult.Failed("$command: ${result.text.trim().take(120)}")
        }
        if (settleMs > 0L) sleep(settleMs)
        val after = runCatching { shell.exec(WirelessDebuggingSetting.READ) }.getOrNull()
        return if (WirelessDebuggingSetting.isOn(after)) SwitchResult.Done else SwitchResult.TurnedBack(after?.trim())
    }
}

/**
 * "Turn wireless debugging back on for me when the system drops it" — off until the owner says otherwise.
 *
 * Same doctrine and the same prefs file as [AccessibilityConsentPrefs]: one switch per thing we may write, read live
 * (never cached) so turning it off applies to the very next detection.
 */
class WirelessDebuggingConsentPrefs(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE),
    )

    var allowed: Boolean
        get() = prefs.getBoolean(KEY, false)
        set(value) { prefs.edit().putBoolean(KEY, value).apply() }

    /** Whether the owner has been asked at all, so the page can ask once instead of on every launch. */
    var asked: Boolean
        get() = prefs.getBoolean(ASKED_KEY, false)
        set(value) { prefs.edit().putBoolean(ASKED_KEY, value).apply() }

    companion object {
        const val KEY = "adb_wifi_auto_on"
        const val ASKED_KEY = "adb_wifi_auto_on_asked"
    }
}
