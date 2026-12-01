/*
 * Ported from wangzan101/mika (Apache-2.0) — automatic accessibility reading of the system
 * wireless-debugging pairing dialog.
 *
 *   Source:   https://github.com/wangzan101/mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/shell/PairingScreen.kt
 *             app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingCodeReader.kt
 *   Licence:  Apache-2.0 — full text at third_party/mika/LICENSE, see also NOTICE.
 *
 * Security invariant: the 6-digit pairing code is NEVER written to any log, file, or state flow.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.pocketagent.m0c.display

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.pocketagent.m0c.M0cService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Extracted 6-digit pairing code and port from a single window; null when absent or ambiguous. */
data class PairingScreenReading(val code: String?, val port: Int?)

/** A validated pairing attempt ready to be submitted. */
data class PairingAttempt(val code: String, val port: Int?)

/**
 * User switch gating accessibility auto-read of the 6-digit wireless debugging pairing code.
 */
object PairingCodeConsentPrefs {
    const val KEY = "a11y_auto_read_pairing_code"

    fun isEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY, true)

    fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY, enabled).apply()
    }

    fun isEnabled(context: Context): Boolean =
        isEnabled(context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE))

    fun setEnabled(context: Context, enabled: Boolean) {
        setEnabled(context.applicationContext.getSharedPreferences("app", Context.MODE_PRIVATE), enabled)
    }
}

/**
 * Pure-JVM parser for the system wireless-debugging pairing dialog.
 *
 * Never relies on view IDs or locale strings: matches an exact 6-digit number (ignoring whitespace)
 * and `IPv4:port` or `[IPv6]:port`. Ambiguous windows with two distinct codes or ports yield null
 * so the user falls back to manual entry.
 */
object PairingScreenParser {
    private val CODE = Regex("""\d{6}""")
    private val IPV4_PORT = Regex("""(?<![\w.:])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3}):(\d{1,5})(?![\w.:])""")
    private val IPV6_PORT = Regex("""\[[0-9A-Fa-f]*:[0-9A-Fa-f:.]*(?:%[\w.]+)?]:(\d{1,5})(?![\w.:])""")

    fun read(texts: List<String>): PairingScreenReading {
        val codes = texts.mapNotNull { t ->
            t.filterNot { it.isWhitespace() }.takeIf { CODE.matches(it) }
        }.toSet()
        val ports = texts.flatMap(::ports).toSet()
        return PairingScreenReading(codes.singleOrNull(), ports.singleOrNull())
    }

    private fun ports(text: String): List<Int> {
        val v4 = IPV4_PORT.findAll(text)
            .filter { m -> (1..4).all { m.groupValues[it].toInt() <= 255 } }
            .map { it.groupValues[5] }
        val v6 = IPV6_PORT.findAll(text).map { it.groupValues[1] }
        return (v4 + v6).mapNotNull { p -> p.toIntOrNull()?.takeIf { it in 1..65535 } }.toList()
    }

    fun attempt(
        reading: PairingScreenReading,
        portFound: Boolean,
        pairingActive: Boolean,
        tried: Set<String>,
        autoReadEnabled: Boolean = true,
    ): PairingAttempt? {
        if (!autoReadEnabled || !pairingActive) return null
        val code = reading.code ?: return null
        if (code in tried) return null
        if (reading.port == null && !portFound) return null
        return PairingAttempt(code, reading.port)
    }
}

/**
 * Reads the 6-digit pairing code from the system Settings dialog on [Display.DEFAULT_DISPLAY] when:
 *  1. The user has enabled auto-read ([PairingCodeConsentPrefs]),
 *  2. [PairingWirelessDebugging] is actively in [DebugConnectionState.Pairing], and
 *  3. [M0cService] is connected.
 *
 * The pairing code is NEVER logged.
 */
object PairingCodeReader {
    private const val TAG = "M0C-PAIR-READER"
    const val SETTLE_MS = 300L
    private const val MAX_NODES = 400

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val triedCodes = java.util.Collections.synchronizedSet(HashSet<String>())

    @Volatile
    private var pairingActive: Boolean = false

    @Volatile
    private var pendingScan: Job? = null

    @Volatile
    private var lastSummary: String? = null

    fun setPairingActive(active: Boolean) {
        pairingActive = active
        if (!active) resetSession()
    }

    fun isPairingActive(): Boolean = pairingActive

    fun isAutoReadEnabled(context: Context): Boolean =
        PairingCodeConsentPrefs.isEnabled(context)

    fun setAutoReadEnabled(context: Context, enabled: Boolean) {
        PairingCodeConsentPrefs.setEnabled(context, enabled)
    }

    fun resetSession() {
        pendingScan?.cancel()
        pendingScan = null
        triedCodes.clear()
        lastSummary = null
    }

    fun resolveSettingsPackage(context: Context): String {
        val intent = Intent(Settings.ACTION_SETTINGS)
        val resolved = runCatching {
            context.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        }.getOrNull()
        return resolved?.takeIf { it.isNotBlank() } ?: "com.android.settings"
    }

    /**
     * Called from [M0cService.onAccessibilityEvent] on [Display.DEFAULT_DISPLAY] window/content changes.
     */
    fun onAccessibilityEvent(service: M0cService, event: AccessibilityEvent, displayId: Int?) {
        if (displayId != null && displayId != Display.DEFAULT_DISPLAY) return
        val link = VdPairing.current() ?: return
        if (!pairingActive && link.state.value != DebugConnectionState.Pairing) return
        if (!isAutoReadEnabled(service)) return
        val settingsPkg = resolveSettingsPackage(service)
        val eventPkg = event.packageName?.toString()
        if (eventPkg != null && eventPkg != settingsPkg) return
        scheduleScan(service, link, settingsPkg)
    }

    /** Triggers an immediate settled read when pairing begins while Settings is already visible. */
    fun triggerScanIfReady(service: M0cService?, link: PairingWirelessDebugging) {
        if (service == null) return
        if (!pairingActive && link.state.value != DebugConnectionState.Pairing) return
        if (!isAutoReadEnabled(service)) return
        scheduleScan(service, link, resolveSettingsPackage(service))
    }

    private fun scheduleScan(
        service: M0cService,
        link: PairingWirelessDebugging,
        settingsPkg: String,
    ) {
        pendingScan?.cancel()
        pendingScan = scope.launch {
            delay(SETTLE_MS)
            if (!pairingActive && link.state.value != DebugConnectionState.Pairing) return@launch
            if (!isAutoReadEnabled(service)) return@launch
            val readings = collectReadings(service, settingsPkg)
            val portKnown = link.currentPairingPort() > 0
            val summary = "windows=${readings.size} hasCode=${readings.any { it.code != null }} " +
                "port=${readings.firstNotNullOfOrNull { it.port }} mdnsPort=$portKnown"
            if (summary != lastSummary) {
                lastSummary = summary
                Log.i(TAG, "scan $summary")
            }
            val attempt = readings.firstNotNullOfOrNull { reading ->
                PairingScreenParser.attempt(
                    reading = reading,
                    portFound = portKnown,
                    pairingActive = pairingActive || link.state.value == DebugConnectionState.Pairing,
                    tried = triedCodes,
                    autoReadEnabled = true,
                )
            } ?: return@launch
            if (!triedCodes.add(attempt.code)) return@launch
            Log.i(TAG, "auto-detected pairing dialog; submitting (port=${attempt.port ?: portKnown})")
            val chars = attempt.code.toCharArray()
            link.submitCode(attempt.port ?: -1, chars)
        }
    }

    private fun collectReadings(service: M0cService, settingsPkg: String): List<PairingScreenReading> =
        runCatching {
            val windows = service.windows.orEmpty()
            windows.mapNotNull { w ->
                val root = runCatching { w.root }.getOrNull() ?: return@mapNotNull null
                if (root.packageName?.toString() != settingsPkg) return@mapNotNull null
                PairingScreenParser.read(collectTexts(root))
            }
        }.getOrDefault(emptyList())

    private fun collectTexts(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen++ < MAX_NODES) {
            val node = queue.removeFirst()
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return out
    }
}
