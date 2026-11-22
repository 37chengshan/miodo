# M07b 生产接线报告（跨 App 分阶段执行）

工作区 `/Users/cc/orca/workspaces/pocket-agent/miodo-m07b`，分支 `37chengshan/miodo-m07b`，基线 `0d836ed`（`ui/walk-1120`）。
只改 agent 模块的非 UI 代码；未读/写 `local.properties`、`seed-model.properties`、`env.md` 或任何 key；未用真机/模拟器/真实模型；未 push。

## 1. 交付

| 文件 | 改动 |
|---|---|
| `agent/.../AgentTypes.kt` | `CrossAppApp(title, pkg)`、`CrossAppPrompt(requestId, runId, epoch, apps, state)`（`AwaitingOwner/Approved(approvedPkgs)/Denied/Cancelled`）、`CrossAppAnswer(Approved/Denied/Stale)`；`AgentUiState.crossApp` |
| `agent/.../AgentSession.kt` | `approveCrossApp(requestId)` / `denyCrossApp(requestId)`（默认 Stale，旧 fake 不用改） |
| `agent/.../crossapp/CrossAppGate.kt`（新） | 单次请求：`open()/await()/approve/deny/cancel/prompt`。id、run、epoch 三者都必须是当前 pending；用过即废；stop/reset 使请求 Cancelled；第二次答案返回 Stale 且不改状态 |
| `agent/.../EngineSession.kt` | 临时的 `cross_app_unavailable` 拒绝替换为：打开 CrossAppPrompt（计划顺序、按 pkg 去重）→ 发 UI 状态 → `await()` → Approved 走 `startCrossApp`，Denied/Cancelled 走原拒绝文案；`stop()/reset()` 取消请求。`startCrossApp` 一次建屏、一个 engine handle、按 subtask 顺序在同一 display 上 `launchOnTaskDisplay` → 每步一个现有 `DisplayRun` 循环；`observeForLoop` 供 orchestrator 验证前台；`StagedCrossAppRun` 结果映射到任务行终态 |
| `agent/.../crossapp/CrossAppDrafts.kt`（新） | 填充步骤的草稿来源：从交接后的观察读 input 正文 + plan.to 收件人；`slots` 是这一步实际用到的槽名，所以 `SendDraftBook.compose` 的 `screenSourced` 成立，M08 的 `approve` 保留该标记 |
| `agent/.../crossapp/StagedCrossAppRun.kt`（新） | 生产编排器：`CrossAppPolicy.requiresCard/apps`；launch → observe → 前包校验；`CrossAppRunState.advance` 产槽；切包保留 display、丢旧 refs；cancel 每步检查；失败保留 `verified` |
| `agent/.../crossapp/CrossAppGate.kt` | 见上 |

**调用路径**：`sendInternal` → `CrossAppPolicy.requiresCard` → `CrossAppGate.open` → `AgentUiState.crossApp` →（UI 卡）`approveCrossApp(id)` → `CrossAppGate.await` 返回 → `startCrossApp` → `StagedCrossAppRun.run` → 每步 `DisplayRun`（同一 `ApprovalEngine`/display）→ `CrossAppRunState.advance`。

## 2. 测试（离线，fake/合成内容）

`CrossAppRunTest`（7）+ `CrossAppDraftTest`（2），agent JVM：
- `singleAppEntryHasNoCard` — 单 App 计划 `requiresCard=false`；卡片 app 顺序为 plan.app 在前、subtask 顺序、按 pkg 去重。
- `unapprovedPackageIsRefusedBeforeLaunch` — 只批 A：B 不 launch、不被 plan，结果 `NeedsOwner(B)`。
- `plannedSwitchKeepsLeaseAndDoesNotCarryOldRef` — A→B 同 display；B 步骤拿到 `body=hello`；切换后 A 的 ref `resolveRef` 为 null。
- `failedStepKeepsVerifiedFirstStep` — A 产槽，B 的 effect 未确认 → `Failed(reconcile=true)`，`verified` 保留第一步。
- `cancelledRunLaunchesNothingMore` — 第一步后 cancel：不再 launch B，结果 `Cancelled`。
- `expiredSlotIsNotOfferedToTheNextStep` — 槽 TTL 过后下一步 `slots` 为空、`missingSlots={body}`。
- `theGateAnswersOnlyTheShownRequestOnce` — 错 id/错 epoch → Stale；正确 → Approved；第二次与 deny → Stale；状态是 Approved。

定向 `:agent:testDebugUnitTest --tests "dev.pocketagent.agent.crossapp.*"` → EXIT=0。

appui 的两处既有测试随行为变化更新（不是弱化断言）：
- `NoScriptForOtherAppsTest.unimplementedCrossAppPlanStopsBeforeStartingItsFirstTask` → `crossAppPlanAsksBeforeStartingItsFirstTask`：仍断言「批准前无 Task 行」，新增卡片 app 顺序与状态、deny 同一 id 后出现原拒绝句。
- `EngineLiveFrameTest.runEndAndStopClearFrame` 的源码窗口因 `stop()` 新增取消卡的行超出 1,200 字符检查窗口；把取消卡的行移到 `liveFrames.end` 之后，窗口恢复，断言未改。

## 3. 与主控的接口（已通过 Orca 两次报出）

- UI 独立卡：`AgentUiState.crossApp`；`approveCrossApp(requestId)` / `denyCrossApp(requestId)`，都校验同一 id；旧 id/已答/取消 → Stale。
- 卡片清单顺序：`CrossAppPrompt.apps`（plan.app 在前，subtask 顺序，pkg 去重）；title 是主人可读名。
- 普通发送卡不能代替这张卡。

## 4. 四模块全量

`bash loop/tools/heavy.sh M07B ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks`
→ **EXIT=0, BUILD SUCCESSFUL in 2m 53s**：**2218 tests / 0 failures**（622 / 201 / 971 / 424）。
证据 `loop/specs/M07B-EVIDENCE.txt`。

## 5. 没做完 / 不确定（重要）

1. **草稿来源已闭环（本轮补上）**：`runCrossAppSubtask` 在 Done 后用 `engineHandle.observeForLoop()` + `CrossAppDrafts.composed` 调 `sendDrafts.compose`；`CrossAppDraftTest` 钉住「用了槽 → screenSourced」「没用槽 → 普通草稿」「compose 后改正文 → 标记失效」。但 A→B 读→填的整条磁盘/设备路径未跑（见第 5 条）。
2. **生产 adapters 未被 EngineSession 级 fake 覆盖**：`StagedCrossAppRun` 的纯逻辑有 7 条测试；`startCrossApp`/`launchOnTaskDisplay`/`runCrossAppSubtask` 只编译通过，没有端到端 replay（`EngineSession` 的 fake engine 不在本分支的测试里）。
3. **staged 路径没有带 live window / 截图视觉 / 静音（care）**：单 App 路径的这些能力保持原样；跨 App 新路径只建屏、launch、loop。评估：安全上不需要它们，但主人看不到跨 App 的实时小窗、微信可能出声；应在下一轮接回 `runCare`/`liveStreamGate`/`textFallback`。
4. **`locate`/vision 与跨 App 的交互**未接：跨 App 子任务的 `DisplayRun` 没有传 vision/textFallback；无树页面会 NO_VIEW。
5. **设备腿未跑**（本项只要 L0/L1）：Android 14 accessibilityDataSensitive 的 Settings→自有 Inbox 读→填草稿未在 5560 验证。
6. `CrossAppGate` 的 `prompt` 在 answer 后保留已结算状态（UI 可画出结果）；`clear()` 由下一个请求/会话清理，未在 run 结束时主动清空——UI 读 `crossApp` 时可能仍看到旧的 Approved/Denied 卡。
