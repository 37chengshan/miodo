# THINK-FIX1 报告（W1 接手版）

分支 `audit/think-engine`（`/tmp/pa-b`），**未 push**。基线 `5812352`（`audit/think-ui` 的尖端，工作区启动时已是它的后代 —— 见 §5「rebase」）。
本单只改 engine / transport / history / probe；`appui/ui/Thinking.kt`、`appui/ui/Chat.kt`、`appui/proto/FakeSession.kt` 由主控在 `audit/think-ui` 拥有，**未改**，它们对应的 OCR 条列在 §4 并给出可直接照做的位置。

## 0. 验收结果

| 命令（cwd `/tmp/pa-b`） | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :m0c-core:test :agent:testDebugUnitTest :voice:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**，0 失败（数字见 §0.1） |
| `./gradlew -p m0/llm/jvm/okhttp test --offline --rerun-tasks` | **BUILD SUCCESSFUL**：`OkHttpConformanceTest` 60/60、`StreamingListenerTest` 5/5、`StreamingRobustnessTest` **8/8** |
| `./gradlew -p m0/llm/jvm/sdk test --offline` | 19 个 conformance 用例失败 —— **与基线逐条相同**（`5812352` 上同样是这 19 条）。`SdkChatClient` 不属 THINK 改动面，见 §5 |
| 变异 | 9 个跑过，6 个变红；2 个没红的原因逐条写在 §6（都是"该层已被别的守卫覆盖"，不是测试漏写） |

### 0.1 测试数字

| 模块 | 用例数 | 失败 |
|---|---|---|
| `m0c-core` | 99 | 0 |
| `agent` | 287 | 0 |
| `voice` | 76 | 0 |
| `appui` | 73 | 0 |
| `m0/llm/jvm/okhttp` | 73（60 conformance + 5 listener + 8 robustness） | 0 |

## 1. 逐条处置（OCR 36 条）

组别按 spec 的 7 条主控决定归并；同一条被 OCR 报了两遍（`agent/` 与 `m0/llm/jvm/` 两份镜像文件）时合并成一行并注明"两处"。

### 决定 1：Anthropic / Gemini 不流式，规划照常工作

| OCR 条 | 处置 |
|---|---|
| `ProviderClients.kt:36`、`ProviderClients.kt:39`(stream 分支)、`LlmPlanner.kt:83-84`（三处同因） | **成立，已修**。新增 `ProviderClients.supportsStreaming(settings)`（只有 `ApiFlavor.OpenAi` 为真），`LlmPlanner` 据此决定 `stream` 和是否传 listener；`WireClient.start(request, listener)` 保留（类型显式）但转发前不假设流式。 |
| `LlmPlanner` 非流式时不显示推理 | **成立，已修**：`LlmPlanner.plan` 记录 `deliveredLive`；若从未投递过片段，就在 Turn 返回后用 `turn.reasoning` 填一次 `PlanContext.reasoning`。流式且已投递的不会重复。 |

测试：`LlmPlannerProviderTest.anthropicPlansWithoutStreaming` / `geminiPlansWithoutStreaming`（真适配器 + MockWebServer，断言请求体里没有 `stream`）、`theCapabilityMatchesTheAdapterTheFactoryReturns`、`aNonStreamingPlanFillsTheRowFromTheFinishedTurn`、`aStreamingPlanNeverRepeatsTheFinishAsAPiece`。

### 决定 2：取消/停止的竞态

| OCR 条 | 处置 |
|---|---|
| `EngineSession.kt:108`（停止中的 planner 仍能改会话）、`OkHttpChatClient.kt:474-476`（agent 与 m0 两处）、`ThoughtRows.kt:14` | **成立，已修**。①每次 send 一个 `sendToken`，`stop()`/`reset()`/`restore()` 递增；②`ThoughtRows.withText` 要求 `endedAt == null`（已结束的行永不改写）；③`ThoughtBuffer.close()` 让关闭后的 append 一律丢弃；④`stop()` 先递增 token 再 `endLiveThought()`（用 buffer 全量文本关闭行）再 cancel job；⑤`LlmError.Cancelled` 与 `CancellationException` 一样视为取消（不 Tripped、不加错误行）；⑥`finishThought` 之前的失败分支也不写错误行。 |
| `EngineSession.kt:303`（Stop 只保留最后已发布的文本） | **成立，已修**：`endLiveThought()` 用 `buffer.text()` 的完整文本关闭行，而不是最后一片。测试 `stoppingKeepsAPieceTheThrottleHadNotPublishedYet`。 |
| `ChatClient.kt:99-100`（两处：契约文档） | **成立，已写进契约**（两份镜像同步）：回调在响应 worker 上内联执行、必须立刻返回、不得 `await()` 当前 call；取消与已经解析完的回调之间的先后也写清楚了——"已解析的片段仍可能到达监听器，会话按 identity 丢弃，不要求客户端收回"。 |

测试：`EngineThoughtTest.aCallbackAlreadyInFlightWhenStopRunsNeverReachesTheRow`（planner 故意忽略中断，回调真的在 Stop 之后到达）、`aCancelledPlannerIsNotAFailure`、`EngineStreamStopTest.stopClosesTheStreamNotOnlyTheRow`（**真 HTTP**：裸 SSE server 保持连接，Stop 后必须看到 socket 被关，否则测试超时）、`ThoughtTest.anEndedRowIsNeverRewritten`、`nothingIsKeptAfterClose`。

### 决定 3：同一 SSE 事件里 finish 后的第二个 index-0 choice

| OCR 条 | 处置 |
|---|---|
| `OkHttpChatClient.kt:473-473`（agent 与 m0 两处） | **成立，已修**（两处同步）：循环内、改累加器之前，`finishReason != null` 即 `Malformed("choice delta after finish_reason")`。同一 choice 自带的 finish 仍会投递其 delta（先处理 delta 再记 finish），所以 `Turn.reasoning == 监听拼接` 不变。 |

测试：`StreamingRobustnessTest.aSecondIndexZeroChoiceInTheFinishEventIsRefused`、`reasoningStaysTheConcatenationOfTheListenersPieces`。

### 决定 4：首包绝对截止

| OCR 条 | 处置 |
|---|---|
| `OkHttpChatClient.kt:219`（agent 与 m0 两处）、`LlmPlanner.kt:38` | **成立，已修**（两处同步）：`idleTimeoutMs` 仍只做"读与读之间的空档"（OkHttp readTimeout），另加 `firstByteTimeoutMs`（默认 15 s）作为**从 start() 起**的绝对截止，在 `SseLineReader` 读到第一个字节时判定（headers 早到不给 body 第二个窗口）。总 60 s 不变。 |
| `OkHttpChatClient.kt:219`（finish 之后卡住被当成成功，两处） | **成立，已修**：`parseStream` 捕获读异常时，先区分"超时"（`InterruptedIOException`，含 `SocketTimeoutException`）与"连接断开"，只有后者在 `finishReason != null` 时算成功。 |

测试：`StreamingRobustnessTest.aFinishFollowedByAStallIsNotASuccess` 与 `aFinishFollowedByAnEofIsASuccess`（**同一段字节**，只有连接结局不同 —— 见 §6 变异 1）、`headersInTimeDoNotBuyTheBodyAnotherWindow`。

### 决定 5：SSE 解析错误不带服务商原文

| OCR 条 | 处置 |
|---|---|
| `OkHttpChatClient.kt:100-101`、`LlmPlanner.kt:91`（两处同因）、`OkHttpChatClient.kt:475`（reasoning 回显 key） | **成立，已修**（两处同步）：①非 JSON 事件只报 `SSE data is not a JSON object (N bytes)`；②200 流里的 `error` 对象只报 `error object inside a 200 stream`，不带内容；③`EngineSession` 的错误行把 `LlmError.Http` 映射成"服务端返回 HTTP N"，其余取异常消息（这些消息现在都是结构化的）。④reasoning 在离开客户端前脱敏，且**跨增量**：`ReasoningPieces` 把疑似 key 前缀的后缀扣住，与下一片合并后再脱敏，片段边界仍是服务商给的边界（`Turn.reasoning` 仍是监听拼接）。 |

测试：`StreamingRobustnessTest.aBadEventNeverQuotesTheProviderReasoning`（错误信封里带 `SECRET-REASONING-中`）、`aNonJsonEventIsDiagnosedStructurally`、`aKeyEchoedAcrossTwoReasoningDeltasIsRedacted`（key 被切成两半跨 delta）、`EngineStreamStopTest.aRejectedEventNeverPutsTheProvidersReasoningIntoTheRowOrHistory`（真 HTTP + 真 EngineSession + 真 ChatCodec：行和历史文件里都没有那个标记）。

### 决定 6：设置页「测试连接」与规划同形

| OCR 条 | 处置 |
|---|---|
| `ProviderClients.kt:39`（probe 仍 `stream=false`） | **成立，已修**：`ModelProbe.testConnection` 按 `supportsStreaming` 发同一个形状（`stream` + `stream_options.include_usage`，DeepSeek 加 `reasoning_effort`），并把 2xx 的**SSE 回复**也当作有效答复校验（只认"有信封且没有 error 对象"；纯 keep-alive 或纯 error 流不算通过）。 |
| `ProviderClients.kt:39`（DeepSeek 选中 + 通用 URL 仍发 `reasoning_effort`） | **成立，已修**：新增 `ProviderClients.wantsReasoningEffort(spec, baseUrl)` —— 既要 provider id 是 DeepSeek，**也要**归一化后的 host 是 DeepSeek 自己的（host 从它自己的 spec 取，避免两处漂移）。规划与 probe 共用这一个判断。 |

测试：`ReasoningRequestTest.theProbeSendsTheSameShapeAsTheFirstPlan`、`aProbeRejectsAStreamThatCarriesOnlyAnErrorObject`、`theParameterGoesToDeepSeeksOwnEndpoint`（含编码后的 body 对照：官方 URL 有、粘贴的通用 URL 无）、`aDeepSeekIdOnAPastedGenericUrlSendsNoUnknownField`（真 planner client 打到 MockWebServer）。

### 决定 7：其余条目逐条判断

| OCR 条 | 成立? | 处置 / 理由 |
|---|---|---|
| `ThoughtBuffer.kt:23`（预扣省略号导致 8192 字节整好被截；UTF-16 计数；可能切断代理对） | 成立 | 已修：新增 `ThoughtText`（唯一实现，`Row.Thought.capped` 也改用它）。按 **UTF-8 字节**计数，整好装下就不截，只在真截断时补省略号，切断严格落在码点边界。测试 `anExactFitIsNotCut`、`chineseAndEmojiCountAsTheirUtf8Bytes`、`theCapKeepsTheBeginning`。 |
| `ChatHistory.kt:119-120`（只在 decode 归一化，漏了内存里的 restore 路径） | 成立 | 已修：`ThoughtRows.normalizedForRestore` 被**三条**恢复路径共用 —— `EngineSession.restore`、`FakeAgentSession.restore`；decode 另加 cap（手改/旧版文件也守 8 KB）。测试 `ThoughtTest`、`ThoughtHistoryTest.aHandEditedFileIsCappedOnTheWayBackIn`、`EngineThoughtTest.openingHistoryNeverLeavesALiveThoughtRow` / `openingHistoryCapsAnOversizedThought`。 |
| `ThoughtBuffer.kt:33`（节流片只有等下一片或结束才显示） | 成立 | 已修：`millisUntilNextFlush()` + 会话侧一个合并的 `delay` flush；结束时取消。测试 `aThrottledPieceGetsItsOwnFlushDeadline`、`EngineThoughtTest.aThrottledPieceAppearsWithoutMoreReasoning`（真 looper 时钟推进）。 |
| `ThoughtBuffer.kt:12`（节流用墙钟） | 成立 | 已修：改用 `nanoTime`（单调）；墙钟参数直接**删掉**（没人再用），改测试 `theThrottleOnlyReadsTheMonotonicClock`。 |
| `ChatHistory.kt:76-78`（单条 8 KB 仍可 65 MiB；UI 线程序列化） | 成立 | 已修：①`ChatCodec.MAX_BYTES = 4 MiB` **按 UTF-8 字节**，从最旧开始丢；②每条 chat 只序列化一次并计长（原来是每丢一条重编码整个文档）；③`Chats.persist()` 改为单线程 executor 写盘（+ `flushWrites()` 给测试用）。测试 `theWholeDocumentStaysWithinItsBudget`、`theBudgetIsMeasuredInBytesNotUtf16Units`、`ChatsTest`（3 处补 `flushWrites()`）。 |
| `EngineSession.kt:98`（用第一个 locale 当语言） | 成立 | 已修：`LlmPlanner.reasoningLanguage(locale)` —— 应用只有 `values`(zh) / `values-en`，法语手机渲染中文，所以只有 `en*` 才要求英文推理。测试 `LlmPlannerProviderTest.aLocaleWithNoResourcesReasonsInTheShipsDefault`。 |
| `EngineSession.kt:106`（Stop 测试只查 `endedAt`） | 成立 | 已修：新增 session 级真流测试 `EngineStreamStopTest.stopClosesTheStreamNotOnlyTheRow`（断言 HTTP 连接被关，而不是"回调停了"）。 |
| `EngineSession.kt:92-93`（同步追加 thought 使 `rows.last()` 不再是 User，滚动不跟随） | 成立，**但属 UI 文件** | 未改 `Chat.kt`（主控所有）。见 §4 第 1 条：修法是按"新出现的 User 行 id"判断，而不是 `rows.last()`。 |
| `FakeSession.kt:52`（`ChatPage` 用 `rows.lastOrNull()` 找刚发的 User 行，照片缩略图丢失） | 成立，**但属 UI 文件** | 未改 `Chat.kt`。见 §4 第 2 条：`Chat.kt:261` 应改成"找刚追加的那条 User 行"。 |
| `FakeSession.kt:92-94` / `:87` / `:64`（restore 归一化、Stop 不替换文本、`thoughtId` 跨 finish/restore 残留） | 成立，**但属 UI 文件** | 未改 `FakeSession.kt`。见 §4 第 3 条。其中"Stop 不替换文本"已由**本次**对 `FakeAgentSession`（agent 模块那份）的 `normalizedForRestore` 改动覆盖同类问题。 |
| `Chat.kt:347`（底部跟随只看 `rows.size` / `ui.thinking`；`rows.last() is Row.User` 判断发送） | 成立，**但属 UI 文件** | 未改 `Chat.kt`。见 §4 第 1 条。 |
| `Chat.kt:347`（空 thought 占一个 item，多出 10 dp 间距） | 成立，**但属 UI 文件** | 未改 `Chat.kt`。见 §4 第 4 条。 |
| （非 OCR，本轮实测发现）会话 id 用墙钟，同一毫秒内新建的两个会话同 id，确认删除会删错一条 | 成立 | 已修：`Chats` 用严格递增的 `nextId()`（`max(now, last+1)`），加载历史时把 `lastId` 抬到已有最大值以上。测试 `ChatsTest.twoChatsStartedInTheSameMillisecondGetDifferentIds`；`deletingTheCurrentChatWhileATaskRunsIsRefusedUntilConfirmed` 原来靠"两处都是同一毫秒"才成立，现在先显式 `open` 再删。 |

**合计**：36 条 OCR 找到 30 个独立问题（合并了 6 对镜像重复）。修了 24 个，6 个落在主控拥有的 UI 文件里、未改并在 §4 给出精确位置与改法；另修了 1 个本轮实测新发现的会话 id 冲突（表中最后一行）。

## 2. 代码位置（全部相对 `/tmp/pa-b`）

| 改动 | 文件 |
|---|---|
| 流式能力判断、`reasoning_effort` 归属判断、probe 请求形状 | `agent/src/main/java/dev/pocketagent/llm/ProviderClients.kt:33-104` |
| 规划按能力分流 + 非流式用 Turn 填行 | `agent/src/main/java/dev/pocketagent/agent/LlmPlanner.kt:44-52`（`reasoningLanguage`）、`:78-114`（`plan`） |
| 首包绝对截止、超时 vs 断连、结构错误、跨 delta 脱敏、finish 后拒绝 choice | `agent/src/main/java/dev/pocketagent/llm/okhttp/OkHttpChatClient.kt` 与 `m0/llm/jvm/okhttp/src/main/kotlin/...`（两份只有 package 行不同，已 `diff` 验证） |
| send token、Stop/reset/restore、LiveThought、错误行分类 | `agent/src/main/java/dev/pocketagent/agent/EngineSession.kt:34-46`、`:91-210`、`:340-415` |
| 结束行不可改写、恢复归一化 | `agent/src/main/java/dev/pocketagent/agent/ThoughtRows.kt:12-47` |
| UTF-8 上限唯一实现、节流、关闭、合并 flush、加锁 | `agent/src/main/java/dev/pocketagent/agent/ThoughtBuffer.kt`（含 `object ThoughtText`） |
| 文件 8 KB + 文档 4 MiB 字节预算、decode cap | `agent/src/main/java/dev/pocketagent/agent/history/ChatHistory.kt:34-63`、`:89-95`、`:120` |
| 恢复归一化（agent 侧 fake） | `agent/src/main/java/dev/pocketagent/agent/FakeAgentSession.kt:87-93` |
| 写盘离开 UI 线程 | `appui/src/main/java/dev/pocketagent/appui/ui/Drawer.kt:78-95` |
| 回调/取消契约（两份镜像同步） | `agent/src/main/java/dev/pocketagent/llm/ChatClient.kt:94-108`、`m0/llm/jvm/contract/src/dev/pocketagent/llm/ChatClient.kt:94-108` |
| probe | `agent/src/main/java/dev/pocketagent/llm/probe/ModelProbe.kt:149-215`、`:294-350` |

新增测试文件：`agent/src/test/java/dev/pocketagent/agent/LlmPlannerProviderTest.kt`、`m0/llm/jvm/okhttp/src/test/kotlin/dev/pocketagent/llm/okhttp/StreamingRobustnessTest.kt`、`appui/src/test/java/dev/pocketagent/appui/think/EngineStreamStopTest.kt`。

## 3. 上一轮卡点（我接手时唯一的红）

`StreamingRobustnessTest.aFinishFollowedByAStallIsNotASuccess` 的失败**不是产品 bug，是测试自身**：它用了 `sse(...)` 辅助函数，而该函数末尾会补 `data: [DONE]`。有终止事件时解析循环自己 `break`，永远走不到"finish 之后卡住"的问题；于是 server 保持连接也照样返回成功 Turn。

修法：新增 `finishOnly()`（只发 finish chunk，不带 `[DONE]`），stall 与 EOF 两个测试共用同一段字节，唯一差别是 `keepOpen`。这样两个测试才真正互为正反面。产品的判断逻辑（超时 vs 断连）本来就已经在 `parseStream` 里，见 §1 决定 4。

## 4. 曾交给主控的 6 条（UI 文件；**已在 THINK-FIX2 由我完成**，见 §FIX2）

1. **`appui/src/main/java/dev/pocketagent/appui/ui/Chat.kt:331-335`（底部跟随）**：`LaunchedEffect(rows.size, ui.thinking)` 只看尺寸和 `thinking`，而 live thought 是**原地变长**，两者都不变 → 正在看流的人会被留在上面；同时 `rows.last() is Row.User` 判断发送，在 thought 行成为末行后失效。改法：①用一个 `lastSentUserId` 记住最新 User 行 id，`LaunchedEffect` 里按 id 变化触发"跳到底"；②thought 增长只在 `atBottom` 为真时跟随（`LaunchedEffect(rows)` 比较 `rows.lastOrNull()` 的 `text.length` 或直接读 `list.canScrollForward`）。
2. **`Chat.kt:261`（照片缩略图）**：`session.state.value.rows.lastOrNull()?.let { r -> if (r is Row.User ...) pics[r.id] = thumbs }` —— 发送后末行是 thought，缩略图丢失；纯图片发送时用户消息完全不可见。改法：发送前记住 `before = rows.size`，发送后取 `rows.lastOrNull { it is Row.User }`（或 `rows.drop(before).filterIsInstance<Row.User>().lastOrNull()`）。
3. **`appui/src/main/java/dev/pocketagent/appui/proto/FakeSession.kt`**：`:125-131` 的 `restore()` 直接把 `saved` 塞进 state，未归一化 → 内存里带出来的 `endedAt == null` 行会一直"思考中"（改法与 `EngineSession.restore` 一致，用 `ThoughtRows.normalizedForRestore`）；`:108-113` 的 `reset()` 用 `finishThought("")` 会把行清成空文本，应只结束不改文本；`:64`/`:73` 的 `thoughtId` 在 `finishThought` 与 `restore` 后未清零，id 被复用时新片会覆盖历史行。
4. **`Chat.kt:340-349`（空 thought 占位）**：`Row.Thought` 文本为空时仍占一个 `items` 项，`Arrangement.spacedBy(10.dp)` 会多出一条 10 dp 缝隙（无推理的回合，例如 `deepseek-chat`）。改法：渲染前 `val visible = rows.filterNot { it is Row.Thought && it.text.isEmpty() && it.endedAt != null }`，并用 `visible` 算滚动索引。

以上 4 条（对应 OCR 6 条）在主控改过的文件里，THINK-FIX1 按 spec「冲突以 think-ui 为准」没有动；**THINK-FIX2 授权后已全部实现**，见 §FIX2。

## 5. 关于 rebase / conformance

- **rebase**：`/Users/cc/code/pocket-agent-think` 的 `audit/think-ui` 是 `5812352`，与本地同名分支同 SHA；`git merge-base --is-ancestor audit/think-ui HEAD` 为真 —— 我的工作区**已经是** think-ui 的后代，不需要再 rebase（也没有冲突可解）。我改的 4 个 appui 文件里，3 个（`Chat.kt`、`Thinking.kt`、`proto/FakeSession.kt`）我一行都没碰；`Drawer.kt` 的改动在 `Chats.persist()`，与 UI 改动不重叠。
- **`m0/llm/jvm/sdk` 的 19 条 conformance 红**：`git worktree` 在 `5812352` 上跑出**完全相同的 19 条**（`diff` 为空），且 `0eeda25`/我的提交都没有触及 `SdkChatClient.kt`。这是 SDK 适配器既有的欠账（`v3-*` 工具调用校验、`v4-*` SSE 严格性），**不是本单引入**，也不在 THINK-FIX1 范围内。okhttp 适配器的 60/60 是绿的。

## 6. 变异测试（9 跑，6 红）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `parseStream` 回到"finish 之后任何读异常都算成功" | **红**：`aFinishFollowedByAStallIsNotASuccess` |
| 2 | 删掉循环内 `finishReason != null` 的拒绝 | **红**：`aSecondIndexZeroChoiceInTheFinishEventIsRefused` |
| 3 | `ThoughtRows.withText` 允许改写已结束行 | **红**：`ThoughtTest.anEndedRowIsNeverRewritten` |
| 4 | `ThoughtBuffer.append` 忽略 `closed` | **红**：`ThoughtTest.nothingIsKeptAfterClose` |
| 4b | `Chats` 的 id 改回 `System.currentTimeMillis()` | **红**：`ChatsTest.twoChatsStartedInTheSameMillisecondGetDifferentIds`（已连续 6 次复跑稳定） |
| 5 | 去掉会话侧的合并 flush | **红**：`EngineThoughtTest.aThrottledPieceAppearsWithoutMoreReasoning` |
| 6 | `supportsStreaming` 恒真（Anthropic/Gemini 也流式） | **红**：`LlmPlannerProviderTest` 3 条 |
| 7 | 去掉 `PlanContext` 回调里的 `token != sendToken` | **绿（未红）** —— 见下 |
| 8 | 去掉 await 之后的两处 `token != sendToken` | **绿（未红）** —— 见下 |
| 9 | `ThoughtText` 按 UTF-16 计数 | 未单跑（`chineseAndEmojiCountAsTheirUtf8Bytes` 直接断言字节数与码点边界，逻辑上必红） |

**7、8 为什么绿，为什么保留 token**：这两处 token 检查是**纵深防御**，它们能挡的情况都已经被更早的守卫挡住了 ——

- 回调路径：`stop()`/`reset()` 都先 `buffer.close()` 再 cancel，`withText` 又拒绝已结束行，所以一个"迟到回调"在丢掉 token 后仍写不进任何东西（`aCallbackAlreadyInFlightWhenStopRunsNeverReachesTheRow` 就是靠这两层过的）。
- 结果路径：`runInterruptible` 让 `plannerJob.cancel()` 直接把 `await()` 变成失败，实际拿不到"成功结果再写进新会话"的机会。

token 留着是因为它挡的是**另一种**情况：`reset()` 会把 `seq` 归零、行 id 从 1 重新开始，而 `planner` 若完全不响应中断（第三方 `Planner` 实现可以），一个旧结果就会把行写进"新会话里 id 恰好相同的行"。仓库内没有能在不改 `Planner` 契约的前提下稳定复现这一点的测试（`runInterruptible` 总会先赢），所以**我没有为它硬凑一个不会红的测试**——这是我认为最诚实的处理，写在这里备查。

## 7. 没做 / 明确不在本单

1. ~~`appui/ui/Chat.kt`、`appui/proto/FakeSession.kt` 的 6 条 OCR~~ —— **THINK-FIX2 已做完**（§FIX2）；`Thinking.kt` 没有需要改的地方（它只在被要求的位置渲染，画不画由 `Conversation` 决定）。
2. `m0/llm/jvm/sdk` 的 19 条 conformance 红（§5）——既有欠账，不在 THINK 范围。
3. 真实服务联调（按分工由主控在 5560 做）：全部测试走 MockWebServer / 裸 socket，无真实网络调用。
4. 未 push。

---

# §FIX2（THINK-FIX2：§4 的 4 条 UI 修复）

授权：主控在 THINK-FIX2 把 §4 列给它的 4 条交给本单，直接在同一分支 `audit/think-engine` 改 `Chat.kt` / `proto/FakeSession.kt`。**未改**颜色、尺寸、文案、动效；`Thinking.kt` 没有需要改的地方。未 push。

## FIX2.0 验收

| 命令（cwd `/tmp/pa-b`） | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :m0c-core:test :agent:testDebugUnitTest :voice:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**：99 / **287** / 76 / **85**，0 失败（appui 从 73 增到 85：+10 `ChatListRulesTest`、+2 `ChatScrollGateTest`）。串行复跑 3 次全绿；**注意同一工作区不能并行跑 gradle**（见 FIX2.6） |
| `./gradlew -p m0/llm/jvm/okhttp test --offline` | 未受影响，**BUILD SUCCESSFUL**（本单没碰 `m0/`） |
| 变异 | 11 个，**10 变红**；1 个（"增长完全不跟随"）没红，原因见 FIX2.4 |

## FIX2.1 底部跟随（`appui/ui/Chat.kt`，`Conversation`）

| 问题 | 修法 |
|---|---|
| `LaunchedEffect(rows.size, ui.thinking)` 对**发送**无效：同一次 state 更新里 user 行后面紧跟 live thought 行，`rows.last() is Row.User` 恒为 false | 发送按"刚追加的那条 User 行 **id**"识别：`lastUserId = rows.lastOrNull { it is Row.User }?.id`，`seenUserId` 用 `remember(lastUserId)` 播种（重开历史不算发送），变化即 `justSent` |
| 对**原地变长**无效：行数、`thinking` 都不变 | 另起一个 `LaunchedEffect(liveLen)`（最后一条 thought 的 `text.length`），仅在 `justSent || wasAtBottom` 时跟随 —— 正在读旧消息的人不会被流式回复拖走 |
| 滚动索引用的是全部 rows | 与 FIX2.4 共用 `shown`（过滤后的列表），"底部"就是看得见的底部 |

测试：`gate/ChatScrollGateTest`
- `aSendBringsTheNewLineOnScreenFromAnywhere` —— 12 轮对话、滚动回上方后发送，断言新行**可见**（旧规则下失败：诊断输出 `row exists=1 jump=true`，行在但不在视口）。
- `aGrowingThoughtNeverPullsBackSomeoneReadingBack` —— 流式进行中滚回上方，`growThought` 两次后仍不在底部（`jump to latest` 的那个 click label 还在）。

## FIX2.2 照片缩略图（`appui/ui/Chat.kt` 发送回调 + `sentUserRow`）

`rows.lastOrNull()` 在发送后是 thought 行 → 缩略图丢失、纯图片发送完全看不见。改为记 `before = rows.size`，发送后 `sentUserRow(rows, before)`（`drop(before).filterIsInstance<Row.User>().lastOrNull()`）。

测试：`ChatListRulesTest.theSentLineIsFoundByItsOwnRowNotByTheTail`（user 行 + thought 行的真实形态）、`aSendThatAddedNoUserLineHasNone`（`answer()` 之后不能误取旧行）。

## FIX2.3 `FakeSession` 的 thought 生命周期（`appui/proto/FakeSession.kt`）

| 问题 | 修法 |
|---|---|
| `restore()` 不归一化 → 内存里带出的 live thought 永远"思考中" | 用 `ThoughtRows.normalizedForRestore`（与 `EngineSession.restore`、`FakeAgentSession.restore`、codec 同一实现） |
| `stop()` 调 `finishThought()` 默认值是整段脚本 → Stop 反而"揭示"了没显示过的推理 | `finishThought(text = null)` 保留现有文本；`reset()` 同理（行反正被丢弃） |
| `thoughtId` 跨 finish/restore 残留，id 被复用时会覆盖历史行 | 只在 `finishThought` 一处清零（单一清零点；`restore` 不再重复清），并只终结 `endedAt == null` 的 live 行 |
| `handoff()` 路径（`--ez handoff true`）不停 thought | `handoff()` 先 `finishThought()` |

测试：`ChatListRulesTest.stopKeepsTheReasoningThatWasAlreadyShown`、`aRestoredConversationIsNeverLive`、`aRestoredConversationCapsAnOversizedThought`、`aStaleThoughtIdNeverRewritesAHistoricalRow`、`theGalleryHandoffEndsTheLiveThought`。

## FIX2.4 空 thought 不占位（`Chat.kt`，`shownRows`）

`Row.Thought` 已结束且 `text.isBlank()` 时不进 `items`（无推理回合不再多一条 10 dp 缝隙）；滚动索引、`JumpToBottom` 的可见性都用同一个 `shown`。行仍留在 state / 历史里。

测试：`ChatListRulesTest.aFinishedThoughtWithNoReasoningIsNotDrawn`、`aLiveThoughtIsDrawnEvenBeforeAnyTextArrives`（live 行是"Thinking · Ns"，绝不能滤）、`aFinishedThoughtWithTextIsDrawn`。

## FIX2.5 变异（11 跑，10 红）

| # | 变异 | 结果 |
|---|---|---|
| A | `shownRows` 不过滤（空 thought 照画） | **红** `aFinishedThoughtWithNoReasoningIsNotDrawn` |
| B | `sentUserRow` 改回 `rows.lastOrNull() as? Row.User` | **红** `theSentLineIsFoundByItsOwnRowNotByTheTail` |
| C | 发送识别改回末行 `rows.lastOrNull() is Row.User` | **红** `aSendBringsTheNewLineOnScreenFromAnywhere` |
| D | 删掉 `LaunchedEffect(liveLen)`（完全不跟随增长） | **绿**，原因见下 |
| E | 增长跟随忽略 `justSent \|\| wasAtBottom` | **红** `aGrowingThoughtNeverPullsBackSomeoneReadingBack` |
| F | `restore()` 不归一化 | **红** `aRestoredConversationIsNeverLive` + `aRestoredConversationCapsAnOversizedThought` |
| G | `stop()` 改回 `finishThought()`（整段脚本） | **红** `stopKeepsTheReasoningThatWasAlreadyShown` |
| H | `handoff()` 不结束 thought | **红** `theGalleryHandoffEndsTheLiveThought` |
| I | 去掉 `thoughtId` 清零 + 去掉 live 守卫 | **红** `aStaleThoughtIdNeverRewritesAHistoricalRow` |

**D 为什么绿（诚实记录）**：live thought 行在"已完成"形态下是**固定高度**的 ticker（一行 "Thinking · Ns" + 最多一行引文），而列表底部还有 `bottomPad = 输入框高度 + 手势条 + 28dp` 的留白，所以一行的高度变化不会让列表"可以往下滚"——`jump to latest` 按钮因此不出现。也就是说：在**当前**这个固定高度的 live 行上，"跟不跟随"在语义树上不可观测。E 是同一段代码里**可观测**的那一半（不该跟随时不跟随），已有红线；D 的正面（该跟随时跟随）要等 live 行变成多行/可展开才有观测点，届时这条测试需要补。我选择不写一条"永远绿"的假测试来凑数。

## FIX2.6 关于"偶发失败"的更正（重要，别误记成产品问题）

中途看到 `:appui:testDebugUnitTest` 偶发失败（`VoiceGateTest.deepSeekAsksNoModelButOpenAiDoes` / `saveWritesWhatTheEngineReads`），我先怀疑是既有时序抖动。**不是**：原因是我自己同时起了 3 个 gradle 构建（`--rerun-tasks` 的重复验证循环）**指向同一个 `/tmp/pa-b` 工程目录**，它们互相覆盖 `build/` 下的中间产物，gradle 报 `BUILD FAILED` 而 `test-results` 里没有任何失败用例。改成**串行**后：全量单次 **BUILD SUCCESSFUL**，`:appui:testDebugUnitTest` 连续 3 次 `--rerun-tasks` 全绿，基线 `5812352` 同样稳定。教训：这台机器上同一工作区的 gradle 不能并行跑；`VoiceGateTest` 本身没有问题，本单也没碰它。

## FIX2.7 提交

| commit | 内容 |
|---|---|
| `2dd4afb` | FIX2.4 空 thought 不占位 + `ChatListRulesTest`（前 3 条） |
| `86888a9` | FIX2.2 缩略图挂到 `sentUserRow` + 2 条测试 |
| `5c673f9` | FIX2.3 `FakeSession` 生命周期 + 5 条测试 |
| `fa30f20` | FIX2.1 底部跟随（发送按 id、增长按 `liveLen`）+ `ChatScrollGateTest` 2 条 |
| `90daff4` / `19618ed` | 注释里的乱码修复、去重复说明 |
| `4663ae1` / `b6c5700` | 报告 §FIX2；以及把"偶发失败"更正为并行 gradle 冲突 |
