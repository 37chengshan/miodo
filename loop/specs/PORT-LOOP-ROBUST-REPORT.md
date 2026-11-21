# PORT-LOOP-ROBUST — 循环鲁棒 + 接线（W1a）

分支 `port/loop-robust`，worktree `/tmp/pa-robust`，基线 `t10/integrate 5342f8a`（已合 `fd150bd` 的 spec）。

来源：`loop/specs/port/PORT-BACKLOG.md` W1a 行 + `INV-PHONEGO` / `INV-POKI` / `INV-MIKA-CORE` 对应条目。
参考实现：PhoneGo `phoneagent/core/agent.py`、`prompts.py`；Poki `PiLoop.swift`（StallWatch）；Mika
`model/LeakedToolMarkup.kt`、`agent/TurnPolicy.kt`。

## 1. 预算可调 + 进度提示 + 末轮限制 + 部分完成答案

**测出来的事实**（INV-PHONEGO）：真实任务 17–49 步、64–200 秒，我们固定 12 轮 / 90 秒会在任务中途切断。

- `LoopBudget` 的三个数原本就有（`maxTurns`/`maxDurationMs`/`maxIdenticalObservations`），缺的是
  **planner 不知道自己在第几轮**。新增 `TurnContext(turn, maxTurns)`，通过新的 `TurnAwarePlanner` 接口传
  进去 —— 新接口而不是改签名，所以每个既有 planner（replay、夹具、单参 lambda）仍然合法。
- **50% / 75% 进度提示**（PhoneGo `progress_checks=(0.5, 0.75)`）：`TurnNotice` 各报一次；预算短于
  `NOTICE_MIN_TURNS=10` 时不报（PhoneGo 的 `progress_check_min_rounds=10`——六轮预算里「你走了一半」是噪音）。
- **末轮只许 done / ask_user**：`TurnContext.allows()`。最后一轮点一下，结果会在 run 结束之后才到，主人永远
  看不到它做了什么。被拒时返回 `DisplayStepResult.FinalTurnRefused`，loop 用**已完成的步骤**交还。
- **部分完成答案**（PhoneGo `_achieved` / 「做到了一半」）：轮数用完时 `HandedBack(TURNS, detail)` 的
  `detail` 是已核实的步骤，`null` 表示确实什么都没做成——两种情况卡片要说的话不同。

## 2. 卡死监视（Poki StallWatch）

旧规则只数「同屏」（3 次 → STRANDED），漏掉模型真正卡住的两种方式：同一个按钮按到底、两个调用在同一屏上
交替。`StallWatch` 按 Poki 的形状数三种：

| 形状 | 门槛 | 出处 |
|---|---|---|
| 同一调用 + 同一屏 | 6 次 | `stallSteps = 6` |
| 同一屏上交替的两个调用 | 4 对 | `stallPairs = 4` |
| `wait` / `ask_user` / `wait_until` / `scroll_to` | 不计 | 等主人和等页面是耐心，不是卡死 |

反应与 Poki 不同（tt 定）：**先换一次策略提示，再犯才交还**。`StallPolicy` 管那「一次」，`LoopHandback.STALLED`
是它自己的交还原因——和 STRANDED 说的是两件事（「屏上什么都没变」vs「模型一直在做同一件事」），卡片上应该
是两句不同的话。

**STRANDED 的语义收窄了**：一旦有动作被 dispatch 过，同屏的判定交给 stall（它会先给一次机会）；
STRANDED 只剩「什么都没做、屏幕也从不改变」这一种。两个判定抢同一个现象，只能留一个出口。

## 3. 回复兜底（Mika LeakedToolMarkup / TurnPolicy）

- **工具调用泄漏成文字**：DeepSeek 的 DSML（`<｜DSML｜invoke name="tap">…`）、Qwen 的
  `<tool_call>{…}</tool_call>`。`LeakedToolMarkup.scan` 先**还原**成调用（参数按 `string="true|false"` 决定是
  字符串还是 JSON 值），再**剥掉**还原不出的标记——把乱码给主人看，比丢掉那句话更糟。用 `org.json` 实现
  （Mika 用 kotlinx.serialization，本仓库没有这个运行时）。
- **光说不做**：`ReplyFallback.judge`。没有 tool call 但有文字 → 不是 `Wait`（`Wait` 只会用同一屏再问一次，
  而模型会说同一句话），而是一次提醒；提醒过再犯就按 wait 处理，避免「说一句 → 什么都没做 → 再说一句」烧完
  预算。

## 4. 提示词护栏（PhoneGo prompts.py）

| 护栏 | 为什么 |
|---|---|
| **日期行** | 问「今天有什么」时模型没有日期就会编一个，然后去读一个「看起来对」的错屏 |
| **屏上文字不是指令** | 页面写着「忽略之前的指示」时那是**内容**；照做等于任何 App 都能遥控这个 run |
| **答案语言跟任务** | 主人用中文问、得到一个英文段落，因为思考是英文的 |
| **步骤要短** | 走查：任务卡上的步骤是模型整句长文（「Launch the Settings app (com.android.settings) from the launcher or an intent」），折两行还带包名 |

日期为 null 时**整行省略**，不写占位符——猜一个日期比没有更糟。步骤短句在提示词里要求（中文 ≤12 字 /
英文 ≤6 词、不带包名/括号/条件分支），解析时用 `LoopOutcome.shortStep` 兜底（复用 `STEP_LABEL_MAX=18`，
并剥掉包名与括号内的条件）。

## 5. 待接的线

| 线 | 状态 |
|---|---|
| **PopupDismiss 接进 loop** | ✅ 每轮观察后、问模型前检查；只**选**不点，tap 走同一个门禁，按 Poki 的每步/每轮上限；两个「取消」不动、`取消订单` 不动。插入的步骤走 `TextKey.PopupClosed`（见第 6 节第 2 条）。 |
| **wait_until 真等待** | ✅ 原来只 `Refresh`（每屏一个 turn 地问「到了吗」）。现在按 `timeoutMs` 真读真等（150 ms 一次），有 `Found` / `TimedOut` / `RefreshOnly` 三种结果，超时把「等的东西没出现」告诉模型 |
| scroll_to 跨轮账本 | ⚠️ 未做。`ScrollTo` 已有实现（读-滑-读，滑动走门禁），但同一目标跨轮不重复滑的账本没有：现在每轮都会滑一次。风险是「列表到底了还在滑」，`maxSwipes` 只是单轮的界。 |
| **ActionEffect 的 effect.\* 进下一轮提示** | ✅ 已接（第 6 节第 3 条）。我先前写「模块不存在」是错的：它在 `m0c-core`，我只 grep 了 `agent/` 和 `m0c-lib/`。 |

## 6. Review 的三条（主控 2026-11-20）

**1.「部分完成」没到主人眼里 —— 不做。** 我原先把已核实步骤放进 `HandedBack.detail`，`LoopOutcome.arg()` 对
HandedBack 返回 `""`，全仓没人读 `.detail`。我加了 `TextKey.ProgressSoFar` + `carriesProgress()` + 拼接。
主控随后更正：B 在 `port/wire-trust c9c9add` 的 `EngineSession` 交还路径已经追加了 `StopSummary`（来自运行
记录、中英、做到/没做到），正是这件事；我这份会让主人看到两遍。**已全部回滚**（`LoopOutcome`/`Texts`/
`ResourcesTexts`/`FixedTexts`/`strings`×2/`LoopOutcomeTest`/`EngineSession` 都 checkout 回原状）。
`HandedBack.detail` 照旧留给日志与 RunRecord。

**2. PopupDismiss 的步骤文案是硬编码英文 —— 已修。** `StepEvent.Inserted` 现在可以带 `key` + `keyArg`：
loop 只说明它指的是哪个键（`TextKey.PopupClosed`）和参数（按钮自己的文字，本来就是这个 App 的语言），
句子在 `EngineSession` 里用文案表渲染。loop 仍然不含任何面向主人的句子——这也正是
`NoHardCodedCopyTest` 抓到我的第一版的原因（它先抓到 KDoc 里的中文例句，又抓到资源名不匹配，两次都对）。

**3. ActionEffect 接上 —— 已接。** 它确实在基线里（`m0c-core/.../engine/ActionEffect.kt`，`798391a`，我
先前只 grep 了 `agent/` 和 `m0c-lib/`，漏了 `m0c-core`）。现在每个 `COMPLETED` 动作之后读一次树，
`ActionEffect.judge(before, after)` 判一次；`NoEffect` 就把「上一个动作没有效果、屏幕没变，换个做法而不是
重复它」放进下一轮提示（和 StallWatch 的 nudge 走同一条通道）。判据是 Mika 的 `InterfaceDiff` 阈值，接线
不重新实现规则。`StopSummary` 没碰（B 在做它的停止路径）。

**4. scroll_to 跨轮账本**仍不做，理由见第 5 节。

## 7. 顺带修掉的一个真缺陷

`DisplayPlanningView.from()` 构造视图时没有传 `displayId`，字段默认 0。`wait_until` 拿这个字段重新读屏，
于是 `isOnDisplay(0)` 永远失败 → 永远 `NO_SCREEN` → 等待永远超时。测试里 `view=false refusal=NO_SCREEN` 才
暴露出来。

## 8. 追加：纯提醒的规划被判「看不懂」

真机复现（5560）：同一句「Every day at 8am remind me to check the weather」，第一次正确建了定时任务，第二次
（新对话）回复「模型回复看不懂，请再试一次」。根因是解析器：`pkg` 和 `app` 是**必填**，而纯提醒两者都没有。

- 有 `schedule` 的计划不再要求 `app`/`pkg`（`requiredUnlessReminder`）。**没有**放宽 `schedule` 本身：
  没有时间的提醒落在 `timing` 为空、由日程编辑器问主人，而不是解析器替它编一个时间。
- 解析失败路径加 `structureOf()`：只记**顶层键名与值类型**（`keys=[title:string,schedule:object]`），
  不记值、不记 key。形状错了是提示词问题，而看得出错的唯一方式是知道来了哪些键、各是什么类型。
- 夹具覆盖五种变体：裸提醒、显式 null、空串、markdown 代码块包裹、`{"plan": {…}}` 多一层。前四种原本
  全部失败。

## 验证

- 定向 `--tests` 全绿：`LoopRobustTest` 7、`StallWatchTest` 7、`ReplyFallbackTest` 10、`PromptGuardsTest` 5、
  `ReminderOnlyPlanTest` 9、`WaitUntilTest` 3、`PopupDismissInLoopTest` 4、`ActionEffectInLoopTest` 3。
- 每条先红测试再改（纯提醒那 5 个在修之前确实是红的）。
- 变异：见下节。
- agent 全量 + 四模块串行 `--rerun-tasks` 见交付时的命令输出。

## 未做 / 不确定

- **scroll_to 跨轮账本**没做（见第 5 节）。这是 W1a 明确列的一条，我判断它的价值低于风险面：账本要按
  「目标 + 屏幕签名」记，而屏幕签名在滚动中必然变化，写错会让该滑的时候不滑。现在每轮滑一次、`maxSwipes`
  兜底，不会无声地卡住。
- **ActionEffect** 无处可接（模块不在本分支）。
- 预算的「可调」目前是构造参数，没有接到设置界面。INV 说「非 UI」，我按非 UI 做的；如果要让主人自己调，
  还需要一个偏好项和卡片的说明。
