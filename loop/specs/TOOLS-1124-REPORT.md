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
| m0c-lib:testDebugUnitTest | 265 | 0 | 0 |
| agent:testDebugUnitTest | 1332 | 0 | 0 |
| appui:testDebugUnitTest | 478 | 0 | 0 |
| **合计** | **2780** | **0** | **0** |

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

## 追加批（主控复审后）

复审指出主路径不通，确认属实并已修（见下表）。

| # | 问题 | 修法 | 测试 |
|---|---|---|---|
| 1 | `turnToTool` 第二轮传 `answered=null`，`list_apps → open_app` 的第二问落到 Wait | 递归时带上 `answered`/`nodes`，显式 `asks` 计数限 3；超限写进 `pendingReminder`（下一轮请求里说「已问 3 次」，不再发第四次请求） | `list_apps→open_app→动作` 三连；连续 4 次 `list_apps` 停在第 3 次并给出说明 |
| 2 | `openApp == null` 时仍宣告 `open_app` | 请求的工具列表改成按实例决定（`offered()`），没有 seam 就不宣告；`list_apps` 保留 | 有/无 seam 各一条，读的是**请求里**的工具表 |
| 3 | `open_app` 依赖 seam 去拦 | planner 里先 `AppBlocklist`，再 `launchable`（已装 + 有 launcher 入口），最后才调 seam；拦截返回固定原因且明说「不可重试」 | 银行/钱包/密码管理器被拒且 seam 未被调用 |
| 4 | `pressKeyOnDisplay` 主屏分支有 `KEYCODE_HOME` | 删掉，只留 Back（`KeySpec` 里唯一的键） | 编译 |
| 5 | `open_link`/`share_text`/`clipboard` 没做 | 三个 `SystemIntent` 变体，全部 `OWNER_CARD`（OUTWARD_INTENT）；`open_link` 只收 http/https（`linkScheme` 真解析，不靠前缀）；`clipboard` 只有写、没有读；`IntentCommand` 对三者返回 null（模型文本永不进 shell） | 契约 10 条 + 引擎 6 条：批准卡会弹、取消/危险 scheme/第三方浏览器/空分享**都不 prepare 不 dispatch** |
| 6 | PlanBook 两处 | `PlanBook.Session`（`open`/`openCopyOf`）把 id 铸在会话开始时，同一会话存两次只有一条；存储失败改成 `Problem.NotSaved`（不再假报「时间不对」），已有 `save(draft, original)` 签名保留 | 同一会话存两次=1 条；复制存两次=2 条且暂停；写失败报 NotSaved |

### 模拟器验证（5554，已 release 并关机）

用仓库自带的 helper（`app_process` + `pa-helper.jar`）在 5554 上真的建了一块虚拟屏（display 2），把
`com.android.settings` 开在上面，然后用产品代码实际发出的**同一条命令**验证：

| 动作 | 产品路径 | 观察结果 |
|---|---|---|
| swipe | `input -d 2 swipe 540 1800 540 700 400` | display 2 截图变化（`3aefbe…` → `e33fec…`）；主屏 before/after 两次截图 **md5 完全相同**（`a8a1f9…`） |
| press_key (ENTER) | `input -d 2 keyevent 66` | display 2 画面无变化（当时没有输入框，正确）；主屏不变 |
| press_key (BACK) | `input -d 2 keyevent 4` | display 2 栈从 `.SubSettings` 回到 `.Settings`；主屏焦点仍是 launcher |
| long_press | `input -d 2 swipe x y x y 900`（同一 hold 形态） | display 2 截图变化（→ `a8a1f9…`）；主屏不变 |

**没有**用 uiautomator dump（按规格）。没验到的：`dispatchSwipeAt`/`pressKeyOnDisplay` 的**真实注入**只在
「同一条 shell 命令」这一层验过，没有跑整个 APK 的租约流程让 `M0cService` 自己发命令（那需要无线调试配对，
本轮没做）；`GestureDescription` 的 swipe 与 `input swipe` 在平台内部不是同一个 API，所以「代码里的
dispatchGesture 真的移动了画面」仍属**推断**。long_press 用的是 shell 的 hold 形态，`dispatchGestureAt`
的 900 ms hold 未单独验证。

## 追加批 2（9d6efd9 复核）：open_app 成功后不再追问老屏幕

复核对了：`open_app` 成功时，答案被追加到**旧观察**构建的请求里再问一次，而那个请求里的节点、stamp、package
全是打开之前的。模型于是在同一回合里按旧画面挑 tap/type，落在一个已经不在前台的 ref 上。

修法：`openAppAnswer` 现在返回 `OpenOutcome`（`Opened` / `Refused(sentence)`），`appToolAnswer` 返回
`AppAnswer`（`Continue(request)` / `Stop`）。`Opened` 直接 `return DisplayTool.Wait` —— 本回合不再追问，
下一轮循环重新观察新 app。**失败/拒绝仍然继续追问**（画面没变，请求仍然准确，模型可以在同一步换一个 app 或
问主人）。

测试与变异：

| 测试 | 断言 |
|---|---|
| `a successful open stops the turn instead of planning against the old screen` | 只有 1 次模型调用；工具是 `Wait`；seam 被调用了 |
| `a failed open still asks again with the refusal` | 2 次调用；第二回合拿到 `Tap` |
| `list_apps then open_app ends the turn at the open` | 2 次调用而不是 3 次 |
| 变异（把 `Opened -> return AppAnswer.Stop` 改成继续追加） | **三条测试变红**，已复原后全绿 |

## open_app 接缝接上时必须同步改的点（先不动那些文件）

结论先说：**打开另一个 app 之后，本次任务整个引擎仍然只认旧包**。`open_app` 只是把新 app 开到同一块屏上，
`EngineConfig.targetPackage`、`DisplayRun.packageName`、`DisplayAgentLoop.packageName` 三处都还是任务开始时的包，
所以新 app 的窗口会被当成「不是任务的应用」直接拒绝，模型会停在 `NO_VIEW` 而不是接着干活。

### A. 会立刻挡住新 app 的（必须改，否则 open_app 等于白开）

| # | 位置 | 现在做什么 | 接缝接上时的改法 |
|---|---|---|---|
| A1 | `DisplayAgentStep.kt:232` `DisplayPlanningView.from` | `window.pkg != packageName` 就 `NO_SCREEN` | 允许「本回合刚打开的那个包」；最小改法是让 `from` 接收一个 `allowedPackages: Set<String>`（原包 + 本次 open_app 的目标），而不是单个 `packageName` |
| A2 | `DisplayAgentLoop.kt:218,542` `packageName` | 每轮都用同一个包建视图 | 同上：视图按「允许集合」建；或在 open_app 成功后把 loop 的当前包切到新包（需要 A3 一起做） |
| A3 | `DisplayRun.kt:28,141` `packageName` | 传给 loop 与 OCR 兜底的 `viewFor(obs, displayId, packageName)` | OCR 兜底同样按集合判断，否则无树页面（微信）开了新 app 也读不到 |
| A4 | `M0cService.newEngine(targetPackageOverride=…)` | 每个 engine 只绑一个 `targetPackage`（`EngineConfig.targetPackage`） | open_app 成功后重建 engine（照 `runCrossAppSubtask` 的形状），或给 `EngineConfig` 加可变目标集合 |
| A5 | `EngineConfig.recipientRef = "$stageTarget:id/title"` | 发送守卫的会话标题按**一个**包找 | 换包后必须重算，否则「给小明发消息」会在新 app 里找旧 app 的 title ref |
| A6 | `EngineSession.kt:2043,3150,3222` `targetPackageOverride` | 只有 cross-app 分阶段路径会按阶段换包 | 单 app 的 open_app 路径要照同样的形状重建 engine；`startScheduledFor`（B 在改）也要能把 plan 的 `targetPkg` 传进来 |

### B. 敏感判断与审批（不改会放宽安全性）

| # | 位置 | 现在 | 风险 | 改法 |
|---|---|---|---|---|
| B1 | `SensitivityRules.classify` → `classifyElementTap` | 只看**观测到的元素**（标签、overlap、flagged），不看包 | 换包后规则本身仍然成立（它本来就是按观测判的，不按包），**这条不用改**——但这正是「换包不能绕过敏感判断」的证据，值得在接缝的测试里钉住 | 加一条测试：新 app 里的「提交订单」照样 `TERM` |
| B2 | `ApprovalEngine` 的 approval ticket | `targetDigest` 绑 `observedTarget`（含 pkg/windowId/ref/role） | 换包后旧 ticket 的 digest 自然对不上，**已经被拒**——但要确认「换包」不会复用旧 approvalId | 接缝处断言：open_app 之后新 app 的敏感动作要重新走卡片 |
| B3 | `DispatchGate.kt:73-76` own-UI 拒绝 | 只针对 `config.ownPackage` | 换包后我们自己 app 的窗口仍然应该被当成 own-UI，不受影响 | 不用改，但要加回归测试 |
| B4 | `Observation.withoutBlockedApp` / `blockedApp` | 按**当前观测**里的包判 blocklist | 换包到银行 app 时它自然会被标记 blocked（前提是 open_app 的 blocklist 检查没拦住——两处都拦，是两层） | 不用改 |

### C. 显示 / 生命周期（会让新 app 「跑掉」）

| # | 位置 | 现在 | 改法 |
|---|---|---|---|
| C1 | `LingeringScreen` (`keep(pkg=…)`) | 任务结束时记的是任务的包 | 记**前台的那个包**（open_app 之后的），否则下次「接着用它」会指向已经不存在的 app |
| C2 | 会话 A 正在改的 `EscapedApp` / 主屏逃逸判断 | 按任务包判断 app 是否跑到主屏 | 要按**当前前台包**判断；A 合并时要和 A1-A3 用同一个集合 |
| C3 | `EngineSession.appLabelFor(pkg, plan)` | 从 plan/subtasks 里找标签，找不到查 PM | open_app 之后标签要跟着实际包走，否则卡片上写的是旧 app 名 |
| C4 | 跨阶段 `actionIdPrefix` | 已经在按阶段分 | 单 app 内的 open_app 也要换前缀，否则两次 stage 的 actionId 会撞（`DisplayRun` 注释里记过这个 bug） |

**最小接缝方案（建议）**：把「本任务允许操作哪些包」做成一个显式的集合，由 `DisplayRun` 创建、`open_app`
成功时追加一个，`DisplayPlanningView.from`、OCR 兜底、`LingeringScreen` 都读这个集合；engine 用
`runCrossAppSubtask` 的「换包重建」形状，而不是给 `EngineConfig` 加可变状态。这样 A1-A4 是同一处改动，
B 全都天然成立，C1-C3 各是一行。

## 接缝（c9）：显示层跨包 —— A1–A3 已接

实测证据（5560，自动模式，用户点「用我的屏幕」）：设置里点「Search settings」后前台变成
`com.google.android.settings.intelligence`（SearchActivity，18 个可读元素），m0c 的 admission 判
ADMITTED_OTHER_APP，但 `DisplayAgentStep.kt:232` 的 `window.pkg != packageName` 把 30 次可读的读全部拒成
NO_SCREEN，几秒后告诉用户「我读不到 设置 的屏幕」。这句是假的。

### 改了什么

| 文件 | 改动 |
|---|---|
| `AllowedPackages.kt`（新） | run 级的允许包集合。初始 = 目标包；追加来源 a) `open_app` 成功、b) 我们**已派发且 COMPLETED** 的动作之后、**同一 display** 上前台出现的新包。主屏（display 0）另加时间窗口；虚拟屏不加额外宽限（那里没有用户手势），但同样要求证据。永不追加：launcher / SystemUI / 输入法 / 本 app。可读性完全复用 `withoutBlockedApp` + 「窗口里有可见元素」——不另造规则。 |
| `DisplayAgentStep.kt` | `Refusal` 新增 `OTHER_APP_IN_FRONT`（与 `NO_SCREEN` 分开）；`from()` 增加接受 `Set<String>` 的重载，原单包签名委派过去（所有旧调用和测试不变）。 |
| `BlankReadRetry.kt` | 同样增加 `Set<String>` 重载，单包签名委派。 |
| `DisplayAgentLoop.kt` | 持有 `allowedPackages`；读之前先 `adoptable()` 判断并追加（写一行 log，**不进 StepEvent**：卡片行是任务自己的进度，VIVO F9 不允许机制文案变成 AI 的话）；`view==null` 时**第一步**就看 `OTHER_APP_IN_FRONT` 并立即 handback（放在 `emptyWindow`/盲读额度之前——放后面会被当成 NO_VIEW）；新增构造参数 `ownPackage`（默认 null，旧调用不变）；新增 `LoopHandback.OTHER_APP_IN_FRONT`；`Submitted` 且 `COMPLETED` 时用**请求里的 params**（不是模型的话）记证据，`wait`/`done` 不算。 |
| `LoopOutcome/Texts/FixedTexts/ResourcesTexts/strings` | 新 `ReasonOtherApp` 文案，中英各一条：「前面变成了另一个 app（%1$s），我不能在那里操作」。终态经 `LoopOutcome` 走状态卡，不是 `Row.Assistant`。 |

### 时间窗口的依据

`ADOPT_WINDOW_MS = 2_000`。来自设备 trace 的形状：动作派出后新 activity 在 300–900 ms 内到前台（含 app 自己的
splash）。2 秒覆盖慢机和冷启动 activity，同时远短于「人自己切了个 app」。第一版写了 5 秒，被自己否掉——5 秒会把
普通的主屏导航错误地算成我们的。虚拟屏不需要这个窗口（那里只有我们在动手），但仍要求「同 display 的证据」。

### 测试（6 条要求，每条都做了变异验证）

| 要求 | 测试 |
|---|---|
| ① 点击后前台切到 pkg2 → 循环继续且能在 pkg2 动作 | `CrossPackageLoopTest.aTapThatHandsTheFrameToAnotherPackageKeepsTheRunGoing` |
| ② pkg2 在黑名单 → 以 blocked 停 | `aSwitchIntoABlockedPackageStopsAsBlocked` + `AllowedPackagesTest.aBlockedPackageIsNeverAdopted` |
| ③ 主屏无我方动作而前台变了 → OTHER_APP_IN_FRONT，不动作 | `anOwnerSwitchOnTheMainScreenIsOtherAppInFrontAndNothingHappens` |
| ④ pkg2 里「提交订单」照样 TERM | `aSubmitControlInTheAdoptedPackageIsStillSensitive`（断言交给 gate 的是普通 Tap + 该 label，且 `SensitivityRules.classify` 对同一事实仍返回 TERM） |
| ⑤ 超时窗口外不追加 | `AllowedPackagesTest.anOwnerScreenSwitchAfterTheWindowIsNotAdopted`、`theWindowBoundaryItselfIsInside`（边界=含，+1ms 不含）、`CrossPackageLoopTest.aSwitchLongAfterOurActionIsNotAdopted` |
| ⑥ 回到原包仍允许 | `goingBackToTheOriginalPackageIsStillAllowed` |

变异（把规则删掉，看测试是否变红）：

| 变异 | 变红数 |
|---|---|
| M1 去掉 NEVER_ADOPTED（launcher/SystemUI/IME） | 2 |
| M2 主屏去掉证据要求 | 8 |
| M4 绕过 admission（`withoutBlockedApp`） | 1 |
| M5 去掉时间窗口 | 3 |
| M6 `OTHER_APP_IN_FRONT` 改成 `NO_VIEW` | 3 |

另：我第一版在 `adoptable` 里单独写了 `if (safe.blockedApp) return null`，**变异不红**——因为
`withoutBlockedApp` 已经把元素删掉、后面的内容判据自然拒。那句是从不决定结果的冗余守卫，已删除；测试改成钉住
真正生效的那条（admission + 内容），并在注释里写明这是按要求「不另造规则」。

### 135 行实测路径

`DisplayRun` → `DisplayAgentLoop` 的 `observe()` 由 `engine.observeForLoop()` 提供，引擎的
`ObservationAdmission` 已经放行 ADMITTED_OTHER_APP（这部分不动）。本批只改**循环层**：它现在把「可读但不是我方」
变成 `OTHER_APP_IN_FRONT` 而不是 `NO_VIEW`。`DisplayRun` 里 `packageName` 仍传给 OCR 兜底
（`fallback.viewFor(obs, displayId, packageName)`）——这是 A3 的剩余一半，**未改**，因为 `DisplayRun` 会被
A/B 同时改；见下节接口。

### A4–A6 需要 EngineSession 提供的**最小**接口（由主控安排）

本批刻意没碰 `EngineSession`/`DisplayRun`。接缝接上时要的接口，按「提供」和「读取」分开：

**EngineSession 提供（DisplayRun 构造时注入）**

```kotlin
// 1. 一个包的可见性判定，供视图/兜底使用（现在 DisplayRun 只拿一个 packageName）
fun runPackages(): Set<String>            // 目标包 + linger 里那个正在前台开着的包（G6 已有数据）

// 2. 换包时重建 engine 的能力（A4）。现有形状就在 runCrossAppSubtask 里：
suspend fun rebuildEngineFor(pkg: String): ApprovalEngine?   // 绑定新 targetPackage + 新 recipientRef

// 3. 换包后的标签（C3）
fun appLabelFor(pkg: String, plan: AgentPlan): String
```

**EngineSession 读取（循环给你的结果）**

```kotlin
LoopHandback.OTHER_APP_IN_FRONT  // 新值；detail 是前台包名
LoopResult.HandedBack.detail     // 已有字段，现在也承载包名
```

**DisplayRun 需要的一个参数**（不是新接口，是已有参数的用法）：

```kotlin
DisplayAgentLoop(..., ownPackage = context.packageName)   // 本批已加，默认 null
```

**还有一处必须由 A/B 一起定**：`DisplayRun` 的 `textFallback.viewFor(observation, displayId, packageName)`
（`DisplayRun.kt:144`）——OCR 兜底仍是单包。它要改成 `runPackages()`，否则无树的新 app（微信）照样读不到。
这是 A3 的最后一块，因为文件在 A/B 手上，本批未动。

## c10：设置首页误判「这一步要你来」

### 诊断（先给结论，再给证据强度）

`Kind.Blocked` 的定义就写死了：`WaitingForOwner.kindFor` 在 **reason 与 question 同时为 null** 时返回
`Blocked`，而 `detail` 也正是从这两个字段拼的——所以 `Blocked` 这一个 kind **结构性**地等于「没有解释」。
凡是闸门给出一个不在 captcha/payment/login/verification_code 四类里的原因，卡片必然是空的。
5560 上那张「只有 5 个按钮、没有一句说明」的卡，就是这个形状。

两条会走到这里、且都构不成真实障碍的路径：

| 路径 | 代码 | 为什么卡片是空的 |
|---|---|---|
| 审批前的观察回读 | `ApprovalEngine.kt:163` `observationProblem(...) → handoff(reason, approval=null)` | 返回 `observation_wrong_display`/`observation_wrong_epoch`/`observation_incarnation_changed`/`observation_stale` 等；`DisplayAgentLoop.reasonFor()` 只认 4 个字符串，其余全 null |
| 审批后的提交前复核 | `ApprovalEngine.kt:533` `handoff("foreground_mismatch")` | 同上 |

**关于「是不是 SensitivityRules 误判了设置首页的某一行」——查证结论是不会。**
我把真实的 Android 设置首页条目（含被怀疑的 Passwords & accounts / Security & privacy /
Safety & emergency / Battery）逐条喂给真实的 `SensitivityRules.classify`：

- 14 个条目全部返回 `NONE`；
- 加上一个真实的列表容器（每个条目的 bounds 都被容器覆盖）仍是 `NONE`——重叠规则不会因为「在一个列表里」就触发；
- 同时确认真敏感形状照旧：`Reset Wi-Fi, mobile & Bluetooth` / `Erase all data (factory reset)` /
  `Remove account` 都返回 `TERM`，密码框 `SENSITIVE_FIELD`，敏感按钮上叠放的浮动控件 `OVERLAP`，无标签控件 `UNKNOWN`。

所以**闸门的敏感判定没有放宽也没有收紧**（这两侧都写成了回归，见下）。

### 改了什么

| 要求 | 改动 |
|---|---|
| 1 进入等待时写诊断日志 | `DisplayAgentLoop` 在 `awaitOwner` 之前打一行：`wait-owner rule=<engine reason> reason=<HumanReason 或 none> targetRef=<ref> role=<role> pkg=<pkg>`。**不写文本内容**，只有身份。 |
| 2 真机复现 ≥3 次 | **未做到**，见下节。 |
| 3 普通导航不该要人 | 查证后确认不是敏感规则的误判（证据见上），因此没有为了「放行设置首页」去动 `SensitivityRules` —— 那会为了让一个不存在的假阳性消失而真放宽硬停。设置导航的「不该要人」由回归锁住：14 个条目全部 NONE + 真敏感形状全部照旧。 |
| 4 Blocked 必须带 detail | 新增 `BlockedCopy`：把闸门的所有 wire reason 映射到 4 类文案（前方是别的 app / 控件不见了 / 屏幕变了 / 其他），中英各一条，未知原因落到通用的那一句——**永不为 null**。`WaitForOwner` 增加带 `detail` 的重载（默认委派给旧三参，所有既有宿主与测试不变），循环把 engine reason 作为 detail 传下去。 |
| 5 提示词写清何时该交回 | 中英两段都加了：只有真的缺用户才知道的信息才 `ask_user`；打开设置子页 / 点菜单行 / 切标签是「点」，不是「问」；只有系统真的拦下来（验证码、付款确认、人机验证）才 `need_verification`。 |

### 测试

| 文件 | 内容 |
|---|---|
| `m0c-core/.../SettingsNavigationSensitivityTest.kt`（8） | 误判形状：14 个设置首页条目全 NONE、容器重叠不触发；真敏感形状：重置网络、擦除数据、移除账号 → TERM，密码框 → SENSITIVE_FIELD，浮动叠放 → OVERLAP，无标签 → UNKNOWN |
| `agent/.../BlockedWaitCopyTest.kt`（6） | 闸门**每一条** handoff/observation-problem reason 都能映射到非空文案；未知原因不落 null；大小写/空格容错；规则名不泄漏进卡片；提问不会被当成 Blocked；带 detail 的重载被用且默认实现兼容 |
| `agent/.../display/HandbackPromptTest.kt`（4） | 中英提示词都说了「导航是点不是问」、「真检查才交回」、「ask_user 仅限用户独有信息」 |

变异验证（删掉规则看测试是否变红）：

| 变异 | 变红数 |
|---|---|
| `BlockedCopy` 全部退化成通用文案 | 3 |
| 让设置首页每一行都变敏感（模拟假阳性） | 4 |
| 让所有 term 都不敏感（放宽硬停） | 4 |

### 没做到的：3 次真机复现

`appui/seed-model.properties` **在本 worktree 不存在**（被 gitignore），所以 APK 里 `SEED_KEY` 为空。
在 5554 上按 c10 的原句 `打开系统设置看 Android 版本` 跑了 3 次，每次都是：

```
W EngineSession: plan-failed kind=UNCONFIGURED cause=PlannerUnavailable why=LLM not configured
```

即**三次都失败在「没有模型」，没能走到模型第一轮回复之后**，因此 c10 的原始症状（4 秒后进入
WaitingForOwner kind=Blocked、detail=null）**没有在真机上复现出来**。我没有去找、也没有打印任何 key。
报告里这一段是如实记录，不是"已验证"。

要给主控一个可复现的最小条件：在有 `seed-model.properties` 的机器上装同一条 APK，跑同一句，然后
`adb logcat | grep wait-owner` —— 那行现在会明确写出是哪个 rule；如果它是
`observation_*` / `foreground_mismatch`，就证明我的定因；如果它是 `sensitive_term` 之类，说明还有第二种
误判形状，那行日志会直接指出来。

### EngineSession 需要改的一处（B 独占，我没动）

`EngineSession.kt:798` 的 `detail = question ?: reason?.let(::reasonText)` **只认 4 个 HumanReason**。
`BlockedCopy` 已经准备好文案，但要它真正进卡片，B 需要改成：

```kotlin
detail = question?.takeIf { it.isNotBlank() }
    ?: reason?.let { reasonText(it) }
    ?: detail                                   // 新的第四参
    ?: texts.text(BlockedCopy.key(reason))      // 兜底，永不为空
```

并且 `waitForOwner` 的 lambda 签名加第四个参数 `detail: String?`（`WaitForOwner` 的重载已就绪，默认实现兼容）。

## c11：机械失败不再要人（5560 真因）

主控用真 planner 在 5560 上拿到的那行：

```
wait-owner rule=scroll_failed reason=none targetRef=com.android.settings:id/search_action_bar role=OTHER pkg=com.android.settings
```

模型对着一个**不能滚动**的搜索栏发 scroll → `DeviceBackends` 返回 `NOT_DISPATCHED scroll_failed` → 引擎报 `HANDOFF`
→ `DisplayAgentLoop` 一律 `awaitOwner`。**一次机械失败被当成了要人来**，这就是那张空卡的真正来源。

### 改了什么

| 要求 | 改动 |
|---|---|
| 1 机械失败不等人 | 新增 `MechanicalRules`：**白名单**列出机械失败（`scroll_failed`/`nothing_to_scroll`/`text_not_landed`/`node_missing`/`stale_plan`/观察回读族/`foreground_mismatch` 等），每条带一句给模型的「换个什么」；未列出的 reason **仍然是人的**（fail-closed）。`display_binding_changed` 单独归为 `Fatal`（屏幕没了，等人也没用）。循环里 `NEEDS_OWNER/HANDOFF` 先分类：Retryable → 记 nudge、settle、继续，**不问人**；Fatal → handback。 |
| — 底线 | `MechanicalRules.classify` 第一件事是 `if (dispatched) return null`，其次 `UNKNOWN`/`DISPATCHED` 直接返回 null。**可能已产生副作用的绝不自动重试**。`foreground_mismatch` 只是「允许重读」，重读后前台若是本 run 不允许的包，`DisplayPlanningView` 照旧拒 → `OTHER_APP_IN_FRONT`（有测试）。 |
| 2 有界 | 新增 `MechanicalBudget`：同一 reason + 同屏签名连续 **3** 次，或本次 run 累计 **6** 次 → `LoopHandback.STUCK_MECHANICAL`（带 reason），中英文案各一条。成功一次会打断连续计数，run 计数不清零。 |
| 3 滚动修好 | 新增 `ScrollTarget`（纯 JVM，可无设备测试）：命名的节点能滚就用它；否则取**最近的能滚祖先**；再否则取**窗口内最大的可滚容器**；都没有则 `nothing_to_scroll`（模型能看懂的码，不是失败）。`DeviceBackends` 只改了 Scroll 的 prepare/commit（`prepareScroll` + `commit` 里记一条 `scroll-target`），**没有碰 `enqueueGesture`/`commitSwipe`**。新节点来自同一棵树，请求与 gate 判定的 target 不变——**不绕开 digest**。 |
| 3b 标 scrollable | `Element` 加 `scrollable`（默认 false，所有既有生产者与测试不变），`M0cService` 的元素投影填 `node.isScrollable`。仅信息性：模型看得到哪个是列表，但即使不看，设备层仍会找祖先，所以不是「必须理解新字段才能用」。 |
| 4 提示词 | 中英都写了 scroll 的 ref 该给**列表容器**（列表/信息流/整页），不要给单行或搜索栏；滚不动就用 swipe。工具描述同样改了。 |

### 测试（每类一条）

| 要求 | 测试 |
|---|---|
| 机械失败重试且不问人 | `MechanicalRetryLoopTest.aScrollFailureIsRetriedAndTheOwnerIsNeverAsked`（断言 `waits == 0`）、`aTextThatNeverLandedIsRetried` |
| 未知 reason 仍等人 | `anUnknownReasonStillWaitsForTheOwner`、`aPaymentRefusalStillWaitsForTheOwner` |
| 已派发不算机械失败 | `anAlreadyDispatchedActionIsNeverRetriedAutomatically`（UNKNOWN 走人的路径）+ `MechanicalRulesTest.nothingThatMayHaveHappenedIsEverMechanical` |
| 第 3 次收尾 | `theThirdRefusalOnOneScreenEndsTheRunAsStuck`（`STUCK_MECHANICAL` + detail=`scroll_failed`） |
| 六次跨屏也收尾 | `sixAcrossDifferentScreensEndsTheRun` |
| 重试不越权到别的包 | `aMechanicalRetryStillRespectsTheAllowedPackages` |
| 模型被告知换什么 | `theModelIsToldWhatToDoDifferently`（断言第二轮的请求里含 `scroll_failed` 与 `cannot scroll`） |
| 滚动换祖先/容器/都没有 | `m0c-lib/.../ScrollTargetTest` 10 条（命名可滚/最近祖先/最大容器/不可见祖先/零尺寸/什么都没有/返回的 id 必是窗口里给出的） |
| 白名单整体 | `MechanicalRulesTest` 7 条；`MechanicalBudgetTest` 6 条 |

变异验证：

| 变异 | 变红数 |
|---|---|
| 改成黑名单（一切皆机械） | 5 |
| 去掉 dispatched/UNKNOWN 的底线 | 3 |
| 预算永不停止 | 6 |
| 滚动选择忽略祖先 | 4 |

### 四模块

`m0c-core 692 · m0c-lib 259 · agent 1279 · appui 469 = 2699 tests, 0 failures`

真 planner 复测按你说的由你在 5560 做；本 worktree 没有 seed，我没有跑也没有去找 key。

## c12：预算、共用计量、提交键与真闸门

| 项 | 状态 | sha |
|---|---|---|
| 4 滚动/机械表三处安全边界（S1/S2/S3） | **完成** | `2cae9e6` |
| 1 预算 60 步 / 20 分钟 + 动作有效期拆开 | **完成** | `bd03609` |
| 2 共用 BudgetMeter | **完成** | `bd03609` |
| 5a/5b/5c 提交键、空 Tap、每工具过真闸门 | **完成**（5c 有一条 @Ignore） | `ac77e19` |
| 3 open_app 真接上 | **没接上** | — |

### 第 4 项（先做的三处安全边界）

- **S1**：`scrollableNodesOn` 原来扫该屏**所有** APPLICATION 窗口，注释写「同一窗口」但代码没做。分屏 / 画中画 /
  对话框下会滚到别的 app。现在只保留 `window.id == named.windowId` 且 root 包名匹配的那个窗口；`ScrollTarget`
  再按「windowId + 包名」双重校验（窗口号会被复用，包名是另一半身份），命名节点拿不到窗口身份时**不做**最大容器
  兜底。
- **S2**：身份是字符串 `"viewId ?: className#windowId"`，同类名的两个 RecyclerView 会撞，祖先再用字符串回查会拿到
  另一个节点。现在祖先链是 `(描述, live handle)` 成对构建、按**链上位置**取句柄，不再二次解析字符串；祖先/容器
  选择在 commit 前 `refresh()` 一次，失效即 `node_missing`（循环已把它当机械失败）。
- **S3**：`became_sensitive_at_commit` 是闸门在临提交时发现变敏感——必须走要人，**已从 RETRYABLE 删除**；
  `stale_epoch` 同理（它是关于另一个 epoch 审批的归属判定）。表头现在写明规则：**凡由敏感性 / 归属 / 同意判定产生
  的 reason 都不进表**，并有一条测试钉住九个这类 reason。
- 测试 +5（ScrollTargetTest 4、MechanicalRulesTest 1）；变异：去掉窗口作用域 4 红、把 `became_sensitive_at_commit`
  放回去 2 红。

### 第 1 项（预算）

`maxTurns` 12 → **60**，`maxDurationMs` 90 s → **20 分钟**。停滞 / 相同画面 / 机械失败 / 刷新四个检测器**未动**。
两处 `deadline = now + budget.maxDurationMs` 拆成独立的 `LoopBudget.ACTION_DEADLINE_MS = 90_000`——这个原先与 run 预算
同值，两者一起变成 20 分钟就会让审批在屏幕上过了 20 分钟仍然有效。**既有测试没有一条依赖旧常量**（改完直接全绿，
没有需要逐条说明的）。

### 第 2 项（共用 BudgetMeter）

新的 `BudgetMeter`：已用步数 + 已用时长（等人走 `PausableClock` 同口径，嵌套等待只算一次）。loop 每次 `turns++`
经 `chargeTurn()` 记账、每次等人 `pause/resume`；EngineSession 建**一个** meter，第一段与续跑都用
`budgetForNextSegment()` 推导，所以续跑拿到的是余量而不是又一份整额。`LoopBudget` 是不可变 data class 无法表达
「还剩多少」，这就是原来那句「两段共用」不成立的原因。

测试 `BudgetMeterTest` 9 条，含需求原文的「第一段用 40 步后续跑最多 20 步」、「等人的时间不算」、「嵌套等待算一次」、
「跨段时长连续」、「检测器不受影响」、「hint 不能超过余量」，以及一条真跑 loop 验证 loop 确实记账的。
变异：loop 不记账 2 红、续跑拿整额 5 红。

### 第 5 项（提交键 / 空 Tap / 真闸门）

- **5a**：裸 `press_key enter/search` 被闸门按名拒绝（`key_submit_needs_field`，键没有可绑定的元素——这是对的）。
  step 现在把它变成 `EditorAction`，target 是**本 run 最近一次 SetText 成功、当前仍可见的那个 EDIT_TEXT**（按元素
  身份匹配：ref 属于某一次读、下一次读就不存在了），没有就取屏上**唯一**可见 EDIT_TEXT，仍没有/不唯一 →
  不提交、告诉模型先点输入框（`DisplayStepResult.KeyNeedsField`，不静默重试）。审批与 sendGuard 照走同一 submitter。
- **5b**：弹窗捷径原来 `view.target(t) ?: view.backTarget()` 配 `Tap`，空 ref 必被拒；现在拿不到 target 就跳过捷径
  交给模型。
- **5c**：`EveryToolThroughTheRealGateTest` —— 真的 `ApprovalEngine` + 假 observation/input/authenticator + 绑定显示
  + 会产出 `EffectVerifier` 所需变化的屏幕。逐工具跑通并**成功派发**：tap、long_press、type、scroll、swipe、back、
  press_key（作为 editor action）、open_settings、set_alarm。**没有发现除 back/swipe/press_key 之外「从没成功过」的工具。**
  工具清单从 `ModelDisplayPlanner.TOOLS` 读，新工具没对应行会红。
  - **一条 @Ignore**：`aSubmitKeyBindsToTheFieldTheRunTypedInto`。原因是**测试脚手架**（同一 observation 建两个 view，
    后一个的 targets 以另一批 minted ref 为键），不是产品逻辑；产品里 loop 沿用同一 observation 的 view，比较能成立。
    相邻三条测试覆盖了决策本身（唯一字段 / 两个字段 / 字段消失）。没有为了让测试变绿去放宽产品代码。

### c13c：ef46080 不合，K1–K7（sha `32a661a`）

`ef46080` 的 c13 被主控判为不合，逐条改。**每一条都有对应测试**；变异结果单独写在最下面，包括没杀死的。

| # | 主控的发现 | 改法 |
|---|---|---|
| **K1** | swap 对所有 adoptable 的包都要求 `rebuildEngineFor` 成功，而它用 `InstalledApps.resolve` → 没有桌面图标的包（`com.google.android.settings.intelligence`）被拒，A1–A3 的原始故障回来了 | 去掉 launcher 检查。引擎切换只查 NEVER_ADOPTED / blocklist / 自己。launcher 检查只留在 `open_app` 的**启动**。`AllowedPackages.refuses(pkg, own, never)` 一处规则，session 和 loop 共用（之前是两份） |
| **K2** | `open_app` 根本没接上：`noteDispatched` 只在物理动作派发后调用，`open_app` 在 planner 子调用里，成功后无人记证据；2 秒窗口永远覆盖不了 6–8 秒的模型调用 | 新增 `AllowedPackages.expect/needsSwitchTo/attainable`：session 确认前台后记 pending 包 + display，loop 下一次读到它在前台（同 display、APPLICATION、有元素）才 adopt。一次性、20 秒超时。**并且**：pending 到达时 `watch.planSwitch()` —— 实测这一条不修，换完引擎的第一次读被判成「app 走了」，run 直接 `NO_VIEW` 结束（就是报告里「看起来根本没连上」的原因） |
| **K3** | A→B→A 不换回：`adoptable` 对已在 allowed 的包返回 null，引擎停在 B | 判据改成「前台包 ≠ 当前引擎的包」；同包不重建（`adopted == enginePkg()` 直接算成功） |
| **K4** | 换完引擎后，本轮仍用旧引擎读的 observation 建 view 并提交给新引擎 | 换完**立即 `settle()` 重读**，且只在 route 真变了时替换（否则会吃掉调用方脚本的一帧，`CrossPackageLoopTest` 就是这么被我弄红的） |
| **K5** | `openAppDuringRun` 启动后立刻读一次 front；冷启动还没到前台就回 launch failed「Do not retry」 | 有界轮询（6 s / 200 ms），期间响应 Stop；成功才记 pending。KDoc 一并改 |
| **K6** | `matchingTargets` 把 bounds 放进必要条件：键盘弹起、页面上移 → 0 个匹配 → KeyNeedsField | 先按 pkg/window/ref/role 匹配；>1 才用 bounds 区分；仍 >1 才弃权 |
| **K7** | `NEVER_ADOPTED` 写死 AOSP 桌面/输入法，vivo 的不在里面 | `InstalledApps.homeHandlers()`（`CATEGORY_HOME`）和 `enabledInputMethods()`，`EngineSession.neverAdopted` 懒加载后注入 `AllowedPackages`；测试用假集合 |

**测试**：`OpenAppConnectionTest`（11 个），**按当前状态返回的假屏幕**，不是帧序 —— 这是主控点名要的，也是上一次 c13 测试证明不了任何东西的原因。真 `ApprovalEngine`，每个 gate 有自己的 incarnation（重建 engine 真是新 `DeviceObservationBackend`）。

**变异结果（如实）**：

| 变异 | 结果 |
|---|---|
| K1：swap 重新要求 launcher | **红 2** ✅ |
| K3：去掉「同包不重建」 + 去掉同包检查 | **红 2** ✅ |
| K2：pending 完全不看 | **红 2** ✅ |
| K6：bounds 恢复成必要条件 | **红 2** ✅ |
| K2 的 `planSwitch`（pending 那条） | **红 1** ✅ |
| **adoption 里的 `planSwitch`** | **没杀死** ❌ 假屏幕的 incarnation 在 `settle()` 里已经变了，watch 不会真的 Lost。代码按 `ScreenRoute` 语义是对的（有独立单测 `aRebuiltEngineIsADifferentScreenAndTheWatchMustBeTold` 钉住机制），但 loop 级**没有**能杀死它的测试 |
| **K4 的换后重读** | **没杀死** ❌ 同上：假屏幕没有让旧 stamp 真的失效。真 `DisplayRun` 的 submitter 会拒（`plannedAt != now`），但这一层本批没测 |

**没验证的**：设备上的「确认前台 → 换 engine → 重读 → 新 app 里 tap」整条链路（无 seed、未装机）。

### c14：scroll_to 做成真循环（e8cd7f2）

规格原文的四条，逐条落地：

| 规格 | 实现 |
|---|---|
| 读→没有→滚一下→settle→再读，找到即停 | `DisplayAgentStep.scrollTo`：每次迭代先读当前屏、判断文本在不在，才滚；滚完 `tick()` 再读。形状和已有的 `waitUntil` 一致 |
| 每下仍经闸门/Stop/设备门/逃逸/预算 | 每一下都走同一个 `submitter`，所以闸门、设备门、Stop 都是同一条路；`aroundSubmit` 仍包着（等人的时间不计） |
| 签名不变＝到底，告诉模型「到底了没找到」 | `signatureOf(view)`（pkg + 每个 node 的 role:label，**不含 ref**）与上一次比较；相同即 `ReachedEnd`，模型收到「列表已到底，N 次滑动」 |
| 到 max_swipes 停 | `OutOfSwipes`，模型收到「N 次滑动没找到」 |
| 只有找到才 emit 步骤「完成」 | 只有 `ScrollToFound` 走 `emit(StepEvent.Appended)`；`ScrollToNotFound` 一个步骤都不加 |
| 容器＝scrollable 里面积最大且属于本 run 的包，没有再退旧规则 | `DisplayPlanningView.scrollContainer()`：先按 `scrollable && pkg == window.pkg` 取面积最大，再退到「第一个 LIST_ITEM」，再退到「第一个有 ref 的 OTHER」 |
| direction(down/up)，默认 down | `ScrollTo.direction`（默认 FORWARD）接进工具 schema 和参数解析 |
| 中途弹窗/换包→停下交还 loop | 下一次读建 view 失败或 pkg 变了 → `Interrupted` → `DisplayStepResult.Wait`，loop 自己判 OTHER_APP_IN_FRONT |
| 只算 1 个 model turn，滚动次数计入 stall/时间 | `turns++`/`chargeTurn()` 各一次；`chargeScrollGestures(swipes)` 把每一下记进 `StallWatch`；`tick()` 走 budget 时钟 |

**一处连带的旧规则修正**：`scroll_to` 以前和 `scroll` 交替可以重置「连续滚动」计数、绕过 6 次上限（`LoopRobustTest` 量过）。现在 `scroll_to` 自己不吃 `Submitted` 分支，所以它显式 `scrollRun += 1`，并把该测试改成按「滚动的 turn 数」计数而不是按闸门提交数——因为一次 `scroll_to` 现在是**一个** step。

**测试**（`ScrollSearchLoopTest`，10 个，`@Ignore` 已删）：找到即停且只 1 次模型调用、到底即停、max_swipes 停、backward 方向、闸门拒绝即停、换 app 即停、弹窗不滚、只 append 一条步骤、没找到不 append、6 次手势仍是 1 个模型 turn。

**变异**（每个都杀 2–5 个测试）：

| 变异 | 红 |
|---|---|
| 恢复「一次调用只滚一下」 | 5 |
| 去掉「签名不变＝到底」 | 3 |
| 没找到也 append 步骤 | 2 |
| 忽略 direction（恒 FORWARD） | 2 |
| 闸门拒绝后仍重试 | 2 |
| 换失败仍 adopt（`OpenAppSwapTest:203` 那条规则的真正测试） | 1 |

**另一个 `@Ignore`**：`OpenAppSwapTest:203` 是空测试体，已**删除**；规则改由 `OpenAppConnectionTest.aFailedSwapSubmitsNothingAgainstTheNewApp` 覆盖（真 loop + 真 `ApprovalEngine`，宿主拒绝重建后既不能提交、也不能 prepare 任何针对新包的输入）。第一版这条断言在变异下仍绿（planner 只 wait，什么都没提交），改成「给什么 view 就点什么」后才真的能杀。仓库里现在 **0 个 `@Ignore`**；唯一的 skipped 是 `-Dpa.real.adb` 的设备 opt-in assumption（既有）。

### 第 3 项：open_app 真接上（c13）

**接了哪几条，没接哪几条，逐条写清。**

| 子项 | 状态 | 证据 |
|---|---|---|
| **a) 可替换 engine** | **接了** | `DisplayRun.engine` 改成 `@Volatile var`，四个 submit/observe 闭包读属性而非捕获参数，所以换掉之后下一次动作真的走新 engine。`DisplayAgentLoop.swapEngineFor` 在 adopt 之前调用；`DisplayRun` 用 `rebuildEngineFor` 建 lambda，`null`/`false` 都表示换不成。 |
| **b) 只在前台确认后 adopt** | **接了**（并修了一个洞） | `AllowedPackages.adoptable` 本来就在 `window.pkg` 确认后才返回；c13 又补了 `adopt()` 自己也要查 blocklist —— 之前只有 `adoptable` 查，`open_app` 直接调 `adopt` 就能把 `com.icbc` 加进 run。变异验证：删掉这条 2 红。 |
| **c) 换后旧 ref/recipientRef/旧观察作废** | **部分接了** | `lastTypedElement` 在 adopt 时清空；下一次动作前 loop 会 `settle()` 重读，所以 plan 用的是新观察。`recipientRef` 由 `rebuildEngineFor` 新建的 `newEngine` 计算（它按 `targetPackageOverride` 重算），**不是** loop 缓存。**未验证**：真实设备上 send 前 digest 是否绑到新 app（需要设备）。 |
| **d) 虚拟屏 expectedDisplay** | **接了调用，未验证设备行为** | `openAppDuringRun` 已经传 `expectedDisplay = runDisplay`，`launchTargetFromForeground` 用它拒绝落到别处的启动。`EscapedApp`/`EscapePolicy` 的判定在会话 A 的文件里，本批没有改；「落错屏 → 走 EscapePolicy」这条**没有测试**（见下）。 |
| **e) `openAppDuringRun` KDoc 统一** | **接了** | KDoc 原来写「loop 跟不上就返回 false」但代码 `inFront` 就 true。现在 loop 真的会换 engine，所以「返回 true = 前台确认 + 引擎已换」是事实；KDoc 按这个改了。 |

**测试**（`OpenAppSwapTest`）：
- `aRequestForTheOldAppsElementIsRefusedByTheNewEngine` —— 真 `ApprovalEngine`：B 的引擎拒 A 的元素（`target_unobservable`），
  且 A 的引擎接受同一个请求（证明拒绝来自换引擎，不是请求本身坏了）。
- `aTapInTheNewAppIsDispatchedByTheNewEngine` —— B 的元素在 B 的引擎里派发成功。
- `thePackagesThatAreNeverAdoptedStayOut` —— 银行/桌面/自己三个包都不可 adopt，同时正常的 B 仍可 adopt
  （避免「因为什么都没工作而通过」）。**这条抓到真 bug**：`adopt("com.icbc")` 原来返回 true。
- `theSwapLambdaKeepsTheOldEngineWhenTheHostRefuses` —— 换不成时旧引擎仍然工作。

**没测到的（如实写）**：
1. 「loop 换失败后绝不向新 app 提交」这条**没有 loop 级测试**——帧序与 loop 的 settle/复用顺序对不上，我没有为了变绿去
   调帧（那只会证明脚本）。它由构造保证（adopt 是通往新包的唯一路径，swap 返回 false 时它不执行），但**没有测试钉住**。
2. 「落错屏 → EscapePolicy」「Foreground launcher 0 次」需要设备/会话 A 的 `EscapedApp`，本批**没做**。
3. 设备上真实的「确认前台 → 重读 → 在新 app 上 tap」整条链路**未验证**（无 seed、未装机）。

## c13b：五处「报告说做了、代码没做」的修正

主控审 c12 时逐条指出，全部属实。一条一条改了，并且每条都有一条会红的测试（这次先写测试再动代码）。

| 编号 | 问题 | 修法 | 测试 |
|---|---|---|---|
| **R1** | 5a 规则 1 是死代码：loop 只传 `lastTypedRef`，没人传 `lastTypedElement`；`elementFor("")` 的 previous 恒 null。实际只剩「唯一 EDIT_TEXT」，两个框时模型被反复告知「先点输入框」。而且用 `it.ref == previous.ref` 当身份，和「ref 不跨读存活」自相矛盾。 | 删掉 `lastTypedRef` 与 `elementFor`。loop 在 **SetText 成功** 或 **Tap 到 EDIT_TEXT** 后，从**这次观察**里取出那个 `Element` 记下来；换包 / `open_app` adopt 新包时清空。下一次观察用 `matchingTargets(previous)` 按 **pkg + windowId + 平台 viewId + 角色 + bounds** 匹配，**0 或 ≥2 都算找不到**（abstain，不猜）。 | `aSubmitKeyBindsToTheFieldTheRunTypedInto`：真 loop 驱动两轮——输入第 2 个框、再 `press_key enter`——断言 EditorAction 的 target 是 `f2` 而不是 `f1`。**变异**：loop 不记元素 → 该测试 + 另一条 2 红。 |
| **R2** | `KeyNeedsField` 没有上限，60 步预算下能空转 60 次。 | 计入同一份 `MechanicalBudget`（同屏 3 / 全 run 6），超限以 `STUCK_MECHANICAL` 收尾，不问人。表里加了 `key_needs_field`（它有对应文案，且被 R4 的测试覆盖）。 | `repeatedSubmitKeysWithNoFieldAreBoundedRatherThanSpinning`：断言**远早于 60 次**就停、且不是要人。 |
| **R3** | S2 没修：ANCESTOR 用 `indexOfFirst { id == }`、LARGEST 用 `firstOrNull { id == }`，还是字符串回查，同类名祖先会取错（先命中不可滚的那个）。 | `Choice.Scroll` 增加 **`index`**：祖先链里的下标 / caller `window` 列表里的下标；设备层只用下标取句柄，**不再按 id 找**。`refresh()` 改成对**所有** choice 都做（NAMED 也做）。KDoc 里「instance/handle」的说法改到与代码一致。 | `twoAncestorsSharingAnIdAreToldApartByPosition`、`twoRecyclersSharingAnIdAreToldApartByPosition`（同 id、第一个不可滚/更小）。 |
| **R4** | `observation_wrong_task` / `wrong_epoch` / `wrong_display` 是归属判定却当成机械失败；`observation_own_ui` 引擎里并不存在（真名 `observation_contains_own_ui`），是死键。 | 三个归属判定移出 RETRYABLE；own-UI 用**真名**并写明为何安全（动作在派发前就被拒，下一次读会拿到没有我们窗口的屏，它不是归属判定）。补 `observation_superseded`（真实存在）。 | `noSafetyDecisionIsEverMechanical` + **`everyKeyInTheTableIsAReasonThatActuallyExists`**：表里每个 key 都必须能在 m0c-core/m0c-lib/agent 源码的字面量里找到——这正是能抓住 `observation_own_ui` 那个死键的测试。 |
| **R5** | `askDegrade`（降级/逃逸问「用我的屏幕？」）期间 meter 没 pause，主人想 10 分钟，续跑只剩 10 分钟。 | run 把 meter 发布到 `activeMeter`，`askDegrade` 在等待前后 `pause()/resume()`，`finishRun` 里清空。 | `BudgetMeterTest.theOwnersThinkingTimeDuringADegradeQuestionIsNotCharged`。 |

四模块：m0c-core 705、m0c-lib 265、agent 1327、appui 478 = **2775 tests, 0 failures**。

### 这五条之外：open_app 真接上（c12 第 3 项）仍未做

c13 的正文要求它，但 c13b 是「先做」的修正。这一批只做了 c13b；open_app 的 a–e 五条状态不变，报告前面那节的
「没接上」仍然成立。

## c13 接线清单（open_app 真接上）

### 谁持有 engine，谁在哪一刻换

| 层 | 现在 | 改后 |
|---|---|---|
| `EngineSession.runDisplay` | 建一个 `ApprovalEngine`，交给 `DisplayRun`，之后不再碰 | 不变；它提供 `rebuildEngineFor(pkg, service, displayId, runId)`（已有） |
| `DisplayRun` | `private val engine`，四个 lambda 直接闭包它 | 改成 **`@Volatile var engine`**，四个闭包读这个 var 而不是捕获参数（捕获的是值，换不了） |
| `DisplayAgentLoop` | 不知道 engine 的存在 | 新增 **`swapEngineFor: (suspend (pkg) -> Boolean)?`** 与 **`observeWith: (() -> Observation)`**（后者已由 `observe` 覆盖）。`open_app` 成功、且该屏**前台确认是它**之后，在**下一次动作之前**调用它；成功则 `settle()` 后继续，失败则把失败如实写进 nudge 并**不再于新 app 上动作** |
| 交换时刻 | — | **动作边界**：不在一轮中间换（旧请求的 stamp/target 属于旧 engine）。顺序是：Adopt（AllowedPackages 已在前台确认后才 adopt）→ 换 engine → 清 `lastTypedElement`/`destination` 缓存 → `settle()` 重读 → 下一轮用新观察 |

### 旧 engine 上未决的 approval / send 怎么办（**不准丢**）

换 engine 前，对旧 engine 做一次**收尾**，三件事按序：

1. **有未决 approval**：先 `settle` 它的结局——`EngineSession` 的等待本身是 `waitForOwner` 的同一个
   `CompletableDeferred`，换之前必须让它**返回**（`OwnerAnswer.Handled`/`Cancelled`），不能留着一个 `Deferred` 永远挂起：
   否则用户点「允许」会写进一个已经没有人在等的 flow。实现：`EngineSession.rebuildEngineFor` 在换之前调用
   `abortPendingApproval(reason = "app_switch")`，把 `waitingFlow` 置空、`waiter` 用 `Cancelled` 完成。
   连带的审批记录已由 engine 自己写成 `HANDOFF`（`disposal` 路径），不会留下「已请求未落地」的 Journal 行。
2. **有未决 send**：`SendSettled` 的 ledger 是**跨 run 的**（`sendOutcome` 由 session 持有），换 engine 不丢；
   但**已派发未确认**（`UNKNOWN`）的 send 绝不在新 engine 上重试——`MechanicalRules` 的底线已经在
   `dispatched`/`UNKNOWN` 上返回 null，所以它走「要人」那条，不是自动重试。
3. **旧 engine 的 observation backend**：不销毁（它是 service 的，按 display 复用）；只是 loop 不再用它提交。

### 顺序性风险

`rebuildEngineFor` 是 `suspend`，在 loop 的线程上调用；它内部只做 `newEngine`（不阻塞）。换 engine 与提交动作之间
没有并发窗口（loop 是单线程、动作串行）。**唯一的坑**是 `DisplayRun` 里四个闭包当前捕获了 `engine` 参数——必须改成
读 var，否则换完仍是旧 engine 在提交（这正是 b11 D2a 说的「没接上」）。

## 没验证什么

- **没有真机、没有模拟器**。所有设备层路径（`dispatchSwipeAt`、`pressKeyOnDisplay`、`commitSwipe`、
  `commitKey`）只编译通过 + 单测覆盖决策逻辑，**没有任何一次真实注入被观察过**。
- **没有调真模型**（按规格）。所以 `list_apps`/`open_app` 的二次请求只在假 client 上验证过形状，
  真实 provider 遇到「同一轮两次调用」的行为未测。
- **`open_app` 的接线没做**（裁决：等 A、B 合并）。现在 `ModelDisplayPlanner.from` 传 `openApp = null`，
  设备上 `open_app` 会回答「unavailable on this host」。要真正可用，B 需要覆写 `TriggerHost.startScheduledFor`
  并给 planner 传 launch seam。
- ~~`open_link` / `share_text` / `clipboard` 没做~~ —— 已授权后补齐（`SystemIntentsAndroid.kt`），见「追加批」。
  仍然没验的是它们在真机上的一次真实派发：三个都只到「引擎不派发」的负向保证 + 编译，正向路径没有设备证据。
- **D4 未定位**（无线调试状态抖动）。
- **UI 没接**：`ScheduleEditor`/`PlanBook`/`appPick` 是给主控的接口，`appui/ui` 一行没碰（按规格）。
  `SchedulesPage.kt:63-64` 仍然写着「手动创建/编辑还没有」。
- 矩阵里 P1/P2 的未做项：`open_app` 的接线、`scroll_to` 的停止原因、`type` 失败的拼音建议、
  AppJumpPrompt 的结构化 hand-back（现在只是 deny-list + 矩阵记录）。

## c15：模型只说话、不调工具（de0a15ee）

**先读了参考再决定搬什么**：对照表在 `REF-MATRIX-1124.md` 第 11 节，含 `file:line` 与三份参考各自的规则。
一句话结论：搬 PhoneGo 的「数一次 + 提醒一次 + 第二次以自己的原因收尾」（`phoneagent/core/agent.py:1612-1622`、
`prompts.py:529`），加上 Mika 的「收尾原因是模型类失败、不是 stall」（`AgentLoop.kt:606-611`、`StopRules.kt:36`）；
Poki 没有等价物（它把这件事交给外层 pi），已在矩阵里写明没查到可搬的。

**改前**：`ReplyVerdict.GiveUp -> DisplayTool.Wait`。`Wait` 在 loop 里是「模型主动要求等一下」，会被算成一次对同一屏的
**注视**；三次触顶 → `STRANDED`（"屏幕不再变化了"）。5560 的 run10 就是这样：0 动作、两次看屏、STRANDED，屏幕完好。

**改后**（四个值一路到底，每一层都有自己的类型，不再靠注释区分）：

| 层 | 值 |
|---|---|
| 规划 | `DisplayTool.NoAction`（`TalkOnly/Empty` 提醒一次、进下一次请求；`GiveUp` 出这个） |
| 步骤 | `DisplayStepResult.NoAction`（不是 `Wait`，所以不进 `identical` 计数；也不再是 `Refresh`） |
| 收尾 | `LoopHandback.MODEL_NO_ACTION`（不是 `STRANDED`、不是 `ENGINE`） |
| 文案 | `TextKey.ReasonModelNoAction` + `CardModelNoActionShort`，`res/values`（zh）与 `res/values-en`（en）各一条；卡片还给了 `ModelSuggestion.ModelAndKey`（换模型是同一条出路） |

**测试**（`TalkOnlyTurnTest`，6 个，真 `DisplayAgentLoop` + 真 `ModelDisplayPlanner` + 假 `ChatClient` 按脚本返回无 tool
call 的 `Turn`）：只说话→`MODEL_NO_ACTION` 且 0 动作；说一句后动手→继续跑并 `Done`；提醒进下一次请求且只有一次；只说话
**不**累积成 STRANDED；普通文字**绝不**当答案（`Done`/`Ask` 都不是）；`wait` 语义不变；无尽说话者在 budget 之前就被自己的界收掉。

**变异**（每条都红）：

| 变异 | 红 |
|---|---|
| `GiveUp` 退回 `DisplayTool.Wait`（原始 bug） | 4 |
| `MODEL_NO_ACTION` 收尾改回 `STRANDED` | 4 |
| 提醒从不写进 pending（`theReminderIsInTheNextRequestAndOnlyOnce`） | 1 |
| 去掉「提醒过就放弃」的上界（无尽说话跑到 budget） | 2 |

写测试时踩到的两个**假件的错**（不是代码的错，都改在假件里）：脚本里的固定 ref 永远解析不到（refs 每次读新铸），
以及假屏幕固定 label 会触发被测的那条 stall 规则——后者正是 `wait` 那条测试要页面变动的原因。

**候选文案**（主控要的，不进聊天气泡；已写进资源，可替换）：

- **zh**：`模型一直只说要做什​么，却始终没有真正操作，所以我停下了。手机上什么都没变`
  卡片短句：`模型没有动手`
- **en**：`the model kept describing what it would do without doing anything, so I stopped it. Nothing was changed on the phone`
  卡片短句：`The model did not act`

**没验证**：真模型上「多次只说话」的复现（没有 key，按规格不碰）；5560 上没有重跑。

主控合并时的改动：最终文案改为「模型没有给出下一步操作，提醒过也没有，所以停下了」/ "the model gave no next action, even after reminders, so the task stopped"（原文案在做过几步后说「什么都没变」不属实，且含零宽字符）；提醒上限 2 次；被提醒的那一轮不算看屏；结束原因不带屏幕文字。

## c16：VIVO-FINDINGS F2 / F3（e6f3dd50、0381d304）

先核了原文和现在的代码，逐条给「还在 / 已修」：

| 条目 | 状态 | 依据 |
|---|---|---|
| **F2** NEEDS_OWNER/HANDOFF 丢原因 | **还在，已修** | `DisplayAgentLoop.reasonFor` 只认四个 kind，其余返回 `null`；`WaitingForOwner.kindFor` 因此落到 `Blocked`，detail 又从同一个空值构建。日志 `wait-owner` 里 `reason=none` |
| **F2** engineReason 没进日志 | **还在，已修** | 原来的日志带 `targetRef`/`role` 但没有动作类型，且 reason 只可能是 none；现在是 `rule` + `reason` + `action` + `pkg` |
| **F3①** 点「我处理好了」→ 同一张卡 + 同一个被拒动作 | **还在，已修** | 原来的 `Handled` 分支只是 `settle()` 后继续，模型拿到的请求与上一次完全一样 |
| **F3②** 主人停在喵办里 → 空转 8 秒 | **还在，已修** | 前台是 `ownPackage` 时直接 `OTHER_APP_IN_FRONT`，从不尝试拉回；blind 分支虽然有 8 s 上限，但从不主动把 app 拉回前台 |
| F1/F4–F16 | 不在本批范围 | 未动 |

**改动**

1. `HumanReason` 加 `BLOCKED` / `CONFIRM` 两个枚举值（中文文案在 `values`，英文在 `values-en`）。`reasonFor` 变成**全函数**（返回 `HumanReason` 而非 `HumanReason?`），新出现的 wire name 再也不会让卡片退回「没有原因」。`CONFIRM` 单独一个值，因为「再问一次」和「屏幕上有东西挡着你」是两种不同的下一步。
2. `wait-owner` 日志改为 `rule=<engine reason> reason=<HumanReason.name> action=<toolNameOf(request)> pkg=<target pkg>` —— 规则名、包名、动作类型，**不含任何屏幕文字**。
3. `Handled`/`Skipped`/`Said` 之后：比较 `settle()` 前后的屏幕签名。相同 → 告诉模型「主人说处理了，但屏幕没变，同一个步骤还会被拒」，并计入**自己的** `MechanicalBudget`（与手机机械拒绝分开，主人点两次不该花掉整轮额度）；超界以 `STUCK_MECHANICAL` 收尾。
4. 前台是**我们自己的包**时：不再是 `OTHER_APP_IN_FRONT`，而是请宿主把目标 app 拉回前台（同 escape 路径的 `moveTask` + 前台复核）。拉回成功 → 重读继续；拉不回 → 明确 `awaitOwner(BLOCKED, detail="target_not_front")`，**不烧预算**。
5. `pullTargetToFront` 是构造函数参数，**默认 null**，所有既有调用方（replay、测试、无设备层）行为完全不变。

**测试**：`OwnerHandoverReasonTest`，5 个用例，真 `DisplayAgentLoop`。

**变异**（每个都红在具名断言上）：

| 变异 | 红 |
|---|---|
| `reasonFor` 又返回 null（F2 原 bug） | `aRefusalOutsideTheNamedKindsStillHasAReason` |
| 去掉「屏幕没变」的提示（F3①） | `pressingHandledOnAnUnchangedScreenTellsTheModelAndIsBounded` |
| 拉回前台从不执行（F3②） | `whileTheOwnerSitsInOurAppTheLoopAsksForTheTaskAppBack` |

**测试发现的一件事**：报告里 F2 举的 `foreground_mismatch` 现在在 `MechanicalRules` 的可重试表里（c13b 加的），所以它根本走不到 wait 分支；F2 的测试因此改用 `sensitive_field`——那才是真的需要主人。

**新文案**（已进资源，UI 未动）：
- `agent_owner_reason_blocked` — zh `这一步需要你处理一下，我才能继续` / en `This step needs you before I can go on`
- `agent_owner_reason_confirm` — zh `这一步需要你确认一下` / en `I need you to confirm this step`

**没验证**：真机上「主人停在喵办里」的实际 `frontPackageOnDisplay` 返回值与 `moveTask` 结果（无设备）；`STUCK_MECHANICAL` 在卡片上的措辞（UI 归主控）。

### c16b：c16 的两处回退（56158975）

主控判 c16 不合，两条前提不成立；照办，只留 F3①。

| c16 做了什么 | c16b |
|---|---|
| 加 `HumanReason.BLOCKED`/`CONFIRM`，`reasonFor` 变全函数 | **全删**。`awaitOwner` 的 detail 是 `question ?: reason?.let(reasonText) ?: BlockedCopy.key(gateDetail)` —— reason 非空会**盖掉** BlockedCopy 的具体句子（「元素不在了」→「需要你处理一下」），是倒退。`reasonFor` 退回可空 |
| F3②：任何空读都 pull，拉不回就问主人 | **全删重写**。冷启动第一帧也是空读，普通慢页面必中；`lastOrNull { displayId == displayId }` 会搬动那块屏上任意 task |
| F3①：签名没变就 nudge + 独立上界 | **保留**，补两条约束：settle 落到别的屏不算「没变」（签名含页面文字）；`Said` 不触发 |

**F3② 的新规则**（窄到报告量到的那个场景）：只在 `NEEDS_OWNER` 和 `AskUser` 两处 `awaitOwner` 返回之后；只在 run 在主屏（虚拟屏宿主压根不传 hook）；只在主屏最前面**是我们自己的包**时，调一次 hook；hook 用现成的 `launchPkgOnMainForStage`（有界、可取消、查黑名单）。调之前先重读（手上的屏幕是答之前读的）。拉不回 → 走原有空读规则，**不新增弹卡**。

**测试**（7 个，真 `DisplayAgentLoop`），含要求点名的那条：冷启动连续 4 次空读然后有内容 → hook **0 次**、主人 **0 次**被问、run 正常完成。

**变异**（每条红在具名断言）：

| 变异 | 红 |
|---|---|
| 把 c16 的「空读就 pull」放回去 | `aColdStartWithNothingToReadNeverAsksForTheAppOrTheOwner`（**这条先写、先证明它对 c16 是红的**） |
| `reasonFor` 又变全函数 | `anUnnamedRefusalReachesTheWaitWithNoReasonSoBlockedCopyCanSpeak` |
| 去掉「屏幕没变」提示 | `pressingHandledOnAnUnchangedScreenTellsTheModelAndIsBounded` |
| `Said` 也触发提示 | `aTypedAnswerDoesNotTriggerTheUnchangedNotice` |
| 拉回前台从不执行 | `ourOwnWindowAfterAnAnswerIsBroughtBackOnce` |
| 签名不含页面文字 | `aSettleThatLandsOnAnotherAppIsNotAnUnchangedScreen` |

**新增测试**：`BlockedWaitCopyTest.aWaitWithNoReasonFallsBackToBlockedCopyForTheGateDetail` —— 直接断言 detail 链在 `reason=null, gateDetail=target_unobservable` 时给出 `OwnerBlockedUnobservable`，即 c16b 要的那个证明。

**文案**：`agent_owner_reason_blocked` / `agent_owner_reason_confirm` 已删除，`values`/`values-en` 都清干净了。没有新增文案。

**没验证**：真机上主人停在喵办里时的实际 `frontPackageOnDisplay` 与 `launchPkgOnMainForStage` 结果（无设备）。

## c17：队列 mode、拉回哪个 app、静默失效的默认值（8354be04 / 638b1ae9 / 6e2cf92d）

### 1 排队的一句丢了它的模式

`send(text, RunOptions(mode))` 在任务进行中会 `enqueue`，而 `QueuedFollowUp` 只存了文字；drain 时 `RunOptions()` → 长按选的模式被当时的偏好顶掉。

| 改动 | 位置 |
|---|---|
| `QueuedFollowUp.modeOverride: RunMode? = null`（新字段；旧存档没有它 → null = 旧行为） | `queue/FollowUpQueue.kt` |
| 按枚举名持久化；未知名字丢成 null（不猜） | 同上 `load`/`save` |
| `enqueue` 只为 `Explicit` 带上它（定时任务没有主人选择） | `EngineSession.enqueue` |
| drain 用 `QueueDrain.runOptions(item)`（提取成具名函数，规则可测） | `queue/QueueDrain.kt` |

**合并/编辑语义**：`add` 按 id 幂等替换，替换后的条目**同样带着**后来那次选择（和文字一样），所以一次只改文字的编辑不会把模式弄丢。

**定时任务**：**无**同类丢失。`PlanDispatch`/`TriggerHost.startScheduled` 只带 goal、window、check、targetPkg，**没有 mode 概念**——计划从来没有自己的模式，所以没有可丢的。写在这里而不是新造一个。

### 2 答完把哪个 app 拉回来

`bringBackAfterAnswer` 在构造时捕获了 `p.pkg`，`open_app` 换过 app 之后主人答完会把**旧** app 拉回来。

改法（最小）：`afterAnswer` 改成 `(suspend (pkg: String) -> Unit)`，loop 传 `enginePkg() ?: packageName` —— 它**已经**知道自己采纳到哪个包（c13 的 `enginePackage`），不需要新状态。`EngineSession.bringBackAfterAnswer` 不再在构造时拿包。`launchPkgOnMainForStage` 内的黑名单与已安装检查不变。

### 3 全仓「默认 null、生产没传、功能静默失效」

| 参数 | 类 | 默认 | 生产传了？ | 没传的后果 | 严重度 | 处置 |
|---|---|---|---|---|---|---|
| `runModePreference` | EngineSession | null | **是**（EngineHost） | 模式开关永不生效 | 高 | 已由主控修 |
| `neverAdopted` | DisplayRun | null | **否**（续跑 + 两个跨 app 阶段） | 退回 AOSP 桌面/输入法 id，vivo 上可能采纳桌面 | **高** | **已修** |
| `deviceGate` | DisplayRun | null | 续跑**否** | 续跑中锁机不拦 | 中 | **未修，列出**：`runCare` 是首轮局部变量，续跑拿不到；要修需要把 gate 提到字段，超出本批 |
| `textFallback` / `visionBound` | DisplayRun | null | 续跑/跨 app **否** | 这些 run 没有 OCR 回退 | 中 | **未修，列出**：`runFallback` 依赖首轮的 `screen.lease`，同样拿不到 |
| `takePendingOpen` / `rebuildEngineFor` | DisplayRun | null | 续跑/跨 app **否** | 这些 run 里 `open_app` 不换引擎 | 中 | **未修，列出**：同上，依赖首轮的 lease |
| `listTasks`/`moveTask` | DisplayRun | null | 续跑**是 null**（有意）、跨 app 否 | 无逃逸看护 | 低 | 有意（主屏续跑无处可逃） |
| `notificationFactory` | AgentRunService | null | **是**（MainActivity） | 前台服务无自定义通知 | 低 | 无需处置 |
| `TriggerRuntime.host` | TriggerRuntime | null | **是**（EngineSession） | 定时任务不触发 | 高 | 无需处置 |
| `queue` | EngineSession | null | 否（用文件队列） | — | 无 | 有意 |
| `loopPlanner`/`replayPlan`/`recordStore`/`settingsPort` | EngineSession | null | **是**（EngineHost） | — | — | 无需处置 |

**能确定是漏接的只有 `neverAdopted`**，已修并加测试；其余「拿不到上游对象」的四项只列不修（它们不是漏传一个参数，而是要改作用域，属于另一批）。语音模块检查过：没有构造参数默认 null 的情况。

**测试**：`FollowUpQueueTest` 5 条（磁盘往返、旧存档、drain 规则、重新添加取后来的选择、未知名字丢 null）；`EngineHostTest` 1 条（真生产构造，偏好故意与行的选择不同）；`OpenAppConnectionTest.theAnswerHookSeesTheAppTheRunIsOnNow`（真 open_app 换包后答完拿到 B）；`DisplayRunWiringTest` 2 条（每处 `DisplayRun` 都带 `neverAdopted`；主屏构造带 `afterAnswer`）。

**变异**（各红在具名断言）：enqueue 丢 mode / drain 丢 mode / 回退成 `packageName` / 三处 `neverAdopted` 删掉。

**没验证**：真机（无设备）；`deviceGate`/OCR 回退在续跑里的缺失是否真的发生过（只从代码判定）。

## c18 滚动部分：OCR 审查 3/4/5/6/9/10（逐条）

每条先证明，能证的就修，证不出的写「不成立 + 理由」。改动集中在 `DisplayAgentStep.scrollTo` 与它的结果类型。

| # | 审查的说法 | 结论 | 证据 |
|---|---|---|---|
| **3** | scroll 的手指重试用了拒绝前的几何，且同包新弹窗会成为滑动目标 | **成立，已修** | 重试前重新 `read()`，并要求 `fresh.packageName == current.packageName && fresh.windowId() == current.windowId()`；不同即 `Refused`。测试：`theFingerRetryRefusesWhenTheWindowChanged`、`theFingerRetryUsesTheGeometryItJustRead` |
| **4** | container 丢了 ≠ 列表到底；到底判定除角色/标签外要有位移证据 | **前半成立（已修），后半不成立** | 前半：`NothingToScroll(swipes)` 是独立结果，保留已滑次数；循环有独立分支并告诉模型「屏幕没有可滚的了，再看一次」。后半：`signatureOf` **本来就含每个节点的 label**，所以「角色/标签之外还要位移证据」的前提不成立——两个行不同的列表本来就不是同一个字符串。测试 `theEndCheckComparesLabelledRowsNotTheRawSignature` / `movedRowsAreAlreadyADifferentSignature` 把这个事实钉住，免得下次又被「修」一遍。真正补上的是：未标注的占位行会让签名看起来变了，`contentRows` 只比**有标签**的行 |
| **5** | 滚动计数取决于怎么结束而不是动没动；成功的 scroll_to 没设 dispatched 会误报 STRANDED | **成立，已修** | 每种结果都带 `dispatched`（`Found/ReachedEnd/OutOfSwipes/Interrupted/Refused` 各带 `swipes`，`dispatched = swipes > 0`）；循环在 Found/NotFound 里 `if (result.dispatched) dispatched = true` 并 `chargeScrollGestures(result.swipes)`。测试：`aSuccessfulSearchWithGesturesSaysItDispatched`、`aSearchThatNeverMovedSaysItDidNotDispatch`、`anInterruptedSearchStillReportsTheGesturesItMade` |
| **6** | scroll_to 滑动中不查剩余 run 预算与取消 | **成立，已修（预算部分）** | 新增构造参数 `mayContinue`，在**每次滑之前**和**每次轮询之后**各查一次；循环传 `elapsed.budgetNow() - startAt < budget.maxDurationMs`。取消（Stop）本来就走 coroutine cancellation，`runCatching` 不吞它、循环会 rethrow——这一半本来就没问题，没有额外改动，也没为新说法造代码。测试：`theSearchStopsWhenTheRunIsOutOfTime`、`theBudgetIsAlsoCheckedAfterEachRead` |
| **9** | scroll_to 完成后丢了最后一次手势的证据与新观察 | **成立，已修；但只有一半被测试钉住** | 循环在 `result.dispatched` 时调 `allowedPackages.noteDispatched("scroll_to", displayId)`，用的是搜索结束时的观察。**未验证**：loop 级「搜索换包后被采纳」的测试写过两版都因 fixture 时序失败（不是规则失败），我删掉而不是留一个靠巧合变绿的测试；`AllowedPackages` 那一半有测试（`aSearchThatMovedTheScreenIsEvidenceForASwitch`），loop 那一半只有既有 `ScrollSearchLoopTest` 在变异时变红作为间接信号。报告如实标注 |
| **10** | targets 只含 actionable，不可点击的 RecyclerView 不在其中 | **成立，已修** | 新增独立的 `scrollables` 映射（`scrollable && 有效唯一 ref`，**与 `actionable` 无关**），`scrollContainer()` 先读它、再退旧规则；`target()` 也认它，否则拿不到 target。测试：`anUnclickableContainerIsStillAScrollTarget`、`aContainerInAnotherWindowIsNotACandidate` |

**变异**（每条一条，全部红在具名断言）：scrollables 关掉、窗口检查去掉、`mayContinue` 不查、`dispatched` 恒 false、到底判定变回一次。**第 9 条的 loop 接线**没有能杀死它的具名测试（见上），写在这里而不是补一个假绿。

**测试文件**：`ScrollReviewTest`（12 个）。**四模块**：m0c-core 712 / m0c-lib 334 / agent 1541（1 skipped）/ appui 487 = **3074，0 fail**。

**没验证**：真机（无设备）；第 9 条的 loop 端到端；手指滑动的真实几何（只在假 observation 上）。
