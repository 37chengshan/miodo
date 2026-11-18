# VOICE-DUPLEX 报告：连续帧、VAD、打断（`:voice` 音频底座）

分支 `audit/voice-duplex`（从 `audit/voice-tts` 的 `e5c4b86` 拉出，**未 push**），工作区 `/tmp/pa-t`。
范围：只改 `:voice`。`appui` / `agent` / `m0c` 一行未改，`build.gradle.kts` 未改。

## 0. 验收结果

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :voice:testDebugUnitTest --offline` | **BUILD SUCCESSFUL，196 测试 0 失败**（TTS 基线 143 + 新增 53） |
| `… --rerun-tasks` | 连续全绿（多次执行，含一次全量重跑） |
| `… ./gradlew :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异测试 | **12 个，12 个变红**（§6），之后全部还原并复跑全绿 |
| 真实网络调用 | 0 次。全部本地合成夹具 + fake 设备 |
| 声学验收 | **没做**，按 spec 留给 P0 真机（模拟器 `-no-audio`） |

新增测试：`DuplexSessionTest` 23、`VadAndUtteranceTest` 17、`BargeInTest` 12、夹具生成器 1。

## 1. 文件

| 文件 | 内容 | LOC |
|---|---|---|
| `DuplexConfig.kt` | 全部参数的 data class + `FrameLevels`（linear/display 两种电平及其互转） | 138 |
| `Vad.kt` | `Vad` 接口 + `EnergyVad`（纯能量，留位给 Silero） | 45 |
| `UtteranceSegmenter.kt` | 帧 → 一句：起句窗口、句末静音、pre-roll 环形缓冲、上限截断 | 174 |
| `BargeIn.kt` | `BargeInGate`（回声门限）+ `BargeInDetector`（连续帧计数、只触发一次） | 137 |
| `AudioRecordFrames.kt` | `FrameSource` + 真实 `AudioRecord`（VOICE_COMMUNICATION）、AEC/NS 真实状态、`MicDevice` 接缝 | 296 |
| `DuplexSession.kt` | 帧进、事件出：Listening / Collecting / Speaking / Barge-in 的状态机 | 162 |
| `Utterances.kt` | 句子 → `AsrEngine`，串行、丢弃计数、WAV 复用 | 70 |
| 测试 | 3 个测试类 + `DuplexTestSupport`（合成音频、fake 设备/播放/识别器）+ 4 个 WAV 夹具 | ~700 + 128 KB |

## 2. FrameSource（帧源）

| 要求 | 实现 | 测试 |
|---|---|---|
| 连续 PCM 帧 16 kHz 单声道 16-bit，10–20 ms | `DuplexConfig(frameMs = 20)` → `frameSamples = 320`；`Vad`/`Segmenter` 全按此换算 | `theConfigurationDerivesEveryCountFromFrameMs` |
| `VOICE_COMMUNICATION` 音源 | `AudioRecordFrames(source = MediaRecorder.AudioSource.VOICE_COMMUNICATION)` | 代码；设备侧留给 P0 |
| 在 audioSessionId 上检查并启用 AEC / NS | `aec(session)` / `ns(session)`：先 `isAvailable()`，再 `create(sessionId)`，再 `setEnabled(true)`，最后**读回 `getEnabled()`** | `anEnabledEffectIsReportedOnlyAfterThePlatformAgrees`（setEnabled 成功但 getEnabled=false → `Failed`）、`anUnavailableAecIsReportedAsUnavailable`、`anEffectThatRefusesToEnableIsReportedAsFailedNotEnabled` |
| 可用性和启用结果作为状态暴露，不假设成功 | `EffectState{Unavailable, Failed, Enabled}` + `EffectStates.echoCanceled`（只有 `Enabled` 才为 true） | 同上 + `theEffectsReportReachesTheSessionFlow` |
| start/stop 幂等 | `start()` 在运行时直接返回 true（不重开设备）；`stop()` 重复调用只释放一次 | `startIsIdempotentAndStopReleasesTheDevice` |
| stop 释放 AudioRecord | `stop()` 内 `stop()`+`release()`，并按「先 AEC/NS 后 session」顺序关闭效果 | 同上 + `stopClosesTheEffectsItOpened` |
| 打不开时如实失败 | `open` 抛异常/返回 null → `start()` 返回 false，`read()` 返回 0 | `aDeviceThatCannotOpenReportsFailureInsteadOfThrowing` |
| 停后不再交付帧 | `stop()` 置 `record = null`，`read()` 立即返回 0 | `framesAreDeliveredUntilStopAndThenNeverAgain` |

**为什么加 `MicDevice` 接缝**：`android.media.AudioRecord` 在 JVM 上没有可继承的行为（构造会走 native），所以「stop 后不交付」「AEC 状态如实」这两条规则没法在单测里看到。`MicDevice` 只有 5 个方法，真实实现 `AndroidMicDevice` 一行 `AudioRecord` 调用对应一个，测试用 `FakeRecord`。

## 3. Vad

| 要求 | 实现 | 测试 |
|---|---|---|
| 接口（留给 Silero） | `fun interface Vad { isSpeech(pcm, linearLevel, echoThreshold) }` | — |
| 能量门限实现 | `EnergyVad`：`linear > max(echoThreshold, −60 dBFS)` | `theEnergyVadSaysNoToARoomAndYesToVoicedAudio`、`theVadRespectsTheEchoAllowanceAboveTheFloor` |
| 起句 `startMs`（120 ms） | `startFrames = ceil(120/20) = 6`，连续 6 帧才起句 | `theStartRequiresTheWholeStartWindow`（5 帧不起、第 6 帧起） |
| 句末 `endSilenceMs`（550 ms） | `endSilenceFrames = 28`；不足则保留（词间停顿不断句） | `aShortGapInsideASentenceIsKeptNotCut` |
| pre-roll `preRollMs`（280 ms） | 环形缓冲只保留最近 280 ms，起句时整体作为句子开头 | `thePreRollRingHoldsExactlyTheConfiguredWindow`、`theKeptPreRollCoversTheWholeConfiguredWindow` |
| 时长换算向上取整 | `frames(ms) = ceil(ms / frameMs)` | `aDurationRoundsUpSoAThresholdCannotFireEarly` |

## 4. Utterances（句子 → 识别）

| 要求 | 实现 | 测试 |
|---|---|---|
| 帧 + VAD 拼成一句 | `UtteranceSegmenter.accept()` 返回 `Utterance(pcm, truncated)` | `listeningProducesOneUtterancePerSentence` |
| 含 pre-roll | 起句时先写入环形缓冲，当前帧不重复追加（一帧绝不出现两次） | `anUtteranceStartsWithTheExactPreRollAndEndsWhereThePauseBegins` |
| 句末裁掉尾部静音 | `silenceSamples` 累加，结束时从长度里减掉 | 同上（560 ms 而不是 950 ms） |
| 交给现有 `AsrEngine` | `Utterances.submit(pcm, truncated)` → `AsrResult`；失败映射为 `Result.Failed(AsrError)` | `aRecognizerFailureIsReportedAsAFailedResult` |
| WAV 封装复用现有代码 | `Utterances.wav()` → `Wav.encode(pcm, 16000)`，测试断言与 `Wav.decode` 往返一致 | `theWavHandedToTheRecognizerIsTheSameEncodingTheRestOfVoiceUses` |
| 串行，不排队 | 识别中再来一句 → `TooShort` 且 `dropped` +1 | `aSecondSentenceWhileOneIsInFlightIsCountedNotQueued` |
| 上限截断 | `maxUtteranceMs = 120 s`（与服务上限一致），`truncated` 一路透传 | `theMaxUtteranceCutsAndSaysSo`、`aTruncatedSentenceIsMarkedAllTheWayThrough` |

## 5. BargeIn（打断）

判定在**线性 RMS** 上做，因为减法只在线性尺度有意义：

```
local       = 本帧线性 RMS
farEnd      = Playback.level（display 尺度）→ 线性
allowedEcho = farEnd × echoFactor(1.5)      （尾部窗口内再 × tailBoost(2.0)）
threshold   = max(energyFloor(0.015), allowedEcho)
speech      = local > threshold
```

| 要求 | 实现 | 测试 |
|---|---|---|
| 近端 VAD 连续 ≥ `bargeMs`（130 ms = 7 帧） | `BargeInDetector.observe()` 累计，中断即清零 | `doubleTalkDoesTriggerAndKeepsTheFirstSyllable`（恰好第 7 帧触发）、`aShortNoiseBurstDoesNotBargeIn` |
| 相对「播放电平 × 回声系数」超出阈值 | `BargeInGate.decide()`；`echoFactor` 默认 1.5（宁可多算回声，不误打断） | `aLoudCatMakesTheGateStricter`、`aPlaybackLevelIsTheFarEndReferenceAndNotTheRoom` |
| TTS-only（只有回声）不触发 | 回声按房间增益衰减进麦克风，永远低于 allowance | `theCatsOwnVoiceReturningDoesNotTrigger`、`ttsOnlyNeverTriggersOverAWholeSentence`（150 帧 0 次）、`echoAloneNeverStopsThePlayback` |
| 双讲触发且**保留首字** | 触发时 `preRoll` 交给 `beginFromPreRoll()`，成为用户句子的开头 | `thePreRollHoldsTheAudioBeforeTheTrigger`、`doubleTalkStopsThePlaybackAndKeepsThePreRoll`、`afterTheBargeInTheUserSentenceIsWhatGetsRecognized` |
| 触发时调用 `Playback.stop()` | 事件携带 `playback`，由调用方 `stop()`；`DuplexSession` 不替它决定 | `doubleTalkStopsThePlaybackAndKeepsThePreRoll` |
| 只触发一次 | `fired` 标志，直到 `reset()` | `theTriggerFiresExactlyOncePerSentence` |
| 结束后 `tailMs`（200 ms）内**只提高阈值、不丢首字** | `TailState.Settling` 只放大 **回声 allowance**，不动绝对 floor | `theTailWindowRaisesTheEchoBarWithoutRaisingTheFloor`（含"静默时 tail 不改变任何东西"） |

**这里修掉的一个真实设计错误**：最初把 `tailBoost` 也乘到了绝对 floor 上。播放结束、麦克风静默时 `farEnd = 0`，放大 floor 会把用户紧接着说的第一个字吞掉——正好是这条规则要防的事。现在 boost 只作用于回声项，`test` 里显式断言 `threshold == energyFloor`。

## 6. 变异表（12 个，全部变红）

| # | 变异（真实缺陷） | 变红的测试 |
|---|---|---|
| M1 | 回声门限恒为 0（把回声当人声） | `theCatsOwnVoiceReturningDoesNotTrigger`、`ttsOnlyNeverTriggersOverAWholeSentence`、`aLoudCatMakesTheGateStricter`、`aPlaybackLevelIsTheFarEndReference…`、`theTailWindowRaises…` |
| M2 | 打断只要 1 帧（不守 `bargeMs`） | `doubleTalkDoesTriggerAndKeepsTheFirstSyllable`、`aShortNoiseBurstDoesNotBargeIn` |
| M3 | 打断时不保留 pre-roll | `doubleTalkStopsThePlaybackAndKeepsThePreRoll` |
| M4 | pre-roll 长度归零 | `theKeptPreRollCoversTheWholeConfiguredWindow`、`thePreRollRingHoldsExactly…`、`anUtteranceStartsWithTheExactPreRoll…`、`theConfigurationDerivesEveryCount…` |
| M5 | 句末把尾部静音一起上传 | `anUtteranceStartsWithTheExactPreRollAndEndsWhereThePauseBegins` |
| M6 | AEC 状态撒谎（setEnabled 成功即 Enabled） | `anEnabledEffectIsReportedOnlyAfterThePlatformAgrees` |
| M7 | 尾部窗口放大绝对 floor（吞首字） | `theTailWindowRaisesTheEchoBarWithoutRaisingTheFloor` |
| M8 | 不守 `startMs` 起句窗口 | `theStartRequiresTheWholeStartWindow`、`anUtteranceStartsWith…` |
| M9 | stop 后仍交付帧 | `framesAreDeliveredUntilStopAndThenNeverAgain` |
| M10 | 句末只要 1 帧静音 | `aShortGapInsideASentenceIsKeptNotCut` |
| M11 | 结束时不复位 `collecting`（一句发两次） | `flushingReturnsWhatWasCollectingAndResettingDropsIt` |
| M12 | 打断事件重复上报 | `theTriggerFiresExactlyOncePerSentence` |

## 7. 夹具（全部合成，无真人录音）

`voice/src/test/resources/duplex/` 下 4 个 1 s WAV（各 32 KB），由 `TestResourceGenerator` 生成后**提交**，生成逻辑在 `AudioFixtures`：

| 文件 | 内容 |
|---|---|
| `voiced-1s.wav` | 150 Hz 谐波堆（含两个共振峰分量 + 缓慢滑音），振幅 0.25 |
| `silence-1s.wav` | −60 dBFS 白噪声（模拟房间，不是全零） |
| `echo-1s.wav` | 同一波形，振幅 0.08（猫的声音回到麦克风） |
| `doubletalk-1s.wav` | 近端 0.4 + 远端 0.08 叠加（双讲） |

`theCommittedFixturesDecodeToTheLevelsTheRulesAssume` 断言这些文件的采样率/声道/相对电平；改夹具就会红，这样阈值和夹具不会悄悄失配。

电平尺度有两套，转换在 `FrameLevels` 里写死：**linear**（RMS，回声门限用）与 **display**（`√rms × 1.4`，与 `Recorder` 完全同一条曲线，波形用）。`linearFromPlayback` 在 clamp 处返回能产生 1.0 的**最小** rms——宁可多算回声，因为少算会让猫自己打断自己。

## 8. 刻意没做 / 偏离

- **没引 Silero**。spec 说先不引；`Vad` 是 `fun interface`，换成 sherpa-onnx 的 Silero 只需实现它，`UtteranceSegmenter` / `BargeInGate` 都不用动。
- **没做声学验收**。模拟器 `-no-audio`，AEC 是否真的抑制、扬声器返回多少、双讲首字是否被吞——全是 P0 真机的事。代码里 `EffectStates.echoCanceled` 只在 `getEnabled()` 亲口说 true 时才为 true，注释里也写明 `isAvailable()` 不代表当前路由有效。
- **`DuplexSession` 不做线程封锁**：设计上由音频线程独占调用（`UtteranceSegmenter` 的 KDoc 也这么说）。UI 只读 `StateFlow`。
- **`Utterances` 不排队**：识别中来的句子丢弃并计数（`dropped`），而不是堆一个队列——两个答案对应一个问题比丢掉一句更糟。
- **`BargeInAndUtterance` 事件**：接口里留了这个形状（同一帧既停止又收完一句），当前实现不会产生它（打断后用户句子还在进行中）。事件测试断言事件只会是这四种之一。

## 9. 给主控的接口

```kotlin
val config   = DuplexConfig.DEFAULT                       // 全部参数在这一个 data class
val source   = AudioRecordFrames(config)                  // 或 duplexFrameSource(config)
val session  = DuplexSession(config)
val out      = Utterances(engine, config)

source.start()
session.observeEffects(source)                            // AEC/NS 真实状态 → 面板
val frame = ShortArray(config.frameSamples)
while (true) {
    val n = source.read(frame); if (n <= 0) break
    when (val event = session.onFrame(frame, n)) {
        is DuplexSession.Event.BargeIn -> {
            event.playback.stop()                         // 立即静音（TTS 已保证）
            session.released()                            // 开尾部窗口
        }
        is DuplexSession.Event.UtteranceReady -> out.submit(event.pcm, event.truncated)
        else -> Unit
    }
}
source.stop()
```

播报开始时 `session.attach(playback)`；播完（无论 Done/Stopped/Failed）`session.released()`。

## 10. 未验证（P0 真机，tt 在场）

- 目标机 `VOICE_COMMUNICATION` 路由下 AEC 是否真的启用（`EffectStates.echoCanceler == Enabled`）以及实际抑制量。
- 扬声器回声系数：默认 `echoFactor = 1.5` 是保守猜测，需要外录波形标定。
- 双讲首字保留：`preRollMs = 280` 是否够（spec 建议 250–300）。
- 用户开口到实际静音的 P95（门槛 ≤ 250 ms）：取决于 `bargeMs` + `HalfBuffer`，需录音测量。
- 耳机路由下的表现（回声几乎消失，`echoFactor` 应可降到 ~0.3）。
