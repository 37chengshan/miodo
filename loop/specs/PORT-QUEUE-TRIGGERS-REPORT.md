# PORT/QUEUE-TRIGGERS — 任务排队 + 定时/条件任务

分支 `port/queue-triggers`，worktree `/tmp/pa-queue`，基线 `t10/integrate` @ `3dc4c2d`。
来源：`/Users/cc/code/esp32/refs/mika`（github.com/wangzan101/Mika，Apache-2.0，commit `6408516c6639e474fbd9953be4c4bf7f0e21b763`）。

搬过来的每个文件头都写了来源路径 + commit + `Apache-2.0, Copyright Mika authors`，仓库根 `NOTICE` 新增一段（在 pinky / PhoneGo 之后；A 的 `vd/ocr-fallback` 若也加 NOTICE，合并两段即可）。

---

## 0. 一句话

- 任务进行中再发消息不再回 `agent_busy`，改为**持久排队**（`files/followups.json`，原子写盘、坏文件改名），当前任务结束（完成 / 提问 / 交回 / 停止 / 引擎无响应）自动开始下一件。
- 定时/条件任务整套搬入：规则与账本进 `:m0c-core`（纯 JVM），闹钟与落盘宿主进 `:agent`；到点经 `AlarmManager` 唤醒，走**同一个** `EngineSession.send` 入口，因此定时任务天然遵守同一条排队规则。
- 给 UI 的东西全部是 `StateFlow` + 接口，无一行 Compose。

---

## 1. 搬了哪些文件

### 1.1 `:m0c-core`（纯 JVM，无 Android、无协程）

| 我们的文件 | Mika 来源 | 说明 |
|---|---|---|
| `trigger/Triggers.kt` | `core/.../trigger/Triggers.kt` | `TriggerDefinition` / `TriggerWindow` / `TriggerStore` / `MemoryTriggerStore` / `TriggerEngine` / `nextCalendarAt` / `upcoming` / `slotTaken` / `canToggle` / `rescheduledTo` / `reschedule*` / `failureStreakBefore` |
| `trigger/ConditionCheck.kt` | `core/.../trigger/ConditionCheck.kt` | `afterCheck` / `revertFire` / `withConditionHistoryFrom` / `conditionCheckGoal` / `ConditionNotify` / 四个跳过原因常量 |
| `trigger/ConditionOutcome.kt` | `core/.../trigger/ConditionOutcome.kt` | `Checked` / `Error` / `parse`（含 `value` 扁平化、去格式字符、按码点截 80） |
| `trigger/PlanEditor.kt` | `core/.../trigger/PlanEditor.kt` | `PlanDraft` / `editedTrigger` / `PlanValidation` / `newPlanDraft` / `toPlanDraft` / `toCopyPlanDraft` / 时刻与钟点解析 |
| `trigger/ScheduleAdmin.kt` | `core/.../trigger/ScheduleAdmin.kt` | `ScheduleAdmin` / `EditedSchedule` / `Scheduled` |
| `trigger/TriggerCodec.kt` | `app/.../task/FileTriggerStore.kt`（编码部分） | 新的单一格式：`{"version":1,"triggers":[...],"windows":[...]}` |
| `trigger/FileTriggerStore.kt` | `app/.../task/FileTriggerStore.kt` | 临时文件 + fsync + 原子替换；claim 落盘后才返回；写失败回滚内存并抛出；坏文件留 `.corrupt` |
| `trigger/Untrusted.kt` | `core/.../observation/Untrusted.kt` | 只保留 `wrap`（基准值进检查目标的标记） |

测试（JUnit 5，`:m0c-core` 原有平台，断言照抄）：

- `trigger/TriggerEngineTest.kt` ← `TriggerEngineTest` + `TriggerToggleTest` + `UpcomingIntervalTest` + `MultiTimePlanTest` + `FailureStreakTest`（合并成一个文件，类名保留）
- `trigger/ConditionCheckTest.kt` ← `ConditionCheckTest` + `ConditionOutcomeTest`
- `trigger/PlanEditorTest.kt` ← `PlanEditorTest` + `PlanEditorTimeTest`
- `trigger/FileTriggerStoreTest.kt` — 新增，覆盖 sidecar 消失后仍成立的规则：claim 先落盘、坏文件留档、新版本文件拒绝误读、写失败回滚、一次性计划送达后才退休

### 1.2 `:agent`

| 我们的文件 | Mika 来源 | 说明 |
|---|---|---|
| `queue/FollowUpQueue.kt` | `app/.../task/FollowUpQueue.kt` | 持久 FIFO、按对话一次一件、`add` 幂等、claim 不落盘、坏文件改名、`changes: StateFlow` |
| `trigger/TriggerRuntime.kt` | `app/.../task/TriggerRuntime.kt` + `LocalScheduleAdmin.kt` | 闹钟、精确闹钟权限引导、时区重排、`delivered` / `actionFailed` / `interrupted` / `checked`、`TriggerAlarmReceiver`、`TriggerSystemReceiver`、`LocalScheduleAdmin`、`LocalScheduledTasks` |
| `KeepAwake.kt` | `app/.../task/KeepAwake.kt` | `SCREEN_DIM_WAKE_LOCK`、30 s 宽限、`SharedWakeLock` 租约、6 h 上限 |

测试：

- `agent/src/test/.../queue/FollowUpQueueTest.kt` ← `FollowUpQueueTest` + `FileFollowUpStoreTest` + `FollowUpDrainTest`（去掉 channel 身份与并行容量两类）
- `agent/src/test/.../queue/ScheduledLandingTest.kt` — 新增：定时任务落在队列时**保留窗口编号**、窗口编号能过盘、主人自己的话没有窗口、宿主拒绝启动时如实上报
- `appui/src/test/.../queue/SessionQueueTest.kt` — 新增（`EngineSession` 需要 Robolectric，所以放 `:appui`，同 `EngineThoughtTest`）

### 1.3 未搬（及原因）

| Mika 的东西 | 为什么没搬 |
|---|---|
| `TaskCenter` / `TaskRegistry` 本身 | 它是「多对话 + 并行上限 + 工作区串行 + 应用占用/剪贴板协调」的登记处。我们是单会话单任务，搬一个只有一半分支有用的调度器不如把规则直接写进 `EngineSession`（见 §3）。规则本身（一对话一件、忙则排、收尾自动下一件、停止不丢队列）全保留 |
| `ResourceScheduler`、`ParallelCapability`、`TaskRunControl.slot`、`TaskState.Held` | 并行与独占资源，本仓库尚无此需求 |
| `RunProvenance` / `ChannelPeer` / `channelMessageId` / `Attendance` | 渠道层（微信等）不存在；`QueuedFollowUp.source` 已能区分「主人排队 / 兜底 / 定时」 |
| `FileTriggerStore` 的主文件 + `.conditions` sidecar | 存在的唯一理由是「旧版本还能读主文件」。我们没有旧版本，`kotlinx.serialization` 也不想为此引入：`:m0c-core` 用手写严格 JSON |
| `TriggerRuntime` 的 `quitRequested` 分支 | 那是 Mika 的「完全退出」开关；我们退出应用不该让定时任务消失 |
| `ExternalSchedule` + 广播入口 | 外部脚本建任务的入口，需要对外暴露广播 + 特性开关 + 限流，属于新面（不是「已有实现」），本次不做 |
| `TaskService.startTrigger` 的 `RunOrigin.Trigger` 免确认等策略 | 我们的确认策略在 M0-C 的 `ApprovalEngine`，定时运行的「无人在场」语义属另一单（A 的 hands-off 线） |
| 条件检查的运行时长限制、`FailKind.TimeLimit`、`OutcomeJudge` | Mika 的 `TriggerFeatureFlags` 一族；我们还没有设置页与结局判定层 |
| 计划页 Compose（`PlansScreen`） | 明确由主控做 |

---

## 2. 怎么接进我们的架构

### 2.1 排队（`EngineSession`）

```
send(text) ──► state.busy? ──否──► 原来的 planning → startEngine（不变）
                   │
                   是
                   ▼
          followUps.add(item)  ──写盘成功──► 用户行 + 「已排队…」
                                └─写盘失败──► 「操作没送到」 (CommandNotDelivered)
```

- 队列文件：`files/followups.json`（`FileFollowUpQueueStore`，原子替换，坏文件 → `.corrupt-<time>`）。
- 每条消息**只出现一次**：排队时立即插 `Row.User`；drain 出来时用 `sendInternal(..., addUserRow = false)`，不会重复。
- 排队的 id 由 `FollowUpQueue.newId()` 生成；`add` 按 id 幂等（发送与收尾赛跑时换新的未 claim 版本）。
- `claimed` 只在内存：UI 看到 `claimed = true` 的项要隐藏；进程在 claim 后被杀的项重启后仍是待处理（宁可重跑，不丢），真正的去重由「运行是否已经登记」承担（单会话下二者等价，见 §5）。

**从哪些地方 drain**（每一个都是 Mika `onRunEnded` / `cancelQueued` 的对应物）：

| 路径 | 位置 |
|---|---|
| 循环正常收尾（完成 / 提问 / 交回 / 拒绝） | `finishRun` → `reportWindowOutcome` → `drainQueue` |
| 主人点停止 | `stop()`（`yield()` 后 drain，`busy` 已清） |
| 引擎没响应 | `failDispatch` |
| 引擎走旧 `agent-flow` 收尾 | `onEngineEvent("agent-flow")` |
| 规划失败（没有 plan 就没有 run） | planning 的 `onFailure` |

**停止时队列怎么处理（照 Mika）**：`stop()` 只结束当前这一件，**队列保留**并立即开始下一件；清空是显式动作（`clearQueue()` / UI 上逐条 `cancelQueued`）。Mika 的 `TaskService.cancelQueued` 只处理「容量队列里还没开跑的那件」，排队项本身同样不因 Stop 而丢。

**一处与 Mika 的差异（有意的）**：Mika 在「等待确认/接管」时仍会把新消息当插话（steer）交给正在跑的 Run。我们还没有插话通道，等待确认时的新消息也会进队列，而不是回 `agent_busy`。等插话通道落地时，这里应是唯一的改动点。

### 2.2 定时/条件任务

```
AlarmManager(一个) ──► TriggerAlarmReceiver ──► TriggerRuntime.fire
                                                 │
                                    TriggerEngine.fire(now)
                                                 │  claimDue → 先落盘 nextAt + window(Claimed)
                                                 ▼
                                    dispatch(trigger, window)
                                       │                  │
                              reminderText != null   否则 TriggerHost.startScheduled
                                       │                  │
                              通知（不走模型）       busy? ─是─► 进队列（带 windowKey）
                                                          └否─► EngineSession.send(同一入口)
                                                                     │
                                                          运行结束 → reportWindowOutcome
                                                                     ▼
                                     TriggerRuntime.delivered / actionFailed / interrupted / checked
```

- **一个系统闹钟**：`rearm` 从账本算最早的一件；`arm` 先 cancel 再 set。闹钟只是唤醒信号，账本是真源，重复广播无害。
- **精确闹钟**：`canScheduleExactAlarms()` 为真用 `setExactAndAllowWhileIdle`，否则 `setAndAllowWhileIdle`；第一次在没权限时保存计划会发一条通知（点了进系统授权页），只提示一次。`Scheduled(onTime, userNotified)` 把这两件事如实回报给调用方。
- **冷进程**：`TriggerRuntime.fire` 在没有 `host` 时**不 claim**，直接撤闹钟。已 claim 的窗口若在进程死亡时丢掉会记成「结果不明」，那是主人没造成的原因，所以宁可不认领、留下到期状态，等下次 App 启动立刻补。
- **重排**：`BOOT_COMPLETED` / `TIME_SET` / `TIMEZONE_CHANGED` / `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` → `TriggerSystemReceiver` → `syncTimeZone`（跟设备旧时区的计划挪到新时区，钉了别的时区的不动）+ `rearm`。
- **检查（条件任务）**：到点先跑「只读检查」，其结果经 `TriggerRuntime.checked` 回到 `afterCheck`：不满足 → `Skipped`（记 `condition_not_met` / `condition_unchanged` / `cooldown` / `plan_edited`）；满足 → `ActionDispatched` 并启动真正的动作；检查本身失败 → `Failed`，**绝不当成「不满足」**。
- **运行归属**：`activeWindowKey` + `activeCheckGoal` 把「这次运行属于哪个窗口」带过 `send`，收尾时由 `reportWindowOutcome` 回报：

  | 结局 | 账本 |
  |---|---|
  | 完成（无检查） | `delivered`（一次性计划随之退休） |
  | 完成（是条件检查） | `checked` → `Skipped` 或 `ActionDispatched` |
  | 交回（含模型失败、被拒） | `actionFailed`，原因是 `LoopHandback` |
  | 提问（`Ask`） | `actionFailed("needs_owner")` —— 这次运行没做成动作，窗口不能一直挂着 |
  | 停止 / 引擎无响应 / 规划失败 | `interrupted`（`Unknown`，永不记成完成） |

  为什么 `Ask` 记失败：本仓库的 `EngineSession` 在 `Ask` 时就结束这次运行（Mika 会留着 Run 等回答）。窗口若一直开着，`rearm` 会每隔 `idleRetryMs` 排一次看门狗、计划页永远显示「进行中」。

### 2.3 屏幕常亮

`KeepAwake` 订阅 `session.state`：`TaskState.Running` → 持有；其他状态 → 30 s 宽限后释放；`close()` 立即释放。锁是 `SharedWakeLock` 的租约，将来第二件任务不会把第一件的锁放掉。

---

## 3. 给 UI 的接口（主控用）

### 3.1 队列

```kotlin
// AgentSession 上（有默认实现，FakeSession / 预览不用改）
val queued: StateFlow<List<QueuedFollowUp>>
fun cancelQueued(id: String): Boolean   // false = 已经开跑，请用 stop()
fun clearQueue()
```

```kotlin
data class QueuedFollowUp(
    val id: String,
    val conversationId: String,   // 目前恒为 "main"（单会话）
    val text: String,
    val createdAt: Long,
    val source: QueuedSource,     // Explicit / Fallback / Scheduled
    val windowKey: String? = null,// 定时任务带来的那条才有
    val claimed: Boolean = false, // true = 正在开始，UI 隐藏
)
```

渲染：按顺序列出（新的在后），过滤 `claimed`；每条给一个取消按钮，`cancelQueued` 返回 false 时提示「已经开始，要停请用停止」。

### 3.2 定时任务

```kotlin
val scheduled: ScheduledTasks?   // AgentSession 上，可为 null（假会话）

interface ScheduledTasks {
    val plans: StateFlow<TriggerSnapshot>          // 所有计划 + 窗口账本
    fun upcomingTimes(id: String, count: Int): List<Long>  // 「接下来三次」
    fun setEnabled(id: String, enabled: Boolean): Boolean  // false = 已跑过的一次性计划，要改时间或立即执行
    fun remove(id: String): Boolean
    fun reschedule(id: String, atMs: Long): Boolean
    fun runNow(id: String): Boolean                // false = 计划不存在或上一窗口还没结束
    fun exactAlarmsGranted(): Boolean              // 计划页要写明「可能不准时」
    fun exactAlarmSettings(): Intent               // 跳系统授权页
}
```

`TriggerSnapshot(triggers, windows)`：每条计划三行所需的数据都在这里——

- 做什么：`goal`；固定提醒看 `reminderText != null`
- 重复与下次：`intervalMs` / `calendarTime(s)` + `calendarZone` + `calendarDays`；下次 `nextAtMs`（或 `enabled = false`）
- 上次结果：`windows.filter { it.triggerId == id }` 最近一条的 `state` + `reason`；跳过原因是四个常量；有条件时带 `lastValue`

`TriggerDefinition` 里的 `lastConditionMet` / `baselineValue` / `lastFiredAtMs` 已按 Mika 的规则维护，计划页可以直接显示「基准：¥700（11-02 记录）」。

### 3.3 文案

新增 6 个 key，中英各一份（`agent_trigger_queued` / `_alarm_title` / `_alarm_body` / `_reminder_title` / `_not_started` / `_finished`）。`NoHardCodedCopyTest` 的两个用例都绿：模块里没有 CJK 字面量，每个 key 两语言都有。

`TextKey.Busy` 保留（等待确认时仍用），但「任务进行中」的正常路径不再说它。

---

## 4. 验收

四模块（`:m0c-core:test :m0c-lib:test :agent:testDebugUnitTest :appui:testDebugUnitTest` + `:appui:assembleDebug`）`--rerun-tasks` 真实退出码见 §4.2（末尾更新）。

### 4.1 新增测试

| 文件 | 用例数 | 覆盖 |
|---|---|---|
| `m0c-core/.../trigger/TriggerEngineTest.kt` | 31 | claim 先于派发、错过区间合并、一次性退休、重启 Unknown、rearm 不空转、启停、时区、多钟点、夏令时、失败计数、开关与引擎一致、预览 |
| `m0c-core/.../trigger/ConditionCheckTest.kt` | 22 | becomes_met / each_time_met、基准推进、冷却（推迟不丢）、时钟回拨、晚到时段、检查目标带基准与 untrusted、结果解析（含 JSON null / 对象 / emoji 截断） |
| `m0c-core/.../trigger/PlanEditorTest.kt` | 22 | 复制保留规则但清历史、本地时间不进 ISO、秒数向上取整、编辑保留身份与账本、条件变化清历史、固定提醒拒绝条件、各类校验 |
| `m0c-core/.../trigger/FileTriggerStoreTest.kt` | 10 | 全字段往返、claim 先落盘、坏文件留档、单条坏项不毁整档、新版本拒读、写失败回滚、一次性退休 |
| `agent/.../queue/FollowUpQueueTest.kt` | 11 + 6（盘） | FIFO 一件、只取空闲对话、claim 后不能取消、add 幂等、drop、写失败不谎报、claim 可见、source 保留；持久化：顺序/来源/窗口/检查目标过盘、claim 不落盘、坏文件留档、drop 持久 |
| `agent/.../queue/ScheduledLandingTest.kt` | 6 | 定时任务保留 windowKey、窗口过盘、主人消息无窗口、检查目标与窗口一起传给宿主、idle 判定、宿主拒绝时如实上报 |
| `appui/.../queue/SessionQueueTest.kt` | 11 | 忙时排队并说明、结束后自动开跑、取消、已 claim 不能取消、停止后保留队列并启动下一件、clearQueue、定时任务带窗口与检查目标进队、isIdle、close 卸载宿主、跨进程仍有队列 |

### 4.2 真实退出码（`--rerun-tasks`，无 `| tail`）

```
ANDROID_HOME=~/Library/Android/sdk ./gradlew --rerun-tasks --offline \
  :m0c-core:test :m0c-lib:test :agent:testDebugUnitTest :appui:testDebugUnitTest :appui:assembleDebug
EXIT=0
```



| 模块 | 用例 | 失败 |
|---|---|---|
| `:m0c-core:test` | **303**（其中 `dev.pocketagent.trigger` **85**） | 0 |
| `:m0c-lib:test` | **59** | 0 |
| `:agent:testDebugUnitTest` | **572**（其中 `queue` **23**） | 0 |
| `:appui:testDebugUnitTest` | **324**（其中 `queue` **11**） | 0 |
| `:appui:assembleDebug` | — | BUILD SUCCESSFUL |

合计 **1258 个用例，0 失败**；新增 **119** 例（trigger 85 + agent queue 23 + appui queue 11）。

队列测试另外串行连跑 4 次 `--rerun-tasks` 全绿（见 §5.8 的时序说明）。

**同一工作区不并行跑 gradle**：本次一开始把三个模块放进同一次 `gradlew` 调用，出现了 3 个既有的时序用例偶发失败（`EngineThoughtTest`、`RealCallControllerTest`、我新加的 `SessionQueueTest` 各一）；单独重跑全部通过，且我把自己那两个用例的等待条件从 `state.busy`（在 planner 线程记录调用之前就会为真）改成「planner 已被请求」，之后连跑 4 次全绿。教训与 THINK-FIX1 报告 §FIX2.6 一致。

---

## 5. 取舍与已知限制（请主控过目）

1. **一个会话 = 一个对话**。`conversationId` 恒为 `"main"`；Mika「按对话分开的 FIFO」的容器在，但目前只有一个键。会话加多对话时，`EngineSession` 之外不需要改。
2. **没有插话（steer）**。等待确认时的新消息也进队列。这是与 Mika 唯一的行为差异，理由是没有通道；插话落地时改 `send()` 里那一个分支。
3. **`claimed` 不落盘** + **没有运行账本**。Mika 用 `RunStore.followUpId` 去重；我们单任务、进程内 claim→remove 之间只有几微秒，实际等价。若将来加崩溃恢复，需要补一个 `followUpId`。
4. **冷进程不认领**（§2.2）。代价：闹钟把进程叫起来但不跑；收益：不会凭空产生「结果不明」。若主控要「冷启动也跑」，需要先有能在无 Activity 时启动 `EngineSession` 的宿主（前台服务），本次没做。
5. **条件检查复用同一个 `send` 入口**，所以检查跑完后 `activeCheckGoal` 会决定「这次答案是机器结果」。检查里模型若调用了会改屏的工具，M0-C 的审批策略照旧生效（不是只读保证）；要真只读，需要 M0-C 的能力面（Mika 的 `RunSpec.capabilities`），属另一单。
6. **`EngineSession` 现在会写两个文件**（`followups.json`、`triggers.json`），都在 `filesDir`。都做了原子写；测试在临时目录里跑。
7. **`EngineDisplayOrderTest` 一行改动**：它按源码形状断言 `override fun send(...)` 之后 600 字符里有 `activeRunMode = ...`；`send` 现在一行委托给 `sendInternal`，锚点移到 `sendInternal`，断言没变（仍要求每次 send 只解析一次、循环里不重读偏好）。

---

## 6. 建议主控接 UI 时的顺序

1. 先接 `queued`（最小面：列表 + 取消 + 「已排队」这行文案已经在会话里说过了），`FakeSession` 不用改。
2. 再接 `scheduled.plans`：只读展示（进行中 / 已停用两段、三行一条）就能验证账本与文案。
3. 最后接编辑与 `upcomingTimes` 预览；`PlanDraft` / `editedTrigger` 已是现成的保存路径，页面只负责把输入装进 `PlanDraft`。
4. 计划页必须显示 `exactAlarmsGranted()`：为 false 时写「可能不准时」并给 `exactAlarmSettings()` 的入口 —— 这是 Mika 的做法，也是这个权限唯一诚实的说法。

## 7. commit

`port/queue-triggers` 上一个 commit（见 `worker_done` 的 commit 字段）：四模块搬入 + NOTICE + 报告。

## 8. 待主控确认的三件事

1. **`Ask` 记失败**（§2.2 表）：本仓库在 `Ask` 就结束运行，所以窗口必须关闭；如果主控希望 `Ask` 之后窗口保持到主人回答（Mika 的行为），需要给会话加「等待回答」的运行状态，本次没做。
2. **冷启动不认领**（§5.4）：要「闹钟叫起进程也跑」，需要一个不依赖 Activity 的会话宿主（前台服务），这是另一次改动的规模。
3. **`agent_busy` 的保留**：`TextKey.Busy` 仍在（等待确认那条路径），但没有路径再说它了。要彻底删掉这个 key（连资源一起）需要主控点头，因为它是 `AgentLocaleGateTest` 里被逐个 key 走一遍的集合的一部分——删是安全的，只是会动到既有的 i18n 集合。
