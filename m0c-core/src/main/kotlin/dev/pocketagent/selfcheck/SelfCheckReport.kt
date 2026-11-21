package dev.pocketagent.selfcheck

/**
 * The self-check as one text a person can read or paste into a message.
 *
 * Shape chosen for a reader, not a parser: the counts first so the answer to "did it work" is the first line, then
 * one line per item with its duration, then the reasons for everything that did not pass. A skipped item says what
 * it was waiting for — "needs virtual display" is actionable, "skipped" alone is not.
 */
object SelfCheckReport {

    fun render(state: SelfCheckState, language: String = "zh"): String {
        val chinese = language.startsWith("zh")
        return buildString {
            appendLine(
                if (chinese) {
                    "自检：${state.passed} 项通过，${state.failed} 项失败，${state.skipped} 项跳过" +
                        "（用时 ${state.elapsedMs / 1000} 秒）"
                } else {
                    "Self-check: ${state.passed} passed, ${state.failed} failed, ${state.skipped} skipped " +
                        "(${state.elapsedMs / 1000}s)"
                },
            )
            if (state.phase == SelfCheckState.Phase.Cancelled) {
                appendLine(if (chinese) "（中途取消了，后面的没跑）" else "(cancelled; the rest did not run)")
            }
            appendLine()
            state.results.forEach { r ->
                val mark = when (r.status) {
                    CheckStatus.Passed -> "OK  "
                    CheckStatus.Failed -> "FAIL"
                    CheckStatus.Skipped -> "SKIP"
                }
                val name = if (chinese) labelZh(r.check) else r.check.key
                appendLine("$mark ${r.check.number}. $name ${r.durationMs} ms")
                r.reason?.let { appendLine("       $it") }
            }
        }.trimEnd()
    }

    /**
     * The Chinese name of each item.
     *
     * Here rather than in the enum because the enum is shared with the runner's logic and this is presentation; a
     * caller that wants English uses [SelfCheck.key] instead.
     */
    private fun labelZh(check: SelfCheck): String = when (check) {
        SelfCheck.DEVICE -> "设备信息"
        SelfCheck.PERMISSIONS -> "权限与无障碍"
        SelfCheck.VIRTUAL_DISPLAY -> "虚拟屏"
        SelfCheck.OPEN_TARGET -> "在虚拟屏上打开测试页"
        SelfCheck.READ_TREE -> "读取控件树"
        SelfCheck.TAP -> "点按"
        SelfCheck.LONG_PRESS -> "长按"
        SelfCheck.TYPE_LATIN -> "打字（英文）"
        SelfCheck.TYPE_CJK -> "打字（中文）"
        SelfCheck.SCROLL -> "滚动"
        SelfCheck.BACK -> "返回"
        SelfCheck.SCREENSHOT_TEXT -> "截图读字"
        SelfCheck.MAIN_SCREEN -> "用户主屏未受影响"
    }
}
