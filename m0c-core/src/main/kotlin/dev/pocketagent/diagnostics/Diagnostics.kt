/*
 * Shape borrowed from Mika's `about/DiagnosticsCollector.kt` (Apache-2.0): collect a fixed set of facts, render one
 * text, let the owner share it by hand. Not ported: its Android-specific probes, which this app already has as
 * separate layers (accessibility service, pairing link, virtual-display lease).
 */
package dev.pocketagent.diagnostics

import dev.pocketagent.engine.RunRecord

/**
 * The report a person sends when something is wrong and they cannot explain it.
 *
 * Built from facts handed in rather than gathered here: every probe this app has needs a service, a shell or a
 * permission, and a collector that reached for them could not be tested — which matters most here, because the
 * report is the artefact that must not leak.
 *
 * **Nothing is uploaded.** The output is a string; copying it somewhere is the owner's act.
 */
object Diagnostics {

    /** Everything the report needs, as values rather than probes. */
    data class Facts(
        val appVersion: String = "",
        val deviceModel: String = "",
        val androidVersion: String = "",
        /** The OEM build string, because "it works on Android 14" is not true of every Android 14. */
        val rom: String = "",
        val abi: String = "",
        val screen: String = "",
        val accessibilityOn: Boolean = false,
        val accessibilityBound: Boolean = false,
        val notificationsAllowed: Boolean = false,
        /** Pairing state's own words, e.g. `Ready` / `Disconnected(DEBUGGING_DISABLED)`. */
        val pairingState: String = "",
        val hasPairingKey: Boolean = false,
        /** Whether a virtual display can be created, and what the last attempt said. */
        val virtualDisplayOk: Boolean = false,
        val virtualDisplayDetail: String = "",
        /** Recent runs, newest first. Summaries only — never their timelines. */
        val recentRuns: List<RunSummary> = emptyList(),
        /** The last few failures, already reduced to one line each by the caller. */
        val recentErrors: List<String> = emptyList(),
    )

    /** One finished run, reduced. Deliberately not the whole timeline: a report is not a data export. */
    data class RunSummary(
        val id: String,
        val steps: Int,
        /** `done` / `failed` / `stopped` — the run's outcome word. */
        val outcome: String,
        val durationMs: Long,
        /** Token total when every call reported usage, or null when it did not. */
        val tokens: Int?,
        val failovers: Int = 0,
    )

    /** Builds a summary from a stored record. */
    fun summarise(id: String, record: RunRecord, outcome: String, durationMs: Long): RunSummary {
        val usage = record.usage()
        return RunSummary(
            id = id,
            steps = record.timeline().size,
            outcome = outcome,
            durationMs = durationMs,
            // A partial total is reported as unknown rather than as a smaller number: a summary that understates the
            // bill with no sign is worse than one that admits it does not know.
            tokens = if (usage.known && usage.calls > 0) usage.total else null,
            failovers = record.timeline().count { it.action == "failover" },
        )
    }

    /**
     * The whole report as one text.
     *
     * Redaction runs on the finished string, once — a mask call beside every field is a mask call someone will
     * forget to add.
     */
    fun report(facts: Facts, language: String = "zh"): String {
        val chinese = language.startsWith("zh")
        val raw = buildString {
            appendLine(if (chinese) "pocket-agent 诊断" else "pocket-agent diagnostics")
            appendLine("=".repeat(24))
            line(if (chinese) "App" else "App", "${facts.appVersion}")
            line(if (chinese) "设备" else "Device", listOf(facts.deviceModel, facts.rom, facts.androidVersion, facts.abi, facts.screen)
                .filter { it.isNotBlank() }.joinToString(" · "))
            appendLine()
            appendLine(if (chinese) "权限" else "Permissions")
            line(if (chinese) "无障碍" else "Accessibility",
                if (facts.accessibilityBound && facts.accessibilityOn) {
                    if (chinese) "已开启并已绑定" else "on and bound"
                } else if (facts.accessibilityOn) {
                    if (chinese) "已开启，未绑定" else "on, not bound"
                } else {
                    if (chinese) "未开启" else "off"
                })
            line(if (chinese) "通知" else "Notifications", yesNo(facts.notificationsAllowed, chinese))
            appendLine()
            appendLine(if (chinese) "虚拟屏" else "Virtual display")
            line(if (chinese) "配对" else "Pairing", "${facts.pairingState}${if (facts.hasPairingKey) "" else if (chinese) "（没有钥匙）" else " (no key)"}")
            line(if (chinese) "能否建屏" else "Can create", "${yesNo(facts.virtualDisplayOk, chinese)}${facts.virtualDisplayDetail.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}")
            if (facts.recentRuns.isNotEmpty()) {
                appendLine()
                appendLine(if (chinese) "最近 ${facts.recentRuns.size} 次运行" else "Last ${facts.recentRuns.size} runs")
                facts.recentRuns.forEach { r ->
                    val tokens = r.tokens?.let { " · ${it} tokens" } ?: if (chinese) " · 用量未知" else " · usage unknown"
                    val failovers = if (r.failovers > 0) " · ${r.failovers} failover" else ""
                    appendLine("  ${r.id}: ${r.outcome} · ${r.steps} steps · ${r.durationMs / 1000}s$tokens$failovers")
                }
            }
            if (facts.recentErrors.isNotEmpty()) {
                appendLine()
                appendLine(if (chinese) "最近的错误" else "Recent errors")
                facts.recentErrors.forEach { appendLine("  ${it.take(200)}") }
            }
            appendLine()
            appendLine(if (chinese) "（这个文件里没有密钥、手机号、邮箱、验证码或聊天内容；分享与否由你决定。）"
                else "(No keys, phone numbers, emails, verification codes or chat text are in this file. Sharing it is your choice.)")
        }
        return Redactor.text(raw)
    }

    private fun StringBuilder.line(label: String, value: String) {
        if (value.isNotBlank()) appendLine("$label: $value")
    }

    private fun yesNo(value: Boolean, chinese: Boolean): String = when {
        value && chinese -> "可以"
        value -> "yes"
        chinese -> "不可以"
        else -> "no"
    }

    /**
     * A chat body, as a diagnostic can include it: never.
     *
     * Exists as a named function rather than a comment so the decision has one place to change, and so a test can
     * point at it when someone later wonders whether the report carries message text.
     */
    fun chatBody(text: String?): String? = null
}
