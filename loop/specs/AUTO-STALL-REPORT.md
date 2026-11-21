# AUTO-STALL · 自动模式的回落路径没有预算、没有告知、还拉了别的 App 到前台

状态：**进行中**（根因已定，先红后绿）。证据来自主控 2026-11-20 21:35 PST 在 emulator-5560 上的复现，`/tmp/pa-stall-evidence/`（只读，不入库）。

## 现象（主控原文）

发「Open Settings and tell me which Wi-Fi I am connected to」，自动模式。任务卡停在第一步「Launch the Settings app…」，计时 1:40 一步不动；聊天里没有「虚拟屏不可用、换到你的屏幕」的提示，也没有 OwnerCard；`e2e.jsonl` 在任务开头 `com.android.settings` 的 invalidation 之后约 100 秒没有任何记录；约 2 分钟后 Settings 突然被拉到主屏前台盖住喵办。

## 时间线（`e2e.jsonl`，任务在 21:35:05 左右发出）

| 时刻 | 事件 | 间隔 |
|---|---|---:|
| 21:34:34 | `svc-connected pid=27593`（进程起来，无配对键以外的准备） | |
| 21:35:06.182 | `transport-arm ok=false reason=no_adb_port`（attempt 1） | 发送后 ~1 s |
| 21:35:50.056 | `transport-arm` attempt **2** | **+43.9 s** |
| 21:35:57.021 | `transport-arm` attempt 1 of a **second** arm sequence | +7.0 s |
| 21:36:30.096 | 第一条链 attempt 3 | +33.1 s |
| 21:36:35.108 | 第二条链 attempt 2 | +5.0 s |
| 21:37:09.273 | 第一条链 attempt 3 失败 → `task-display arm ok=false` | +34.2 s |
| **21:37:09.373** | logcat：`START u0 {… cmp=com.android.settings/.Settings} … from uid 10192 (BAL_ALLOW_VISIBLE_WINDOW)` | **发送后 124 s** |

logcat 同段：`21:39:16.039 EngineSession: target-launch-decision … display=0 anyVd=false` / `launch-main-display-path` —— 回落分支是**直接在主屏 launcher**，且**在此之前没有向聊天写任何一行**（`e2e.jsonl` 里 21:35:06–21:37:09 之间只有 transport arm 与 helper/invalidation，没有 `snapshot`、也没有任何「说了一句」的记录）。

## 根因（三件事，按影响排序）

1. **arm 没有墙钟预算，单次尝试本身要 27–44 s。**
   `ArmPolicy.retrying` 只限次数（3 次）和间隔（2 s），每次 `armOnce()` 内部是：`discoverAdbPort()` = mDNS 4 s + `AdbPortScanner.discover()`（缓存探测 → 再 mDNS 6 s → `scan()` 走 32768..60999 全端口 ×2 轮 ×192 线程）+ `Pairing.credentials()`（无键时生成 RSA-2048）。证据里 5 次失败尝试的间隔是 `5 / 34.2 / 65.1 / 34.3 / 27.3 s`——`retrying` 的 2 s 退避根本不是这段耗时。3 次 × ~40 s ≈ 124 s，与 21:37:09 的 launcher 完全吻合。
2. **同一时间有两条 arm 链在跑**（证据里 attempt 编号交错：1,2 → 1,3 → 2,3，两条链各自 3 次）。一条来自 `TaskDisplay.start()` 的 `armTransport`，另一条来自 `VdPairing.attachService()/install()` 的 `armIfPaired()`。没有单飞，互相抢端口扫描的 CPU，把总耗时翻倍。
3. **回落是静默的，而且不看主人在哪。** `startTaskDisplay` 的 `FellBackToMain` 分支写着 `scope.launch { say(VirtualFellBack) }`——异步、且紧接着 `launchTargetFromForeground()` 就把 Settings 拉到主屏；设计里的「换之前会先告诉你」变成了「换完再补一句」，而那 124 s 里主人什么也没读到（任务卡第一步的计时是唯一反馈）。也没有「要主人在喵办里才能拉别人的 App」这条约束。

## 要的修法

1. 虚拟屏不可用 **≤10 s 内**决定：arm 带截止时间（每次尝试也带），任务起始的预算 8 s；`TaskDisplay` 再兜一层 `join(budget)`，任何不守预算的 arm 都不能把任务拖住。
2. 回落主屏前**先在聊天里说一句**（中英 strings），且**只有主人在喵办里（我们在前台）**才把别的 App 拉起来；不在前台就先问（`WaitingForOwner`，OwnerCard 已有 Answer/Skip），不答或答否 → 交还并说原因。
3. 单飞：并发的第二个 arm 调用按自己的预算排队，拿不到就如实返回「不可用」，不再叠加扫描。

## 做了什么（commit `07d4c81`）

| 层 | 改动 |
|---|---|
| `ArmPolicy` | `BUDGET_MS = 8_000`；`retrying` 接 `deadlineAtMs` + 注入的 `now`，**到点不再起新尝试**，退避也计入预算（剩余时间不足时把 sleep 截短）。 |
| `AdbPortScanner` | `discover(context, deadlineAtMs)` / `scan(deadlineAtMs=…)`：mDNS 与端口扫描都按同一截止时间收口，不再各自跑自己的时钟。 |
| `M0cService.armPairingTransport(budgetMs)` | 单飞改为**共享同一次尝试**（`ArmAttempt` + latch）：第二个调用方等到同一个结果，最多等到自己预算剩余；已有 shell 直接返回 true。`id` 探测的 `timeoutMs` 也按剩余预算收口。记录 `transport-arm-budget`（ok/budgetMs/spentMs）与 `transport-arm{reason=joined\|joined_timeout}`。 |
| `TaskDisplay.armBudgetMs` | `start()` 里 `armWithinBudget()`：起线程 `join(预算)`，超时记 `task-display arm abandoned after Nms budget` 并返回 `NO_TRANSPORT`——**任何不守预算的 arm 都不能把任务拖住**。 |
| `fallbackDecision(mode, chatVisible)` | 纯函数（`RunOptions.kt`）：Auto+聊天在前 → `SayThenOpen`；Auto+不在 → `AskFirst`；Foreground → `JustOpen`；VirtualOnly 落下问。 |
| `EngineSession.startTaskDisplay` | 回落不再 `scope.launch`：`sayNow()` 在**loop 线程上、launch 之前**把这句写进聊天；需要问时把问题放进 `TaskScreen.ask`。 |
| `EngineSession.confirmOpenOnOwnerScreen` | 走**现有** owner-wait（OwnerCard 的 Answer/Skip/Cancel + 通知回复），只有明确的「是」（`ConfirmWords`）才开；否则写「好，那我没打开。」/「你没有回答，所以我没打开。」并把任务行关成 Stopped、`activeRunId` 清空、FGS 停止，队列继续。 |
| 文案 | `agent_virtual_fallback_ask` / `_declined` / `_unanswered`，中英各一份（`TextKey` 三个新键，`ResourcesTexts` 穷尽映射）。 |
| 无线调试页「重新连接」 | `PairingWirelessDebugging.reconnect()`：开关关着（`PairingEnvironment.debuggingEnabled()`）→ 立刻 `Disconnected(DEBUGGING_DISABLED)` + `PairingFailure.DEBUGGING_OFF` 通知，不再花预算去找一个不可能存在的端口；开着则仍走同一条预算化、单飞的 arm。新增 `vd_pair_debugging_off{,_hint}` 中英文案。 |

## 验证

**JVM（先红后绿，每条都用「把修复改回去」证明会红）**

| 测试 | 断言 | 变异 |
|---|---|---|
| `TaskDisplayBudgetTest.aStuckArmIsADecisionNotAWait` | 5 s 的 arm + 300 ms 预算 → `FellBackToMain(NO_TRANSPORT)` 且在预算量级内返回 | 把 `armWithinBudget()` 换回 `armTransport()` → **红** |
| `TaskDisplayBudgetTest.anArmThatAnswersInTimeIsStillUsed` | 预算内返回的 arm 仍然拿到 `OnVirtual` | — |
| `ArmPolicyTest.anAttemptIsNotStartedPastTheDeadline` | 已过期 → 一次都不跑 | — |
| `ArmPolicyTest.theSleepAfterAFailedAttemptIsChargedToTheBudget` | 退避被截短到剩余时间，下一次尝试不越界 | — |
| `ArmPolicyTest.aSuccessInsideTheBudgetStillWins` | 预算内的成功照常 | — |
| `FallbackDecisionTest.*` | 四种 mode × 前台/非前台 | 去掉 `chatVisible` 分支 → **红**（`autoWithTheOwnerElsewhereAsksFirst`） |
| `EngineDisplayOrderTest.theFallbackLineIsSaidBeforeTheTargetIsOpenedAndOnlyAfterAnAnswer` | 源码级：`scope.launch{say(VirtualFellBack)}` 不复存在、`sayNow` 在回落路径里、`confirmOpenOnOwnerScreen` 在 `launchTargetFromForeground` 之前 | — |
| `VdReconnectBudgetTest.reconnectingWithWirelessDebuggingOffAnswersAtOnceAndSaysSo` | 开关关 → 不 arm、`DEBUGGING_DISABLED`、`DEBUGGING_OFF` 通知、<1 s | 把开关判断短路掉 → **红** |

四模块 `--rerun-tasks` 串行：`:m0c-core` exit=0、`:m0c-lib` exit=0、`:agent` 全绿、`:appui` 全绿（见交付说明）。

**设备（emulator-5556，无配对键 = 必然 arm 失败；replay planner，不需要 key）**

```
23:12:49.380  M0C: task-display arm abandoned after 8000ms budget
23:12:49.394  M0C: task-display arm ok=false
23:12:49.417  M0C: transport-arm refused reason=no_adb_port
23:12:49.436  EngineSession: target-launch-decision display=0 anyVd=false
23:12:49.474  ActivityTaskManager: START … com.android.settings/.Settings
```

发送 → 放弃 arm → 说明 → 打开，全部在 9 秒内（此前 124 s）。聊天里先出现「I could not open a hidden screen, so this task runs on yours.」，之后才是 Settings（`loop/specs/auto-stall/leg2-chat-says-first.png`，Settings 在主人屏幕上见 `leg1-settings-on-owner-screen.png`）。

> 设备腿暴露的**另一个**问题（不在本次范围）：replay planner 的路线字符串被当成源文本，`tap:Network|done:wifi` 出现在任务卡上，随后读不到 `com.android.settings` 的节点而 `NO_VIEW`。这与停摆的根因无关：arm、预算、告知、询问四条路径都按预期走完。

## 跨 App 的两条接口（W5A §3.2 依赖）

`agent/display/ScreenRoute.kt`：

1. **归属看屏，不看前台包名。** `ScreenRoute(displayId, incarnation)`；`ScreenWatch.classify` 只比这两者。同一块虚拟屏上依次开两个 App → `Progress`（包名怎么变都不影响）；display 号被复用但 backend 重建（`incarnation` 变）→ `Lost`。接进 `DisplayAgentLoop` 的读屏路径：`Lost` → `NO_VIEW` 交还。
2. **计划内切 App 不计数。** `ScreenWatch.planSwitch()` 是给 W5A `switch(app)` 用的入口：之后**两次**读屏归为 `Planned`，调用方把「屏幕没变」计数器清零（否则启动动画的两次相同读屏会算成 STRANDED）；计划用完后再次换屏照常判 `Lost`。`ScreenRouteTest` 7 条覆盖上述四类。

> 注：`Observation` 里没有 `leaseId`，却有 `incarnation`（每次 backend 重建都换），这才是「还是不是同一块屏」的可判定依据；`leaseId` 在 `Observation` 之外，需要 lease 的调用方自己拼，故接口用 `incarnation`。W5A 若要按 lease 判定，把 `ScreenRoute.incarnation` 换成 lease 即可，`ScreenWatch` 的判定规则不变。

## 合并 ui/walk-1120

只有 `DisplayAgentLoop.kt` 一处冲突，且是**两个都要**：A 的 `pendingObservation`（settle 后的观察给下一轮复用，同一时刻不重复读树）与我的 `ScreenWatch` 分类。合起来是：

```kotlin
val observation = pendingObservation ?: observe()
pendingObservation = null
val watch = screenWatch ?: ScreenWatch(ScreenRoute.of(observation)).also { screenWatch = it }
when (watch.classify(ScreenRoute.of(observation))) {
    ScreenChange.Lost -> return LoopResult.HandedBack(LoopHandback.NO_VIEW)
    ScreenChange.Planned -> { identical = 0; previous = null; stall.reset() }
    ScreenChange.Progress -> Unit
}
```

**两个 watch 是两件事，互不替代**：

| | 问的问题 | 回答 |
|---|---|---|
| `StallWatch`（A/Poki） | 模型是不是在同一块屏上重复同一个/交替同一对调用 | `STALLED` → 先提醒一次，再来就交还 |
| `ScreenWatch`（本卡） | 这还是不是我的屏；我是不是有意走到这里的 | `Lost` → `NO_VIEW`；`Planned` → 不算停滞、不算丢屏 |

因此 `Planned` 同时清 `identical`/`previous` 和 `stall.reset()`：切 App 后启动动画的那几次读屏是「同一个调用、同一块屏」，不清就会在**正当的跨 App 切换中途**被判 `STALLED`。`StallWatchTest.a planned switch clears the record so a launch cannot become a stall` 钉住这一点，并断言 reset 只是推迟判定、不是关掉它（重置后第 6 次照样 `Stalled(SAME_CALL)`）。

`Texts`/`strings`/`EngineSession` 都是自动合并，合完逐键核对过：`agent_virtual_fallback_{ask,declined,unanswered}` 与 A 的 `agent_reason_stalled` 在中英两套里各一份，没有丢键。


## 未做 / 需要注意

- **主控的 UI 部分**（按钮文案、跳转、连接中状态）由主控做，本报告只给出状态值与文案键。
- 设备腿用的是 replay planner，因此任务本身在 Settings 上没有可读节点 → `NO_VIEW`（见上）。真实模型腿需要 key，本轮未跑。
- `:m0c-lib` 的 arm 路径只在 JVM 上验证；`5556` 上 `no_adb_port` 是预期（没配对），**成功 arm** 的那条路要靠有配对键的设备腿复验。

