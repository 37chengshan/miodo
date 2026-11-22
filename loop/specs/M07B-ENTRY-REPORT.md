# M07b 入口接线修复报告（合并 71b7e79 之后）

工作区 `/Users/cc/orca/workspaces/pocket-agent/miodo-m07b`，分支 `37chengshan/miodo-m07b`。
`git merge --ff-only 71b7e79` 成功（三区已进本机集成分支）。本轮只改 agent 的 EngineSession M07 段、`AgentTypes.busy`、
`StagedCrossAppRun`、`M0cService` 的 stage target/display 绑定；未改 Compose、未改 M08 的签发/台账。
没读没写任何 key/`local.properties`/`seed-model.properties`/`env.md`；未用真机、模拟器、真实模型或真实聊天；未 push。

## 1. 修正的真实入口问题

| 问题 | 修法 |
|---|---|
| staged 路径没有 `Row.Task` | `startCrossApp` 在创建屏之前按单 App 入口同一形状写入 `Row.Assistant`（PlanReady/PlanReadyApp）+ `Row.Task`（Running、steps、current=0）；每个阶段的 `applyStep`/`updateTask` 现在有卡片可落 |
| 授权等待不计 busy | `AgentUiState.busy` 增加 `crossApp?.state == AwaitingOwner`；卡未答时新 send 不能把当前 field 清掉 |
| 固定 `targetPackage` 的 engine | `M0cService.newEngine(..., targetPackageOverride)`；`EngineConfig.targetPackage`、`recipientRef`、`targetActivity` 都用当前 stage 的 pkg。staged 路径不再在 launch 前建一个固定 engine，而是**每阶段验证前台后**建自己的 engine；每阶段的 planner 也按该 pkg 的知识重新建 |
| 只观测一次 | `StagedCrossAppRun` 现在**每一阶段都重新 observe**（即使同一 pkg 的连续子任务），把本次观察放进 `StepInput.screen`；`EngineSession` 的验证读用 `M0cService.observeStageDisplay(displayId, ...)`（显示级前窗，不是某个 engine 的固定 target）；切包后旧 refs 由 `CrossAppRunState` 清空，旧 engine/approval 不再复用 |
| 阶段内顺手发送 | 填充阶段的 engine 仍使用 session 的 `sendGuard`；`CrossAppDrafts.composed` 只在步骤 **Done 之后** `compose`，所以阶段内没有 `approved` 草稿，M08 guard 拒绝任何发送（hands-off 也不会绕过；发送需要后续独立批准） |

## 2. 测试与证据

新增/扩展（agent JVM，无 Android/真机）：
- `AgentUiStateBusyTest.crossAppAwaitingOwnerCountsBusy` — 卡未答 busy；已结算/无卡不 busy。
- `CrossAppWiringContractTest.everyStageObservesItsOwnFreshScreen` — 三个子任务（A、A、B）每步拿到新的 observation（generation 递增），第三阶段是 B 的新屏。
- `CrossAppWiringContractTest.theSessionCreatesOneEnginePerStageOnTheVerifiedFront` — 生产源码契约：`targetPackageOverride = input.pkg`、`observeStageDisplay(`、`Row.Task(` 都在 staged 段；`M0cService` 接受并消费 stage target。
- 既有 `CrossAppRunTest`（7）+ `CrossAppDraftTest`（2）继续通过；`CrossAppDraftTest` 的 `StepInput` 补了 `screen`。

定向（我的测试类，`--offline`）：**EXIT=0**。

## 3. 全量状态（重要：基线已有失败，不是本轮引入）

- `:agent:testDebugUnitTest --rerun-tasks`：4 个 **`DualAppFixtureTest`** 失败（`read-to-draft`/`same-name`/`duplicate-click`/证据矩阵）。
- 用 `git worktree add /tmp/m07-base 71b7e79`（合并基线、**不含本轮改动**）跑同一 fixture：
  `DualAppFixtureTest` 同样 4 failed（14 tests / 4 failed / 3 skipped，EXIT=1）。**这是三区合并带进来的已存失败**，
  属于 fixture/M08 区域，不在本轮 M07 入口修复范围；没有为了变绿改任何断言。
- 四模块全量：见 §4。

## 4. 四模块全量退出码

`bash loop/tools/heavy.sh M07B ... --rerun-tasks` → **EXIT=1, BUILD FAILED in 1m 59s**：
m0c-core 623/0、m0c-lib 201/0、agent **998 / 4 failures（3 skipped）**、appui 424/0，共 2246；4 个失败全部是
§3 已复现的 `DualAppFixtureTest`。除这 4 条基线失败外，本轮新增测试与其余模块全绿。证据
`loop/specs/M07B-ENTRY-EVIDENCE.txt`。

## 5. 未验 / 风险

1. **没有 EngineSession 级 fake replay**：`startCrossApp`/`runCrossAppSubtask` 的 adapter 仍只有源码契约 + 编译验证；
   现有证据是 `StagedCrossAppRun` 的 fake replay 和 `CrossAppWiringContractTest` 的调用点断言。生产体需要一次
   带 fake `M0cService` 的会话级 replay（本单的 L0/L1 边界内做不完）。
2. **设备 A→B 未跑**（本单禁真机）：同一 lease 切包、每阶段 engine 重建、`agent-approval` 的 recipientRef 在真实
   Inbox 上的行为只有编译与离线模型。
3. staged 路径仍不带 live window / 截图视觉 / 静音（care）；跨 App 时主人看不到小窗，微信类应用可能出声。
4. `M0cService.observeStageDisplay` 每次新建 `DisplayObservationBackend` 做一次读；未测真实 lease 上的耗时和
   `targetPackage` 对 backend 的语义（当前 backend 只按显示取前窗，不按 target 过滤——这点符合“验证新包前台”的用途）。
