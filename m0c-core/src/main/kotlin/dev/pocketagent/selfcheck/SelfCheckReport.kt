package dev.pocketagent.selfcheck

/**
 * The self-check as one text a person can read or paste into a message.
 *
 * Shape chosen for a reader, not a parser: the counts first so the answer to "did it work" is the first line, then
 * one line per item with its duration, then the fact and the fix for everything that did not pass. A skipped item says
 * what it waited for, or that this build deliberately does not have it — "skipped" alone is not actionable.
 */
object SelfCheckReport {

    fun render(state: SelfCheckState, language: String = "zh"): String {
        val chinese = language.startsWith("zh")
        return buildString {
            appendLine(
                if (chinese) {
                    "自检：${state.passed} 项通过，${state.partial} 项部分可用，${state.failed} 项失败，" +
                        "${state.skipped} 项跳过（用时 ${state.elapsedMs / 1000} 秒）"
                } else {
                    "Self-check: ${state.passed} passed, ${state.partial} partial, ${state.failed} failed, " +
                        "${state.skipped} skipped (${state.elapsedMs / 1000}s)"
                },
            )
            if (state.phase == SelfCheckState.Phase.Cancelled) {
                appendLine(if (chinese) "（中途取消了，后面的没跑）" else "(cancelled; the rest did not run)")
            }
            appendLine()
            state.results.forEach { r ->
                val mark = when (r.status) {
                    CheckStatus.Passed -> "OK  "
                    CheckStatus.Partial -> "PART"
                    CheckStatus.Failed -> "FAIL"
                    CheckStatus.Skipped -> "SKIP"
                    CheckStatus.Pending, CheckStatus.Running -> "..  "
                }
                val name = if (chinese) labelZh(r.check) else r.check.key
                appendLine("$mark ${r.check.number}. $name ${r.durationMs} ms")
                if (r.detail.isNotBlank()) appendLine("       ${r.detail}")
                if (r.fix != null && (r.status == CheckStatus.Failed || r.status == CheckStatus.Partial)) {
                    appendLine("       → ${fixText(r.fix, language)}")
                }
            }
        }.trimEnd()
    }

    /** The localized fix sentence, for a screen that wants to show it next to the reason. */
    fun fixText(fix: Fix, language: String = "zh"): String = if (language.startsWith("zh")) fix.zh else fix.en

    /**
     * The Chinese name of each item.
     *
     * Here rather than in the enum because the enum is shared with the runner's logic and this is presentation; a
     * caller that wants English uses [SelfCheck.key] instead.
     */
    /** The item's name in [language]; English falls back to the item's key. */
    fun label(check: SelfCheck, language: String = "zh"): String = if (language.startsWith("zh")) labelZh(check) else check.key.replaceFirstChar { it.uppercase() }

    private fun labelZh(check: SelfCheck): String = when (check) {
        SelfCheck.DEVICE -> "设备信息"
        SelfCheck.PERMISSIONS -> "权限与无障碍"
        SelfCheck.HELPER -> "内置助手"
        SelfCheck.VIRTUAL_DISPLAY -> "虚拟屏"
        SelfCheck.APP_LAUNCH -> "打开目标页与系统设置"
        SelfCheck.SCREEN_READING -> "读屏与画面"
        SelfCheck.ACTIONS -> "动作效果"
        SelfCheck.STAYS_ALIVE -> "画面持续在动"
        SelfCheck.MODEL -> "规划模型"
        SelfCheck.MAIN_SCREEN -> "用户主屏未受影响"
        SelfCheck.BROWSER -> "内置浏览器（本构建无此项）"
        SelfCheck.SANDBOX -> "沙箱（本构建无此项）"
        SelfCheck.APP_COPIES -> "App 分身（本构建无此项）"
    }
}
