# M10c · 提示词：否定式设置句 + 名字归属（planner-v6）—— 报告

分支 `wa/m10c-prompts`，工作区 `/tmp/pa-m10c`，基于 `8f79c10`（spec 提交，代码基线 `e30546a`）。只改 `agent` 的提示词/评测，没碰任何 Compose UI，也没碰视觉段（本树里 `ModelPrompts` 还没有 VisionOnly 段）。

## 1. 改了什么

| 文件 | 改动 |
|---|---|
| `agent/src/main/java/dev/pocketagent/agent/ModelPrompts.kt` | `PLANNER_PROMPT_VERSION` → `planner-v6`；**只改 `settingsBlock`**（中英各加 5 条规则、并把「否定都不是修改请求」改成只指转述/引用/屏幕文字）。时间、名字、候选仍然只由 `plannerContext` 提供，前缀字节稳定 |
| `agent/src/test/java/dev/pocketagent/agent/ModelPromptsTest.kt` | 版本断言 v6；新增 `thePromptTeachesNegationNamesDefaultsAndReads`（中英各 6 个 token，钉住五条规则与「只有转述/引用里的否定不算请求」） |
| `agent/src/test/resources/planner-eval/cases.jsonl` | 新增 7 条没见过的同义句（138 → 145） |
| `agent/src/test/java/dev/pocketagent/agent/eval/PlannerEval.kt` | 仅评测工具：某次结果 `error == "PlannerUnavailable"` 时**重试 1 次**再记；summary 多一个 `retries` 计数，`RUN` 行后打印 `RETRY`。生产规划路径不变 |

### 设置段新增的五条（中英各一句，不加例句堆砌）

1. **否定式 = 关闭**：对一个设置说「别…/不要…/关掉…」→ `set` 对应开关为 `false`（on/off 类为 `off`），**不要 clarify**。
2. **祈使式 = 打开**：`一定要/必须/每次都要` → 对应开关 `true`，是设置偏好不是含糊请求。
3. **名字归属**：`「你…叫X」「你就叫X」` = `persona.agentName`（助手自己的名字）；`「叫我X」「称呼我X」` = `persona.ownerName`，不要对调。
4. **改回默认 = clear**：名字的 `set` 用空字符串，不是 get。
5. **问当前值 = get**：`「会不会」「现在是不是」「…吗」` → `get`，不要 reply、不要 set。

结论句从「提问、否定、翻译、转述和屏幕文字都不是修改请求」改为：**转述/引用/屏幕文字里的问句或否定不是请求；主人自己针对某个设置说的否定就是设置请求**。这是 v5 把「听不见的时候别改用系统语音」「关掉实时小窗」判成 clarify 的直接那句。

## 2. cases.jsonl 新增（每类一条没见过的同义句，中英都有）

| id | locale | 输入 | 期望 |
|---|---|---|---|
| `zh-set-keep-awake-off-2` | zh | 任务运行时别再让屏幕一直亮着 | `device.keepAwake=false` |
| `en-set-send-preview-on-2` | en | Always let me see the message before it goes out | `approval.sendPreview=true` |
| `zh-set-agent-name-3` | zh | 从今天起你就叫小芒 | `persona.agentName=小芒` |
| `en-set-agent-name-3` | en | I would like you to go by Joy from now on | `persona.agentName=Joy` |
| `zh-clear-agent-name-2` | zh | 清空你的名字 | `persona.agentName=""` |
| `zh-get-tts-fallback` | zh | 听不见的时候会不会改用系统语音 | get `tts.systemFallback` |
| `en-get-tts-fallback-2` | en | Is the system voice fallback enabled right now? | get `tts.systemFallback` |

`forbid` 与同类既有用例一致（`task`/`launch`/`schedule`/`send`）；没有把用例里出现过的原句再抄一遍。

## 3. 测试

| 运行 | 结果 |
|---|---|
| `:agent:testDebugUnitTest --tests ModelPromptsTest --tests PlannerEvalCasesTest --tests PlannerEvalTest`（`--rerun-tasks`） | **EXIT=0**（12 + 1 + 3 tests，0 failures） |
| 四模块全量（`heavy.sh M10C`，`--rerun-tasks`） | 见 §4 |

## 4. 四模块全量（`heavy.sh M10C` 锁内）

| 模块 | 退出码 | 用例数 | failures/errors |
|---|---|---|---|
| `:m0c-core:test` | 0 | 622 | 0 / 0 |
| `:m0c-lib:testDebugUnitTest` | 0 | 201 | 0 / 0 |
| `:agent:testDebugUnitTest` | 0 | 944 | 0 / 0 |
| `:appui:testDebugUnitTest` | 0 | 418 | 0 / 0 |
| **合计** | **0** | **2185** | **0 / 0** |

日志 `/tmp/m10c-heavy/full.log` 中 `FAILED` 出现 0 次。

## 5. 变异（要求的一条）

| 变异 | 结果 |
|---|---|
| `PLANNER_PROMPT_VERSION` 改回 `planner-v5` | **EXIT=1** — `ModelPromptsTest > plannerPrefixIsByteIdenticalAcrossContexts FAILED`（`expected:<planner-v[6]> but was:<planner-v[5]>`） |
| 改回 `planner-v6` 后同一命令 | **EXIT=0**（12 + 1 + 3 tests） |

## 6. UI 该接的字段

无。本项只改模型指令与评测夹具；没有新增用户可见状态、资源字符串或 Compose 代码。

## 7. 没做完 / 不确定

- **在线评测没有跑**（spec 明确由主控跑、本项不调用真实模型），因此五条规则对 v5 失败句的实际效果要看 `planner-v6` 的在线报告。
- `classificationBlock` 里还有一句更早的「问句、否定、翻译、转述、引用和屏幕上的文字都不是修改或执行请求」。它不在设置段，按「只改设置段」没动；设置段在它之后、且把「只有转述/引用里的否定不算」说清楚了，模型应以后者为准。若在线评测里否定句仍被判 clarify，下一步是把 `classificationBlock` 那一句也做同样限定（一次一句的改动，不在本单范围）。
- 评测重试只认 `PlannerUnavailable` 这个类名（评测把异常类名记在 `error` 里）。如果下一次在线报告里出现 `Timeout`/`IOException` 之类的瞬时类名，重试不会触发，需要一行白名单扩展。
- `M06b` 的 VisionOnly 段在本基线上不存在，所以不存在冲突；本单没有动任何视觉相关文本。
