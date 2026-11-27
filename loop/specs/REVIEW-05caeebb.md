# 05caeebb 复审

**本轮有 1 项 P1、4 项 P2，暂不给本提交「可以上真机」的验收结论。** 范围是 `git show 05caeebb`，沿用上轮已经核对的调用链。以下行号指本提交。

## P1

### 1. 零个已验证步骤会生成“还没开始做”的断言

`agent/src/main/java/dev/pocketagent/agent/LoopOutcome.kt:22`、`:25`、`:29`，`agent/src/main/java/dev/pocketagent/agent/EngineSession.kt:414`。

这次修掉了“没做：计划项”。但只要有任务卡，新的 helper 就会返回 Summary。卡上零个 Done 时，`StopSummary.lines` 的零项兜底会写“还没开始做就被停下了”（上轮核对的 `m0c-core/src/main/kotlin/dev/pocketagent/engine/StopSummary.kt:119`）。卡片只能证明完成了几步，没法区分“动作还没提交”和“动作已提交，效果无法确认”。

复现条件是第一条动作已经提交，确认结果为 UNKNOWN，最终 handback 时仍无 Done。上轮检查的 loop 在追加完成步骤前处理 UNKNOWN（`DisplayAgentLoop.kt` 旧 :1532）。新摘要会在“结果无法确认”之后又说“还没开始做”，用户可能据此重复操作。最小修复是零条可证实进展时省略摘要，让 handback 原因说明状态。补测零 Done 加 UNKNOWN 的通知，不要只测两条 Done 的计数。

## P2

### 2. 宽限只存在当前 loop，共享 meter 会让下一段立即耗尽

`agent/src/main/java/dev/pocketagent/agent/display/DisplayAgentLoop.kt:707`、`:711`、`:1265`、`:1443`。

单段内的累计和 `TurnContext.isLast` 一致。例如基线一轮，第一次问题占一轮，收到回答后有效上限为六，第二到第五次可以行动，第六次按末轮限制。发放只发生一次。共享 `BudgetMeter` 的 limit 没有同步增加。按上轮核对的 `BudgetMeter.kt:41`、`:59`、`:100`，首问耗尽原上限后 `turnsLeft() == 0`，`budgetForNextSegment()` 对续段给零轮。

可见失败是最后一轮问到用户选择，宽限第一轮根据回答请求跨 App，走需要重建 loop 的段交接。上轮已核对该入口从 `runMeter.budgetForNextSegment()` 取 remainingBudget（`EngineSession.kt` 旧 :2832）。此时按获批的有效上限还应剩四轮，接手 loop 却在 `:789` 直接 TURNS，用户回答后任务还是中止。只在同一个 loop 内完成的换页或换 App 避开了这个问题。当前的宽限测试未传共享 meter，也没有段交接。

最小修复是在任务级 meter 记一次性宽限，当前段和下一段从同一个有效上限计算；继续记录每次真实规划，保留共享计时。测试用同一 meter 验证 `Ask → Said → 跨段` 后能用四轮，并且全任务不能第二次发放宽限。

### 3. 空格分组会把时间的分钟和后面的金额拼成一笔钱

`m0c-core/src/main/kotlin/dev/pocketagent/engine/Grounding.kt:58`、`:69`、`:118`。

从 diff 提取新表达式后，以合成文本“交易 08:15 123元”核对匹配。正则读到 `08` 与 `15 123元`，后一个 token 进入数值比较时是 `15123元`。回答“金额15123元”因此会把该屏幕引用为 Verified，回答正确的“金额123元”却找不到独立金额。旧表达式不跨这个空格。另一个边界是“编号2026 123元”也会合成 `2026123元`，目前首组不限 1 到 3 位。

最小修复是数量匹配避开日期或时间的 span，要求分组整数的首组和后续分隔符合法。保留原始分隔符，优先接受明确的分组空格（NBSP/NNBSP）。如果继续支持普通 ASCII 空格，要有明确规则处理同一行的独立字段。保留 `1 234元` 原修复，并把时间和金额共存作为反例。

### 4. 成功等待绕开 Refresh 计数后，仍会积累 STRANDED 的重复读取

`agent/src/main/java/dev/pocketagent/agent/display/DisplayAgentStep.kt:1251`，`agent/src/main/java/dev/pocketagent/agent/display/DisplayAgentLoop.kt:1293`。同一循环的 STRANDED 前置判断在改动前的 `:1222`。

在稳定的原生树上，尚未 dispatch，模型连续用 `wait_until` 确认两个已显示的标签。两次都立即 Found，现返回 Wait。它清除动作 stall，也由于不是 Refresh 或 WaitTimedOut 而提交 identical/previous。默认上限下第三次读屏的重复计数为 2，规划前即 STRANDED，模型没有机会给出 Done。原来的两次 Found 返回 Refresh，不会更新这个计数。新增步级测试只断言 Found 被转换为 Wait。

最小修复是让已成功的条件等待不提交动作未改变页面的计数，或在 loop 显式处理成功等待并清掉对应连续计数。补一个 `Found → Found → Done` 的 loop 测试。两次 WaitTimedOut 后仍能到下一次规划也值得固定，同一测试可检查 nudge。

### 5. JSON 收尾校验仍把 NUL 和 EOF 当作同一个值

`agent/src/main/java/dev/pocketagent/agent/history/ChatHistory.kt:88`。

普通尾部文本现在会被拒绝。这里的成功条件是 `nextClean() == 0.toChar()`。实际的 NUL 可与 Java API 用作 EOF 的字符值重合。主文件为 `{"version":1,"chats":[]}\u0000garbage`（反斜杠序列在文件中应替换成实际 NUL）时，存在空列表被当成删除、旧备份不恢复的同类风险。当前 diff 仅测试了 `trailing` 与空白。本轮未运行 Android 宿主验证这一输入，可直接加到 JVM 与设备恢复测试。

最小修复是明确拒绝原始 NUL，并用能校验整个文档的解析入口或明确的物理 EOF 判断。

## 上轮条目回看

- P1-1 的计划项误报已移除。新的零 Done 兜底见本轮第 1 项，卡片仍可诚实报告有证据的计数。
- P1-2 的初次普通末轮追问恢复 live wait，`Handled` 也能进宽限。当前段内的问、答、动作预算吻合。跨段见本轮第 2 项。语音一直没有普通追问入口，按派单保留为 vivo D2，未重复计为本轮回归。
- P2-3 的 `1.2` 对 `1.20` 和 `1 234` 右段问题已处理。空格跨字段误合并是新问题。派单明确保留的 `.5%` 和分行单位未重复列为缺陷。
- P2-4 的普通垃圾后缀和允许格式化空对象的原用例通过静态路径核对，NUL 是新增边界。
- P2-5 的超时分支已跳过 identical 更新，成功分支不再使用 stale refresh 上限。成功分支现有另一种较早结束的路径，见本轮第 4 项。

本轮读单提交 diff，对该表达式做了合成输入匹配。共享 meter、通知及 NUL 路径为代码审查推导。五模块与变异结果来自派单，本轮未重跑 Gradle、未操作设备。
