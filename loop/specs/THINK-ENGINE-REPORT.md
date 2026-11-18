# THINK 引擎报告（W1）

分支 `audit/think-engine`（从 `t10/integrate` 0437161 拉出），工作区 `/tmp/pa-b`，**未 push**。
UI（`appui/ui/Thinking.kt`）由主控在 `audit/think-ui` 做，本单没有改 `Thinking.kt`；`Chat.kt` 只加了一个**临时**分支让 `Row.Thought` 能编译（等 UI 合入后由主控的 `ThoughtRow(...)` 替换）。

## 0. 验收

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :m0c-core:test :agent:testDebugUnitTest :voice:testDebugUnitTest :appui:testDebugUnitTest :appui:assembleDebug --offline --rerun-tasks` | **BUILD SUCCESSFUL**；**m0c-core 99 / agent 266 / voice 76 / appui 57，0 失败** |
| `./gradlew -p m0/llm/jvm/okhttp test --offline --rerun-tasks` | **OkHttpConformanceTest 60/60 + StreamingListenerTest 5/5** |
| 变异 | 8 个，全部变红后还原（§6） |

新增测试：`agent/.../llm/okhttp/StreamingListenerTest`（5，M0-D 独立构建）、`agent/.../agent/ThoughtTest`（5）、`LlmPlannerStreamingTest`（3）、`history/ThoughtHistoryTest`（3）、`ReasoningRequestTest`（3）、`appui/.../think/EngineThoughtTest`（4，Robolectric 真 EngineSession）、`FakeThoughtTest`（4）。

## 1. 契约：流式监听（spec 第 1 条）

| 改动 | 位置 |
|---|---|
| `interface TurnListener { onReasoning(piece) ; onText(piece) }`（两者默认空实现）+ `ChatClient.start(request, listener)` 默认委托 `start(request)`；`ChatRequest` **未改动** | `agent/src/main/java/dev/pocketagent/llm/ChatClient.kt:78-101`；镜像 `m0/llm/jvm/contract/...`（`diff` 为空） |
| runner/所有既有客户端不改也能编译：默认实现就是旧行为 | 同上（`start(request, listener) = start(request)`） |

测试：`StreamingListenerTest.aCallerWithoutAListenerStillWorks`（只用 `start(request)` 仍拿到 Turn）。

## 2. OkHttp 客户端回调（spec 第 2 条）

| 改动 | 位置 |
|---|---|
| 解析到 `delta.reasoning` / `delta.reasoning_content` 时回调 `onReasoning`；`delta.content` 时回调 `onText`；只在**未取消且未见 finish_reason** 时投递（同一 chunk 里的片段仍属于 Turn） | `agent/.../llm/okhttp/OkHttpChatClient.kt:437-480`（`start` 重载 `:85-91`），镜像 `m0/llm/jvm/okhttp/...`（`diff` 为空） |
| 流式空闲预算（spec 第 4 条的 15 s）：`OkHttpChatClient(idleTimeoutMs=…)` 用 OkHttp 的 read timeout（每读一次重置 ="没有字节这么久就死"）；非流式请求不受影响 | `OkHttpChatClient.kt:83-90`、`:213-215`；`ProviderClients.kt:41-46`、`:56-57`（`STREAM_IDLE_TIMEOUT_MS = 15_000`） |
| Anthropic / Gemini：**本轮不开**（spec 允许），代码未动 | — |

测试（spec 第 3 条全部覆盖）：
- `theReasoningPiecesJoinToTheTurnReasoning`：`recorder.reasoning.joinToString("") == turn.reasoning`，`text` 同理。
- `nothingArrivesAfterTheFinishReason`：finish chunk 之后只剩 usage-only chunk，监听器不再收到任何片段。
- `aCancelledCallDeliversNothingAfterCancel`：20 个片段 + `throttleBody(64, 100ms)` 让流持续约 2 s，收到第一个片段后 `cancel()`，之后 600 ms 内片段数不再增长（取消真的中止 HTTP）。
- `aNonStreamingRequestNeverCallsTheListener`。

## 3. LlmPlanner（spec 第 4 条）

| 改动 | 位置 |
|---|---|
| `stream = true`，`timeoutMs = 60_000`（总上限；15 s 首包/空闲由客户端负责） | `agent/src/main/java/dev/pocketagent/agent/LlmPlanner.kt:41-58` |
| 推理片段经 `PlanContext.reasoning` 回调（默认空，既有调用者不变） | `LlmPlanner.kt:60-66`；`AgentTypes.kt:66-77`（`PlanContext` 新增 `language`、`reasoning`） |
| 系统提示词：按 `context.language` 明确写推理语言（中文界面用实测有效的 `Write all of your reasoning in Simplified Chinese (简体中文), because the user reads it.`）；并写明**只能规划 M0 Inbox（dev.pocketagent.m0target，收件人「测试收件人」）**，用户要别的 App 时 pkg 照实填 | `LlmPlanner.kt:76-99`（`plannerSystemPrompt`） |
| `reasoning_effort: "high"` 只给 DeepSeek：`OkHttpChatClient(reasoningEffort=…)` 只在 `spec.id == DEESEEK` 时非空 | `OkHttpChatClient.kt:76-83`、`:935-940`（`RequestJson.encode`）；`ProviderClients.kt:33-46`、`:65-67` |

测试：`LlmPlannerStreamingTest.thePlanRequestStreamsAndDeliversReasoningThroughTheContext`（stream=true、60 s、片段原样到达）、`theSystemPromptAsksForTheReasoningLanguageExplicitly`（中英两种原句、M0 Inbox 与「不要改写成 M0 Inbox」）、`aPlanForAnotherAppStillCarriesItsRealPackage`；`ReasoningRequestTest.deepSeekGetsReasoningEffortHigh` / `anotherOpenAiProviderNeverGetsTheUnknownField` / `aNonDeepSeekCustomEndpointAlsoOmitsIt`（真实客户端 + MockWebServer，断言实际请求体）。

## 4. `Row.Thought` 与生命周期（spec 第 5、7 条）

| 改动 | 位置 |
|---|---|
| `Row.Thought(id, text, startedAt, endedAt: Long?)` + 8 KB 上限常量与 `capped()` | `agent/src/main/java/dev/pocketagent/agent/AgentTypes.kt:24-48` |
| 状态转换抽成纯函数（插入/更新/只结束一次/停止时结束所有 live） | `agent/src/main/java/dev/pocketagent/agent/ThoughtRows.kt`（`start`/`withText`/`end`/`endAllLive`/`isLive`） |
| 片段节流与上限 | `agent/.../agent/ThoughtBuffer.kt`（`append` 最多 250 ms 一次 → ≤4 次/秒；超 8 KB 保留前 8 KB 并以 `…` 结尾） |
| 发送后立即插入（用户行之后），规划结束（成功/失败/停止）写 `endedAt`；取消用 `runInterruptible` 真正中断阻塞的 `await()`（客户端把它当 `cancel()`，HTTP 流停止） | `agent/.../agent/EngineSession.kt:84-160`、`:149-176`（`updateThought`/`finishThought`）、`:281-306`（`stop` 里 `endAllLive`） |

测试：`ThoughtTest`（`theRowEndsOnceAndKeepsItsFirstEndTime`、`stopEndsEveryLiveThought`、`theBufferStopsAtEightKilobytesAndSaysSo`、`theCapKeepsTheBeginning`、`updatesAreThrottledToFourPerSecond`）；`EngineThoughtTest`（发送后立刻有 live 行、成功后 ended、失败后 ended、`stop()` 写 ended、PlanContext 带语言）。

## 5. 历史存储（spec 第 6 条）

| 改动 | 位置 |
|---|---|
| `thought` 行写入/读出；恢复时 `endedAt == null` 一律按 `startedAt` 结束 | `agent/src/main/java/dev/pocketagent/agent/history/ChatHistory.kt:73-80`（encode）、`:113-120`（decode） |

测试：`ThoughtHistoryTest.aThoughtRoundTripsWithItsEndTime`、`aThoughtWithNoReasoningStillRoundTrips`（deepseek-chat 无推理：空文本 + 只有时长）、`aSavedLiveThoughtComesBackEnded`。

## 6. FakeSession 脚本化推理（截图用）

| 改动 | 位置 |
|---|---|
| `Script` 新增 `reasoning`（中英各一句真实推理）；`send` 插入 live Thought，`next()`/`stop`/`reset` 结束时写入脚本推理 | `appui/src/main/java/dev/pocketagent/appui/proto/FakeSession.kt:18-31`（脚本）、`:47-70`（thought 生命周期） |

测试：`FakeThoughtTest.theChineseScriptThinksInChinese`（含「微信」、汉字）、`theEnglishScriptThinksInEnglish`、`stoppingBeforeThePlanEndsTheThought`、`aResetClearsTheThoughtWithTheRest`。

## 7. 变异（8 个，全部变红后还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `ThoughtRows.end` 直接返回原行（永不结束） | `ThoughtTest` **1 failed**：`theRowEndsOnceAndKeepsItsFirstEndTime` |
| 2 | `stop()` 不结束 live 行 | `EngineThoughtTest` **1 failed**：`stoppingMidThoughtEndsItAndCancelsTheStream` |
| 3 | 历史恢复时保留 `endedAt = null` | `ThoughtHistoryTest` **1 failed**：`aSavedLiveThoughtComesBackEnded` |
| 4 | `LlmPlanner` 改回 `stream = false` | `LlmPlannerStreamingTest` + `LlmPlannerTest` **2 failed** |
| 5 | `reasoning_effort` 发给所有 OpenAI 兼容服务商 | `ReasoningRequestTest` **2 failed** |
| 6 | `ThoughtBuffer` 不节流 | `ThoughtTest` **1 failed**：`updatesAreThrottledToFourPerSecond` |
| 7 | `ThoughtBuffer` 不设 8 KB 上限 | `ThoughtTest` **1 failed**：`theBufferStopsAtEightKilobytesAndSaysSo` |
| 8 | 系统提示词改回「Think in the same language as the user」（实测无效的那句） | `LlmPlannerStreamingTest` **1 failed**：`theSystemPromptAsksForTheReasoningLanguageExplicitly` |

另有两个变异**没有**让测试变红，记录下来：①去掉监听器里的 `finishReason == null` 判断——协议层已经在 finish 之后拒绝 choice delta（`Malformed`），所以那条投递路径不可达；②让监听器漏投片段——`nothingArrivesAfterTheFinishReason` 会红，但拼接触发的是同一处代码，不重复计数。

**oracle 的时序用例**：`v3-cancel-races-completion` 在本机高负载下偶发失败（与 F 轮同一个测量窗口问题，`m0/llm/jvm/okhttp/NOTES.md` §13 已记录）；同一提交连续复跑 2 次均 60/60。

## 8. 没做到 / 需要主控知道

1. **UI 未接入**：`Chat.kt` 里 `Row.Thought` 目前用临时 `Bubble` 显示正文（只为能编译）。主控在 `audit/think-ui` 合入 `ThoughtRow(text, startedAt, endedAt)` 后，把那一个 `is Row.Thought ->` 分支替换即可；`Row.Thought` 字段与 spec 里 `ThoughtRow` 的参数一一对应。
2. **Anthropic / Gemini 不开思考**（spec 明确本轮不做）：它们的 `start(request, listener)` 走默认实现，不回调。
3. **DeepSeek 之外的推理模型**（如 OpenRouter 上的 reasoner）会在 `reasoning` / `reasoning_content` 片段上正常回调，但不会收到 `reasoning_effort`（只有 DeepSeek 官方端点发它）。
4. **真实服务未联调**（按分工由主控在 5560 做）：全部测试走 MockWebServer；`reasoning_effort`、语言提示词、流式拼接都有按 spec 复现步骤写的用例。
5. **超时的 15 s 首包**：用 OkHttp 的 read timeout 实现（每读一次重置）。它与"首包 15 s"在同一粒度上等价（首读也要在 15 s 内返回），但没有单独区分"首包"和"之后的空闲"两个不同预算——spec 两段都是 15 s，所以行为一致。
6. **`Row.Thought` 不进通知**：`TaskNotifier` 只读 `Row.Task`，推理文本不会出现在通知里（spec 第 8 条）；日志同理，全仓没有打印 reasoning 的语句。
