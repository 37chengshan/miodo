# 硬规则：聊天里的助手消息只能是模型写的（ENGINE-1124 §1/§2 补充）

tt 2026-11-23。起因：点「停止」会冒一条 `LoopStopped` 消息。规则：**`Row.Assistant` 只允许承载模型自己写的文字**。
停止、报错、降级、静音、等待提醒、失败/结束原因、排队、审批结果、定时保存结果，一律不进消息流。

## 1. 审计：`EngineSession.kt` 里所有「App 自己说话」的位置

`say()` = `Row.Assistant`（:1181）；`sayNow()` = say 的 run 守卫版（:2492）。下表按行号，**固定文案 = 必须搬走**。

### 1.1 `say` / `sayNow`（19 处）

| 行 | 文案来源 | 内容 | 去处 |
|---|---|---|---|
| 712 | 固定（reminder 的 text 是模型/计划的文本） | `TriggerRuntime.deliverReminder` 的提醒正文 | **保留**：提醒正文是任务产出 |
| 760 | 固定 | `OwnerStillWaiting` 周期提醒 | `WaitingForOwner`（已有 `waiting` 流）→ 一次性提醒 |
| 1027 | 固定 | `TriggerQueued`「已排队」 | `SessionNotice(TRIGGER_QUEUED)` |
| 1029 | 固定 | `CommandNotDelivered` | `SessionNotice(COMMAND_NOT_DELIVERED, retry)` |
| 1130 | 固定 | `SendRefusedAlreadyPending` | **保留**？→ 改为 `SessionNotice(SEND_ALREADY_PENDING)`（含"去 app 看一眼"） |
| 1156 | 混合 | `failDispatch(message)` 的参数 | 调用方逐个改；`failDispatch` 本身收结构化原因 |
| 1180 | — | `override fun say` | 唯一入口，见 §3 |
| 2236 | 固定 | `ReasonLocked`（设备门禁） | `SessionNotice(DEVICE_LOCKED)` + `WaitingForOwner` |
| 2492 | — | `sayNow` 定义 | 随 say 一起收口 |
| 2518 | 固定 | `VirtualFallbackUnanswered/Declined` | 已由 `DegradeNotice` 取代（§1 已删） |
| 2541 | 固定 | `refuseRun(key)` | 任务行 `reason` + `SessionNotice` |
| 2798 | 固定 | 记忆指令回执（`MemoryStored/Refused/…`） | `SessionNotice(MEMORY_*)`；模型的 `answer` 保留 |
| 3494 | 固定 | `AutoApproved` | 审批结果 → 任务行 + `SessionNotice(APPROVAL_AUTO)` |
| 3554 | 固定 | `terminalMessage(engineState, status, reason)` | 任务行 `reason` + `SessionNotice(TERMINAL_*)`，含"结果未知" |
| 3561 | 固定 | `NotSent` | 同上（`SEND_NOT_SENT`） |
| 3620/3625 | 固定 | `CommandNotDelivered`（allow/deny 没送达） | `SessionNotice(COMMAND_NOT_DELIVERED, retry)` |
| 3684 | 固定 | `CommandNotDelivered` | 同上 |
| 3701 | 固定 | `LoopStopped` / `TerminalStoppedNotDispatched` | 任务行 `Stopped` + 原因；`SessionNotice` 仅当"未送达" |

### 1.2 直接 `Row.Assistant(...)`（20 处）

| 行 | 文案来源 | 内容 | 去处 |
|---|---|---|---|
| 341 | 固定 | `sayNotice`（静音失败等自述） | 已独立，见 §4：`SessionNotice` |
| 1181 | — | `say` 本体 | 唯一入口 |
| 1185 | 混合 | `answer(text, reply)`：`reply` 是模型写的 | **保留**（模型文字） |
| 1360 | 固定 | `BlockedApp` | 任务行 `reason` + `SessionNotice(BLOCKED_APP)` |
| 1367 | 固定 | `UnsupportedPkg` | 任务行 `reason` + `SessionNotice(UNSUPPORTED_PKG)` |
| 1381 | 固定 | `LoopLaunchRefused`（没装/无 launcher） | 任务行 `reason` + `SessionNotice(LAUNCH_REFUSED)` |
| 1424 | 固定 | `CrossAppUnavailable` | `SessionNotice(CROSS_APP_UNAVAILABLE)` |
| 1437 | **固定** | `PlanReadyApp`/`PlanReady`「好的，我打开…」 | **删除**（tt 点名）：任务卡自己说明；模型 `reply` 有则发 |
| 1461 | 固定 | `plannerMessage(t)`（解析失败等） | `SessionNotice(PLANNER_*)` |
| 1482 | 模型 | `answerOnly(line)` 的 reply/clarify | **保留** |
| 1566 | 固定 | 设置类回答（`Settings*`） | `SessionNotice(SETTINGS_*)` |
| 1735 | 固定 | 计划被拒（`Refused*`） | `SessionNotice(PLAN_REFUSED)` |
| 1749 | 固定 | `ScheduleNotSaved` | `SessionNotice(SCHEDULE_NOT_SAVED)` |
| 1767 | 固定 | 定时已保存（`ScheduleSaved` + 通知关闭提醒） | `SessionNotice(SCHEDULE_SAVED, once)` |
| 2009 | 固定 | `PlannerUnconfigured` | `SessionNotice(PLANNER_UNCONFIGURED)` |
| 2694 | 混合 | `line` = 结束语；`helperLine` | 任务行 `reason`；`line` 若来自模型保留 |
| 2828/2829 | 模型 | 流式回复 | **保留** |
| 3129 | 固定 | cross-app 计划就绪 → 同上 1437 | 同 1437 |
| 3475 | 固定 | `Rejected(reason)` | 任务行 `reason` + `SessionNotice(REJECTED)` |

**总计**：约 **39 处**（say 19 + 直接构造 20），其中「模型文字」**5 处**保留（712 提醒正文、1185 answer、1482 reply、2694 的 line 视来源、2828/2829 流式），其余 **34 处**搬走。

## 2. 落点（新增类型，都在 `agent` 包，不改 UI）

```kotlin
enum class SessionNoticeKind {
    TRIGGER_QUEUED, COMMAND_NOT_DELIVERED, SEND_ALREADY_PENDING, DEVICE_LOCKED,
    BLOCKED_APP, UNSUPPORTED_PKG, LAUNCH_REFUSED, CROSS_APP_UNAVAILABLE,
    PLANNER_UNCONFIGURED, PLANNER_PARSE, PLANNER_NETWORK, PLANNER_AUTH, PLANNER_NO_CREDIT, PLANNER_RATE_LIMITED,
    SETTINGS_FAILED, SETTINGS_NEEDS_OWNER, SETTINGS_OVERLAY_PERMISSION, SETTINGS_POLICY_LOCKED,
    PLAN_REFUSED, SCHEDULE_NOT_SAVED, SCHEDULE_SAVED, REJECTED, MEMORY_RESULT,
    TERMINAL_FAILED, SEND_NOT_SENT, RESULT_UNKNOWN, MUTE_NOT_WORKED,
}

data class SessionNotice(
    val id: Long,
    val kind: SessionNoticeKind,
    /** 已经渲染好的句子（复用现有 TextKey 的字符串，先不新增文案）。 */
    val text: String,
    /** true = 只出现一次（同一 kind 在本会话内不重复）。 */
    val once: Boolean,
    /** 界面可提供的动作；null = 只需读。 */
    val action: SessionNoticeAction? = null,
)

enum class SessionNoticeAction { RETRY_SEND, ALLOW, DENY, OPEN_SETTINGS, OPEN_APP, OPEN_PAIRING }
```

`AgentSession.notices: StateFlow<List<SessionNotice>>`；`dismissNotice(id)`。

**任务结局**进 `Row.Task`（已存在）：`state` + `reason`（人话）+ `suggestion`（下一步）。

## 3. 唯一入口 + 架构测试

```kotlin
/** The only way model text reaches the chat. Empty text writes nothing. */
private fun publishAssistant(text: String?) { ... Row.Assistant ... }
```
- `override fun say(text)` / `sayNow(...)` 保留签名（主控还在调，改完再删），但内部改为 `publishAssistant`；
  **测试断言**：`EngineSession.kt` 里 `Row.Assistant(` 只出现在 `publishAssistant` 一处。
- **架构测试** `AssistantIsModelTextTest`：
  1. 静态：`say(`/`sayNow(` 的实参不能是 `texts.text(`（正则扫描源码），`publishAssistant` 之外不许构造 `Row.Assistant`；
  2. 动态：跑一条脚本化会话，断言所有 `Row.Assistant.text` 都来自脚本模型输出集合。
- 已知例外：712（提醒正文 = 计划内容）、`answer()`、流式 reply——测试用白名单函数名而不是行号。

## 4. 停止 / 降级 / 静音

- 停止：`Row.Task.state = Stopped` + `reason`；不写 `LoopStopped`。若命令没送达，`SessionNotice(COMMAND_NOT_DELIVERED)`。
- 降级：`ScreenStatus`/`DegradeNotice`（§1 已实现）。
- 静音：`SessionNotice(MUTE_NOT_WORKED, once = true)`（H2 的全局一次改用它表达）。
- 审批结果：任务行 + `SessionNotice(APPROVAL_*)`；「结果未知，请去 app 里看一眼」**必须**保留为
  `SessionNotice(RESULT_UNKNOWN, action = OPEN_APP)`。

## 5. 旧数据

已保存的旧聊天记录**不迁移、不删除**：它们里有 `Row.Assistant` 的固定文案，读出来就按原样显示。
新规则只约束新产生的内容。

## 6. 给模型的上下文

停止/失败原因要作为**给模型的上下文**（`PlanContext.history` 那类数据）传，而不是助手发言——
实际做法：它们进 `Row.Task.reason` 与 `SessionNotice`，下一轮 `ConversationHistory` 只回放模型文字，
所以模型天然看不到它们；需要时由 `PlanContext` 的 notice 块单独传（后续 §2 再做）。
