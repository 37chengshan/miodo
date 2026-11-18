# VOICE-TTS 报告：`speak(text, voice) → Playback`

分支 `audit/voice-tts`（基于 `t10/integrate` 0437161，**未 push**），工作区 `/tmp/pa-t`。
范围：只动 `:voice`（及其测试）。`appui` / `agent` / `m0c` 一行未改。

## 0. 验收结果

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :voice:testDebugUnitTest --offline` | **BUILD SUCCESSFUL**，**143 测试 0 失败**（原有 76 + 新增 67） |
| `… ./gradlew :voice:testDebugUnitTest --rerun-tasks` ×4 | 连续 4 次全绿（含一次 `--offline` 冷跑） |
| `… ./gradlew :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异测试 | **12 个，12 个变红**，之后全部还原并复跑全绿（§6） |
| 真机/模拟器 | 模拟器 5558（arm64、`-no-audio`）上直接跑真实 `AudioTrackSink`：§5 |
| 真实网络调用 | **0 次**。全部经 MockWebServer；没有也不找密钥 |

新增测试分布：`DeepSeekTtsTest` 29、`TtsContractTest` 16、`TtsRouterTest` 13、`SystemTtsTest` 9。

## 1. 文件

| 文件 | 内容 | LOC |
|---|---|---|
| `Tts.kt` | `TtsEngine`、`Playback`（`state`/`level`/`stop`）、`PlaybackState`（Buffering/Playing/Done/Stopped/Failed）、`TtsErrorKind`、`AudioSink`+`AudioSinkFactory`、`LevelTracker`、`HeadCounter`、`pcmLevel`、`FixedPlayback` | 206 |
| `DeepSeekTts.kt` | HTTP PCM 流式播报；`TtsEndpoint`（base URL 归一化）；`PcmFormat`（按 `Content-Type` 解析采样率）；`DEFAULT_TTS_HTTP` | 360 |
| `AudioTrackSink.kt` | 真实输出：`MODE_STREAM`、小缓冲、`USAGE_ASSISTANT` 可配；非阻塞有界写；`pause()+flush()` | 162 |
| `SystemTts.kt` | Android `TextToSpeech` 回退；`SystemSpeechEngine` seam；中文 voice 不可用 → `Failed(NoVoice)` | 219 |
| `TtsRouter.kt` | Cloud→System 回退表；`TtsSettings`（voice/回退开关/base URL） | 160 |
| `TtsInput.kt` | 装配：读设置 + `VoiceKeys`（复用 ASR/`llm` key 规则），无新 secret、无 BuildConfig | 44 |
| 测试 | `TtsTestSupport.kt`（RecordingSink/FakeTtsEngine/FakeSpeechEngine/await 工具）+ 4 个测试类 | 411 + 807 |

`:voice/build.gradle.kts` **未改**（androidTest 依赖在离线缓存里不可得，见 §7）。`settings.gradle.kts` 未改。

## 2. `Playback` 契约

| 要求 | 实现 | 测试 |
|---|---|---|
| `speak(text, voice): Playback` | `TtsEngine` 接口；`DefaultTts` 不写死 provider | 全部 |
| `stop()` **幂等** | `stopped` 一次性标志 + `if (stopped) return`；`stop` 三次只 flush 一次 | `stopIsIdempotentAndSilencesImmediately`、`stopIsIdempotentThroughTheRouter` |
| **立即静音**（`pause()`+`flush()`） | `AudioTrackSink.pauseAndFlush()`：先 `pause` 再 `flush`，之后 `dead=true` 拒写 | 同上 + `pauseAndFlushDropsQueuedAudio…`（设备） |
| **取消 HTTP** | `stop()` 在写锁内 `call.cancel()` | `stopCancelsAnHttpCallThatIsStillStreaming`（<1 s 返回） |
| **之后不再写任何旧帧** | 所有写都在 `writeLock` 内；`stop` 持同一锁设置标志并 flush；测试 sink 记录 `writesAfterFlush` | `noFrameIsWrittenAfterStop`（200 ms 后帧数冻结、0 次 flush 后写） |
| 状态流 | `StateFlow<PlaybackState>`，五个终态互斥一次 | `doneOnlyAfterTheLastWrittenFramePlayed`、`everyTerminalStateIsTerminal` |
| **实际播放电平**（按播放位置） | `LevelTracker.onWritten(endFrame, rms)` 记窗口；`levelAt(head)` 只返回**已渲染**到的那个窗口；`head` 来自 `playbackHeadPosition`（`HeadCounter` 折叠回绕） | `levelFollowsTheRenderedPositionNotTheDownload`（全部到达但未渲染 = 0；渲染 1200 帧后才 >0）、`theLevelIsZeroUntilAChunkHasActuallyStartedRendering`、`theHeadCounterFoldsTheWrappingRingBufferIntoOneNumber` |

`Done` 的语义：最后一个写出的帧**真的播完**才发 `Done`（`drain()` 轮询播放头），不是"字节写完"。

## 3. `DeepSeekTts`

| 要求 | 实现 | 测试 |
|---|---|---|
| `POST {base}/v1/tools/tts` | `TtsEndpoint.url()`；粘贴整条 endpoint 或裸 base 都归一化成同一个 URL | `theRequestShapeIsTheDocumentedOne`、`aPastedEndpointIsNormalized…`、`theBaseUrlIsNormalizedTheSameWayAsTheChatPage` |
| Bearer key | 只进 `Authorization` header | `theRequestShapeIsTheDocumentedOne` |
| JSON `{text, voice_id, format:"pcm"}` | `JSONObject` 三字段；voice 默认 `stella` | 同上 + `theVoiceDefaultsToStella` |
| **base URL 和 key 由调用方注入** | 构造函数参数；`TtsInput` 从设置/`VoiceKeys` 读，每次调用时读 | `TtsInput`（不写 BuildConfig，不入日志） |
| **边读边写** `AudioTrack` | 1920 字节（40 ms@24 kHz）一块，读到就写；不缓存整段 | `audioIsWrittenWhileItArrivesNotAfterTheWholeReply`（`throttleBody` 让后半段 600 ms 后才到，第一段已在 sink 里） |
| `MODE_STREAM`、小缓冲 | `AudioTrack.Builder` + `MODE_STREAM`，`getMinBufferSize()×4`（通信路由 ×3） | 设备 §5 |
| `USAGE_ASSISTANT` / `VOICE_COMMUNICATION` **可配置** | `AudioTrackSink(rate, usage, bufferMultiplier)`；`factory(usage, bufferMultiplier)` | `theFactoryCreatesOneSinkPerPlaybackAtEachRate`（设备） |
| **按 `Content-Type` 解析采样率，不写死** | `PcmFormat.parse`：取 `rate`/`samplerate`/`sample-rate`，无则 24000；`rate` 大小写/引号不敏感 | `theSampleRateComesFromTheContentType`（16k）、`theDocumentedTwentyFourKilohertz…`（24k）、`aContentTypeWithoutARateFallsBack…` |
| 非 PCM / 不可用格式拒绝 | media type 非 pcm/l16/raw、`channels≠1`、`bits≠16`、rate 越界 → `Failed(Unexpected)` | `aJsonBodyWherePcmWasPromisedIsUnexpected`、`stereoOrEightBitPcmIsRejectedRatherThanPlayedAsNoise` |
| **错误信息脱敏** | 只报 `TtsErrorKind` + HTTP 状态码；OkHttp 头构造失败（key 含控制字节）→ `NoKey`，不转发原异常文本 | `noFailureCarriesTheKey`（服务端把 key 回显在 body 和 header 里，state 里不含）、`aKeyWithControlBytesIsNoKeyAndNeverAppearsInAnException` |

错误映射：401/403→`BadKey`、429→`RateLimited`、5xx→`ServerError`、首包前断→`FirstByteTimeout`、出声后断→`Truncated`、其它→`Unexpected(code)`（`statusCodesMapToTheKindsTheUiNames` 逐码覆盖）。

首包预算 4 s：`DEFAULT_TTS_HTTP` 的 read timeout 就是它（`connectTimeout` 同值）；stall 超过即 `FirstByteTimeout`，且在**任何帧**之前（`aFirstByteTimeoutIsReportedBeforeAnyFrame`）。

## 4. `SystemTts` 与 `TtsRouter`

| 要求 | 实现 | 测试 |
|---|---|---|
| Android `TextToSpeech` | `AndroidSpeechEngine`：懒初始化、按 utterance id 派发回调、`stop()` 先清回调再停 | `aPresentVoiceGoesBufferingThenPlayingThenDone`、`stopIsIdempotentAndALateDoneCannotOverwriteIt` |
| 中文 voice 不可用 → `Failed(NoVoice)` | `speak()` 先问 `isLanguageAvailable(SIMPLIFIED_CHINESE)`；不可用则不读 | `aMissingChineseVoiceIsNoVoiceAndSaysNothing`（断言 `texts.isEmpty()`） |
| 同样的 Playback 契约 | 同一 `Playback`；`level` 恒 0（平台不暴露渲染 PCM，实现和报告都写明） | `theLevelIsAlwaysZeroBecause…` |
| **DeepSeek 失败时按设置回退** | `TtsRouter(cloud, system, fallback)`；7 种"没人听见"的失败都回退 | `everyUnheardFailureFallsBack`（逐个 kind） |
| **中途断流（已出声）不回退重播，报 `Failed(Truncated)`** | 回退条件显式排除 `Truncated` | `aTruncatedSentenceIsReportedAndNeverReplayed`（断言 system 一次都没被调用） |
| 用户打断不是失败 | `Stopped` 不回退 | `aUserStopIsNotAFailureAndNeverFallsBack` |
| 回退开关可关 | `TtsSettings.systemFallback`，默认开 | `theFallbackSwitchIsObeyed`、`aGarbledFallbackFlagIsTreatedAsOn` |
| 没有云引擎 / 两个都没有 | 直接系统 / `Failed(NoVoice)`，不抛异常 | `withNoCloudTheSystemEngineSpeaksDirectly`、`withNeitherEngineThePlaybackFailsWithoutThrowing` |
| 播放与审批无关 | 本任务不接 `agent`；`TtsInput` 只依赖设置和 `SecretStore` | 代码结构 |

## 5. 真实 `AudioTrackSink`（模拟器 5558，arm64，`-no-audio`）

JVM 的 `RecordingSink` 证明契约，但它证明不了 `android.media` 的用法。做法：把 `AudioTrackSink` 的编译产物和 Kotlin stdlib 一起 `d8` 成 dex，用 `app_process` 在设备上跑（同一份 class 文件，不经 app 进程）。

```
PROBE 24k written=4800 counted=4800 head=0 headAfter=0
PROBE 16k written=3200
PROBE flush written=24000 before=24000 after=24000 postRelease=0
```

- 24 kHz track 打开并接受 **4800/4800** 帧，`framesWritten` 精确计数；
- 16 kHz `USAGE_VOICE_COMMUNICATION` track 同样可用；
- `pauseAndFlush()` 不改帧计数，`release()` 两次安全，release 后 `write` 返回 0（不抛）；
- `head=0` 是 `-no-audio` 的正常结果：没有音频路由就不渲染。**这正是 `NO_PROGRESS_MS` 守卫要处理的情况**，也是本轮设备验证发现的真 bug（§7）。

一个顺带的事实：模拟器上 `AudioTrack` 的 head 恒 0，所以"电平跟随播放位置"这条只能在 JVM fake 上按契约验证，真机听感验收仍留给 P3。

## 6. 变异表（12 个，全部变红）

方法：改一行实现 → 跑对应测试类 → 还原。每次失败都落在**本该抓它的那个测试**上。

| # | 变异（真实缺陷） | 变红的测试 |
|---|---|---|
| M1 | `stop()` 不 `pause()+flush()` | `stopIsIdempotentAndSilencesImmediately`、`noFrameIsWrittenAfterStop` |
| M2 | 断流后回退重播 | `aTruncatedSentenceIsReportedAndNeverReplayed` |
| M3 | 采样率写死 16000 | `theDocumentedTwentyFourKilohertzIsUsedWhenTheHeaderSaysSo`、`aContentTypeWithoutARateFallsBackToTheServiceDefault` |
| M4 | 先收完整个响应再写 | `audioIsWrittenWhileItArrivesNotAfterTheWholeReply` + 6 个流式相关 |
| M5 | 电平跟"已下载"而非播放头 | `levelFollowsTheRenderedPositionNotTheDownload` |
| M6 | 字节写完就发 `Done` | `doneOnlyAfterTheLastWrittenFramePlayed`、`levelFollowsTheRenderedPosition…` |
| M7 | 坏 key 的 OkHttp 异常原文外泄 | `aKeyWithControlBytesIsNoKeyAndNeverAppearsInAnException` |
| M8 | 接受 stereo/8-bit 当噪声播 | `stereoOrEightBitPcmIsRejectedRatherThanPlayedAsNoise` |
| M9 | 系统引擎忽略"没有中文 voice" | `aMissingChineseVoiceIsNoVoiceAndSaysNothing` |
| M10 | 尾部半个采样补齐（而不是丢弃） | `aPartialLastSampleIsDroppedNotGuessed`、`aSampleSplitAcrossChunksIsReassembled` |
| M11 | sink 不再接受音频时继续循环 | `aDeadSinkFailsTheSentenceInsteadOfHanging` |
| M12 | drain 不检查播放头是否在动，总是等满 3 s | `aTrackThatNeverConsumesDoesNotHoldThePlaybackOpen` |

## 7. 设备验证发现并修掉的两个真 bug

1. **`WRITE_BLOCKING` 在没有音频路由时会永久阻塞**。设备上（`-no-audio`，head 恒 0）`AudioTrack.write(…, WRITE_BLOCKING)` 把 worker 线程锁死：状态永远停在 `Playing`，`Done` 不来，`stop()` 也无法报告静音（音频线程卡在写里）。改为 `WRITE_NON_BLOCKING` + 有界等待（`STALL_MS=1 s`），写入方最多等 1 s 就放弃；`DeepSeekTts` 把"写不进去"当失败（已出声→`Truncated`，未出声→`Unexpected`），并新增 `aDeadSinkFailsTheSentenceInsteadOfHanging` 锁住它。这是 JVM fake 抓不到的，只有真机/设备路径能暴露。
2. **没有任何东西渲染时 `Done` 会白等 3 s**。`drain()` 现在额外检查播放头是否移动过（`NO_PROGRESS_MS=250 ms`），没动就立即收尾，猫不会假装修还在说话。`aTrackThatNeverConsumesDoesNotHoldThePlaybackOpen` 断言总耗时 <2 s。

## 8. 刻意没做 / 偏离

- **instrumented test 没进仓库**。尝试过 `androidx.test:runner` 和框架 `android.test.InstrumentationTestRunner`：前者离线缓存缺 `lifecycle-common-jvm`/`annotation-jvm`，会**弄坏 `:voice` 的构建**；后者在 API 37 设备上类不存在，且自定义 `Instrumentation` 在模拟器上 `onStart` 从未被调用（`ActiveInstrumentation.mFinished=false`，进程卡在 attach），所以这条路本身不可靠。最终用 `d8`+`app_process` 直接跑同一份编译产物（§5），`build.gradle.kts` 保持零改动。
- **没有真实网络调用**。所有慢分块/断流/401/429/500/首包超时都用 MockWebServer 的 `setChunkedBody` + `throttleBody` + `setBodyDelay` + `DISCONNECT_DURING_RESPONSE_BODY`。主控实测的 1.22 s 首包已写进 `FIRST_BYTE_MS` 的注释作为依据。
- **`level` 用 RMS 曲线**，与 `Recorder` 同一个 `RecordingCap.level` 公式，听/说两条波形视觉一致。
- **`SystemTts.level` 恒 0**：平台不暴露渲染 PCM。UI 需要这条时画静态指示而非波形（契约里写死，测试锁住）。
- **没有 emitter/collector 抽象**：`Playback.state` 是 `StateFlow`，UI 直接收。

## 9. 给主控的接口

```kotlin
// 面板只需要这个：
val tts: TtsEngine = TtsInput(context)          // 云端优先，失败按设置回退系统
val playback = tts.speak(文本, voice = null)     // null → 设置里的音色（默认 stella）
playback.state.collect { /* Buffering/Playing/Done/Stopped/Failed(kind, code) */ }
playback.level.collect { /* 0..1，按实际播放位置 */ }
playback.stop()                                  // 打断：幂等、立即静音、取消 HTTP
```

打断直接 `stop()`；之后想听下一句就再 `speak()`——`stop()` 返回时静音已经生效（持锁 pause+flush），不需要额外等待。

设置项在 `TtsSettings`（同一份 `pocket_agent_voice` prefs）：`voice`、`systemFallback`、`baseUrl`。key 走 `VoiceKeys`：有 `asr` key 用它，否则 DeepSeek 语音 + DeepSeek 聊天时复用 `llm`。

## 10. 未验证（留给后续）

- 真机扬声器的首音延迟、实际静音时刻、打断尾部回声（P0/P3，需 tt 在场）。
- `USAGE_ASSISTANT` vs `VOICE_COMMUNICATION` 与 AEC 的实际配合（P3）。
- 真实 DeepSeek TTS 一次调用（无密钥，按 spec 不做）。
