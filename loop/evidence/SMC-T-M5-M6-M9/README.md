# SMC-T · M5 思考深度 / M6 测试连接 / M9 用量（数据层）

分支 `37chengshan/smc-t`。基线 `2365d20f`（F5C-B3）+ `bed2cba7`（SMC-M 的 P0 契约：`ModelRef`、
`ModelRunSnapshot`、`ProviderCatalog`、`ProviderSettingsStore`）。只做非 UI 部分：不碰 Compose、`appui/ui/*`。

## 事实

### M5 思考深度（含 tt 11-28 追加：自动识别 + 手动填写）

**新增文件**

| 文件 | 内容 |
|---|---|
| `agent/.../model/ReasoningLevels.kt` | `ModelRef`（用 SMC-M 的）、`ReasoningRole`、`ReasoningSource`、`ReasoningSupport`、`ReasoningOptions`、`ReasoningHints`、`ReasoningCatalog.detect()`、`ReasoningLadder.validate()`、`ReasoningProblem` |
| `agent/.../model/ReasoningStore.kt` | 按 `(account, model, role)` 存档位、按 `(account, model)` 存手动档位表；键名见下 |
| `agent/.../model/ReasoningWire.kt` | 档位 → 三种协议原生字段的唯一翻译表 |

**检测优先级**（`ReasoningCatalog.detect`，返回 `levels / source / support / detectedAt`）：

1. `Manual` — 用户自己填的档位表（存在 `ReasoningStore`，跨进程）
2. `Api` — 模型列表接口给的 `declaredEfforts`；`apiRefusesReasoning` 直接给空档位 + `Unsupported`
3. `Preset` — 服务商预设（DeepSeek `none/low/high/max`，见 `ReasoningCatalog.declaredLevels`）
4. `Inferred` — 按模型名（`deepseek-reasoner`、`o3`/`gpt-5`、`qwen3`、`gemini-2.5-*`、`claude-*`）
5. `Generic` — 通用档位，**标为未声明**

**`Unsupported` ≠ `Unknown`**（评审 §1 P0 第 3 条）：前者档位为空、`selectable=false`，后者给通用档位但
`source.declared=false`。两个状态分开测试（`unsupportedIsNotTheSameStateAsUnknown`）。

**Anthropic 终于能选档**：`reasoningLevel` → `thinking.type=adaptive` + `output_config.effort`；
数字 → `thinking.type=enabled` + `budget_tokens`（限制 1024–32000）；`none` → `thinking.type=disabled`。
开思考时 `max_tokens` 抬到 16000（思考 token 从这个额度里出，Mika `THINKING_MAX_TOKENS`）。
Gemini 2.5 用 `thinkingBudget`（数字原样），3.x 用 `thinkingLevel`（名字，或 `budget:0` = 关）。
OpenAI 兼容仍只发 `reasoning_effort`，只在 DeepSeek 官方 host 或自定义服务商；显式 `none` **不**发字段。

**存储键**（`ModelConfigStore.PREFS` 这一个 prefs 文件里）：

| 键 | 值 |
|---|---|
| `thinking_depth` | `Fast`/`Standard`/`Deep`（原有快捷入口，保留） |
| `reasoning_level:{account}\|{model}\|{role}` | `high`、`none`、`budget:8192` |
| `reasoning_custom:{account}\|{model}` | 档位用 `\|` 连接 |
| `reasoning_refs` | 有值的 `{account}\|{model}`，用 `,` 连接（重置时不必遍历整个 prefs 文件） |

id 里的 `%`、`|`、`,`、`/` 百分号转义，`org/team%model|v1` 这类 id 可原样往返。

**快照**：`ModelRunSnapshotFactory.resolve(..., reasoningLevel: (ModelRef, ReasoningRole) -> String?)`，
`RoleBinding.Ready.reasoningLevel` 每个角色各自一格；`SameAsMain` 的视觉角色按 `Main` 去问
（它解析到的就是主模型）。`thinkingDepth` 保留不动。

### M6 测试连接（tool probe）

`agent/.../llm/probe/ToolProbe.kt`，旧的 `ModelProbe.testConnection` **原样保留**（有测试钉住它仍是 16 token、
无 `tools`）。

- 发一个带沙盒工具 `get_time`（`{"type":"object","properties":{}}`）、`tool_choice: required` 的请求，
  `max_tokens` ≥ 1024（16 会在思考模型出答案前截断）。
- 三种结果：`ToolCalled(latencyMs, toolName, argumentsJson)` / `NoToolCall(latencyMs)` /
  `Failed(reason: TestResult, latencyMs)`，`reason` 复用 `ModelProbe.kt:34-53` 的分类。
- 请求前的自检：地址不可用、schema 不是 JSON object → 直接 `Failed`，**不发请求**。
- 超时：`ChatRequest.timeoutMs` 是唯一预算（注入 client 的 callTimeout 会被替换，生产上预算在 spec 上）。

### M9 用量

`agent/.../agent/usage/UsageBook.kt`：

- 一条记录 = 一次尝试：`UsageWho(attemptId)` 去重，同一个 attempt 的成功回调和结束回调只算一次；
  重试是新的 attempt，算两次。**失败/无 usage 也记**，`callsWithoutUsage` 单独计，不当 0。
- `cachedInputTokens` / `reasoningTokens` 是 input / output 的**子集**，从不重复相加。
- 汇总：`runUsage(runId)`（任务卡的「用时 · token」）、`summary(days)`（今天 / 窗口 / 按模型 / 按服务商 /
  按天），按本地日历日切（`ZoneId.systemDefault`）。
- 持久化：app 私有 `usage/usage.json`，整份原子写（临时文件 + rename），后台线程 2 秒后落盘；
  `KEEP_DAYS = 30`，读入和写出都裁剪；文件损坏则改名保留后从空开始。

**两个引擎都记账**

| 引擎 | 接缝 | 改动量 |
|---|---|---|
| 旧引擎 | `ModelDisplayPlanner.ask()` 的 `send` lambda → `onUsage(UsageSample)` | 每次真实请求一次，`attempt` 是该 `ask()` 内的序号 |
| Mika 引擎 | `MikaChatModel.onUsage` 回调（`record()` 里，`onEvent` 之后同一对象） | **只加回调**，错误处理一行没碰（B3 已合入） |

Session 侧 `recordDisplayUsage` / `recordMikaUsage` 写同一本 `UsageBook`。

**planner 设置（agent-native）**

| id | set | get |
|---|---|---|
| `model.reasoningLevel` | ✅ 走 `ReasoningStore.writeLevel`（协议校验） | ✅ |
| `usage.summary` | ❌ `PolicyLocked` | ✅ 一句 `今天 N tokens（M 次调用）· 近 7 天 X` |

两者都绕过 app 的 `SettingsPort` 在 `EngineSession` 里直接回答（store 和 book 属于 agent 层），
混合 `get` 时要么全答要么不答（避免报一半）。

## 测试

`./gradlew --offline -Pmiodo.unseeded <module>:testDebugUnitTest`

最终一次跑（`./gradlew --offline -Pmiodo.unseeded :agent:testDebugUnitTest :appui:testDebugUnitTest :mika-loop-core:test`，
BUILD SUCCESSFUL，commit `117bc24f`）：

| 模块 | 用例 | 失败 |
|---|---|---|
| `agent` | 1993 | 0 |
| `appui` | 612 | 0 |
| `mika-loop-core` | 1576 | 0 |

本任务新增的套件：

| 套件 | 用例 | 结果 |
|---|---|---|
| `agent` `ReasoningLevelsTest` | 13 | 全绿（含 `CachedModel` 桥） |
| `agent` `ToolProbeTest` | 10 | 全绿 |
| `agent` `UsageBookTest` | 11 | 全绿 |
| `agent` `UsageWiringTest` | 7 | 全绿（含「两个引擎写同一本账」） |
| `appui` `ReasoningSettingsTest` | 8 | 全绿 |


### 变异（每条都确认变红）

| # | 变异 | 变红 |
|---|---|---|
| 1 | `detect` 忽略 API 列表和模型名推断 | `theApiListOutranksThePresetAndThePresetOutranksAGuess`、`unsupportedIsNotTheSameStateAsUnknown` |
| 2 | `Unsupported` 当作 `Unknown` 返回 | `unsupportedIsNotTheSameStateAsUnknown` |
| 3 | store 键里去掉 role | `theStoreKeepsOneLevelPerRoleAndOneLadderPerModel` |
| 4 | probe 永远返回「没调工具」 | `aToolCallIsReportedWithItsNameArgumentsAndLatency`、`theRequestCarriesTheSandboxToolWithAStructuredSchema` |
| 5 | `UsageBook` 不去重 attempt | `oneAttemptIsOneEntryEvenWhenItEndsAndSucceeds`、`theBookSurvivesARestartAndStillRefusesTheSameAttempt`、`theSameTraceRowReportedTwiceIsStillOneEntry` |
| 6 | `tokens` 把缓存和推理重复相加 | 5 个用例（含 `cacheAndReasoningAreSubsetsAndNeverAddedTwice`） |

## commit

| commit | 内容 |
|---|---|
| `3e5deefe` | merge SMC-M `bed2cba7`（契约 + 服务商目录）；顺带修了它删掉 `ProviderPresets` 后遗留的两处引用 |
| `4ae63fca` | merge 前的 WIP 检查点（M5/M6 首版，仅供追溯） |
| 本文件所在提交 | M5 + M6 + M9 全部实现、测试、证据（`git log -1 --format=%h`） |
| `02036f01` | merge `37chengshan/smc-m` `aa1625d7`（accounts / roles / failover / 模型列表能力提示） |
| 本提交 `git log -1 --format=%h` | merge `37chengshan/smc-m` `e6145c1c`（最终目标：含 `ui-smc` `8b5c58b3` 的 Markdown / 任务卡过程 / 模型页） |

## 与 SMC-M 的合并（9 处冲突）

SMC-M 是底座，M5/M6/M9 坐在上面。逐处只保留一方的**行为**，不保留双方同名结构：

| 文件 | 解决 |
|---|---|
| `agent/settings/Settings.kt` | 两边的 id 都留：`ModelMain/ModelVision/ModelFallback1/2/ModelAutoRefresh` + `ReasoningLevel/UsageSummary` |
| `llm/ProviderClients.kt` | 取 SMC-M 的 `supportsImages`（`settings.vision ?: catalogue`）：它修的正是 M3 的自定义服务商矛盾，我的是临时补丁 |
| `vision/VisionAccess.kt` | 同上，取 SMC-M 的 owner 声明优先；两半从此对同一问题给同一答案 |
| `agent/FixedTexts.kt`、`ResourcesTexts.kt`、`values/`、`values-en/` | 两边的 key 都留 |
| `EngineSession.kt` | 5 个 `when` 分支合并：settingsWriteLine / settingsReadLine / settingsLabel / settingsValueWord / settingsDefaultWire 各多两到三支 |
| `appui/settings/AppSettingsPort.kt` | 读和写都保留双方：M-model 走 `ProviderSettingsStore`，M5/M9 走 `ReasoningStore` / `UsageBook` |

顺带加了一处**必要的桥**：SMC-M 的 `ModelProbe.listModelDetails` 已经把模型列表的能力提示放在 `CachedModel`
里（`reasoningEfforts` / `thinkingTypes`），所以 `ReasoningHints.of(CachedModel)` 现在是唯一的桥，
`thinkingTypes`（思考**模式**：`adaptive`/`disabled`）不会被当成请求能带的**档位**。空模式列表视为
「列表说这个模型不能思考」→ `Unsupported`。变异：把 `thinkingTypes` 当档位 → `aModelListEntryReachesTheCatalogueThroughOneBridge` 变红。

## 推断（未在设备上验证）

- **Mika 引擎每步两次记账的语义**：`MikaChatModel` 一次 `complete` 可能产生两行 event（成功一行，重试一行），
  它们 attempt 不同，所以记两次——这是「按 attempt 记」的定义。若 B3 之后的 `ModelCaller` 会为同一个
  attempt 再发射一次，`attemptId` 去重会挡住。
- **旧引擎的 `attempt` 序号从每次 `ask()` 起算**：`askTwice` 的两次请求是 1 和 2；`answerInsideTurn` 的
  追加请求在同一 `ask()` 内继续递增。没有跨 run 复用的计数器。
- **用量只在 session 存活时写入**：`UsageBook` 是 session 的懒字段。进程被杀前最后 2 秒的记账会丢
  （与 Mika 一致，「最多丢最后几秒」）。
- **模型列表接口的 hints 接线由主控做**：`ReasoningHints.of(CachedModel)` 已就绪（SMC-M 的
  `ModelProbe.listModelDetails` 会填好 `reasoningEfforts` / `thinkingTypes`），剩下的是在刷新模型列表时
  把 `detect(hints = …)` 的结果存进页面状态——那是 UI 接线，不在本任务。

## 不确定

- `role` 目前固定写 `main`：Mika 引擎的视觉/备用模型路径还没接（`M4` 的接线在主控），
  `ReasoningStore` 已按 role 存储，接线时按实际角色传入即可。
- 用量页的「按天」列表按本地时区切，但 `UsageBook` 的 `zone` 是可注入的；生产用 `systemDefault`，
  测试固定 UTC。跨时区旅行的历史数据会按当时的本地日期重新分桶（Mika 的做法，未改）。

## 风险

1. **`mika-loop-core` 的 `MikaUsage` 字段语义**：`reasoningTokens` 是 output 的子集（OpenAI/DeepSeek 口径），
   Anthropic 适配器已把 `cache_creation` 并进 input。若将来有服务商把 reasoning 单列（不并进 output），
   `tokens` 会少算——测试钉住了「子集」假设，改口径要一起改。
2. **`ReasoningWire.geminiBudget` 的名字→数字步进表**是推断（minimal 512 / low 1024 / medium 4096 /
   high 8192 / xhigh 16384 / max 24576）：Gemini 文档只写 `thinkingBudget` 数字，这些名字来自
   `thinkingLevel` 的档位名，映射关系没有官方文档背书。
3. **Anthropic `thinking.type=enabled` + `budget_tokens`** 在很新的模型上可能已被 `adaptive` 取代；
   `adaptive` + effort 是 Mika 现在的写法（其源码注释称「Claude 5.1 起」），本仓库按 Mika 跟。
4. **`usage.summary` 的句子是 `FixedTexts` 英文**：`appui` 看不到 `agent` 的资源，app 侧返回的是
   `tokens|calls|window|topModel` 的竖线串，页面自己排版；session 侧走资源。

## 没做（超出本任务）

- 模型列表接口的 hints 解析（SMC-M / 主控接线）
- 用量页本身、任务卡上的「用时 · token」渲染（UI）
- `ProviderSettingsStore` 的版本围栏（fencing）用在探测结果上（主控接线）
- 多 key 轮换、每日预算（方案 §3 明确本版不做）
