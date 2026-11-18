# VOICE-LOOP 报告：`:voice` 的语音对话编排器（W3，无 UI）

分支 `audit/voice-loop`（从 `audit/voice-duplex` 的 `e5b5081` 拉，**未 push**），工作区 `/tmp/pa-t`。
范围：只改 `:voice`。`appui` / `agent` / `m0c` 未动，`build.gradle.kts` 未改。不依赖 appui 的 `CallController`。

## 0. 验收结果

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :voice:testDebugUnitTest --offline` | **239 测试 0 失败**（duplex 基线 220 + 19 新增） |
| `… --rerun-tasks` ×3 | 连续三次全绿 |
| `… ./gradlew :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异测试 | **8 个全红**（要求 ≥4），§5 |
| 真实网络调用 | 0 次；全部夹具/假实现 |
| 真机/模拟器 | 未涉及（本任务是纯编排逻辑，声学留给 P0） |

新增：`VoiceConversation.kt`（434 行）、`VoiceConversationTest.kt`（19 测试，502 行）。

## 1. 状态机

```
  Listening ──utterance──▶ Recognizing ──text──▶ Thinking ──line──▶ Speaking
       ▲                                                                 │
       │                    ┌──────────── barge-in ─────────────────────┤
       └────────────────────┘  (pre-roll 成为新一句的开头)              │
       └──────────────────── 播完 ──────────────────────────────────────┘
                              AwaitingConfirm（只在整句播完后开）
```

`ConvState` 是 sealed interface：`Listening(heard)` / `Recognizing` / `Thinking` / `Speaking(line)` /
`AwaitingConfirm(prompt)` / `Ended`。`Ended` 是终态，之后任何回调都不能改变它。

| 要求 | 实现 | 测试 |
|---|---|---|
| 听 → 句末 → `onUserSaid(text)` | `onFrame()` 返回 `Step.Recognize(pcm)`；调用方识别后 `onHeard(text)` 走 turn | `aFinishedSentenceBecomesATurnAndTheAnswerIsSpoken` |
| 说话 → `Speaking(line)` → 回听 | `speak()` 挂到终态，再 `backToListening()` | 同上 |
| 自己的 sealed class | `ConvState`；UI 层映射到 `CallUi` | 代码结构 |
| 听时用麦克风电平、说时用 `Playback.level` | `level()` 按状态选 `listeningLevel` 或 `speaking.level.value` | `levelFollowsWhoIsTalking` |
| 回调返回 null 就不说 | `Line.isNullOrBlank()` → `Turn.Silent` + 回听 | `aQuietCallbackReturnsToListeningWithoutSpeaking` |
| 回调抛异常不毁会话 | `runCatching` 包住 `onUserSaid` | `aCallbackThatThrowsDoesNotEndTheConversation` |

## 2. 打断保留首字

| 要求 | 实现 | 测试 |
|---|---|---|
| 播放中 BargeIn → `stop()` TTS | `bargeIn()` 先 `playback.stop()` 再改状态 | `aBargeInStopsThePlayerAndKeepsTheFirstSyllable`（断言 `stops == 1`、状态回到 `Listening`） |
| 带 pre-roll 进新一句 | 复用 `DuplexSession`：pre-roll 在 segmenter 的环形缓冲里，`beginFromPreRoll()` 让它成为新句开头 | 同上（`heardSampleCount()` > 0） |
| 自己的回声不误触发 | `DuplexSession` 的回声门限（`echoFactor`） | `theCatsOwnEchoDoesNotBargeIn`（1200 ms 回声，0 次 stop） |

## 3. mute / end

| 要求 | 实现 | 测试 |
|---|---|---|
| mute 停交付帧但不释放 FrameSource | `mute()` 只设标志；`onFrame` 早返回；`source.stop()` 不被调用 | `muteStopsDeliveryButKeepsTheHalfSaidSentence`（断言 `source.stops == 0`、`running == true`） |
| mute 不丢已说的半句 | 不给 segmenter 送帧，也不 `reset()`，所以已收集的音频保留 | 同上（`heardSampleCount()` 不变；unmute 后继续增长） |
| unmute 继续而非重来 | 同上 | 同上 |
| end 全部释放 | `finish()`：停 player → `session.reset()` → `source.stop()` → 关窗 | `endIsIdempotentAndReleasesEverything` |
| end 幂等 | `_ended` 一次性，第二次返回 false | 同上 |
| end 后无迟到回调 | 所有入口先查 `_ended`；worker 的终态回调被 `speak()` 的 `if (_ended != null) return Turn.Ended` 拦住 | `endStopsThePlayerAndALateCallbackCannotMoveTheState`、`framesAfterEndAreIgnored`、`anEndedConversationTakesNoMoreTurns` |
| 麦克风打不开 | `start()` 返回 false → `ConvEndReason.NoMicrophone` | `aMicrophoneThatWillNotOpenEndsTheConversation` |

## 4. 确认窗口（防误确认）

| 要求 | 实现 | 测试 |
|---|---|---|
| 播完**整句**才开窗 | `speakAndAwaitConfirm` 先 `speak(prompt)`，只有 `Turn.Spoken` 才设 `AwaitingConfirm` | `aConfirmWindowDoesNotOpenUntilThePromptFinishedPlaying`（播放期间反复采样，窗口不存在且短语无效） |
| 播报被打断 → 不开窗 | `Turn.Silent`（被打断走这条）→ 直接返回 `TIMEOUT` | `anInterruptedPromptOpensNoWindowAndReportsTimeout` |
| 只接受固定短语 | `ConfirmPhrases.classify()` **完全匹配**（去空白/句读/大小写），不是子串 | `thePhraseListsAreExactAndConfigurable`（`确认发送吧等一下`、`发送给妈妈` 都不触发） |
| 否定短语 | 先查否定再查肯定；同一短语同时出现在两表 → 构造时拒绝 | `aNegativePhraseDeniesAndIsCheckedBeforeTheAffirmative`、`aPhraseInBothListsIsRejectedAtConstruction` |
| 既非肯定也非否定 → 窗口保持 | `classify` 返回 null，不动状态 | `aSentenceThatIsNeitherPhraseKeepsTheWindowOpen`（`再读一遍`） |
| 超时 | 注入 `clock()`，`awaitConfirm()` 轮询到 deadline | `anUnansweredWindowTimesOutAndNeverCountsAsConsent`（超时是 `TIMEOUT`，不是 `DENIED`） |
| 不在窗口里的短语无效 | `onConfirmHeard` 先查状态 | 被 M6 变异覆盖 |

`ConfirmAnswer` 三值：`CONFIRMED` / `DENIED` / `TIMEOUT`。超时**永远不等于同意**——调用方必须把 `TIMEOUT` 当未确认处理。

## 5. 变异表（8 个，全部变红）

| # | 变异（真实缺陷） | 变红的测试 |
|---|---|---|
| M1 | `mute()` 顺带 `source.stop()` | `muteStopsDeliveryButKeepsTheHalfSaidSentence` |
| M3 | 被打断的提示仍开窗 | `anInterruptedPromptOpensNoWindowAndReportsTimeout` |
| M4 | `end()` 不释放 FrameSource | `endIsIdempotentAndReleasesEverything` |
| M5 | 打断时不 stop player | `aBargeInStopsThePlayerAndKeepsTheFirstSyllable` |
| M6 | 窗口已关仍识别短语（迟到确认） | `aConfirmWindowDoesNotOpenUntilThePromptFinishedPlaying` |
| M7 | 超时报成 `DENIED`（不安全默认） | `anUnansweredWindowTimesOutAndNeverCountsAsConsent` |
| M8 | `mute()` 把已收集的句子清掉 | `muteStopsDeliveryButKeepsTheHalfSaidSentence` |

**一个存活并因此放弃的变异**：把 `AwaitingConfirm` 设到 `speak(prompt)` **之前**——不可观测，因为 `speak()` 的第一行立刻把状态改成 `Speaking(line)`，两步都在同一个挂起点之前完成，外部看到的序列完全相同。专门为它造一个「观察中间态」的钩子会让生产代码为测试变形，不值得。真正要防的「打断后仍开窗」由 M3 抓住。

## 6. 接口（给 W2 的 `CallController`）

```kotlin
val conv = VoiceConversation(
    config = DuplexConfig.DEFAULT,
    source = AudioRecordFrames(config),
    asr = VoiceInput(context),              // 现有 :voice 装配
    tts = TtsInput(context),
    onUserSaid = { text -> planner(text) }, // 返回要说的话，或 null 保持沉默
)

conv.state.collect { /* ConvState → CallUi */ }
conv.level()      // 听：麦克风；说：Playback.level
conv.isMuted()
conv.heardSampleCount()   // 听的时候画"听见了"的条

// 每帧：
when (val step = conv.onFrame(pcm, n)) {
    is Step.Recognize -> launch { conv.onHeard(asr.transcribe(step.pcm).text) }
    else -> Unit
}

conv.mute(); conv.unmute()
conv.end()                 // 幂等；之后 state == Ended 且不再变化

// 确认：
when (conv.speakAndAwaitConfirm("要发送『报告』给妈妈吗")) {
    CONFIRMED -> send()
    DENIED, TIMEOUT -> Unit     // 超时不是同意
}
```

`onConfirmHeard(text)` 由同一帧管线喂入：窗口开着时，识别结果先进它，没命中短语才当新一句处理（`onHeard` 内部已这样做）。

## 7. 刻意没做 / 偏离

- **不映射 `CallUi`**：spec 明确 UI 层再映射；`:voice` 不依赖 `appui`，也不 import 任何 Compose/Activity 类型。
- **`Step` 只有两种**（`None`/`Recognize`）。最初还写了一个 `AwaitingRecognition`，没有任何路径会产生它，也没有调用方用得着——已删掉，不留"以后再接线"的空壳。
- **轮询而非 push**：`awaitConfirm()` 每 50 ms 查一次注入的时钟。用 `delay()` 会更优雅，但测试需要注入时间，轮询配合 `clock` 是唯一在 JVM 上确定性的写法。
- **`attachForTest()`**：面板恢复"已经在播"的会话时需要，测试也用它驱动打断。名字带 `ForTest` 是因为正常路径不该绕过 turn loop。
- **未做真机声学**：pre-roll 长度、AEC 效果、打断延迟都是 P0 的事。

## 8. 未验证

- W2 的 `CallController` 实际接线（他们那边的接口尚未落地）。
- 真实打断的听感（需要 P0 真机样本）。
- `onUserSaid` 背后的 planner 真实延迟（`Thinking` 会停留多久）。
