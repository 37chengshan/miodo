package dev.pocketagent.m0c.care

import android.content.Context
import android.provider.Settings

/**
 * 无线调试自动拉起与 3 秒回读防踢回自愈（参考 Mika WirelessDebuggingAutoOn / BuiltinShellRecovery）。
 *
 * - 受用户开关（[WirelessDebuggingConsentPrefs]）严格门控，绝不静默自启；
 * - 写入 `adb_wifi_enabled = 1` 后，等待 [SETTLE_MS]（3000ms）再次回读校验；
 * - 若系统因未信任当前 Wi-Fi 在 3 秒内将开关踢回，如实返回 [SwitchResult.TurnedBack] 而不是误报成功。
 */
object WirelessDebuggingAutoOn {
    const val SETTLE_MS = 3_000L
    const val POLL_MS = 250L
    const val MAX_WRITES = 3
    const val RETRY_BACKOFF_MS = 500L

    /**
     * 纯 JVM 可测的状态机：执行门控检查 -> 写入 -> 等待 3s settle 并轮询 -> 回读判定。
     */
    fun ensureOn(
        consentAllowed: Boolean,
        hasChannel: Boolean,
        readSetting: () -> String?,
        writeSetting: () -> Boolean,
        sleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
        nowMs: () -> Long = System::currentTimeMillis,
    ): SwitchResult {
        if (!consentAllowed) return SwitchResult.NoChannel
        if (!hasChannel) return SwitchResult.NoChannel

        val initial = runCatching { readSetting() }.getOrElse {
            return SwitchResult.Failed("read: ${it.javaClass.simpleName}")
        }
        if (WirelessDebuggingSetting.isOn(initial)) {
            return SwitchResult.AlreadyOn
        }

        var lastRead: String? = initial
        for (attempt in 1..MAX_WRITES) {
            val wrote = runCatching { writeSetting() }.getOrElse {
                return SwitchResult.Failed("write: ${it.javaClass.simpleName}")
            }
            if (!wrote) {
                return SwitchResult.Failed("write_refused_attempt_$attempt")
            }

            // 等待满 SETTLE_MS 再做最终回读；期间分片检测是否被系统立刻踢回，避免盲等之外的语义误差。
            val settleDeadline = nowMs() + SETTLE_MS
            var remaining = settleDeadline - nowMs()
            while (remaining > 0L) {
                val step = minOf(POLL_MS, remaining)
                sleepMs(step)
                remaining = settleDeadline - nowMs()
            }

            lastRead = runCatching { readSetting() }.getOrNull()
            if (WirelessDebuggingSetting.isOn(lastRead)) {
                return SwitchResult.Done
            }
            if (attempt < MAX_WRITES) {
                sleepMs(RETRY_BACKOFF_MS)
            }
        }
        return SwitchResult.TurnedBack(lastRead?.trim())
    }

    /**
     * 通过进程内 `WRITE_SECURE_SETTINGS` 权限直接尝试拉起 `adb_wifi_enabled`。
     */
    fun ensureOnInProcess(
        context: Context,
        consentAllowed: Boolean,
        canWriteSecureSettings: Boolean,
    ): SwitchResult {
        val resolver = context.applicationContext.contentResolver
        return ensureOn(
            consentAllowed = consentAllowed,
            hasChannel = canWriteSecureSettings,
            readSetting = {
                Settings.Global.getInt(resolver, WirelessDebuggingSetting.KEY, 0).toString()
            },
            writeSetting = {
                Settings.Global.putInt(resolver, WirelessDebuggingSetting.KEY, 1)
            },
        )
    }
}
