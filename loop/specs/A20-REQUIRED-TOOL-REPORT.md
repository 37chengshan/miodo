# a20：屏幕循环的请求要求模型必须调工具

分支 `fix/vd-frames-1123`（已合 int `4a2f03e7`）。不碰 UI、不加依赖、未找/读/打任何 key、未联网。

## 现象与原因

5560 真模型日志 `turn tool=NoAction`：五步任务里 1–3 轮只说话不调工具，每轮 4–6 秒，连续三次 → `MODEL_NO_ACTION`。
原因候选成立：`OkHttpChatClient` 的请求体固定 `tool_choice: "auto"`（原 `:1062`），模型可自由以文字作答。

## 1. 开关

`ChatRequest.requireToolUse: Boolean = false`（`agent/.../llm/ChatClient.kt`）。默认关，只有屏幕循环打开。

**查过的每个 `ChatRequest(` 生产调用方**：

| 调用方 | 位置 | tools | 开关 | 理由 |
|---|---|---|---|---|
| 屏幕循环 `next` | `ModelDisplayPlanner.kt:102` | `offered(context)` | **打开** | 每轮本该是动作 |
| 屏幕循环 `nextFromText`（OCR 屏） | `ModelDisplayPlanner.kt:132` | `offered()` | **打开** | 同上 |
| 屏幕循环 `nextVision`（看图屏） | `ModelDisplayPlanner.kt:170` | `VISION_TOOLS` | **打开** | 同上；它同样要动作（tap/wait/done） |
| `list_apps`/`open_app` 的追问 | `ModelDisplayPlanner.kt:244`（复用 `answer.request`） | 继承 | **继承打开** | 追问是对上一次请求的续问，用户看到的仍是同一轮动作 |
| 聊天/规划 `LlmPlanner` | `LlmPlanner.kt:170` | `emptyList()` | 关 | 规划阶段的文字就是答案 |
| 看图描述 `VisionAccess` | `vision/VisionAccess.kt:98` | `emptyList()` | 关 | 它要的是一句话/一个框，不是工具 |
| 连接探针 `ModelProbe` | `llm/probe/ModelProbe.kt:175` | `emptyList()` | 关 | "ping" 的回答就是文字 |
| Anthropic 客户端 | `llm/anthropic/` | — | 不适用 | 不读这个字段，协议不同 |
| Gemini 客户端 | `llm/gemini/` | — | 不适用 | 同上 |

后四个即使调用方误开也不会有变化：`encode` 只在 `tools.isNotEmpty()` 时写 `tool_choice`，而它们都是空表（有测试
`aRequestWithNoToolsCarriesNoChoiceAtAll`）。

## 2. 请求体三形态

`RequestJson.encode(request, reasoningEffort, toolChoice)`：

| requireToolUse | tools | 写出 |
|---|---|---|
| false（所有其它调用方） | 非空 | `"tool_choice": "auto"` — 与改动前**逐字节一致** |
| true | 非空 | `"tool_choice": "required"` |
| 任意 | 空 | 不写 `tool_choice`（与改动前一致） |

"逐字节一致"由 `theSwitchOffSendsAutoExactlyAsBefore` 直接断言解析出的值；CI 里的 conformance 工程不在 gradle
构建内（独立工程），本次没有跑它。

## 3. 供应商不认 required 的退路

只在**同时**满足时触发一次：`4xx` 且 `tool_choice` 当前是 `"required"` 且 响应体**提到 tool_choice**。
满足则改成 `"auto"` 重发一次，并把 `(baseUrl, model)` 记进进程内 `RefusesRequiredToolChoice`；此后同一端点同一
模型第一次就用 `auto`（不再付被拒的那一次）。

不允许触发：其它 4xx（`anUnrelated4xxIsNotFallenBackFrom`、`aRefusalWithNoMentionOfToolChoiceIsNotFallenBackFrom`）、
429/5xx（`aRateLimitOr5xxKeepsTheExistingRetryPolicy`：仍走既有重试，且两次都带 `required`）、超时、无工具请求。

次数与计费语义：`Turn.attempts` = 实际 HTTP 请求数，被拒的那次**计入**（测试断言 2）。既有 429/5xx 重试策略
（`isRetryable`、最多 3 次）一字未改；退回不占用那个配额，是独立的一次。

### thinking 与 required 会不会同时出现

现状：`reasoning_effort` **只**发给 DeepSeek 官方 host（`ProviderClients.wantsReasoningEffort`：`spec.id == DEEPSEEK`
且规范化 host 等于 DeepSeek 自己的域名）；其它 OpenAI 兼容供应商一律不带该字段。而 DeepSeek 接受
`tool_choice: "required"`，所以"开 thinking 又开 required"只可能发生在 DeepSeek 上，那里不会被拒。
Anthropic/Gemini 走另一套客户端，不读 `requireToolUse`，也不发 `reasoning_effort`。

即：**当前代码里不存在"某供应商在 thinking 模式下拒绝 required"的组合**；若将来给其它供应商加 thinking 参数，
退回逻辑会自动覆盖它（只要错误体提到 tool_choice）。

## 4. required 下仍不调工具

`ModelDisplayPlanner` 的 NoAction/提醒逻辑（`turnToTool` 的 `NoAction`、`takeReminder`、`reply.reset`）**未改**。
required 只是让供应商多一次机会；模型仍可能不调，现有路径照旧（本工作未动，也无测试变化）。

## 5. 测试

`agent/src/test/java/dev/pocketagent/llm/okhttp/RequiredToolChoiceTest.kt`（10 条，MockWebServer）：

| 测试 | 断言 |
|---|---|
| `theSwitchOffSendsAutoExactlyAsBefore` | 关：`auto` |
| `theSwitchOnSendsRequired` | 开：`required` |
| `aRequestWithNoToolsCarriesNoChoiceAtAll` | 空 tools：不写键 |
| `aProviderThatRefusesRequiredIsAskedOnceMoreWithAuto` | 先 `required` 后被拒 → `auto`，attempts=2 |
| `theRefusalIsRememberedForThatEndpointAndModel` | 下一次直接 `auto` |
| `aRefusalForOneModelDoesNotChangeAnother` | 同端点不同模型仍 `required` |
| `anUnrelated4xxIsNotFallenBackFrom` | 认证 400：不退回，只 1 个请求 |
| `aRateLimitOr5xxKeepsTheExistingRetryPolicy` | 429 走既有重试，两次都 `required` |
| `aRefusalWithNoMentionOfToolChoiceIsNotFallenBackFrom` | 400 但没提 tool_choice：不退回 |
| `onlyTheScreenLoopTurnsItOn` | 三个非屏幕调用方都不含 `requireToolUse`；planner 恰好 3 处 `= true` |

变异（都变红）：

| 变异 | 红在哪 |
|---|---|
| `encode` 恒写 `auto`（忽略开关，即原 bug） | 4 条（含 required 与退回相关） |
| 不记忆被拒 | `theRefusalIsRememberedForThatEndpointAndModel` |
| 任何 4xx 都退回 | `anUnrelated4xxIsNotFallenBackFrom`、`aRefusalWithNoMentionOfToolChoiceIsNotFallenBackFrom` |
| planner 不打开开关 | `onlyTheScreenLoopTurnsItOn` |

四模块全绿：`m0c-core 712 / m0c-lib 334 / agent 1527（1 skip）/ appui 483`，0 fail。

## 没验到

- 真模型行为（由主控测）：required 之后是否真的减少了 NoAction。
- 没有跑独立 conformance 工程（不在本仓库 gradle 构建里）；"逐字节一致"只有单元断言与"空 tools 不写键"的断言。
- 未验证任何具体供应商的 required 支持度——只有退回路径与记忆。
