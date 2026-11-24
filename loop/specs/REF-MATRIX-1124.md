# 对照矩阵（TOOLS-1124 §1）

基线 `ui/walk-1120` @ `3bab1d8`，本 worktree `37chengshan/tools-1124`。参考仓库的 commit 见下表，
所有参考行号都在这几个 commit 上核对过。

| 参考 | 路径 | commit | licence |
|---|---|---|---|
| Mika | `/Users/cc/code/esp32/refs/mika` | `6408516c6639e474fbd9953be4c4bf7f0e21b763` (2026-11-20) | Apache-2.0 |
| PhoneGo | `/Users/cc/code/esp32/refs/phonego` | `fd08dc8b43e9857f02ba429c9aeb5a2150f9451e` (2026-11-20) | MIT |
| Poki iOS | `/Users/cc/code/esp32/refs/poki-latest` | 无 git 元数据（工作副本） | AGPL-3.0 |

优先级：**P0** 现在就在 vivo 上出错 / **P1** 影响绝大多数任务 / **P2** 体验 / **P3** 不做。
「搬」= 移植逻辑并写明来源；「改」= 只借结论、自己写；「不做」= 有理由地不跟进。

---

## 1 模型工具全表

我们的工具是 `agent/.../display/ModelDisplayPlanner.kt:402-452` 的 `TOOLS`（16 条）和
`ModelDisplayPlanner.kt:391-400` 的 `VISION_TOOLS`（3 条）。`DisplayAgentStep.kt:554-820` 是执行体（`run()` 在 554）。

| 能力 | 我们 file:line | Mika file:line | PhoneGo file:line | Poki file:line | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|---|---|
| 列已装应用 | 无（只有提示词里的静态列表 `LlmPlanner.kt:32-49`） | `cap/phone/AppTools.kt:36-72`（`phone_list_apps`，带 `user` 区分分身） | `core/agent.py:141` 只有 `launch` 按名字解析 | `agent/task-runner.mjs:20,230`（`list_apps`，必填 query，最多 10 条） | 模型无法在任务中途问「装了哪些」；C6 的根因之一 | **搬**：`list_apps(query?)`，返回 name+package；无 query 时给全表 | P0 |
| 中途打开另一个 app | 无（`ModelDisplayPlanner.kt:374-382` 注释明确排除） | `cap/phone/AppTools.kt:74-142`（`phone_launch_app`，`cold`/`user`/`wait`） | `core/agent.py:141`（`launch`）、`2175-2260` 有 singleTask 拒绝与 `_launch_grace` | `agent/task-runner.mjs:20`（`launch_app`）、`fast/run.mjs:49` | tt 2026-11-24 同意任务中途开另一个 app（同一块屏） | **搬**（Mika 的参数校验 + PhoneGo 的 singleTask 结论）：`open_app(package, cold?)`；`InstalledApps.resolve` 校验；必须在**任务自己的 display** 上启动 | P0 |
| 按 ref 点击 | `ModelDisplayPlanner.kt:408` | `uistate/tools/Tap.kt:39-90` | `core/agent.py:2167-2185`（坐标 + `_confirm_spending`） | `task-runner.mjs:20` | 无差距 | 不动 | — |
| 按识别行点击 | `ModelDisplayPlanner.kt:403-407` | `uistate/tools/Tap.kt:49-120`（`LOCATED_REF` 在 77） | `core/agent.py:125-130`（`tap_text`） | `task-runner.mjs`（`tap_text`） | 无 | 不动 | — |
| 输入 | `ModelDisplayPlanner.kt:409` | `uistate/tools/TextTools.kt` | `core/agent.py:2201-2255`（`input_text` 失败 → 建议拼音） | `task-runner.mjs:20`（`fill`/`type_text`） | PhoneGo 的「输入框不是无障碍框」降级建议我们没有 | **改**：type 失败时把「换拼音再点建议」写进 nudge | P2 |
| 长按 | 无工具（`ActionParams.LongPress` 已存在于 `contracts/Action.kt:61-75`，`DeviceBackends.kt:359-362,561-576` 也实现，但没有模型工具） | `cap/phone/PhoneAdvancedTools.kt:275`（`phone_gesture`） | `core/agent.py:127-129,2187`（`long_press`） | `task-runner.mjs:25`（`long_press`） | 长按是列表行菜单的唯一入口，模型现在只能点 | **搬**（Mika 的「敏感目标拒绝长按」结论已在 `DeviceBackends.kt:359-362`）：新增 `long_press(ref)`；敏感目标由 gate 拒绝 | P1 |
| 滑动 | 无（只有 `scroll(ref)` 走 `ACTION_SCROLL_FORWARD`，`DisplayAgentStep.kt:723-740`） | `uistate/tools/ScrollTools.kt:28-70,72-100`（`scroll` 四方向 + `swipe` 起点终点） | `core/agent.py:127-129,2189,3137`（`swipe` 相对坐标） | `task-runner.mjs:20`（`scroll`/`swipe`） | 横滑（翻页、左滑删除菜单）完全做不到；`scroll(ref)` 在某些 app 的 `RecyclerView` 上无效 | **搬**（Mika 的四方向语义 + PhoneGo 的 duration 参数）：`swipe(direction|from/to)`；一律走 gate 的 `TAP_XY` 路径 | P1 |
| 按键（回车/搜索/返回） | 只有 `back`（`ModelDisplayPlanner.kt:411`） | `uistate/tools/KeyTools.kt:34-52` + `uistate/PressKeys.kt:7-30`（白名单 18 键，`BY_NAME` 在 8-14） | `core/agent.py:1014`（`press_key("ENTER")`） | `task-runner.mjs:20`（`press_key`） | 搜索页只能点放大镜；`IME_ACTION` 那条路（`DeviceBackends.kt:363,588-616`）只有 EditorAction 用 | **搬**（Mika 的白名单，**去掉** Home/最近任务/音量——那些作用于整台手机）：`press_key(key ∈ {ENTER, SEARCH, BACK_ISH…})` | P1 |
| Home | 无 | `PressKeys.kt:8-12` 注释明确**拒绝** Home | `core/agent.py:141,2226`（`home`） | `scripts/self-chat.mjs:74`（`system_gesture go_home`） | 我们 `ActionKind` 里没有 HOME；全局 Home 会把前台 app 踢走 | **不做**（本轮）：`open_app` + `back` 已覆盖任务内导航；全局 Home 需要新的物理原语与权限判定，收益低于风险 | P3 |
| 列表滚动到某处 | `scroll_to`（`ModelDisplayPlanner.kt:413-417`，循环在 `DisplayAgentStep.kt:648-672`） | `cap/phone/PhoneAdvancedTools.kt:31-91`（`phone_find`，带 `stoppedBecause`） | 无（模型自己 swipe） | 无 | Mika 会报告**为什么停**（`scroll_limit`/`content_unchanged`/`app_switched`） | **改**：`scroll_to` 结果里带上停止原因，而不是只有 GaveUp | P2 |
| 打开链接 | 无 | `cap/phone/OpenLink.kt:26-67`（`deepLinks` 开关 + `LinkPolicy`） | `core/agent.py:127-135`（`web_open` 内置浏览器） | 无 | 「打开某条通知里的链接」做不到 | **搬**（做成 `SystemIntent.OpenLink` 变体，走 OUTWARD_INTENT 审批）：`open_link(url)` | P1 |
| 分享文字 | 无 | `cap/phone/AppTools.kt:193-235`（`phone_share_text`，ACTION_SEND，**不发出**，只开分享页） | 无 | 无 | 「把这段发到微信」现在要模型自己找分享入口 | **搬**（同上，`SystemIntent.ShareText`）：`share_text(package, text)` | P1 |
| 剪贴板 | 无 | 无（`ReadScript.kt:89` 把 `clipboard` 列为 DENIED） | 无 | 无 | 读：无需求。写：`paste` 类输入框需要 | **改**：只做**写**（`clipboard(text)`），且走审批（裁决 §2 要求）；读不做 | P2 |
| 关闭挡路弹窗 | `m0c-lib/.../display/PopupDismiss.kt:32-160`，接线在 `DisplayAgentLoop.kt:689-731` | `general/HandleObstacle.kt:22-46`（只出提示，不点） | 无 | 无 | 我们已有自动关闭（W1c），但**词表没有「以后再说/跳过广告/×」的变体覆盖**，且只在 `textLines.isEmpty()` 的树上跑 | **改**：扩词表 + 把「×」图形按钮判断写进 `PopupDismiss`（见 §2.4） | P0 |
| 视觉定位 | `ModelDisplayPlanner.kt:391-400` + `VisionFallback` | `uistate/tools/VisionTools.kt` | 无 | 无 | 无 | 不动 | — |
| 系统动作 | `set_alarm`/`set_timer`/`add_calendar_event`/`open_settings`（`ModelDisplayPlanner.kt:423-442`） | `cap/phone/SystemActionTools.kt:57,113,146,166,210` | 无 | 无 | 我们有，且比 Mika 多了 `skipUi` 语义 | 不动；**加** `open_link`/`share_text` 两种 | — |
| 问人 | `ask_user`（`ModelDisplayPlanner.kt:444`） | `general/…` + `TaskState.WaitingInput` | `core/agent.py:127-135`（`ask_user`） | `task-runner.mjs:20`（`ask_user`） | 我们有（W2a 等待语义） | 不动 | — |
| 需要验证 | `need_verification`（`ModelDisplayPlanner.kt:445-449`） | `general/HandleObstacle.kt`（`kind=captcha`） | `hand_over` | `handle_alert` | 我们有专门的 reason | 不动 | — |
| 结束 | `done` | `end_not_done`/`finish` | `finish` | `finish_task` | 无 | 不动 | — |
| 明确「办不到」 | 无 | `end_not_done` | `hand_over` | `finish_task(success=false)` | 我们只能 `done` 或 `ask_user` | **不做**（本轮）：`done` 带上答案已经足够 | P3 |

**结论**：§2 要补的高优先级是 `list_apps`(P0) / `open_app`(P0) / `long_press`(P1) / `swipe`(P1) /
`press_key`(P1) / `open_link`(P1) / `share_text`(P1) / `clipboard`(P2)；`home` 判为不做。

---

## 2 任务卡 / 提问 / 排队

| 项 | 我们 file:line | Mika file:line | PhoneGo | Poki | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|---|---|
| 任务卡 | `appui/.../ui/TaskCard.kt:102-260`（Poki iOS `TaskCard.swift` 移植） | `capsule/CapsuleCardContent.kt`、`CapsuleCardModel.kt:167` | — | `desktop`/`agent`（`Chat/TaskCard.swift`） | 卡在，但 `Ask` 钉在消息上方（H11） | 主控做，列此待验 | P1 |
| 步骤三态 | `TaskCard.kt` 里步骤是一行行文本 | `capsule/CapsuleCardContent.kt` | — | — | H5/H12：空心圆圈当成单选 | 主控做 | P1 |
| 提问（WaitForOwner） | `agent/.../WaitingForOwner.kt:17-128`（`waitKey`/`kind`/`actions`），消费在 `DisplayAgentLoop.kt:876-905` | `core/agent/TaskState.kt:51`（`WaitingTakeover(reason,message,item,amount,address)`）、`UserExchange.kt:140` | `ask_user`/`hand_over` | `task-runner.mjs` `ask_user` | **VIVO F2**：`NEEDS_OWNER` 分支 `question=null`，reason 只认 4 种 → 卡片只有「这一步要你来」 | 会话 B 修（记录在此） | P0 |
| 排队 | `agent/.../queue/FollowUpQueue.kt:1-70`（Mika 移植） | `task/FollowUpQueue.kt` | — | `routes.mjs:240-312`（`current`/`pending`/`readback`） | H7/H9：没有任务在跑也排队；等回答时新话被当排队 | 会话 B 修 | P0 |
| 队列可撤可改 | `QueueTray.kt:53-120`（`onCancel`/`onClear`） | — | — | `desktop` queue | 有撤回，无编辑 | 主控做（低） | P2 |

---

## 3 悬浮胶囊

| 项 | 我们 | Mika | Poki | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|---|
| 胶囊 | `appui/.../ui/LiveWindow.kt:116,187-191,237`（`LiveCapsule`，`collapsed` saveable） | `capsule/CapsuleContent.kt`、`CapsuleDock.kt`、`CapsulePreviews` | — | F1：**前台任务里悬浮球根本不出现**（`BallApprovalUi.showStep` 无调用者；`LiveOverlay` 要求有 VD 画面） | 会话 A/B 修（`LiveOverlay` 在无帧时也出现占位，见 H4） | P0 |
| 胶囊状态 | `LiveWindow.kt:77-85`（holding = 任务结束但 app 还开着，G6） | `capsule/CapsuleModel.kt:206,372`（按 `TaskState` 分阶段） | — | 我们只有 running/holding | 主控做 | P2 |

---

## 4 小窗与全屏查看

| 项 | 我们 | Mika | Poki | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|---|
| 小窗 | `LiveWindow.kt:191`（`LiveMiniWindow`） | `capsule/CapsuleCardContent.kt` | `desktop` viewer | D1 花屏 = stride（**已修** `m0c-lib/src/main/helper/com/pocketagent/helper/Main.java:350-394`） | 已验证 | — |
| 全屏 | `LiveWindow.kt:190`（`onOpen`/展开） | `CapsuleControls.kt` | — | 无 | 不动 | — |
| 任务结束后留着 | `agent/.../display/LingeringScreen.kt:29-213`（G6/D5） | — | — | H4：第二次起无帧 → 不显示 | 会话 A 修「无帧也占位」 | P0 |

---

## 5 模式与降级

| 项 | 我们 | Mika | PhoneGo | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|---|
| 三模式 | `agent/.../RunOptions.kt:4-75`（`RunMode`、`VirtualFailureDecision`、`ForegroundFallback`） | `device/…`（`quitRequested`） | `TaskDisplay`/`LaunchVerify` | F5：Auto+聊天可见 `SayThenOpen` **不问就上主屏**；ENGINE-1124 已要求删掉 | 会话 B 按 ENGINE-1124 §1 做 | P0 |
| 降级原因 | `RunOptions.kt:8-17`（`VirtualFailure` 枚举） | — | — | 没有 `ScreenStatus`/`DegradeCause` 契约 | 会话 B 做契约（`loop/specs/MODE-CONTRACT-1124.md` 已存在） | P0 |

---

## 6 定时任务页

| 项 | 我们 | Mika | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|
| 列表/暂停/立即运行/删除 | `appui/.../ui/SchedulesPage.kt:69-105`、`agent/.../trigger/TriggerRuntime.kt:83-100,593-607` | `ui/PlansScreen.kt:68-200` | **没有手动新建/编辑**（`SchedulesPage.kt:63-64` 注释承认） | §3 做逻辑层（`PlanDraft`→校验→保存）+ 主控接界面 | P0 |
| 编辑器 | 无 | `ui/PlanEditorDialog.kt:96-320`（新建/编辑共用草稿，预览用 `editedTrigger`） | 缺整个编辑器；`PlanDraft`/`PlanValidation` **已存在**于 `m0c-core/.../trigger/PlanEditor.kt:15-241` | §3 补：`ScheduleEditor`（无 Compose 的门面）+ 可搜索 app 列表 | P0 |
| 预览三次 | `ScheduledTasks.upcomingTimes`（`TriggerRuntime.kt:88`）+ `upcoming()`（`Triggers.kt:309-332`） | 编辑器和列表都用 `upcoming` | 已有；缺「草稿态」预览（保存前） | §3 补 `PlanDraft` 级预览 | P1 |
| 复制 | 无 | `PlanEditorDialog.kt:166-190`（`toCopyPlanDraft`，改名 + 停用） | `toCopyPlanDraft` 已在 `PlanEditor.kt:110-140`，但**没有调用者** | §3 接上 | P1 |
| 迁移 | `TriggerCodec.kt:38-56`（缺字段=默认值） | 主文件 + `.conditions` sidecar | 我们单文件、无旧版本，`VERSION=1`；`PlanDraft` 新增字段全部有默认值即可 | §3 保留「缺字段=默认」并加测试 | P1 |

---

## 7 设置 / 通知

| 项 | 我们 | Mika | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|
| 设置页 | `appui/.../ui/Settings.kt:58`（14 个 `SettingsPage`） | `ui/AdvancedSection.kt` 等 | 无结构性差距 | 不动 | — |
| 定时任务入口 | 抽屉内一行（`Drawer.kt:314`），E1 要求侧栏独立入口 | — | 主控做 | P1 |
| 通知 | `AgentRunService.kt`、`TriggerRuntime.kt`（reminder channel） | `PairingNotifier.kt`、`SystemStatusMonitor.kt` | D2 配对通知 4711 已显式 `cancel`（`m0c-lib/.../display/PairingForegroundService.kt:281-302,366-383`） | 已验证 | — |
| 诊断 | `m0c-lib/.../display/VdDiagnostics.kt:1-63`（D3 写入者已补） | — | 无 | 已验证 | — |

---

## 8 VIVO-BUGS-1123 C1–C7 / D1–D5 是否真修

对照代码，不看历史报告。

| # | 结论 | 证据 |
|---|---|---|
| C1 会话历史 | **已修** | `EngineSession.kt:1206` 传 `ConversationHistory.block(recent(...))` → `LlmPlanner.kt:132-150` 作为**独立 context 消息**（不进 cache prefix） |
| C2 静音提示 | **部分修** | `m0c-lib/.../care/Audio.kt:249,259,273,438-445` 仍会返回 `OriginalUnknown`/`Unparsable`；提示频率由 `MuteNoticeBook` 控制（提交 `4399b15` 在兄弟 worktree，**本基线未含**）。本 worktree 的 `EngineSession.kt` 里没有「只在第一次提示」的实现 → **在 ui/walk-1120 上仍每次都说** |
| C3 微信 0 节点 / OCR 兜底 | **未修（在 A 的范围）** | `EngineSession.kt:2067-2101` 传了 `textFallback`，但 vivo 上静态截图失败（H3）→ `ocr-fallback outcome=no_capture`。修在 VD-1124 §4 |
| C4 淘宝查不到 | **已修** | `LlmPlanner.kt:22-49` 去掉了 40 行上限，`installedAppLines` 全量 + 稳定排序 |
| C5 只能操作 M0 Inbox | **设计如此，未改** | `EngineSession.kt:247-290` 的 `sendGuard` 用 `SendWiring.guard`；`AppBlocklist` 仍在 `EngineSession.kt:3183`。tt 要求能用微信 = 需要改 `SendGuardOptions.requireProvenConversation` 的 app 白名单 → **未做** |
| C6 「能看到多少 App」 | **部分修** | 提示词侧全量已修（C4），但模型**没有工具**在任务中途列 app（§1 第 1 行）→ §2 补 `list_apps` |
| C7 多轮上下文 | **已修** | 同 C1（`EngineSession.kt:1206`）+ `openOnAgentScreen`（`EngineSession.kt:1213-1216`，G6） |
| D1 虚拟屏花屏 | **已修** | `m0c-lib/src/main/helper/com/pocketagent/helper/Main.java:350-394`（`FrameCopy.isTight` + 逐行拷贝 + stride 变化记录） |
| D2 配对通知不消失 | **已修** | `PairingForegroundService.kt:281-302`（`stopForeground` 后显式 `cancel(ID)`）、`:366-383`（终态时 `nm.cancel`） |
| D3 诊断全是「—」 | **已修（有写入者）** | `m0c-lib/.../display/VdDiagnostics.kt:1-63` 定义 `Diag` 与写入 API。**未验证** vivo 上是否真的每秒更新（没跑真机） |
| D4 无线调试状态抖动 | **未查到** | `appui/.../ui/VdPages.kt:124-176` 只渲染 `DebugConnectionState`；抖动来自 `VdLink`/`DebugConnectionState` 的刷新时机，本次未定位到具体代码 |
| D5 任务结束浮窗消失 | **已修** | `agent/.../display/LingeringScreen.kt:29-213`（keep/reuse/release 三条规则）；H4 的「第二次起无帧不显示」仍待会话 A |

---

## 9 vivo 的 AppJumpPrompt（「允许打开」弹窗）

**现状（先说明，不动手）**：vivo 在 `am start` 别的 app 时弹「允许喵办打开 XX 吗？」，这是系统层的
`AppJumpPrompt`。我们的代码里**没有任何**针对它的处理：`grep -rn "AppJumpPrompt|允许打开"` 无结果；
`PopupDismiss`（`m0c-lib/.../display/PopupDismiss.kt:32-160`）的词表里有 `以后再说/取消/跳过`，**没有**
「允许」——所以即使弹窗出现，也不会被自动点掉，任务会停在 NEEDS_OWNER（VIVO F2/F3，用户点「我处理好了」
后又被拒一次）。

**建议（不自动点「允许」）**：把它归到 `WaitingForOwner.Kind.Blocked`，detail 写清「系统在问要不要允许
打开 XX」，由人决定。理由：点「允许」等于代替主人给一次跨 app 跳转授权，属于「越过用户授权的边界」，
与 `SensitivityRules` 的 OUTWARD_INTENT 同一类。真机结论见
`/Users/cc/code/pocket-agent-int/loop/specs/VIVO-FINDINGS-1123PM.md`（F3）。

---

## 10 弹窗关闭（§2.4，主控 11-24 追加）

| 项 | 我们 | Mika | 差距 | 建议 | 优先级 |
|---|---|---|---|---|---|
| 广告/升级/引导弹窗 | `PopupDismiss.kt:32-160` | `general/HandleObstacle.kt:22-46`（只给提示） | 词表缺「以后再说/跳过广告/暂不需要」的变体；**「×」是图形按钮，没有文字** | §2.4：扩词表 + 加「×」的图形判定（`contentDescription` ∈ {close, dismiss, 关闭, ×} 且尺寸 < 屏幕 10%）+ 绝不点 `立即升级/同意/支付/立即安装` | P0 |
| 只在有树时才关 | `DisplayAgentLoop.kt:689`（`view.textLines.isEmpty()`） | — | 截图型页面（微信）没有树 → 不关 | §2.4：视觉兜底页也要能关（用 `locate` 找 ×） | P1 |

## 11 「只有文字、没有 tool call」的轮（c15，主控 11-24 追加）

对照三份参考对「模型这一轮只说话、不调工具」的处理，以及我们改前/改后的规则。

| 参考 | 位置 | 规则 |
|---|---|---|
| **PhoneGo** | `phoneagent/core/agent.py:1612-1622`（`if not action:` 分支）<br>`phoneagent/core/llm.py:142-152`（`calls` 为空则回 `Choice(text=...)`）<br>`phoneagent/core/prompts.py:529-531`（`EMPTY_NOTICE`） | 这一轮既没有 tool call、也没有能解析出的动作：`empty_nudges += 1`，第一次把 `EMPTY_NOTICE`（"Your last turn contained neither a function call nor an answer. Call exactly one function now; to answer the user, call finish(message=...)."）放进下一轮；**第二次**就 `return self._result(False, "", "empty_reply: the model neither acted nor answered", round_no)` 结束。计数器在拿到真动作后清零 |
| **Mika** | `core/src/main/kotlin/com/wangzan101/mika/core/agent/AgentLoop.kt:606-611`<br>`.../TurnPolicy.kt:44-45`（`afterEmpty`）<br>`.../StopRules.kt:36`（`noAnswer`） | 文字为空或被 `MaxTokens` 截断：`TurnPolicy.afterEmpty(emptyNudged, ...)` 返回 null（已提醒过）就 `StopRules.noAnswer()` → `Failed("模型停止了操作,没有给出回答。", FailKind.Model)`；否则提醒一次并 `continue`。**它的收尾不是"屏幕卡住"，而是模型类的失败**，和 PhoneGo 同构 |
| **Poki** | `native/ios-app/Poki/Chat/PiLoop.swift:141-196`（注释：「pi's loop until the model answers without tools」） | 没有自己的等价物：loop 交给 pi 的 agent，pi 在「没有 tool call」时视为任务结束，由 `finish_task` 的 verdict 决定成败；`PiLoop` 只在 `gate.stopped` 时给出 `overTurns/stuck/stopped`。**它的 `acted: toolCalls > 0`（ChatModel.swift:888）只用于 Live Activity 的措辞**，不是收尾原因 |

**判定**：搬 PhoneGo 的「数一次 + 提醒一次 + 第二次以自己的原因收尾」形状，加上 Mika 的「收尾原因是模型类失败，不是 stall」。Poki 没有可搬的东西（它把这件事交给外层 pi，而我们的 loop 就是外层）。license：PhoneGo MIT（`phoneagent` 目录）、Mika Apache-2.0；已有 `ReplyFallback.kt` 头部的 Mika 来源注释保持不变，本批新增的逻辑写在自己的 KDoc 里。

**我们改前**：`ReplyFallback.GiveUp -> DisplayTool.Wait`。`Wait` 在 loop 里是「模型主动要求等一下」，会被算成一次**对同一屏的注视**；三次之后 `identical` 触顶 → `STRANDED`（"屏幕不再变化了"）。5560 的 run10 就是这样：0 动作、两次看屏、STRANDED，而屏幕完全正常。

**我们改后**：

| 规则 | 位置 |
|---|---|
| 只有文字的轮 → `DisplayTool.NoAction`（提醒仍然进下一次请求，只有一次） | `ModelDisplayPlanner`（`ReplyVerdict.TalkOnly/Empty/GiveUp`） |
| `NoAction` 不是 `Wait`：不进入「同一屏看了 N 次」的计数，也不再是 `Refresh` | `DisplayAgentStep`（`DisplayStepResult.NoAction`） |
| 收尾用自己的 `LoopHandback.MODEL_NO_ACTION` + `TextKey.ReasonModelNoAction` / `CardModelNoActionShort`，中英文案在 `values` / `values-en` | `DisplayAgentLoop`、`LoopOutcome`、`Texts`、`FixedTexts`、`ResourcesTexts` |
| 超界不再落到 STRANDED；也不把普通文字当答案（唯一答案路径仍是 `done` 工具） | `TalkOnlyTurnTest`（6 个用例） |
| 每轮计一次 turn（`chargeTurn`），不会在「看起来在工作」的状态下烧光预算 | 同上第 6 个用例 |
| 真的调用 `wait` 语义不变 | 同上第 5 个用例 |
