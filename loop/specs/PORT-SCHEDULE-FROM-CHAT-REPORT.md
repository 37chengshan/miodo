# W1f 从聊天建定时任务 — 报告（port/schedule-from-chat）

分支 `port/schedule-from-chat`，工作区 `/tmp/pa-schedule`，基线 **`ae21192`**（`t10/integrate`，含 W1d）。**未 push**。

一句话：用户在聊天里说「每天早上8点帮我看看天气」「明天下午3点提醒我…」「每周一三五…」「如果降价了告诉我」时，规划阶段认成**建计划**而不是立即执行；计划经**已搬的 `editedTrigger`**（C 的 PlanEditor）保存到 `TriggerRuntime`，聊天回一句**从已保存计划生成**的确认；没说时间就**反问一次**，不猜。

---

## 0. 验收

| 命令（cwd `/tmp/pa-schedule`） | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL，`EXIT=0`**；**m0c-core 333 / m0c-lib 138 / agent 646 / appui 327，0 失败** |
| 新增单测 | `agent` 38 + `appui` 3（见 §6） |

## 1. 复用了什么（没有第二套规则）

C 的 `port/queue-triggers` 已经带来整条引擎：`m0c-core/.../trigger/*`（`TriggerDefinition`、`PlanEditor.editedTrigger`、`Triggers.nextCalendarAt/upcoming`、`TriggerEngine`、`FileTriggerStore`）+ `agent/.../trigger/TriggerRuntime.kt`（`schedule/edit/rearm`、`TriggerHost`、把到点运行交给 `EngineSession`）。缺的只有一件事：**没有任何生产调用者**去创建计划（Mika 靠对话代理调 `schedule_task` 工具，我们没有工具通道）。

所以本单**不新增**校验、不新增存储、不新增调度：

| 需要 | 复用的东西 |
|---|---|
| 什么算合法计划 | `PlanEditor.editedTrigger`（同一个函数，计划页保存也走它） |
| 时钟归一化、跨夏令时不漂 | `Triggers.normalizedCalendarTimes` / `nextCalendarAt` |
| 「下次什么时候」预览 | `Triggers.upcoming` |
| 存盘 + 设闹钟 + 精确闹钟提示 | `TriggerRuntime.schedule(context, def)` |
| 到点运行 | 已有 `TriggerRuntime.host = EngineSession` |

## 2. 识别（`ModelPrompts.scheduleBlock` + `PlannerJson.scheduleOrNull`）

我们的规划器是**一次调用返回一个 JSON 对象**（没有工具轮次），所以计划必须能装进那个对象。新增可选的 `schedule` 键：

```
schedule = { goal, reminder?, at?, repeatAt?, repeatTimes?, zone?, weekdays?,
             intervalMinutes?, condition?, notifyWhen?, cooldownMinutes?, whenIdle? }
```

**字段名与 Mika `schedule_task` 工具的参数同名**（`at`/`repeatAt`/`repeatTimes`/`weekdays`/`intervalMinutes`/`condition`/`reminder`/`notifyWhen`/`cooldownMinutes`/`whenIdle`），这样提示词是从他们的工具描述改写、而不是另造一套词汇。

提示词里写死的三条规矩（各自对应一个最坏结果，`ModelPromptsTest` 钉住）：

1. **保存成功之前绝不说「已经安排好了」**（Mika 工具契约原话）；
2. **没说清时间就不要猜**（「提醒我买牛奶」不许变成 09:00）；
3. **「提醒我…」是 reminder，不是任务**（reminder 到点只显示文字，不跑模型、不打开 App）。

解析层（`PlannerJson`）的三种情况分开处理：

| 模型给的 | 结果 | 为什么 |
|---|---|---|
| 没有这个键 / `null` / `{}` / goal 全空白 | 普通任务，立即执行 | 这是 W1f 之前的所有计划，行为不能变 |
| 正确的对象 | 带 `ScheduleRequest` 的计划 | — |
| 类型不对（字符串等） | `PlannerUnavailable` | 不猜，问一次；猜成「立即执行」正好和用户要的相反 |

时刻值只接受真的是时钟的形状（`25:99` 不通过），其余交给编辑器报错。

## 3. 变成计划（`scheduling/SchedulePlanner.kt`）

`sentence → ScheduleRequest → PlanDraft → editedTrigger(nowMs = floor)`。本文件自己只决定**哪种重复形状**，其余全交给编辑器：

| 用户说的 | 形状 | 说明 |
|---|---|---|
| 每天 8 点 | `Daily`，`calendarTime=08:00` | 本机时钟，跨夏令时不漂（不是算出一个 `at`） |
| 明天下午 3 点 | `Once`，`nextAtMs` | — |
| 每周一三五 8 点 | `Weekly`，`calendarDays=[1,3,5]` | — |
| 每 90 分钟 | `Interval`，`intervalMs` | — |
| 早上八点和晚上八点 | 一个计划、两个时钟 | 不是两个计划要人手工对齐 |

两个细节，都是实测抓到或 Mika 踩过的：

- **`at` 作下限**（Mika `ScheduleTask.editedPlan` 的 `floor`）：给了 `at` 又说「每天 8 点」，`nowMs` 传 `at-1ms`，编辑器算「严格晚于 now 的下一个 8 点」就落在用户说的那一天，而不是当天早上 8 点（可能十分钟后就触发）。
- **`8:00` 归一成 `08:00`**：编辑器用严格 `LocalTime.parse`，模型写「8点」时天然产出 `"8:00"`，直接喂会被拒。补零不是猜（就是不补零到同一时刻），而归一不了的（短语、范围内、25 点）保持原样，让编辑器的拒绝带上原值。

拒绝都有具体原因（`ScheduleProblem`：`NoTime` / `Unreadable` / `InThePast` / `Invalid(PlanValidation)`），每种一句文案，不是「出错了」。

## 4. 确认句（`scheduling/ScheduleConfirmation.kt`）

**从已保存的计划生成**，不是从模型的回答生成：模型复述「明天 08:00」正是确认和闹钟对不上的来源。

- 四种形状各一个 key（`Schedule{Daily,Weekly,Interval,Once}`，reminder 各再一个），因为「每天 8 点」和「20 分钟后」不是同一个句子；
- 条件按 `notifyWhen` 追加一句（每次检查 vs 只在变化时）；
- 手机没给精确闹钟许可时追加 `ScheduleAlarmLate`（Mika 契约要求「如实说可能晚点」）；
- 相对时间也走资源（`ScheduleTomorrow` / `ScheduleInMinutes`），否则中文界面会露出英文 `tomorrow`；
- 一句话里同一个时钟不重复：用 `calendarClocks()` 而不是 `calendarTime + calendarTimes`（多时钟时后者会把第一个时钟算两遍——测试抓到过）。

## 5. 接线（`EngineSession`）

`sendInternal` 在 `result.onSuccess` 的最前面分叉：**有 `schedule` 就保存并返回**，在 App 黑名单检查、装机检查、启动之前。理由：为「每天早上八点看天气」在当下打开天气 App 是错的；第一次运行就是计划的第一个槽位。

顺序是**先存后说**（Mika 契约），存失败就不留确认句。保存与重排闹钟在规划协程上（已离开 Main），不会 ANR。

## 6. 测试

| 测试类（模块） | 数量 | 钉住什么 |
|---|---|---|
| `scheduling.SchedulePlannerTest`（agent） | 16 | 四种形状各自的字段；多时钟是一份计划；条件带 `notifyWhen`；reminder 不跑模型；**没时间 → `NoTime` 而不是猜**；过去时间拒绝而不是自己往后挪；读不懂的时间/星期几带原值报错；空目标拒绝；`at` 作 `Daily` 的下限；`Interval` 从 `at` 起算；预览三次且都在未来；id/thread 用调用方给的；两次 `newId` 不同 |
| `scheduling.ScheduleParseTest`（agent） | 8 | 无键/`null`/`{}`/空 goal 都是普通任务；正确对象各字段解析；reminder 无 goal 也可；类型不对 → 拒绝；`25:99` 不当时钟传下去；普通字段与 schedule 共存 |
| `scheduling.ScheduleConfirmationTest`（agent） | 11 | 四种形状 × 中英；reminder 说「提醒你」而**不说**会做那个 goal；条件的两种从句；没精确闹钟要如实说；英文句子里**不许有汉字**；`1440 分钟` 说成 `1d`；一次性要说出「明天」不能只说 `15:00`；多时钟不重复；形状来自已保存的计划而不是请求 |
| `ModelPromptsTest`（agent，新增 3 条） | 3 | 新契约字段两种语言都在；「不要提前说已安排」「不要猜时间」两句都在；reminder ≠ 任务 |
| `think.ScheduleFromChatTest`（appui） | 3 | **有时间的请求保存计划且不产生任务行**；**没时间 → 不存任何东西并反问**；无 schedule 的普通计划仍然照旧跑成任务 |
| `i18n.AgentLocaleGateTest`（appui，既有） | — | 每个 key 都要两种语言；渲染参数从两个补到四个（weekly 模板有 4 个占位符），断言一条没改 |

总新增 41 个用例（`agent` 38 + `appui` 3）。

## 7. 四模块真实退出码

```
> Task :appui:testDebugUnitTest
BUILD SUCCESSFUL in 2m 3s
96 actionable tasks: 96 executed
EXIT=0
```

| 模块 | 用例 | 失败 | 本单新增 |
|---|---|---|---|
| `:m0c-core` | 333 | 0 | 0（未改动） |
| `:m0c-lib` | 138 | 0 | 0（未改动） |
| `:agent` | 646 | 0 | 38（新文件 `SchedulePlannerTest` 16、`ScheduleParseTest` 8、`ScheduleConfirmationTest` 11；既有 `ModelPromptsTest` 加 3 条，8 条中 5 条原样保留） |
| `:appui` | 327 | 0 | 3（`ScheduleFromChatTest`） |

退出码取自 gradle 进程本身（`EXIT=${PIPESTATUS[0]}`），不是管道末端；`| tail` 只用于看尾部输出。

## 8. 不给 UI 添麻烦（我碰了什么）

- **没有改 Compose**。计划页 `SchedulesPage.kt` 不动，它读的 `ScheduledTasks` 已经是 `TriggerRuntime` 的。
- 唯一改动的既有测试是 `AgentLocaleGateTest` 的渲染参数（§6 末），因为它的两个参数是 incidental 约束，而新 key 有四个占位符；它的三条断言原样保留。
- 新增 `TextKey` 23 个（`Schedule*`），中英各 23 条资源。

## 9. 已知限制（写清，不藏）

1. **只有一轮规划**：模型若把「每周一三五」听成 `repeatTimes` 而不是 `weekdays`，会存成「每天」。提示词写了、测试锁了形状映射，但真正的准确率只能上模型量（按约束本单不调真实模型）。
2. **歧义只处理「没时间」这一种**：「明天」不说几点会落到 09:00 吗？不会——`at` 缺失且无时钟时报 `NoTime`。但「下午」这种词如果模型自己算成 `15:00`，我们无法分辨，只能照它说的存。
3. **时区**：`zone` 由模型填，缺省本机；跨时区旅行时标了 `zone` 的计划仍按那个时区（与 Mika 一致，也是想要的）。
4. **`reminder` 与 `goal` 合并**：Mika 是两个字段（goal 描述、reminder 原样显示），我们的 PlanEditor 只有一个 `content`，所以 reminder 文本同时是 goal。列表里看到的就是提醒文字，这是这个仓库的既有形状，没有为它新增第二个字段。
5. **`cooldownMinutes` 只在有 `condition` 时生效**（编辑器规则），无条件时会被拒为 `Invalid(InvalidCooldown)`——提示词已写「有 cooldown 就要有 condition」。
6. 到点**能不能真的跑起来**取决于既有引擎的闹钟/权限/开机重排，不在本单范围。

## 10. 与不变量的关系（没退步）

- 逐动作过 `DispatchGate`/`ApprovalEngine`：没碰。计划的**第一次运行**仍然走原来的会话与闸门，和手动发送一模一样。
- 模型不能自选 App：没碰；计划里的 `app`/`pkg` 仍受 `AppBlocklist` 与装机检查约束（在它真正运行的那次发送里）。
- 文案走资源中英两份：是（§6 两个门禁都过）。
- 不调用真实模型：单测全部用假 planner / 直接解析 JSON。
- 不碰模拟器 5560：没有设备动作。
