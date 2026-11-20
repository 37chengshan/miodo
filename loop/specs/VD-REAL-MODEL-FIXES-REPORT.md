# VD 真模型两处修复（vd/real-model-fixes）

基线 `t10/integrate 1d35316`。真模型（eco，PrefsPlanner + ModelDisplayPlanner，无 fixedPlanner/replay）在
5560 上跑「打开设置看看连的是哪个 Wi-Fi」暴露的两个 bug。

## 1 【P0】NO_VIEW 判得太早：预算从「次数」改成「时间」

**设备时间线（主控提供）**

| 时刻 | 事件 |
|---|---|
| 02:15:06.056 | `launch display=18 com.android.settings`（冷启动；DESTROY_CONTENT 已杀掉旧实例） |
| 02:15:08.391 | **engine-ended**（loop 放弃，报 NO_VIEW） |
| 02:15:08.803 | `SettingsHomepageActivity` 才出现 |

旧规则是 `MAX_BLIND_READS = 3`，三次 `settle()` 约 2.3 s——距离屏幕出现还差 0.4 s。读数次数本来就不该当预
算：一次读多久取决于后端，而用户等的是墙钟时间。

**修法**（`DisplayAgentLoop`）

- 每个「连续读不到」的区间记开始时刻（预算时间，`PausableClock`），与两个常量比较。
- `BLIND_BEFORE_FIRST_VIEW_MS = 12_000`：**这一轮还没读到过任何可读屏**时的额度。
  依据写进注释：模拟器 Settings 冷启动 ~2.7 s（本次实测 2.75 s），真机慢 App 5–8 s，12 s 给首启
  （dexopt、无 profile 的第一次）留余量，同时有界。
- `BLIND_AFTER_FIRST_VIEW_MS = 3_000`：已经见到过屏之后，中途空白只可能是转场或崩溃，两者一两秒内
  都有结论，等更久只是让失败更慢地报出来。
- 删掉 `MAX_BLIND_READS`（已无引用）。
- 保留一个**计数兜底** `MAX_BLIND_READS_CEILING = 120`：时间来自注入时钟，时钟不前进时不能变成死循环。
  这不是为测试让步——`DisplayAgentLoopTest` 里固定时钟的旧用例真的会无限转，说明注入时钟坏掉时循环
  必须有界。

**测试**（`BlindBudgetTest`，5 条，全部用假时钟）

| 测试 | 断言 |
|---|---|
| `aColdStartIsNotAbandonedBeforeItsFirstScreen` | 12 次空白读（每次推进 750 ms ≈ 9 s）后出首屏 → 任务完成，不 handback |
| `aScreenThatNeverAppearsIsStillHandedBack` | 永远空白 → 仍以 NO_VIEW 结束（预算是预算，不是无限等） |
| `theFirstScreenGetsLongerThanAMidRunTransition` | 12 s vs 3 s 的关系（值本身也钉住） |
| `aMidRunBlankStillHandsBackQuickly` | 见到过屏之后空白，在 **2.5–5 s** 内结束（断言墙钟时间而非读数） |
| `aBlankInTheMiddleOfAPlanUsesTheShortAllowance` | 同上，且用时钟断言「短的额度」而非长的那条 |

**变异（全部 caught）**

| 变异 | 结果 |
|---|---|
| 首屏额度和中途一样用 3 s | `caught cold-start-short` |
| 中途也用 12 s 首屏额度 | `caught midrun-also-long` |
| 永不 handback（忽略预算） | `caught never-give-up` |

## 2 【P1】计划播报用错模板：收件人属于发送任务

**现象**：真模型对 App 任务也填了 `to`（`"Wi-Fi settings screen showing the currently connected network"`），
`EngineSession` 只看 `p.to.isBlank()` 就说了「打开 设置，把这条消息发给「…」」。

**根因**：不是模型不听话，是 **schema 要求它**。`PlannerJson.parse` 里 `to` 和 `body` 都走 `required()`，
所以任何任务都必须给收件人，模型只能编。

**修法**

- 解析层：`to`/`body` 改为 `optional()`（缺省、null、空白都算「没有」）。
- 发送任务的判据写在解析层，一个地方：`sendsMessage = body.isNotEmpty() && to.isNotEmpty()`——有正文才
  是有东西要发；只有收件人没有正文，正是「查一下」被模型答成一句话的那个形状。非发送任务的 `to`/`body`
  在这里被**清空**，所以后面任何一行都不会再提到那个编出来的收件人。
- `AgentPlan.sendsMessage` 暴露同一判据；`EngineSession` 的播报分支改用它（不再散落 `isBlank()`）。
- `ModelPrompts.plannerSystem` 中英各加一句：`to`/`body` 只属于发送任务，其它任务留空、不要编。

**测试**（`PlanAnnouncementTest`，6 条）

| 测试 | 断言 |
|---|---|
| `anAppTaskFromTheModelIsNeverAnnouncedAsAMessage` | 模型给了收件人、`body=""` → `sendsMessage=false`、`to` 与 `body` 被清空、播报是 `PlanReadyApp` |
| `aSendTaskKeepsItsRecipient` | 真发送任务仍保留收件人，播报仍是 `PlanReady` |
| `aMissingRecipientFieldIsAnAppTaskNotAFailure` | 字段直接缺席是 App 任务，不是解析失败 |
| `aWhitespaceRecipientIsTheSameAsNone` | 空白等价于没有 |
| `theSchemaStillRequiresTheFieldsATaskAlwaysHas` | title/app/steps 仍必填 |
| `thePromptTellsTheModelWhereTheRecipientBelongsTo` | 提示词真的说了这件事（中英都断言） |

**变异**：把清空改回 `to = to, body = body` → `caught invented-recipient`。

## 验收

四模块 `--rerun-tasks` 全绿，直接看退出码（未用 `| tail`）：

| 模块 | 结果 |
|---|---|
| agent | PASS |
| appui | PASS |
| m0c-core | PASS |
| m0c-lib | PASS |
| `:appui:assembleDebug` | PASS |

`exit=0`（`/tmp/all2.log`）。未调用真实模型；测试全部走假时钟 / 假 planner。未改任何 UI 文案资源。
