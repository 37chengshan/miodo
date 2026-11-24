# a15：发送段收件人绑定 + 截图白等

分支 `fix/vd-frames-1123`（已合 int `24eeab5d`）。不碰 appui/5560/真机；未找密钥。

## 一、发送段：确认过的会话被固定，三处全等

### 原来的洞（属实）

`CrossAppSendStage.decide`（`agent/.../crossapp/CrossAppSendStage.kt:33`）只**比较**屏幕标题与 `plan.to`，没有把读到的
`ConversationRef` 传出去。卡片时刻 `DraftSendGuard.onApprovalSnapshot`（`agent/.../crossapp/SendEvidence.kt:462`）用**当时
那张屏**读会话并绑定。于是：

- 预检通过之后、出卡之前换会话 → 卡片绑新的那个，派发时 `verifyDraft` 比对的也是它，全链一致地“通过”，但主人确认的
  不是他看到的那个收件人。

### 修法（三处全等，不重试不换绑）

| 时刻 | 位置 | 规则 |
|---|---|---|
| 预检 | `CrossAppSendStage.decide` → `Decision.Go(pkg, conversation)` | 把**确认过的** `ConversationRef` 随决定带出 |
| 预检后 | `EngineSession.runCrossAppSend` → `sendDrafts.confirmConversation(ref, runId)` | 出卡前固定；`SendDraftBook.checkedConversation` |
| 出卡 | `DraftSendGuard.onApprovalSnapshot` → `conversationMatches?.invoke(ref) == false` → `SendProblem.WrongConversation` | 卡片读到的会话必须与固定值全等，否则**不出卡** |
| 派发 | `DraftSendGuard.check` → `SendEvidence.verifyDraft`（既有，`:213-230`） | 新屏幕的 route 必须等于票上的 `conversation`，否则 `WrongConversation` |

标识用 `ConversationRef(pkg, activity, route)`，route 来自 app 自己的 `chatEvidence`（`conv:<route>`），**不是标题**，
所以同一会话重排（元素顺序变化、generation 前进）不会误拒——有测试。

单 app 路径：从不调用 `confirmConversation`，`conversationMatches` 恒真，卡片与派发行为不变（有测试）。

### 测试（真 `DraftSendGuard` + 真 `SendDraftBook`）

`agent/.../crossapp/SendConversationBindingTest.kt`（6 条）：

| 测试 | 断言 |
|---|---|
| `aConversationReachedBeforeTheCardIsNotApproved` | 预检 chat-42，卡片时屏幕是 chat-43 → `WrongConversation`，且 `current() == null`（不出卡） |
| `theConversationConfirmedIsTheOneTheCardBinds` | 同会话出卡，票上 `conversation.route == chat-42` |
| `aConversationReachedAfterTheCardIsNotDispatched` | 出卡 chat-42，派发时 chat-43 → `WrongConversation`（不派发） |
| `theSameConversationReorderedIsStillAccepted` | 同 route、元素反序、generation 7 → 通过（不误拒） |
| `aRunWithNoPreCheckKeepsItsOldCardBehaviour` | 单 app：卡片照旧绑定自己屏幕的 chat-99 |
| `theBooksIdentityIsClearedByAnEpochChange` | `begin(run-2)` 后不继承旧身份 |

变异（各一条独立测试变红）：

| 变异 | 红在哪 |
|---|---|
| 卡片不比对固定会话（删 `conversationMatches` 分支） | `aConversationReachedBeforeTheCardIsNotApproved` |
| `verifyDraft` 不比对会话 | `aConversationReachedAfterTheCardIsNotDispatched`（另加 `SendLedgerTest` 一条） |
| 预检不带出 ref（`Go(pkg, null)`） | 上述 4 条 |

### 顺带删掉的死分支

「`screen == null` 在 `Decision.Go` 之后不可达」**属实**：`decide` 在 `screen == null` 时返回 `Refuse("front")`，
`runCrossAppSend` 对任何 `Refuse` 都返回 `unverified`。已删该分支与随之无用的 `onMain` 参数（`EngineSession.kt:4202`
附近），并在原位写明理由。

## 二、截图白等：读到 NOFRAME 立即结束

### 改前

- 活窗口首帧：`captureTaskFrameAny` 默认 **2 000 ms**（`M0cService.kt:1809`），实测 `polls=9` ≈ 2 s。
- OCR：`OCR_CAPTURE_TIMEOUT_MS = 5 000 ms`（`LeaseVirtualDisplayDevice.kt:463`）。
- 期间 helper 早已回 `NOFRAME`（它表示“这屏还没画”），但没人读，纯粹等满。

### 改后

`awaitFrameFile` 在文件不存在时用 **30 ms 探测读**（`NOFRAME_PROBE_MS`）看 helper 是否已经说了 `NOFRAME`
（`helperSaidNoFrame`）：说了就立即返回，`lastCaptureRefusal = "helper_noframe"`。心跳与 NOTE 被跳过；`FRAME` 不算
“没画”，继续等。`readReply` 给 `fps`/`stream`/`stop` 的语义**未改**。

| 场景 | 改前 | 改后 |
|---|---|---|
| 首帧，helper 回 NOFRAME | ≈ 2 000 ms | ≈ 30 ms + 一次 `stat`/`rm`（实测测试里 < 200 ms） |
| OCR，helper 回 NOFRAME | ≈ 5 000 ms | ≈ 30 ms + 一次 `stat`/`rm` |
| helper 沉默（真的在写） | 2 000 / 5 000 ms | **不变**（仍等满上限） |

测试 `CaptureNoFrameWaitTest`（2 条，注入时钟）：NOFRAME 时 `clock.elapsed < 5 000`（实际只有几十毫秒）且
`lastCaptureRefusal == "helper_noframe"`；沉默时仍等满给定的 bound。变异（删早退）→ 第一条红，且耗时涨到 29 s
（这正是改前每次要付的代价）。

### 首帧不再占主线

`captureTaskFrameAny` 原本在**打开目标之前**同步调用（`EngineSession.kt:2529`），2 s 落在任务时间里。现移到
`startLiveStream` 之后、放进 `scope.launch`：活窗口稍晚出现即可，`publishStep` 用 `owns(runId)` 拒绝已结束 run 的迟到帧。

## 验证

四模块全绿：`m0c-core 711 / m0c-lib 326 / agent 1469（1 skip）/ appui 480`，0 fail。未跑真机；未改 appui。
