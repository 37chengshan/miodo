# M02 报告：卡住时可见（引擎侧，非 UI）

工作区 `/tmp/pa-m02`，分支 `wa/m02-progress`，基线 `t10/integrate 5bfd51d`。只做了 M02 spec 的非 UI 部分；没有改任何
Compose、预算数值、派发或停止语义。背景以 `COMPLETE-PLAN-REVIEW.md` 的主控改动为准。

## 1. 改了哪些文件

| 文件 | 改了什么 |
|---|---|
| `agent/src/main/java/dev/pocketagent/agent/display/RunProgress.kt`（新） | `RunPhase`（10）、`WaitReason`（11）、`RunProgress(runId, phase, reason, app, sinceMs, attempt)`；`RunProgressReporter`（1 s 节流、reason 变化立即发、`sinceMs`/`attempt`、慢调用计时）；reason → `TextKey` 与资源名映射 |
| `display/DisplayAgentLoop.kt` | `LoopObserver.onProgress` 默认空实现；每一轮 `ReadingScreen`；改走截图/OCR 再发 `ReadingScreen`；`NOTHING_ACTIONABLE` **第一次进入就发** `WaitingForContent + ElementsMissing`；截图失败 `ScreenshotUnavailable`（受保护页 `ProtectedWindow`）；`Planning` + 8 s `ModelSlow`；动作 `Executing`；settle `Verifying` + 无效果 `NoEffect`；等审批/回答 `AwaitingOwner`；`Finished`（per-run wrapper 的 finally）；注入 `appName`、`fallbackOutcome`、`modelSlowMs`、`ownerWaitMs` |
| `display/DisplayAgentStep.kt` | `aroundPlan`：只把一次 planner 调用包起来，供 loop 在阻塞调用期间起 8 s 计时；默认 identity，旧调用不变 |
| `display/RunObserver.kt` | 把 `onProgress` 转发给构造时可选的 sink；不写 run record |
| `DisplayRun.kt` | 把 `appName`、`fallbackOutcome`、observer 透传给 loop |
| `EngineSession.kt` | 选 **state 字段方案**：`AgentUiState.progress`（见 §4）；独立的 `progressRunId`（Stop 后立即失效，而 `activeRunId` 仍保留 15 s 给引擎终态）；`publishProgress` 在 Main 上按 runId 守卫；`beginProgress`/`endProgress`；pre-loop 的 `Connecting`、`OpeningTarget`、`AwaitingOwner`、`MainDisplayFallback` 由 session 发；loop finally、Stop、failDispatch、planner 失败、rejected、restore、reset 都清空 |
| `AgentTypes.kt` | `AgentUiState.progress: RunProgress? = null` |
| `AgentLogic.kt` | `acceptsProgress(liveRunId, progress)` |
| `Texts.kt` / `FixedTexts.kt` / `ResourcesTexts.kt` / `values/strings.xml` / `values-en/strings.xml` | 11 个 `TextKey.Wait*`，中英各一句，4 个带 `%1$s` 应用名占位 |

## 2. 事件语义

- **`sinceMs`**：当前 phase+reason 第一次发布时的时间（run 的注入时钟），后续节流重复不改变它。
- **`attempt`**：当前 phase+reason 被发布了几次；进入时 1，超过 1 s 的重复为 2、3…
- **节流**：相同 (phase, reason) 1 s 内只发一次；**reason 或 phase 变化立即发**。由 `RunProgressReporter` 一处实现，
  loop 里没有第二个计时规则。
- **慢调用**：模型调用 8 s 没回，另起 `Dispatchers.Default` 上的计时发 `Planning + ModelSlow`（loop 线程此时阻塞在
  网络调用里，同 dispatcher 的协程不可能按时醒）；gate 调用超过 1 s 视为等审批，发 `AwaitingOwner`（自动批准/立刻
  派发不会闪）。
- **`Finished`**：`run()` 的 per-run wrapper 保证每条返回路径（Done/Ask/Handback/Stop 取消/异常）都只发一次，然后取消
  per-run 计时 scope。Stop 时 session 已先清空 `progressRunId`，所以被取消 run 的 `Finished` 会被丢弃——卡片不会在
  主人按下 Stop 后又出现一条“正在工作”。
- **pre-loop 阶段**：`Connecting` / `OpeningTarget` / `AwaitingOwner` / `MainDisplayFallback` 发生在 loop 存在之前，
  由 `EngineSession` 用同一套 `publishProgress` 发（同一 runId 守卫）。spec 把 `MainDisplayFallback` 列在 loop 的
  发射点里；loop 此时尚未启动，这是**唯一的功能性偏离**，报告里写明。
- `MainDisplayFallback` 只在 Auto 真的回落到主人屏幕时发（`TaskScreen.fellBackToMain`），Foreground 模式按请求运行
  不算回落。

## 3. 测试与退出码

新增测试（oracle 名字照写）：

| 测试 | 覆盖 |
|---|---|
| `DisplayAgentLoopTest.noActionableViewPublishesReasonBeforeExit` | 虚拟时钟 + 空树 window：**3 虚拟秒内**收到 `WaitingForContent/ElementsMissing`；预算到只结束一次（`Finished`=1）；不需要模型；结果仍是 `NO_VIEW` |
| `DisplayAgentLoopTest.sameProgressIsThrottledButReasonChangeIsImmediate` | 相同 pair 1 s 内只发一次、窗口后 attempt+1、`sinceMs` 不变、reason 变化立即 |
| `EngineDisplayOrderTest.cancelledRunProgressCannotReplaceNewTask` | 行为：旧 run 的迟到 progress 被 `acceptsProgress` 拒绝；源码：runId 守卫在 Main 协程内、且在写 state 之前；Stop 清 `progressRunId` 和 `progress` |
| `RunProgressTextsTest.everyReasonHasChineseAndEnglish` | 每个 reason 中英都有、语言不同、4 个应用名 reason 有 `%1$s`、无 `NO_VIEW`/`NOTHING_ACTIONABLE`/`elements=`/`frame_refused`、不显示 enum 名 |

定向：

- `:agent:testDebugUnitTest --tests dev.pocketagent.agent.display.DisplayAgentLoopTest` → **EXIT=0**（14 tests）
- `:agent:testDebugUnitTest --tests dev.pocketagent.agent.EngineDisplayOrderTest` → **EXIT=0**（7 tests）
- `:agent:testDebugUnitTest --tests dev.pocketagent.agent.RunProgressTextsTest` → **EXIT=0**（1 test）
- agent 模块全量：`:agent:testDebugUnitTest` → **EXIT=0**（**862 tests / 0 failures / 0 errors**，含旧测试）

变异：

| 变异 | 红（退出码） | 改回后绿（退出码） |
|---|---|---|
| ① 删掉 `NOTHING_ACTIONABLE` 分支里的 emit | `DisplayAgentLoopTest` 14 tests, 1 failed（`noActionableViewPublishesReasonBeforeExit`），**EXIT=1** | **EXIT=0** |
| ② 删掉 `publishProgress` 里的 `acceptsProgress` 守卫 | `EngineDisplayOrderTest` 7 tests, 1 failed（`cancelledRunProgressCannotReplaceNewTask`），**EXIT=1** | **EXIT=0** |

## 4. UI 该接哪个字段（主控接线）

- 读 `EngineSession.state: StateFlow<AgentUiState>` 的 **`AgentUiState.progress: RunProgress?`**（选的是 state 字段方案，
  不是单独 StateFlow）。
- `progress != null` 且 `progress.runId` 与卡片的任务同一单时：显示一行“阶段 + 原因”。
  - 原因句子：`texts.text(progress.reason.textKey, progress.app)`（`ResourcesTexts`；`reason == null` 时用阶段自己的
    文案，阶段文案属于 UI 侧，本次不提供）。
  - `progress.app` 是主人认得的应用名（`EngineSession` 用 `appLabelOf(plan)` 填），不是包名。
  - `progress.sinceMs` 可显示“已等待 N 秒”，`progress.attempt` 可显示重试次数；两者都用 run 的注入时钟。
- `progress == null`（任务结束/Stop/新任务开始）→ 回落到现有卡片摘要；不要保留上一条进度。
- 不要显示 `RunPhase`/`WaitReason` 枚举名或任何日志词；11 个 reason 都有中英资源（`agent_wait_*`）。
- 无障碍播报只按 phase 变化（节流已经在源头做了，同一 pair ≤1 次/秒）；这条本应由 UI 侧按 `COMPLETE-PLAN` §4 做。

## 5. 没做完 / 不确定

1. **未发**的 reason：`Unlock`（`DeviceGateHook` 没有“开始等”的回调；为了不在每次动作闪“等你解锁”而没有硬塞）、
   `ResultUnknown`（现在 UNCERTAIN 直接交还，属于停止语义，本轮不改）、`ConfirmDraft`（M08 的草稿确认）、
   `Recovering`（NoEffect 的 nudge 就是恢复信号，没有单独 phase 事件）。这些 reason 已有 Type 和双语文案，后续项
   可以直接发。
2. **慢计时没有专门测试**：`ModelSlow`/审批 1 s 计时是真的 wall-clock（`Dispatchers.Default`），默认值可注入；oracle
   没要求，且要测需一个会阻塞的假 provider/gate。真机上如果 8 s 偏早/偏晚，改构造参数即可。
3. **L0/L1 only**：没有模拟器/真机、没有真实模型（spec 明确如此）；阶段顺序和文案只由单元测试与资源测试证明。
4. `RunProgressReporter.emit` 在锁内调用，约定回调必须非阻塞（`EngineSession.publishProgress` 只是 `scope.launch`）。
   这是刻意换事件顺序的稳定性；注释里写明。
5. 性能：每次发布只写一个 `AgentUiState`（不复制 rows 列表）；同一 pair ≤1 次/秒。

四模块全量（`bash loop/tools/heavy.sh M02`，一条 Gradle 命令带四个 `--rerun-tasks`）：

`:m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest` →
**FOUR_EXIT=0**，**2018 tests / 0 failures / 0 errors**（m0c-core 609、m0c-lib 185、agent 862、appui 362）。
appui 的语言门 `AgentLocaleGateTest`（5/0）把 11 个新 key 的中英资源都走了一遍。
