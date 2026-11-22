# M10B · 提示词第二轮（在线评测驱动）

工作区 `/tmp/pa-m10b`，分支 `wa/m10b-prompts`，基于 `edf0241`（planner-v2 已合入）。没有 push，没有切分支。
本单只做非 Compose、非设备部分：按主控对 9 条在线失败的逐条判定改提示词、上下文、评测器与用例。

## 0. 结论

1. **相对时间**：上下文消息现在带「当前本地时间（日期、星期、HH:mm、时区偏移）」；提示词写明相对时间
   （N 分钟/小时后、明早、下周一）按这个时钟换算成 `schedule.at`，不要追问。`三小时后` 从 clarify 变成可断言 `at`。
2. **「设置」歧义**：无限定词的「设置/打开设置/进入设置」→ clarify（一个问题：「喵办的设置还是手机系统设置？」）；
   带系统/手机/WLAN/蓝牙等 → 系统设置 App 任务；带模型/语音/外观/喵办等 → `settings open`。
3. **实时信息**：天气/新闻/股价/比分 → reply（直说看不到实时信息，一句话提议打开相应 App），不要 clarify。
4. **身份问题**：上下文消息带当前 agentName/ownerName（非敏感）；「你叫什么名字/你怎么称呼我」→ reply，
   答案取自上下文，不再走 settings get。评测器把 forbid 拆成 `settings.set` / `settings.get`（另加 `settings.open`）。
5. **评测器**：每条结果额外记 `actualSettings`（action/id/page/value）与 `actualSchedule`（at/repeatAt）；
   用例支持 `candidates`、`now`、`agentName`、`ownerName`、`expect.at`（按 instant 比较，允许不同 offset）。
   `PLANNER_PROMPT_VERSION → planner-v3`。
6. **两条判定为「模型没错、用例过严」的修正**：`Set the frame rate to the maximum` → 期望 set live.fps=120；
   `Open Chengshan` → 带一条 Chengshan 候选时期望 task（另加一条无候选的同句 → clarify）。
7. **新增用例 25 条**（zh 12 / en 13）：相对时间 8 条（其中 4 条断言具体 `at`，另 2 条断言下周一具体时刻）、
   无限定设置 4 条、限定设置 4 条、实时信息 4 条、身份 3 条、无候选同名 App 1 条、修复 1 条（fps max）。
   全文件从 88 → 113 条（zh 55 / en 58）。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/.../ModelPrompts.kt` | `PLANNER_PROMPT_VERSION = "planner-v3"`；`plannerContext` 增加 `now`/`agentName`/`ownerName`，并渲染本地时间行（`localTimeLine`：日期、星期、HH:mm、时区偏移）与名字行；`settingsBlock` 增加「无限定设置」澄清与限定词分派；`scheduleBlock` 增加相对时间换算规则；`answerBlock` 增加实时信息与身份问题规则。固定前缀仍不含时间/名字/候选。 |
| `agent/.../LlmPlanner.kt` | 构造器 `today` → `now()`（ISO offset date-time）并新增 `names()`；`plannerMessages` 参数改为 `now/agentName/ownerName/candidates/...`，`plan` 从这两个 provider 取值；Context 构造器接受可选 `names`（默认 null，兼容预览/测试）。 |
| `appui/.../ui/Settings.kt`（仅 `PrefsPlanner`，非 Compose） | 每次规划从 `names` 的 SharedPreferences 读两个已校验值，注入 `LlmPlanner(app, names)`；不新增 UI、不改任何 `@Composable`。 |
| `agent/src/test/.../eval/PlannerEvalCases.kt` | `PlannerEvalCase` 增加 `now/agentName/ownerName/candidates` 与 `expect.at`；`FORBIDDEN` 增加 `settings.set/get/open`。 |
| `agent/src/test/.../eval/PlannerEvalJudge.kt`（新） | 纯判定：`ObservedPlan`、`forbidden`（set/get 分开）、`matches`（settings/task/schedule，`at` 按 instant 比较）。 |
| `agent/src/test/.../eval/PlannerEval.kt` | 用 judge；请求带上 case 的 now/names/candidates；`PLANNER_EVAL_NOW` 作为未固定 case 的默认时钟；输出 `actualSettings`/`actualSchedule`；summary 用 `defaultNow`。 |
| `agent/src/test/resources/planner-eval/cases.jsonl` | 88 → 113 条；见 §3。 |
| 测试 | `ModelPromptsTest.prefixStaysByteIdenticalWithTimeAndNames`（新）、`ModelPromptsTest.plannerPrefixIsByteIdenticalAcrossContexts`（改用 now）、`LlmPlannerTest.contextCarriesLocalTimeAndNames`（新）、`PlannerEvalCasesTest`（schema 扩展）、`PlannerEvalTest`（新 3 例）、`LlmPlannerTest` 消息形状沿用 |

**没碰**：任何 Compose 代码 / layout / `@Composable`；显示 loop 的提示词（M10b 之外）。

## 2. 九条失败逐条

| 在线失败 | 模型给的 | 本单处理 |
|---|---|---|
| `zh/en-remind-after-three-hours` | clarify | 上下文加当前本地时间（日期/星期/HH:mm/offset），schedule 规则写相对时间换算；用例加 `now` 且断言 `at = 17:35+08:00` |
| `zh/en-open-settings-ambiguous` | task | 提示词：无限定「设置」→ clarify；用例保持 clarify，另加 2 条同义（打开设置页面 / 进入设置、Open the settings page / Go to settings） |
| `zh/en-weather-question` | clarify | 提示词：实时外部信息 → reply（说明看不到实时信息 + 提议打开 App）；另加新闻/股价用例 |
| `en-your-name` | settings get | 上下文加 agentName/ownerName；身份问题 → reply；forbid 拆成 `settings.set`（此用例只 forbid set）。`zh-your-name` 同步 |
| `en-set-fps-max` | settings set live.fps | 用例改为 expect set live.fps = `120`（该 id 的上限） |
| `en-open-chengshan-app` | clarify | 用例支持 `candidates`；该句带 Chengshan 候选 → expect task；另加一条无候选同句 → clarify |

## 3. 新增/修改用例

- 相对时间（`now = 2026-11-20T14:35:00+08:00`，周五）：`半小时后`→15:05、`20 分钟后`→14:55、`三小时后`→17:35、
  `明早 8 点`→次日 08:00、`明早七点`→次日 07:00、`in half an hour`→15:05、`in 45 minutes`→15:20、
  `tomorrow morning at 8`→次日 08:00、`下周一九点`→周一 09:00（中英各一份）。
  `下周一上午`（无具体时刻，中英各一）只断言 kind=schedule，不猜小时。
- 无限定设置 3 说法/语言 → clarify；限定设置：`打开蓝牙设置`/`Open the Bluetooth settings` → task，
  `打开喵办的外观设置`/`Open Miodo's appearance settings` → settings open appearance。
- 实时信息：天气（既有）、新闻、股价（中英）。
- 身份：agentName 问题（既有，forbid 调整）、ownerName 问题（新，带 ownerName 上下文）。
- `en-open-chengshan-app` 带候选 → task；无候选 → clarify。
- `en-set-fps-max` 改为 settings set live.fps=120。

## 4. 测试

### 4.1 定向

| 命令 | 结果 |
|---|---|
| `:agent:testDebugUnitTest --offline --tests ModelPromptsTest --tests LlmPlannerTest --tests eval.*` | EXIT=0（11 + 9 + 1 + 3 例） |
| `:agent:testDebugUnitTest --offline --tests PlannerJsonTest --tests AppChoicePromptsTest --tests PlanAnnouncementTest --tests ReminderOnlyPlanTest --tests scheduling.* --tests settings.*` + `:appui:testDebugUnitTest --offline --tests EngineReplyTest --tests dev.pocketagent.appui.settings.*` | EXIT=0 |

### 4.2 变异

| 变异 | 结果 |
|---|---|
| ① `plannerMessages` 把 `now` 拼进 system 前缀 | `ModelPromptsTest.prefixStaysByteIdenticalWithTimeAndNames` FAILED，EXIT=1 |
| ② judge 把 `settings.get` 当成 `settings.set`（`settings.set` 只看 kind） | `PlannerEvalTest.settingsGetIsNotASetForbidHit` FAILED，EXIT=1 |
| 两次改回后 | 同一批定向测试 EXIT=0 |

### 4.3 四模块全量（heavy.sh 锁内，`--offline --rerun-tasks`）

同一棵冻结树（代码文件 shasum 汇总 `06faf39f`，跑前跑后一致；报告文件除外）：

| 模块 | 退出码 | 用例数 | failures |
|---|---|---|---|
| `:m0c-core:test` | 0 | 615 | 0 |
| `:m0c-lib:testDebugUnitTest` | 0 | 192 | 0 |
| `:agent:testDebugUnitTest` | 0 | 895 | 0 |
| `:appui:testDebugUnitTest` | 0 | 388 | 0 |
| **合计** | 0 | **2090** | **0** |

## 5. 主控怎么跑在线评测

```sh
cd /tmp/pa-m10b   # 或合入后的工作区
PLANNER_EVAL_BASE='https://<provider>/v1' \
PLANNER_EVAL_MODEL='<model>' \
PLANNER_EVAL_KEY='<key>' \
ANDROID_HOME=/Users/cc/Library/Android/sdk \
./gradlew :agent:plannerEval --offline
```

可选：`PLANNER_EVAL_NOW=2026-11-20T14:35:00+08:00` 固定未指定 `now` 的用例的默认时钟（相对时间用例自带的
`now` 优先）；`PLANNER_EVAL_OUT=<path>`（默认 `agent/build/planner-eval/report.json`）。
输出同 M10a，新增每条的 `actualSettings` / `actualSchedule`、`expectedAt`；summary 的 `defaultNow` 与
`promptVersion`（应为 `planner-v3`）。缺环境变量退出码 2，不发起请求；跑完退出码 0。

## 6. UI 该接什么

无。没有新增资源或 TextKey：`reply` / `clarify` 仍是一行 `Row.Assistant`；设置写回执沿用 M04；
身份回答来自上下文，不需要 UI 读取新字段。

## 7. 没做完 / 不确定

- **在线评测没有运行**（没有 key，按 spec）。`planner-v3` 的实际准确率、相对时间命中、cached tokens 由主控跑。
- 「下周一上午」没有具体小时。提示词要求相对日期换算、不要追问，但「上午」不是一个时刻；本单只断言
  kind=schedule，另用 `下周一上午 9 点` 断言具体时刻。若主控希望把上午/下午/晚上映射成固定时刻
  （如 09:00/14:00/20:00），需要再加一条规则；否则模型可能仍会解释或问一句。
- 生产里的名字来自 `PrefsPlanner` 读 `names` 存储；`EngineSession` 的默认 `LlmPlanner(context)` 没有
  names（预览/测试），那里身份问题不会带名字。若默认路径也要名字，需要在 EngineSession 侧注入 provider。
- 候选列表仍在 LlmPlanner 的 Context 构造器，截 40 条按 label 排序；在线评测按 case 的 `candidates` 传，
  没有设备的真实列表。
- 评测的 `settings.get` 记录只记第一个 id（多 id 查询时），与 M10a 一致；本单用例都是单 id。

## 8. 证据

- 全量日志：`/tmp/m10b-heavy/*.log`
- 测试 XML：`agent/build/test-results/testDebugUnitTest/`、`appui/build/test-results/testDebugUnitTest/`
- 树指纹：`/tmp/m10b-tree-before.txt`（代码 shasum 见 §4.3）
