# VOICE-REAL 报告：真实 CallController（W3：`:voice` 接到喵办会话）

分支 `audit/voice-real`（从 `/tmp/pa-d` 的 `audit/voice-ui2` `0277f55` 拉，merge `audit/voice-loop` `a0cd6eb`，**未 push**），工作区 `/tmp/pa-t`。

## 0. 验收结果

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :voice:testDebugUnitTest --offline` | **239 测试 0 失败** |
| `… :appui:testDebugUnitTest --offline` | **107 测试 0 失败**（新增 41） |
| `… --rerun-tasks`（两模块一起） | **BUILD SUCCESSFUL**，58 s |
| `… :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异测试 | **5 个全红**（要求 ≥4），§5 |
| 真实网络/真机 | 0；全部假实现 |

## 1. 新增文件

| 文件 | 内容 |
|---|---|
| `appui/.../voice/CallMapping.kt` | **纯函数**：新行判定、`SpokenLines` 水位、审批提示词、终态台词、`CallUi` 映射、麦克风闸门 |
| `appui/.../voice/RealCallController.kt` | `RealCallController : CallController`、`ConfirmGate`、`FrameSourceDriver` |
| `appui/src/test/.../voice/CallMappingTest.kt` | 22 个纯映射测试（含 `ConfirmGateTest` 5 个） |
| `appui/src/test/.../voice/RealCallControllerTest.kt` | 19 个控制器测试 |

**唯一改动的既有文件**：`voice/.../VoiceConversation.kt`，两处**纯增量**：
- `config` 从 `private val` 改为 `val`——调用方要按 `frameSamples` 建帧缓冲；
- 新增 `speakOnly(line)`——session 产生的行（助手行、任务结果）不是用户句子的回答，走 `onHeard` 会让 `onUserSaid` 去回应猫自己的话。

没有触碰 W2 正在改的 `Chat.kt` / `Composer.kt` / `MainActivity.kt` / `VoiceCall.kt`；`CallController` 接口一行未改。

## 2. 任务要求 → 实现

| 要求 | 实现 | 测试 |
|---|---|---|
| `RealCallController : CallController` | `state`/`level()`/`mute()`/`end()`/`allow()`/`deny()`/`retry()`/`bargeIn()` 全部实现 | 全部 |
| 用户说完 → `session.send(text)` | `onUserSaid` 回调由装配方接到 `session.send`；泵把识别文本交给 `onHeard` | `aUserSentenceBecomesSessionSend` |
| 新 Assistant 行 → TTS | `SpokenLines.next(rows)` 按 **row id 水位**判定新行 | `aNewAssistantLineIsSpokenOnce` |
| **只念新行** | `newAssistantLine` 过滤 `id > byId`，取最大 id | `onlyTheNewestUnspokenAssistantLineIsRead` |
| **恢复历史/切会话不重念** | `start()` 时 `spoken.adopt(session.rows)`；`SpokenLines.adopt` 抬高水位 | `aRestoredConversationIsNeverReadAloud`、`switchingToAnotherConversationDoesNotReadItsHistory`、`aNewLineAfterARestoreIsSpoken` |
| `ui.thinking` → `CallUi.Thinking` | `ConvState.Thinking`/`Recognizing` 都映射 | `theConversationsOwnStatesMapOneToOne` |
| Waiting.Approve → 念提示 | `approvePrompt` 念收件人 + **正文原文**（不截断） | `theApprovalPromptNamesTheRecipientAndReadsTheBodyVerbatim`、`aLongBodyIsNotTruncatedInThePrompt` |
| 整句播完才开窗 | `speakAndAwaitConfirm` 只在 `Turn.Spoken` 后开；控制器发布卡片时 `windowOpen = conv is AwaitingConfirm` | `aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt` |
| Confirmed → `session.allow()` → `CallUi.Verifying`、麦克风关 | `answer()` 置 `verifying=true` + `_state=Verifying`；`CallMapping.listens(Verifying)` 为 false | `aSpokenConfirmAllowsExactlyOnce`、`theMicrophoneIsClosedWhileVerifying...` |
| Denied → `session.deny()` | 同一条 `answer()` 路径 | `aNegativePhraseDeniesAndNeverAllows`、`aDenyButtonAlsoDeniesExactlyOnce` |
| Timeout → 保持卡片等按钮 | 超时不 seal 窗口；`Confir­mGate.consume(TIMEOUT)` 返回 false | `aTimeoutDoesNotSealSoTheButtonsStillWork`（gate 层）、`anUnansweredWindowTimesOutAndNeverCountsAsConsent`（`VoiceConversation` 层） |
| **按钮点了也结束窗口；只生效一次** | `ConfirmGate` 按 approval 身份去重 | `aSpokenConfirmAllowsExactlyOnce`、`aButtonAndAPhraseInTheSameTurnSendOnce`、`aButtonPressEndsTheWindowSoALatePhraseDoesNothing` |
| 任务终态 → 念结果 → Finished / Problem(retry) | `terminalLine` + `CallMapping.ui` 优先级 | `aFinishedTaskIsAnnouncedAndThePanelSaysFinished`、`aFailedTaskOffersRetry` |
| `end()` 不停任务、幂等 | 只 `frames.stop()` + `conversation.end()`，**不** `session.stop()`/`close()` | `endIsIdempotentAndStopsTheDriver`、`endingDoesNotStopTheRunningTask` |
| 状态映射是纯函数 | `CallMapping` 全是 `object` 内的纯函数，无 coroutine / 无 Android 类型 | `CallMappingTest` 22 条 |

## 3. 两处关键设计

**新行判定用 row id 水位，不用位置或文本。** 恢复会话或切会话会把整个 `rows` 替换掉，位置规则会把历史重念一遍——这是语音 UI 最不能犯的错。`SpokenLines.adopt()` 抬高水位后，`next()` 只返回严格更大的 id。

**同意只消费一次由 `ConfirmGate` 保证，而不是靠调用方时序。** 按钮和口令会在同一轮到达，两次 `allow()` 就是发两条。`consume(approval, answer)` 以 approval 身份为键：同一 approval 的第二次返回 false；`TIMEOUT` 不 seal（"还没答"不是答案）；不同 approval 各自决定（上一张卡的回答不能批准下一张）。

`CallMapping.ui` 的优先级也写死了顺序：**未答的审批 > 任务终态 > 对话自身状态**。一个没人回答的发送问题必须盖住猫正在说的话；任务结果必须盖住最后一句台词，否则用户看不到结果。

## 4. 变异表（5 个，全部变红）

| # | 变异（真实缺陷） | 变红的测试 |
|---|---|---|
| M1 | 每条助手行都念（含历史） | `aRestoredConversationIsHistoryAndSaysNothing`、`spokenLinesNeverRepeatsALineAcrossCalls`、`switchingToAnotherConversationDoesNotReadItsHistory`、`aNewLineAfterARestoreIsSpoken` |
| M2 | `ConfirmGate` 允许重复回答 | `aButtonAndAPhraseInTheSameTurnSendOnce`、`aButtonPressEndsTheWindowSoALatePhraseDoesNothing`、`aDenyButtonAlsoDeniesExactlyOnce`、`aDenyAlsoSealsTheApproval` |
| M3 | 提示还没播完窗口就开 | `aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt`、`aSpokenConfirmAllowsExactlyOnce`、`aNegativePhraseDeniesAndNeverAllows` |
| M4 | 认证期间仍收音 | `theMicrophoneIsClosedWhileTheUnlockIsUp`、`theMicrophoneIsClosedWhileVerifyingAndReopensAfterwards` |
| M5 | `end()` 不释放 driver / 不结束会话 | `endIsIdempotentAndStopsTheDriver` |

## 5. 开发中发现并修掉的真 bug（都在实现里，不是测试凑数）

| 现象 | 根因 | 修法 |
|---|---|---|
| 面板在提示播放中显示 `windowOpen=true` | `maybeAsk` 先置 `windowOpen=true` 再播 | 先发布 `Speaking(prompt)`，窗口由 `conv is AwaitingConfirm` 派生——**这是安全属性，不是显示细节** |
| 审批提示一播，整个面板冻结在旧卡片 | `speakAndAwaitConfirm` 挂在 session collector 里，播报+等待用户无界长 | 确认轮次独立 `Job`；collector 只发布 |
| 卡片在无关的 session 更新时被刷回 closed | `publish()` 每次都从 session 重算 | 轮次进行中时，卡片与窗口由轮次自己的状态决定 |
| 同意后立刻跳回卡片 | `publish()` 覆盖刚设的 `Verifying` | `verifying` 期间 `publish()` 早返回；任务终态或引擎不再询问时清除 |
| 第二张卡片永远不开窗 | 上一轮的 `currentConfirm`/`pending` 残留 | 无卡片且无活动轮次时清空槽位；轮次活跃性判断改为 `isActive && currentConfirm == pending` |
| `end()` 后仍收音 | 无 | `driver.stop()` + 会话结束，`publish` 的 `Ended` 路径关闭麦克风 |

## 6. 刻意没做 / 偏离

- **没做真机/真实网络**：spec 明确假实现；`FakeAsr` 返回固定文本。
- **没接 `MainActivity`**：W2 正在改那几个文件，接线是主控的合并动作。
- **`retry()` 只重置门并回到 `Listening`**：重跑哪条任务由 session 决定，控制器不该猜。
- **`bargeIn()` 是手动版的打断**：真实打断由帧管线自动触发（`DuplexSession`），按钮调的是同一个结果。
- **`FrameSourceDriver` 是新接口而非复用 `FrameSource`**：`FrameSource.read` 会阻塞在设备上，而控制器需要区分"暂时没有帧"和"永远不会有"（`exhausted`）——阻塞调用表达不了这个区别。真实装配用一个把 `FrameSource` 包起来的实现即可。

## 7. 未验证

- 真实 App 的接线与面板观感（W2 的 UI 尚未合并）。
- 真实 ASR/agent/认证链路的时序（本任务全部假实现）。
- 声学（麦克风在认证期间真的关闭、打断首字保留）——P0 真机。
