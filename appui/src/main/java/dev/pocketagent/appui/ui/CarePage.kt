package dev.pocketagent.appui.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.pocketagent.appui.R
import dev.pocketagent.m0c.care.AccessibilityConsentPrefs
import dev.pocketagent.m0c.care.CareSettings
import dev.pocketagent.m0c.care.RepairConsent
import dev.pocketagent.m0c.care.WirelessDebuggingConsentPrefs

/**
 * Settings › While a task runs: the device-care switches (W1d, PORT-KEEPALIVE-REPORT).
 *
 * The first two are on by default (a dark screen drops touches; a beeping app reads as a failure). Repair,
 * wireless debugging auto-recovery, and pairing-code auto-read are gated on explicit user consent.
 */
@Composable
fun CarePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val care = remember { CareSettings(ctx) }
    val consent = remember { AccessibilityConsentPrefs(ctx) }
    val wifiConsent = remember { WirelessDebuggingConsentPrefs(ctx) }
    var awake by remember { mutableStateOf(care.keepAwakeEnabled) }
    var mute by remember { mutableStateOf(care.muteEnabled) }
    var repair by remember { mutableStateOf(consent.consent == RepairConsent.Allowed) }
    var wifiAuto by remember { mutableStateOf(wifiConsent.allowed) }
    var autoReadCode by remember { mutableStateOf(care.autoReadPairingCodeEnabled) }
    GroupedPage(stringResource(R.string.care_title), onBack) {
        Section(footer = stringResource(R.string.care_footer)) {
            val toggleAwake = { awake = !awake; care.keepAwakeEnabled = awake }
            val toggleMute = { mute = !mute; care.muteEnabled = mute }
            SettingRow(stringResource(R.string.care_awake), chevron = false, onClick = toggleAwake,
                trailing = { SwitchDot(awake, stringResource(R.string.care_awake), toggleAwake) })
            SettingRow(stringResource(R.string.care_mute), chevron = false, last = true, onClick = toggleMute,
                trailing = { SwitchDot(mute, stringResource(R.string.care_mute), toggleMute) })
        }
        Section(footer = stringResource(R.string.care_repair_footer)) {
            val toggleRepair = {
                repair = !repair
                consent.consent = if (repair) RepairConsent.Allowed else RepairConsent.AskFirst
                consent.asked = true
            }
            val toggleWifi = {
                wifiAuto = !wifiAuto
                wifiConsent.allowed = wifiAuto
                wifiConsent.asked = true
            }
            val toggleAutoRead = {
                autoReadCode = !autoReadCode
                care.autoReadPairingCodeEnabled = autoReadCode
            }
            SettingRow(stringResource(R.string.care_repair), chevron = false, onClick = toggleRepair,
                trailing = { SwitchDot(repair, stringResource(R.string.care_repair), toggleRepair) })
            SettingRow(stringResource(R.string.care_wireless_adb), chevron = false, onClick = toggleWifi,
                trailing = { SwitchDot(wifiAuto, stringResource(R.string.care_wireless_adb), toggleWifi) })
            SettingRow(stringResource(R.string.care_auto_read_pairing), chevron = false, last = true, onClick = toggleAutoRead,
                trailing = { SwitchDot(autoReadCode, stringResource(R.string.care_auto_read_pairing), toggleAutoRead) })
        }
    }
}
