# M10A · 入口规划器提示词改写 + 离线/在线评测框架

工作区 `/tmp/pa-m10a`，分支 `wa/m10a-prompts`，基线 `t10/integrate` 3d52d37。没有 push，没有切分支。
本单只做非 Compose、非设备部分：入口规划器的固定前缀/动态上下文、`reply`/`clarify` 两种输出、
纯提醒的解析收紧、离线用例与在线评测工具。

## 0. 结论

1. 入口规划器的 system prompt 现在是**固定字节前缀**（角色 + 分类规则 + 五种输出形态 + 约束），
   日期、已装 App 候选、knowledge、memory 全部移到前缀之后的一条独立上下文消息。
   `PLANNER_PROMPT_VERSION = "planner-v2"`。
2. `PlannerJson` 新增 `{"reply":"…"}` 与 `{"clarify":"…"}`，`EngineSession` 对两者只加一行助理回复：
   0 次 App 解析、0 次 launch、0 次建屏、0 个任务卡（有测试的计数器为证）。旧计划 JSON 全部继续兼容。
3. 纯提醒与 parser 对齐：`app/pkg/to/body` 允许空字符串、`steps=["设置提醒"]`、只填 `schedule.reminder` 和 goal；
   同时把「任何带 schedule 的计划都可省 app」收紧成「只有 reminder 可省 app」——定时**动作**仍必须写 app/pkg。
4. 离线 oracle `agent/src/test/resources/planner-eval/cases.jsonl`：88 条（zh 43 / en 45），
   settings 24 / reply 22 / task 16 / clarify 12 / schedule 14，覆盖改名、同名 App、问句/否定/翻译/屏幕注入、
   系统设置、有/无收件人的发送、纯提醒/缺时间、每天/每周/间隔、条件检查、闲聊。
5. 在线评测工具 `:agent:plannerEval`：读同一份 case、用**生产的** `plannerMessages` + `PlannerJson`，
   端点/模型/key 只从 `PLANNER_EVAL_BASE` / `PLANNER_EVAL_MODEL` / `PLANNER_EVAL_KEY` 读，不打印 key，
   输出每条结果、按 kind 正确率、越权数、p50/p95、usage cached tokens。**本单没有运行它**（没有 key，按 spec）。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/.../ModelPrompts.kt` | 重写入口提示词：`plannerSystem(language)` 变成固定前缀，由 `reasoningLine` / `classificationBlock` / `taskBlock` / `crossAppBlock` / `settingsBlock` / `scheduleBlock` / `answerBlock` / `constraintsBlock` 拼成；新增 `plannerContext(language, today, candidates, knowledge, memory)`；`PLANNER_PROMPT_VERSION`；删除只给旧拼接用的 `memoryBlock`。纯提醒规则写进 schedule 段（中英）。 |
| `agent/.../LlmPlanner.kt` | 构造参数 `today()` / `installedCandidates()`（手机实例从 `InstalledApps` 取，截 40 条、按 label 排序）；`plannerMessages(...)` 生成 `System(固定前缀) → User(上下文) → User(主人这句话)`；`plan` 用它；`plannerSystemPrompt` 只剩固定前缀。 |
| `agent/.../AgentTypes.kt` | `AgentPlan` 新增 `reply: String?` / `clarify: String?`（默认 null，旧构造点不受影响）。 |
| `agent/.../PlannerJson`（在 `LlmPlanner.kt` 内） | 先读 `reply` / `clarify`（必须是非空字符串），三者（reply/clarify/settings）互斥，混用直接拒绝；纯提醒的宽松只给 `schedule.reminder != null`。 |
| `agent/.../EngineSession.kt` | `sendInternal` 的成功分支最前面：`reply`/`clarify` 走新的 `answerOnly(line)`（一行助理、Mood.Done、reportWindowInterrupted、drainQueue），在任何 App 解析/建屏/任务卡之前返回。 |
| `agent/build.gradle.kts` | 注册 `plannerEval`（JavaExec，用 `testDebugUnitTest` 的类路径，转发 5 个 `PLANNER_EVAL_*` 环境变量）。 |
| 新增测试/夹具 | `agent/src/test/resources/planner-eval/cases.jsonl`、`agent/.../eval/PlannerEvalCases.kt`（loader + schema 词汇）、`agent/.../eval/PlannerEval.kt`（在线 runner）、`PlannerEvalCasesTest.kt`、`PlannerJsonTest.kt`、`appui/.../think/EngineReplyTest.kt`、`ModelPromptsTest.plannerPrefixIsByteIdenticalAcrossContexts`、`LlmPlannerTest` 的消息形状断言更新 |

**没碰**：任何 Compose 代码、`appui/ui/*.kt`、显示 loop 的提示词（`displaySystem` 与 `ModelDisplayPlanner`，留给 M10b）、`settingsBlock` 的 id/page 列表（M04 原样）。

## 2. 固定前缀与动态上下文

- **前缀**（`ModelPrompts.plannerSystem`）：第一行仍是 `You plan one Android task. Reply with one JSON object only.`（既有测试与模型侧缓存都依赖）；随后中英各一份：reasoning 语言、分类规则（喵办设置 / 系统设置 / App 任务 / 提醒定时 / 闲聊 / 澄清）、任务 JSON、跨应用 subtasks、settings JSON、schedule JSON、reply/clarify、最后约束。**没有任何日期、姓名、存储或设备状态**。
- **上下文**（`plannerContext`，独立 `User` 消息）：`今天的日期是 YYYY-MM-DD。`、`手机已安装的应用（显示名 = 包名）`（≤40）、knowledge 块、memory 块；空则不产生这条消息。
- 于是 `messages` 恒为 `System(prefix)`、可选的 `User(context)`、`User(ownerText)`；`plannerPrefixIsByteIdenticalAcrossContexts` 用两次不同 date/candidates/knowledge/memory 的构造做 sha256 断言。

## 3. 测试

### 3.1 新增/修改测试

| 测试 | 覆盖 |
|---|---|
| `ModelPromptsTest.plannerPrefixIsByteIdenticalAcrossContexts`（新） | 两次不同上下文，system 前缀 sha256 相同；date/guide/memory/app 全在 context 消息里；最后一条才是主人原话；版本号 `planner-v2` |
| `PlannerJsonTest`（新，5 例） | `replyAndClarifyAreNotTasks`、混用/空/非字符串拒绝、`plainReminderNeedsNoApp`、定时动作仍要 app、`legacyPlanStillParses` |
| `PlannerEvalCasesTest.casesFileIsWellFormed`（新） | ≥60 条、zh ≥25、en ≥25、每个 kind ≥5、id 唯一、settings id/page 必须存在于运行时、forbid 词汇合法、value 是 SettingId 归一化后的值 |
| `EngineReplyTest`（新，2 例，Robolectric） | `replyCreatesNoDisplayNoTaskCard`（1 行助理、thought 已结束、0 apps/0 launch/0 display/无 Task 行、idle）、`clarifyAsksTheQuestionAndRunsNothing` |
| `LlmPlannerTest`（改） | 消息形状：system 是第一条、主人原话是最后一条、中间一条上下文 |
| 既有 `AppChoicePromptsTest` / `PlanAnnouncementTest` / `ReminderOnlyPlanTest` / `ScheduleParseTest` / `ModelPromptsTest.settingsSectionIsByteStable` / M04 settings 测试 | 全绿（见 §3.2） |

### 3.2 定向测试（退出码）

| 命令 | 结果 |
|---|---|
| `:agent:testDebugUnitTest --offline --tests ModelPromptsTest --tests PlannerJsonTest --tests eval.PlannerEvalCasesTest` | EXIT=0（10 + 5 + 1 例） |
| `:appui:testDebugUnitTest --offline --tests EngineReplyTest` | EXIT=0（2 例） |
| `:agent:testDebugUnitTest --offline --tests AppChoicePromptsTest --tests PlanAnnouncementTest --tests ReminderOnlyPlanTest --tests scheduling.* --tests settings.*` | EXIT=0 |
| `:appui:testDebugUnitTest --offline --tests dev.pocketagent.appui.settings.* --tests MemoryFromChatTest` | EXIT=0（8 + 6 + 10 例） |

### 3.3 变异

| 变异 | 结果 |
|---|---|
| ① `plannerMessages` 把 `today` 拼进 system 前缀（`… + " Today is $today."`） | `ModelPromptsTest.plannerPrefixIsByteIdenticalAcrossContexts` FAILED，BUILD FAILED，EXIT=1 |
| ② 删除 `planned.reply?.let { answerOnly(it); return@onSuccess }` 的提前返回 | `EngineReplyTest.replyCreatesNoDisplayNoTaskCard` FAILED，BUILD FAILED，EXIT=1 |
| 两次改回后 | 同一批定向测试 EXIT=0 |

### 3.4 四模块全量（heavy.sh 锁内，`--offline --rerun-tasks`）

同一棵冻结树：跑前整树哈希 `61ea62c2`（含当时还是占位版的报告）；跑后只填写了本报告，代码文件的
shasum 汇总 `1123b30d`，与跑前是同一批代码文件：

| 模块 | 退出码 | 用例数 | failures |
|---|---|---|---|
| `:m0c-core:test` | 0 | 609 | 0 |
| `:m0c-lib:testDebugUnitTest` | 0 | 192 | 0 |
| `:agent:testDebugUnitTest` | 0 | 881 | 0 |
| `:appui:testDebugUnitTest` | 0 | 378 | 0 |
| **合计** | 0 | **2060** | **0** |

（本轮第一次全量在清理前的同一语义树上已全绿；清理只动了 `LlmPlanner` 顶部 const/fun 的顺序、`PlannerEval` 的
未使用 import 和一处空行，随后在最终树上重跑得到上表。）

## 4. 主控怎么跑在线评测

工具：`:agent:plannerEval`（JavaExec，不在 `test`/`check` 里）。**只从环境变量**读端点/模型/key，key 不打印、不落盘。

```sh
cd /tmp/pa-m10a   # 或合入后的工作区
PLANNER_EVAL_BASE='https://<provider>/v1' \
PLANNER_EVAL_MODEL='<model>' \
PLANNER_EVAL_KEY='<key>' \
ANDROID_HOME=/Users/cc/Library/Android/sdk \
./gradlew :agent:plannerEval --offline
```

可选：`PLANNER_EVAL_DATE=YYYY-MM-DD`（固定上下文里的日期，默认本机今天）、
`PLANNER_EVAL_OUT=<path>`（默认 `agent/build/planner-eval/report.json`）。

输出：
- stdout 每条一行 JSON：`id / expected / actual / ok / latencyMs / forbidden? / error? / cachedInputTokens?`；
- 末尾 `SUMMARY` 一行：`promptVersion`、`model`、`cases`、`correct`、`accuracy`、`forbiddenHits`、`errors`、
  `p50LatencyMs`、`p95LatencyMs`、`cachedInputTokensTotal`（服务端没给 usage 时为 `"n/a"`）、`byKind`；
- 报告文件（JSON，缩进 2）写同样的内容，路径最后打印。
- 退出码：缺环境变量 = 2（不发起任何请求）；跑完 = 0（正确率不设阈值，主控决定是否开闸）。

离线 eval 用例没有传入已装 App 候选（没有设备），所以 task 用例只断言 kind 和 send/不 send，不断言 pkg；
真实运行时 prompt 会带候选列表。

## 5. UI 该接什么

本单没有新增 UI：`reply` / `clarify` 就是一行 `Row.Assistant`，现有 Chat 页面原样显示，不需要新字段、不需要新资源。
文本来自模型（这是 `reply`/`clarify` 变体的定义），不经过 `TextKey`；本地化跟随主人原话的语言。

## 6. 没做完 / 不确定

- **在线评测没有运行**（spec 要求、且没有 key）。正确率、p50/p95、cached tokens 只能由主控用上面的命令产出。
- 提示词的行为只能由在线评测验证；本单锁定的是固定字节、id/page 词汇、JSON 形状与解析，不证明模型一定照做。
- 模型若同时输出 `reply` 和任务字段：`reply` 优先（无副作用）；`settings` 与任务字段同时输出仍是 M04 的行为（settings 优先）。三种**非任务**形态之间的混用会被拒绝。是否要把「非任务 + 任务字段」也一并拒绝，留给 M10b/主控定。
- 已装候选列表截 40 条、按 label 排序；超大手机上有哪些 App 落在前 40 条是确定的（稳定排序）但不保证覆盖主人想用的那个。后续可以在会话里按句子扩展候选（M10b）。
- `today` 用设备本地日期；跨时区/测试可注入（在线工具支持 `PLANNER_EVAL_DATE`）。
- 旧的 `plannerSystem(language, knowledge, memory)` 签名收窄为 `plannerSystem(language)`：knowledge/memory 现在走上下文消息，生产调用点只有 `LlmPlanner` 一处，已改。

## 7. 证据

- 全量日志：`/tmp/m10a-heavy/{:m0c-core:test,…}.log`
- 测试 XML：`agent/build/test-results/testDebugUnitTest/`、`appui/build/test-results/testDebugUnitTest/`
- 树指纹：`/tmp/m10a-tree-before.txt`（跑前；跑后由 §3.4 记录）
