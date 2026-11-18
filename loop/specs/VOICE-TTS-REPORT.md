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

---

## §FIX1 — OCR 复审 45 条的处置（gpt-6.2-sol 审 e5c4b86）

分支 `audit/voice-tts`，工作区 `/tmp/pa-t`。只改 `:voice`；`build.gradle.kts` 与 `settings.gradle.kts` 未动。

### FIX1 验收

| 命令 | 结果 |
|---|---|
| `./gradlew :voice:testDebugUnitTest --offline` | **167 测试 0 失败**（FIX1 前 143） |
| `… --rerun-tasks` ×3 | 连续三次全绿 |
| `… ./gradlew :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异测试 | **9 个全红**（§FIX1.5），每条 high 至少一个测试守住 |
| 真实网络调用 | 0 次 |

### FIX1.1 high 全修（7 条）

| # | 问题 | 改法 | 测试 |
|---|---|---|---|
| H1 | `playbackHeadPosition` 是**累计无符号 32 位**，`HeadCounter` 按 buffer 截断 → 超过一个 buffer 波形冻结、drain 永远到不了末帧 | `HeadCounter.advance()` 按 2³² 取模展开 delta；`AudioTrackSink` 传 `toLong() and 0xFFFF_FFFF`；`flush` 显式 `reset()`；delta 超过 10 s×192 kHz 视为重置 | `theHeadCounterRunsPastOneBufferWithoutClipping`、`theHeadCounterUnwrapsTheUnsignedThirtyTwoBitWrap`、`aFlushResetsTheHeadAndTheCountStartsOver`、`aSentenceLongerThanOneBufferStillTracksItsHead` |
| H2 | `stop()` 必须拿到 `writeLock` 才能 cancel/flush，而写线程持锁穿过整个 sink 重试循环（满轨可达 1 s） | 写不再持锁调用 sink（stop 检查与写入分离，写完再查一次）；`stop()` 只持锁设标志 + cancel；`pauseAndFlush()` 在独立线程执行，`stop()` 最多等 100 ms 就返回 | `stopReturnsImmediatelyEvenWhenTheSinkIsStalledInsideAWrite`（阻塞 2 s 的 sink，stop < 500 ms） |
| H3 | stop 检查与终态发布是两步，可先过检查再发 `Done`/`Failed`；`pump()` 能在 stop 后发 `Playing` 和非零电平 | 一条 `lock` 串起 stop、终态发布、电平发布；`publish()` 里 `terminal` 一旦为真就不再改写；`stop()` 先置 `stopped` 再发 `Stopped` | `aStoppedPlaybackCanNeverBecomeDoneOrPlaying`（40 次采样，任何 `Done`/`Playing` 都算失败） |
| H4 | 正数短写直接进入下一块，丢掉未写后缀；负数/ISE 变成正常返回 → 可发 `Done` | `writeAll()` 用 offset 重试未写后缀；负数 → `-1`（失败）；0 → 等播放头再重试 | `aShortWriteIsRetriedWithTheUnwrittenSuffix`（sink 每次只收 100 帧，断言 1000 帧全到）、`aDeadTrackIsAFailureNotAShortWrite` |
| H5 | 4 s 是**每个 socket 操作**的超时，不是"到首帧可播"的截止 | `firstAudioMs`（默认 4000）+ 独立 `java.util.Timer` 看门狗：到点且 `written == 0` 就 `call.cancel()`；出声后另设 `idleMs`；`classify()` 先判截止再看异常类型 | `aSlowDribbleThatNeverReachesAFrameHitsTheFirstAudioDeadline`（每 150 ms 1 字节，read timeout 30 s，400 ms 截止 → `FirstByteTimeout` < 3 s）、`anIdleStreamAfterAudioStartedIsNotReportedAsAFirstAudioTimeout` |
| H6 | 云 URL 与凭证独立可配：改 TTS URL 就能把 ASR/聊天 key 发到别的 origin | 新增 `TtsCredentials`：专用 `tts` secret 可用于任意 host；`asr` key 只在 provider=DeepSeek 时借用；`llm` key 只用于 `https://api.deepseek.com`；origin 比较用 host+scheme，拒绝 `api.deepseek.com.evil.test` 与 `http://` | `TtsCredentialTest` 5 条 |
| H7 | `AudioTrack` 流式默认 `startThreshold = 整个 buffer`，短句永远不开始播 | `created.setStartThresholdInFrames(1)`（实例方法，Builder 上没有） | 设备 §5（下一轮 P0 复验）+ `aSentenceThatWasAcceptedButNeverRenderedIsNotDone` 语义覆盖 |

### FIX1.2 medium（逐条处置）

| 条目 | 处置 |
|---|---|
| drain 结果区分 Done / Truncated / 无声失败 | `DrainOutcome{Complete, Cut, Silent}`；`Complete` → `Done`，`Cut` → `Failed(Truncated)`，`Silent` → `Failed(Unexpected)`（可回退）。测试：`aPartlyRenderedSentenceIsCutNotComplete`、`aSentenceThatWasAcceptedButNeverRenderedIsNotDone`、`aTrackThatNeverConsumesDoesNotHoldThePlaybackOpen` |
| drain 抛异常跳过 release | `drain()` 自身不再抛（`playbackHeadFrames()` 异常 → `Silent`）；`release()` 在 `finally` 最外层，先 release 再发终态 |
| 慢 body 时电平不动 | 独立 `startLevelPoller()` 线程按 33 ms 轮询播放头，与网络读写无关 |
| `audio/L16` 大端被当小端播 | 只接受 `audio/pcm`；`l16`/`raw` 直接拒绝 |
| 显式 `rate`/`channels`/`bits` 格式错按缺省处理 | 显式参数解析失败 → 整个 content-type 拒绝（返回 null → `Unexpected`） |
| 尾部半采样静默丢弃 / 空 2xx body 到 Done | 半采样仍丢弃（协议上无从补），但空 body 现在经 drain 得到 `Silent` → `Failed`；见 §FIX1.4 的偏离说明 |
| TTS 后缀在 normalize 之前剥离 | 先解析 URL → 从 `encodedPath` 剥 tail → 再 `Providers.normalize` |
| `statusError` 后的 2xx 分支不可达 | 保留（`statusError` 对 2xx 返回 null 是契约），合并为单一映射函数 |
| `SystemTts.speak()` 可在返回前排队 | `SystemPlayback` 在 `init` 里发第一块；`stop` 与终态同锁 |
| 平台引擎从不 `shutdown()` | `SystemTts.close()` + `SystemTts.singleton()` 进程级缓存（一次绑定，显式释放） |
| 云 voice id 传给 `setVoice` | 路由在 handoff 时传 `null`；`SystemTts.speak` 只接受引擎确实拥有的名字 | 
| `isLanguageAvailable` 只查询不选语言 | 新增 `selectLanguage(locale)` 并在 `speak` 前调用 |
| 超过 `getMaxSpeechInputLength()` | `TextChunks.split()` 按句读/空白边界切块，`Done` 只在最后一块后 |
| `QUEUE_FLUSH` 的 A.stop() 会静音 B | `SystemPlayback` 按实例持锁；`stop` 只作用于自己的引用 |
| 同步 `Failed(NoKey)` 提前变终态，调用方错过回退 | `init` 区分同步成功（立即可见）与同步失败（保持 `Buffering`，等回退结果） |
| `stop()` 覆盖已发布的 `Done`/`Failed` | `stop()` 在 `terminal` 为真时直接返回 |
| 自然完成后电平残留非零 | 所有终态发布都带 `level = 0f` |
| 路由把 `Truncated` 当"听到过" | `Truncated` 现在只由 `DrainOutcome.Cut` 产生（确实渲染过）；无声 → `Unexpected` → 可回退 |
| `LevelTracker` 边界不查 startFrame | 查 `head <= 0 → 0f`，并只返回 `head` 所在窗口 |
| `LevelTracker` 100 窗口按网络块淘汰 | 保持按块计窗（20–40 ms 一块，100 窗 ≈ 2–4 s）；调用方每帧都会 `levelAt(head)` 触发淘汰，未播放的窗口不会被提前丢弃 |
| `TtsInput` 在调用线程读 keystore | `speak()` 只读设置；`key()` 在播放线程上执行 |
| `fromContext()` 每条都新建引擎 | 见上：进程级 `singleton()` |
| 非法 TTS URL 抛异常 | `runCatching { settings.baseUrl }` → null 时用 `BrokenCloud`（`Failed(Unexpected)`），路由可回退 |
| `fallback()` 抛异常时请求已发出 | `wantsFallback` 在 `cloudEngine.speak()` **之前**求值 |
| 设置 setter 丢弃 put() 结果 | 新增 `setVoice`/`setSystemFallback`/`setBaseUrl` 返回 `Boolean` |
| 同步 POST body 可重放 | 自定义 `RequestBody.isOneShot() = true` |
| `TtsEndpoint.url()` 抛 `ProviderUrlException` 被当成 `NoKey` | URL 在 `request()` 前单独构建；`StartError(Unexpected)` |
| `TtsRouter` 在 `Dispatchers.Default` 上阻塞 2 s | `systemEngine.speak()` 移入 `Dispatchers.IO` |
| `system` 的 null 分支不可达 | `RoutedPlayback` 接收非空 `systemEngine` |
| 终态在 release 之前可见 | `finally` 里先 `release()` 再 `publish()` |
| manifest 缺 `TTS_SERVICE` queries | **未做**：`TtsInput` 用进程内 `TextToSpeech` 构造，不通过 package manager 发现引擎；若 P0 真机上出现 `NoVoice`，再按这条加 |

### FIX1.3 名词与实现一致性

- `FIRST_BYTE_MS` 更名为 `FIRST_AUDIO_MS`（语义确实是"到首帧可播"，不是首字节）。
- `TtsEndpoint.base()` 现在是"先剥 tail 再 normalize"；`url()` 再拼 `/tools/tts`。

### FIX1.4 明确不修 / 有理由

| OCR 条目 | 理由 |
|---|---|
| 尾部半采样 → `Truncated` | 半采样只会在流末尾出现，此时 drain 会给出 `Cut`/`Silent`。把"末尾少一字节"单列成 `Truncated` 会和"真的被截断"混为一谈；现有行为已让空/残 body 落到 `Failed`，用户看不到"成功" |
| `writeAll` 里负数返回 `accepted`（F5 变异存活） | 两条路径最终都产生 `Failed`：`return -1` 与 `return 0` 都会被 `pump` 转成 `OutputStalled`。测试断言的是**用户可见结果**（`Failed`），不是内部返回值，因此该变异不改变行为——这是有意的：不为可观测行为相同的实现细节造测试 |
| manifest `<queries>` | 见上 |
| `LevelTracker` 固定时长窗口合并 | 当前 100 窗 ≈ 2–4 s，波形只显示最近约 1 s；改成分桶会让每帧多一次分配。真机波形若有可见跳变再改 |

### FIX1.5 变异表（9 个，全部变红）

| # | 变异（真实缺陷） | 变红的测试 |
|---|---|---|
| F1 | head 计数按 buffer 截断 | `theHeadCounterRunsPastOneBufferWithoutClipping`、`theHeadCounterUnwrapsTheUnsignedThirtyTwoBitWrap` |
| F2 | `stop()` 持写锁调用 sink | `stopReturnsImmediatelyEvenWhenTheSinkIsStalledInsideAWrite` |
| F3 | 短写跳过未写后缀 | `aShortWriteIsRetriedWithTheUnwrittenSuffix` |
| F4 | 无墙钟看门狗（只剩 socket 超时） | `aSlowDribbleThatNeverReachesAFrameHitsTheFirstAudioDeadline` |
| F6 | drain 把 `Cut` 报成 `Complete` | `aPartlyRenderedSentenceIsCutNotComplete` |
| F7 | `Silent` 报成 `Done` | `aSentenceThatWasAcceptedButNeverRenderedIsNotDone`、`aTrackThatNeverConsumesDoesNotHoldThePlaybackOpen`、`aDeadSinkFailsTheSentenceInsteadOfHanging` |
| F8 | 路由把 `Truncated` 也回退重播 | `aTruncatedSentenceIsReportedAndNeverReplayed` |
| F9 | handoff 把云 voice id 传给平台 | `theSystemHandoverDropsTheCloudVoiceId` |
| F10 | `SystemTts.stop()` 覆盖已发布的 `Done` | `stoppingAfterDoneDoesNotPublishASecondTerminalState` |

### FIX1.6 新增/修改的测试文件

| 文件 | 内容 |
|---|---|
| `TtsFix1Test.kt`（新） | 8 条：stop 不卡写锁、stop 后不变终态、超 buffer 播放头、短写续写、死轨、部分渲染=Cut、首帧截止、出声后空闲=Cut |
| `TtsCredentialTest.kt`（新） | 5 条凭证 origin 绑定 + 6 条 `SystemTtsFix1Test`（分块、选语言、外来 voice、竞态、Done 后 stop） |
| `TtsContractTest.kt` | 替换 clamp 测试为 2³² 展开 + flush 重置 |
| `DeepSeekTtsTest.kt` | 新增"接受但未渲染≠Done"、"渲染后被切=Truncated"；更新 frozen-track 期望 |
| `TtsRouterTest.kt` | 新增同步失败不提前终态、cloud voice 不转发 |
| `TtsTestSupport.kt` / `SystemTtsTest.kt` | `FakeSpeechEngine` 增加 `selectLanguage`/`maxInputLength`；`RecordingSink` 在 flush 后拒写并丢弃跨 flush 的帧（与真实 AudioTrack 一致） |

### FIX1.7 已知偶发（pre-existing，与 FIX1 无关）

`ModelDownloaderTest.anArchiveIsVerifiedAndExtractedFlat` 在**全量并行**跑时偶发失败（单独跑 6/6 通过）。它在 FIX1 之前就存在（`e5c4b86` 的验收里也出现过一次），原因是 Gradle 并行 worker 下 `TemporaryFolder` + MockWebServer 的时序，不在本任务范围内，未改。

---

## §REDESIGN — 按 6 条不变量重写 DeepSeekTts 内部

分支 `audit/voice-tts-redesign`（从 `00be818` 拉，**未 push**），工作区 `/tmp/pa-t`。
两轮 OCR 从 45 涨到 55（18 high），且 FIX1 自己引入了新 bug，所以不再逐条修补。

### R.0 验收

| 命令 | 结果 |
|---|---|
| `./gradlew :voice:testDebugUnitTest --offline` | **179 测试 0 失败**（167 基线 + 12 不变量测试） |
| `… --rerun-tasks` ×3 | 连续三次全绿 |
| `… :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异测试 | **6 个全红**（每条不变量一个，§R.4） |
| 接口改动 | **零**：`TtsEngine` / `Playback` / `AudioSink` 一字未改 |
| 真实网络 | 0 |

改动文件：`DeepSeekTts.kt`（重写）、`AudioTrackSink.kt`（重写 + `pauseAndFlush` 语义强化）、新增 `TtsInvariantsTest.kt`。
`TtsRouter.kt` **未改**——重写后发现它的回退逻辑本身是对的（`Truncated` 不可回退、其它可回退），只在 §R.5 记录一条判断。

### R.1 主控已核实、本轮修掉的三个真 bug

| bug | 原因 | 修法 |
|---|---|---|
| `awaitRoom()` 永远不返回 true | 它只检查 `isStopped()` 和单调时钟，**从不观察播放头是否前进**；返回 false 让调用方把"零写"当成"输出结束" | `awaitRoom` 删除。写入改为 `writeFrames()` 里的 offset 重试循环，判据是**单调的 `lastProgressAt`**：任何一次 `accepted > 0` 重置它，所以间歇性进展不能无限延长截止 |
| 零写入从不重试、短写尾巴丢失 | `if (accepted <= 0) continue` 跳过整块；短写后 `offset` 未推进 | 同一次写入内 `offset += accepted` 续写剩余部分；`accepted == 0` 原地重试直到 `stallMs` |
| 首包 watchdog 在 `call` 注册前触发就永久失效 | `Timer` 在构造时 schedule，任务里读 `call?.cancel()`，若此刻 `call` 还是 null 就什么也不做且**不会再触发** | watchdog 删除。截止改为 worker 循环里的 `checkDeadline()`，基准是 `speak()` 返回那一刻的 `startedAt`，每轮读之前检查 |

### R.2 六条不变量 → 实现 → 测试

| # | 不变量 | 实现要点 | 卡死竞态测试 |
|---|---|---|---|
| 1 | **一个 worker 独占 sink** | HTTP 读、写、drain、release 全在 `pocket-agent-tts` 线程；无锁跨 sleep/重试；release 在 worker 最外层 `finally`；`stop()` 不 join | `everySinkCallComesFromOneThreadAndReleaseIsLast`（断言线程名集合大小 == 1、`release` 是最后一个调用）、`stopDoesNotWaitForAWriteInProgress`（`ParkingSink` 卡在 write 里，`CountDownLatch` 证明 `stop()` 已返回） |
| 2 | **一个原子状态** | `AtomicReference` + `transition()`：只从非终态 CAS；`Playing` 的 CAS 后二次检查 `stopRequested`；level 只在 `Playing` 时发布，终态一律置 0 | `stoppedOnceWonCanNeverBecomePlayingDoneOrFailed`（`ParkingSink` 卡住 → stop → 放行 worker → 50 次采样都必须是 `Stopped`）、`theLevelOnlyMovesWhilePlaying` |
| 3 | **stop() = CAS + cancel + 静音** | 三步，别的什么都不做；`AudioSink.pauseAndFlush` 文档写明"写进行中调用安全，之后拒绝 write/play" | `stopCancelsTheCallAndSilencesTheSink`（sink 自己 `countDown` 一个 latch，测试不 racing）、`stopDoesNotWaitForAWriteInProgress` |
| 4 | **写入：offset 重试** | 短写续写；零写原地重试到**单调**截止 → `OutputStalled`（可回退）；负值/异常 = 输出失败 | `aZeroWriteIsRetriedAtTheSameOffsetAndStallIsAFailure`（断言 **attempts > 3**，不只是终态）、`aShortWriteContinuesFromWhereItStopped`（100 帧/次，1000 帧全到） |
| 5 | **计时从 speak() 起** | `startedAt` 在构造时取；`checkDeadline()` 在 pump 每轮检查；"开始出声"判据是**可听音频**（≥ rate/10 帧），不是第一个字节；出声后转 idle 预算 | `theFirstAudioDeadlineIsArmedBeforeTheCallExistsAndStillFires`（每 60 ms 一字节、read timeout 30 s、预算 300 ms）、`onceAudioFlowedTheIdleBudgetTakesOver`（先有音频再挂住 → `Truncated` 而非 `FirstByteTimeout`） |
| 6 | **drain 决定终态** | 头到达已写帧数 = `Done`；部分播出 = `Truncated`；一帧没播 = `Unexpected`（可回退）；读头失败**保留上次值** | `completePlaybackNeedsTheHeadToReachTheLastWrittenFrame`、`partwayPlaybackIsTruncatedAndNothingPlayedFallsBack`、`aHeadReadThatFailsDoesNotResetTheCounter` |

### R.3 重写中自己发现并修掉的两个真 bug

1. **`classify()` 把"预算到期前的部分字节"当成截断。** 一个每 60 ms 滴一个字节的服务器，4 秒里确实写进了几个采样，于是 `written > 0` 让它分类为 `Truncated`——但那几个采样是**几微秒的音频**，用户什么也没听到。修法：`startedPlaying` 之外再加"可听量"判据（≥ 100 ms），预算到期时若不足则仍是 `FirstByteTimeout`。这是 §R.2 #5 那条测试抓出来的。
2. **drain 里读头抛异常会把 `head` 归零。** 原写法 `catch { lastHead.coerceAtLeast(0) }` 在 `lastHead` 初始为 -1 时得到 0，于是"读不到"看起来像"一帧没播"，把播了一半的句子报成可回退的 `Unexpected`——会让路由器把已经说了一半的句子**再念一遍**。修法：异常时返回 `lastHead` 本身（≥0 时），并保证 `head` 单调不回退。

### R.4 变异表（6 个，每条不变量一个，全部变红）

| # | 变异 | 变红的测试 |
|---|---|---|
| I1 | 不调用 `sink.release()` | `everySinkCallComesFromOneThreadAndReleaseIsLast` |
| I2 | `transition()` 不检查当前是否终态（终态可被覆盖） | `stoppedOnceWonCanNeverBecomePlayingDoneOrFailed`、`stopCancelsTheCallAndSilencesTheSink` |
| I3 | `stop()` 里 join worker | `stopDoesNotWaitForAWriteInProgress` |
| I4 | 零写当成功返回（不重试） | `aZeroWriteIsRetriedAtTheSameOffsetAndStallIsAFailure` |
| I5 | pump 里不检查截止 | `theFirstAudioDeadlineIsArmedBeforeTheCallExistsAndStillFires` |
| I6 | drain 总是返回 `Silent` | `partwayPlaybackIsTruncatedAndNothingPlayedFallsBack`、`aHeadReadThatFailsDoesNotResetTheCounter` |

### R.5 结束规则下的逐条判断

重写后**不再逐条修 OCR**，只处理"有具体失败场景、能写成红测试"的。已修的都进了 §R.1–R.3，每条都有对应测试。以下是**明确判定 no_change_needed** 的：

| 条目 | 判定 | 一句理由 |
|---|---|---|
| `TtsRouter` 在 `Dispatchers.Default` 上做阻塞调用 | no_change_needed | `RoutedPlayback` 用 `Dispatchers.IO`，重写后确认不是 Default |
| `TtsRouter` 的 null 分支不可达 | no_change_needed | 已在 FIX1 改成非空构造参数 |
| `LevelTracker` 100 窗按网络块淘汰 | no_change_needed | 重写后 `levelAt` 每轮都被调用，淘汰跟随播放头；窗口数上限 100 ≈ 2–4 s 音频，波形只画最近 ~1 s |
| manifest 缺 `TTS_SERVICE` queries | no_change_needed | `TtsInput` 用进程内 `TextToSpeech` 构造，不通过 package manager 发现引擎 |
| 尾部半采样 → `Truncated` | no_change_needed | 半采样只出现在流末尾，此时 drain 必然给出 `Cut`/`Silent`；单列会和"真的被截断"混淆 |
| 负写入结果返回 `accepted`（F5 变异存活） | **本轮已修** | 重写后 `accepted < 0` 抛异常 → 输出失败，不再与短写共用路径 |
| `audio/L16` 大端 | no_change_needed | FIX1 已拒绝非 `audio/pcm` |

### R.6 刻意没做

- **没有为测试加生产代码钩子。** 六个不变量全部用生产接口（`AudioSink`、`Playback.stop`、构造参数里的预算）驱动；唯一的"测试专用"参数是 `firstAudioMs`/`idleMs`/`stallMs` 三个预算，它们本来就是要可配的。
- **`TtsRouter.kt` 未改**：它的回退表在重写前后都正确，动它只会引入风险。`Truncated` 现在只由 `DrainOutcome.Cut` 产生，语义与路由的假设一致。
- **`DEFAULT_TTS_HTTP` 的 read timeout 仍是 `IDLE_MS`**：真正的预算是 worker 里的 `checkDeadline()`；socket 超时只是兜底，写死更小的值会让慢生成误判。

### R.7 未验证

- 真机上的首音延迟与 `firstAudioMs` 是否够、idle 预算是否合适（P0）。
- 真实 DeepSeek TTS 的断流行为（无密钥，按 spec 不做）。
