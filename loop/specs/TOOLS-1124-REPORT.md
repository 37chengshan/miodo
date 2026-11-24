# TOOLS-1124 报告（会话 C，worktree tools-1124）

基线 `ui/walk-1120` @ `3bab1d8`，本分支 `37chengshan/tools-1124`。
三个提交，全部本地，没有 push。

| 节 | 提交 | 内容 |
|---|---|---|
| §1 | `f1fc03c` | `loop/specs/REF-MATRIX-1124.md` |
| §3 | `3aed00e` | 定时任务逻辑层（手动建/改/复制/暂停/立即跑/删 + plan 的目标 app） |
| §2 | `db40035` | 六个模型工具 + 弹窗关闭 |

## 参考（file:line 都已核对）

| 参考 | commit | licence | 用了什么 |
|---|---|---|---|
| Mika | `6408516c6639e474fbd9953be4c4bf7f0e21b763` | Apache-2.0 | `cap/phone/AppTools.kt:36-72,74-142,193-235`、`cap/phone/OpenLink.kt:26-67`、`cap/phone/PhoneAdvancedTools.kt:31-91,275`、`cap/phone/SystemActionTools.kt:57,113,146,166,210`、`uistate/tools/KeyTools.kt:34-52`、`uistate/PressKeys.kt:7-30`、`uistate/tools/ScrollTools.kt:28-70,72-100`、`uistate/tools/Tap.kt:39-90`、`ui/PlanEditorDialog.kt:96-320`、`ui/PlansScreen.kt:68-200`、`task/LocalScheduleAdmin.kt`、`general/HandleObstacle.kt:22-46` |
| PhoneGo | `fd08dc8b43e9857f02ba429c9aeb5a2150f9451e` | MIT | `phoneagent/core/agent.py:125-205`（工具表）、`:2160-2260`（执行）、`:3137`（swipe）、`:108` |
| Poki iOS | 工作副本无 git 元数据 | AGPL-3.0 | `agent/task-runner.mjs:20,25,230,235,636`、`agent/routes.mjs:240-312`、`agent/fast/run.mjs:49`；`PopupDismiss` 原始移植在之前就在仓库里 |

许可证核对：Mika Apache-2.0、PhoneGo MIT（`LICENSE` 首行 "MIT License"）、poki AGPL-3.0。本仓库是 AGPL-3.0
（`LICENSE` 首行），所以三者都可引入。没有拷贝代码文本：Mika 的参数语义、白名单、校验规则按结论重写；
`PopupDismiss` 的常量来源已在原文件头写明（Poki AGPL，逻辑重写）。

## 改了什么

### §1 `loop/specs/REF-MATRIX-1124.md`
10 节矩阵：模型工具全表（22 行）、任务卡/提问/排队、悬浮胶囊、小窗与全屏、模式与降级、定时任务页、设置、
通知、C1–C7/D1–D5 代码核对、vivo AppJumpPrompt、弹窗关闭。每条都有我们 file:line、参考 file:line、差距、
建议（搬/改/不做 + 理由）、优先级；行号逐条打开核过（有四处初稿行号偏移，已修正）。

**C1–C7 / D1–D5 核对结论（读代码，不读旧报告）**
- 已修：C1（`EngineSession.kt:1206` + `LlmPlanner.kt:132-150`）、C4（`LlmPlanner.kt:22-49` 去掉了 40 行上限）、
  C7（同 C1 + `openOnAgentScreen`）、D1（`m0c-lib/src/main/helper/.../Main.java:350-394` rowStride）、
  D2（`PairingForegroundService.kt:281-302,366-383`）、D3（`VdDiagnostics.kt:1-63` 有写入者）、
  D5（`LingeringScreen.kt:29-213`）
- 部分修：C2 只在兄弟 worktree（`4399b15` 不在本基线），本基线上仍每次都提示；C6 提示词侧已修，
  但模型没有工具在任务中途列 app → §2 补了 `list_apps`
- 未修/不属我：C3（VD-1124 §4）、C5（设计限制：`SendWiring.guard` 的 app 白名单）
- 没查到：D4（无线调试状态抖动，`VdPages.kt:124-176` 只渲染状态，源头未定位）

### §3 定时任务逻辑层（`3aed00e`）
- `TriggerDefinition.targetPkg`：构造时按包名校验（`Triggers.kt`）。`TriggerCodec` 写它、缺 key 读作 null，
  旧文档照常加载（有测试）。
- `PlanDraft.targetPkg`：blank→null 归一；`toPlanDraft` / `toCopyPlanDraft` / `editedTrigger` 都带上。
- `PlanApps`：可搜索列表（label 或 package，大小写不敏感，查不到返回空而不是全表）。
- `ScheduleEditor`：无 Compose 的门面。`draft → check → {plan, preview}`，永不抛异常（页面在每个按键上都调它），
  preview 由**即将保存的那份 plan** 算出，所以预览和保存不会不一致。拒绝原因是 Mika 的 `PlanValidation`
  或新的 `Problem.TargetApp`。
- `PlanBook`（agent）：页面的保存路径（create/edit/copy/pause/run/delete），注入 lambda，另有
  `PlanBook.from(context)` 设备接线；手动建的 plan 走 `DEVICE_THREAD`（设备全局，Mika `LocalScheduleAdmin` 同款决定）。
- `TriggerHost.startScheduledFor`：additive seam，默认透传给三参调用；`TriggerRuntime` 三处 fire 收敛成一个
  `startPlanned` 辅助，带着 `targetPkg` 下去。

### §2 模型工具（`db40035`）
- `list_apps` / `open_app`：在 planner 内部回答——结果追加成同一形状的 user 消息再问一次，每轮最多两次。
  **`DisplayAgentLoop.kt` 一行没改**，循环仍是「一轮一个工具」。
  - `list_apps` 无 query 给全表（沿用 prompt 的 `label = package`，不重犯 C4 的截断）；有 query 按 label 或
    package 匹配、上限 20 且明确说被截断。
  - `open_app` 先查已装列表，不在就告诉模型为什么；启动是注入的 seam（`ModelDisplayPlanner.from` 里是 null），
    所以它绝不会在主人屏幕上开 app。**接线待 B**：给 `openApp` 传 session 的 `launchPkgOnTaskDisplay`。
- `long_press(ref)`：列表行菜单；`NodeAction`，gate 按 tap 规则判元素，敏感目标由 `DeviceBackends` 拒绝。
- `swipe(direction)`：两点来自视图自己的几何（最大观测框内缩 10%），不是模型写的数字；没有几何就 `Refresh`。
- `press_key`：`KeySpec` 闭集（enter/search/back/tab/escape/delete），Home/最近任务/音量/电源照 Mika 白名单排除；
  ENTER/SEARCH 在 `SensitivityRules` 里按 `IME_SUBMIT` 判敏感。
- 弹窗：词表补了真机出现的以后再说/暂不需要/跳过广告/下次再说/残忍拒绝，以及图形「×」（按 accessibility 名，
  旧词表看不到它）；新增 `CONSENT_WORDS`（立即升级/立即安装/同意/允许/支付/允许打开…）**从候选里过滤**，
  不拒绝整张弹窗——广告同时有「购买会员」和「跳过」时拒绝整张会让任务卡死（`PopupDismissInLoopTest` 抓到）。
- 契约新增：`ActionParams.Swipe`、`ActionParams.Key`、`ActionKind.SWIPE/KEY`、`KeySpec`、
  `SensitivityRules` 的两条判断（都是新增，没有放宽任何现有敏感判断）。
- 设备层：`DeviceBackends` 的 `prepareSwipe/commitSwipe`（起点做遮挡检查、ack 丢失是 UNKNOWN 不是「没动」）、
  `prepareKey/commitKey`（Back 走既有全局动作，其余走 lease shell 且带 `-d display`）；
  `M0cService.kt` 只加了 `dispatchSwipeAt` 与 `pressKeyOnDisplay`（都有显式 display 参数，都没有回退主屏）。

## 测试结果（真实退出码）

```
./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:compileDebugKotlin
BUILD SUCCESSFUL
EXIT=0
```

| 模块 | tests | failures | errors |
|---|---|---|---|
| m0c-core:test | 668 | 0 | 0 |
| m0c-lib:testDebugUnitTest | 216 | 0 | 0 |
| agent:testDebugUnitTest | 1166 | 0 | 0 |
| **合计** | **2050** | **0** | **0** |

新增测试 72 个：

| 文件 | 数量 |
|---|---|
| `m0c-core/.../trigger/PlanTargetTest.kt` | 5 |
| `m0c-core/.../trigger/PlanDraftTargetTest.kt` | 6 |
| `m0c-core/.../trigger/PlanAppsTest.kt` | 7 |
| `m0c-core/.../trigger/ScheduleEditorTest.kt` | 18 |
| `agent/.../scheduling/PlanBookTest.kt` | 15 |
| `agent/.../trigger/PlanDispatchTest.kt` | 5 |
| `agent/.../display/LongPressToolTest.kt` | 4 |
| `agent/.../display/SwipeToolTest.kt` | 5 |
| `agent/.../display/PressKeyToolTest.kt` | 6 |
| `agent/.../display/InstalledAppListTest.kt` | 6 |
| `agent/.../display/AppToolsInPlannerTest.kt` | 10 |
| `m0c-lib/.../display/PopupDismissTest.kt` | 11 |

全部先红后绿：先写测试跑到编译失败（字段/类型不存在）或断言失败，再实现。中途我自己的测试写错过四次，
都是测试期望错、不是实现错，已按真实契约改正并在注释里写明原因（CJK 排序顺序、一次性任务的 preview 只有
一条、「wechat」既不是 label 也不是 package、`appLabel` 无列表时回落到包名）。

`NoHardCodedCopyTest` 抓到我写在注释里的一句中文引文，已改成英文转述——这条守卫是对的。

## 没验证什么

- **没有真机、没有模拟器**。所有设备层路径（`dispatchSwipeAt`、`pressKeyOnDisplay`、`commitSwipe`、
  `commitKey`）只编译通过 + 单测覆盖决策逻辑，**没有任何一次真实注入被观察过**。
- **没有调真模型**（按规格）。所以 `list_apps`/`open_app` 的二次请求只在假 client 上验证过形状，
  真实 provider 遇到「同一轮两次调用」的行为未测。
- **`open_app` 的接线没做**（裁决：等 A、B 合并）。现在 `ModelDisplayPlanner.from` 传 `openApp = null`，
  设备上 `open_app` 会回答「unavailable on this host」。要真正可用，B 需要覆写 `TriggerHost.startScheduledFor`
  并给 planner 传 launch seam。
- **`open_link` / `share_text` / `clipboard` 没做**。它们需要 `SystemIntent` 新变体，而
  `SystemIntentsAndroid.build`（m0c-lib）是穷尽 `when`，不在我获准修改的文件里。裁决只给了
  contracts/、SensitivityRules.kt、sysintent/、DeviceBackends.kt —— `sysintent/` 我理解为 m0c-core 那个包，
  没有动 m0c-lib 的 `SystemIntentsAndroid.kt`。补齐需要一次明确的文件授权。
- **D4 未定位**（无线调试状态抖动）。
- **UI 没接**：`ScheduleEditor`/`PlanBook`/`appPick` 是给主控的接口，`appui/ui` 一行没碰（按规格）。
  `SchedulesPage.kt:63-64` 仍然写着「手动创建/编辑还没有」。
- 矩阵里 P1/P2 的未做项：`open_app` 的接线、`scroll_to` 的停止原因、`type` 失败的拼音建议、
  AppJumpPrompt 的结构化 hand-back（现在只是 deny-list + 矩阵记录）。
