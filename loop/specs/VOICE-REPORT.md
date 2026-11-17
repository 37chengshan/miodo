# VOICE 报告：语音输入（离线 SenseVoice + 云端 API）

分支 `audit/voice`（基于 `audit/f-model`，**未 push**），工作区 `/tmp/pa-v`。
执行：worker。分工：我做数据层、引擎、下载器、测试和 debug 注入口；录音条 UI 由主控做。

## 0. 验收结果

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :voice:testDebugUnitTest :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| `:voice` JVM 单测 | **76 全绿**（CloudAsr 17、Router 12、Downloader 12、Recorder 9、Offline 8、Wav 7、Settings 6、Keys 5） |
| 模拟器 5556（arm64、`-no-audio`）离线识别 | **中文、英文都一字不差**，见 §6 |
| APK（arm64，debug/release） | debug 30,175,603 → 64,952,045（**+34.78 MB** / +33.17 MiB）；release 3,890,653 → 35,771,109（**+31.88 MB** / +30.40 MiB）；两个 APK 里 **0 个** `model.int8.onnx`/`tokens.txt` |
| 变异测试 | 3 个，全部变红后还原（§8） |

`sherpa-onnx-2.0.1.aar` 从 GitHub release 下载放进 `voice/libs/`（48 MB，四 ABI 的 AAR），提交进仓库（Apache-2.0）；APK 里只打包 arm64。

## 1. 模块与结构

新 Android library `:voice`（`dev.pocketagent.voice`），依赖 `:agent`（SecretStore、Providers）。

| 文件 | 内容 |
|---|---|
| `voice/src/main/java/dev/pocketagent/voice/Wav.kt` | 44 字节 WAV 头编码、PCM16 解码（单声道/立体声，其它格式明确拒绝）、线性重采样 |
| `…/Asr.kt` | `AsrEngine`、`AsrResult`、`AsrEngineKind`（Cloud(provider)/Offline）、`AsrError`、`AsrLimits`（120 s / 8 MiB） |
| `…/VoiceProviders.kt` | 语音服务商表：DeepSeek（`/v1/tools/asr`，无 model）、OpenAI/Groq/SiliconFlow/自定义（`/v1/audio/transcriptions`，带 model 和 `response_format=json`）、`normalize`/`endpoint` |
| `…/CloudAsr.kt` | 两种 multipart 形状、15 s 总预算、429/5xx 重试 1 次、错误映射、key 只进 header |
| `…/OfflineAsr.kt` | sherpa-onnx `OfflineRecognizer` + SenseVoice int8；懒加载、进程单例、`close()` 释放；`OnDeviceRecognizer` seam 供 JVM 测试 |
| `…/ModelDownloader.kt` | 源（GitHub tar.bz2 + hf-mirror 两个文件）、Range 断点续传、sha256 校验、解压、进度、取消、删除、空间检查 |
| `…/VoiceRouter.kt` | 三种模式的决策表 + 自动回退 |
| `…/VoiceInput.kt` | 读设置 + key，组装 Cloud/Offline 与 Router（`VoiceSettings`、`ModelFiles`、`Network`） |
| `…/VoiceKeys.kt` | `asr` key 优先；DeepSeek 语音 + DeepSeek 聊天时复用 `llm` key |
| `…/Recorder.kt` | `Recorder` 契约；`AudioRecordRecorder`（16 kHz 单声道 PCM16、level/elapsed/autoStopped、120 s 上限、stop/cancel）；`WavFileRecorder`（debug）；`VoiceTestHook` |
| `…/VoiceSelfTest.kt` | debug 端到端：装模型 → 强制「仅本机」→ WAV 走同一条链路 → 结果写日志和 `files/voice-selftest.txt` |

`settings.gradle.kts` 增加 `include(":voice")`；`appui` 依赖 `:voice`。

## 2. CloudAsr：两条协议

| 要求 | 实现 | 测试 |
|---|---|---|
| DeepSeek `{base}/v1/tools/asr`，只传 `file` | `CloudAsr.kt:69-72`（`AsrFlavor.DeepSeek` 不加 model） | `deepSeekSendsOnlyTheFilePart`（断言 body 里没有 `name="model"` 也没有 `response_format`，有 `RIFF`） |
| OpenAI 兼容传 `file`+`model`+`response_format=json` | `CloudAsr.kt:73-75` | `theOpenAiShapeSendsFileModelAndFormat`、`theProviderDefaultModelIsUsedWhenNoneIsSet` |
| key 存 `asr`，DeepSeek 可复用聊天 key，界面说明 | `VoiceKeys.kt:14-23` | `VoiceKeysTest`（5 个：专用 key 优先、DeepSeek 复用、**其它服务商绝不复用**、聊天不是 DeepSeek 时不复用、都没有） |
| 超时 15 s | `CloudAsr.kt:36,51`（整调用预算，含两次尝试） | `aSlowServerIsATimeout` |
| 只有 429、5xx 重试 1 次 | `CloudAsr.kt:56-62,92-98` | `rateLimitRetriesOnceThenSucceeds`、`serverErrorsRetryOnce`、`aClientErrorIsNotRetried` |
| 错误映射 | `CloudAsr.kt:100-112`（401/403→BadKey、413→TooLong、其它→Unexpected(code)） | `badKeysMapToBadKey`、`tooLargeMapsToTooLong`、`aReplyWithoutTextIsUnexpected` |
| 120 s / 8 MiB | `CloudAsr.kt:45-48`、`Asr.kt:50-59` | `limitsAreCheckedBeforeAnyRequest`、`WavTest.limitsMatchTheService` |
| 日志/异常里没有 key | 只放 header；构造 header 失败 → `BadKey`（OkHttp 的异常文本里带值） | `aKeyWithANewlineIsBadKeyAndNeverEchoesIt`、`aServerEchoingTheKeyLeaksNothing`、`anUnreachableServerIsNetwork` |
| 取消 | `suspendCancellableCoroutine` + `invokeOnCancellation` | `cancellingTheCallStopsIt` |

云端真实联调按分工留给主控；这里只跑 MockWebServer，没有任何真实 key。

## 3. OfflineAsr

| 要求 | 实现 | 测试 |
|---|---|---|
| sherpa-onnx OfflineRecognizer + SenseVoice int8 | `OfflineAsr.kt:110-140`（`modelType="sense_voice"`、`language=""` 自动、`greedy_search`、`numThreads=2`）；原生调用在 `SherpaRecognizer` | 真机（§6） |
| 第一次用时在 IO 线程懒加载 | `OfflineAsr.kt:70-81` | `theRecognizerIsOpenedOnceAndReused` |
| 不用了释放 | `close()` 释放原生句柄，下次调用重新打开 | `closeReleasesAndTheNextCallReopens` |
| 模型缺失 → ModelMissing | `OfflineAsr.kt:57-59` | `aMissingModelIsModelMissing`、`aZeroLengthModelFileCountsAsMissing` |
| PCM16 → [-1,1] float | `OfflineAsr.kt:60` | `samplesAreScaledToUnitFloat` |
| 单例（模型重） | `OfflineAsr.singleton(dir)` | `theSingletonIsOnePerDirectory` |

## 4. ModelDownloader

| 要求 | 实现 | 测试 |
|---|---|---|
| 先 ModelScope 失败换 GitHub | 实际实现为**两个源**：① GitHub release 的 `tar.bz2`（官方，163 MB）② `hf-mirror.com` 上的同两份文件（国内可达；ModelScope 上没有这个 int8 仓库，实测 404）。任一源失败换下一个 | `aChecksumMismatchFailsOverToTheNextSource`、`allSourcesFailingIsAnErrorAndInstallsNothing` |
| 断点续传（Range） | `ModelDownloader.kt:210-215`：`.part` 保留已下载字节，续传发 `Range: bytes=<have>-`；服务器回 200 则整体重来 | `aPartialFileIsResumedWithARangeRequest`（断言 `Range: bytes=N-`）、`aServerIgnoringRangeRestartsTheFile` |
| 下完校验 sha256（常量） | `SenseVoiceModel.MODEL_SHA256`/`TOKENS_SHA256`/`ARCHIVE_SHA256` + `ModelDownloader.kt:239-256` | `plainFilesAreDownloadedAndVerified`、`anArchiveWithABadChecksumIsNeverExtracted` |
| 解压到 `filesDir/models/sensevoice/` | `extract` 去掉顶层目录、拒绝路径穿越 | `anArchiveIsVerifiedAndExtractedFlat` |
| `progress` + 取消 + 删除 | `StateFlow<DownloadState>`（含 phase/fraction/detail）、`cancel()`、`delete()` | `progressMovesThroughDownloadingAndDone`、`deleteRemovesTheModelAndTheProgressGoesIdle` |
| 空间不足提前报错 | `requiredBytes` vs `usableSpace`（解压后大小 + 16 MB 余量） | `insufficientSpaceFailsBeforeAnyRequest` |
| 下载要跟随重定向 | 下载专用 client 打开重定向（GitHub release 就是 302） | `aRedirectIsFollowedForDownloads` |

三份 sha256（实测，tar.bz2 与镜像文件一致）：

```
model.int8.onnx c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51  239,233,841 B
tokens.txt      f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc      315,894 B
tar.bz2         7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e  163,002,883 B
```

## 5. VoiceRouter 决策表

`VoiceRouter.kt:1-40` 的表格就是实现；`VoiceRouterTest`（12 个）逐行覆盖：
`OnDevice` 不碰云端（`cloud.calls == 0`）、OnDevice 无模型 → ModelMissing、Cloud 只用云端、Cloud 没配 → NotConfigured、Auto 优先云端、Auto 在 `Network/Timeout/5xx` 回退离线并标 Offline、Auto **不隐藏** `BadKey/TooLong/400/NotConfigured`（且离线未被调用）、Auto 回退但没模型时如实报云端错误、Auto 没配云端走离线、都没配 → NotConfigured、Auto 离线时跳过云端（0 次调用）、Auto 离线且没模型报 Network。

## 6. 模拟器实测（5556，先 lease）

租约：`loop/tools/emu.sh lease 5556 VC`（用完 release；5554 是 A 的，5560 没碰）。

测试音频（`say` + `afconvert`，16 kHz 单声道）：

```
say -v Tingting "打开微信，给妈妈发一条消息，说我今晚七点到家" -o zh.aiff && afconvert -f WAVE -d LEI16@16000 -c 1 zh.aiff zh.wav
say -v Samantha "Open Settings and turn on dark mode"           -o en.aiff && afconvert -f WAVE -d LEI16@16000 -c 1 en.aiff en.wav
```

路径：`/sdcard/Download/` 读不了（分区存储），改成推到 `/data/local/tmp/` 再 `run-as … cp` 到 app 私有目录 `files/testaudio/`。

结果（首次运行包含下载 + 解压 + 校验）：

| 音频 | 采样 | 引擎 | 耗时 | 文本 |
|---|---|---|---|---|
| zh.wav（5.5 s） | 88,676 | Offline | 下载后首跑 4220 ms，热跑 **3170 ms** | `打开微信给妈妈发一条消息，说我今晚7点到家。` |
| en.wav（2.2 s） | 35,373 | Offline | **4697 ms** | `Open settings and turn on dark mode.` |

- 中文结果含「微信」「妈妈」「七点」（模型把「七点」归一成「7点」，SenseVoice 的 inverse text normalization），英文含 settings 与 dark mode。
- 模型下载在设备上完成：`github` 源 → `Downloading 0…99%` → `Extracting` → `Verifying` → `model installed: 239233841 bytes`，之后 `files/models/sensevoice/` 里是 `model.int8.onnx`（239,233,841 B）+ `tokens.txt`（315,894 B）。这同时证明了下载、解压、校验、离线识别四段都对。
- 可复跑脚本：`/tmp/voice-selftest.sh`（push 音频 → `am start --es voiceWav …` → 抓 `VoiceSelfTest: engine=…`）。

**给主控的云端注入入口**（同一入口，改成云端即可，不需要任何真实 key 在我这边）：
`adb shell am start -n dev.pocketagent.appui.proto/dev.pocketagent.appui.MainActivity --es voiceWav <设备上的 wav 路径>`；
`VoiceTestHook.wavPath` 只替换录音源，识别链路（WAV → 上限 → VoiceInput → Router）不变；`VoiceSelfTest` 会把 `engine=Cloud(deepseek-asr)`、耗时、文本写进 logcat 和 `files/voice-selftest.txt`。
注意：当前 `VoiceSelfTest` 为满足「仅本机」验收会把模式强制设成 `OnDevice`；主控要测云端时，把那个赋值改掉或先通过设置页保存云端配置（我在报告里标出来，避免误以为是 bug）。

## 7. APK 体积

| 变体 | 加 sherpa 之前 | 之后 | 增量 |
|---|---|---|---|
| debug（arm64） | 30,175,603 B | 64,952,045 B | +34,776,442 B（**+34.78 MB** / +33.17 MiB，×2.15） |
| release（arm64，R8） | 3,890,653 B | 35,771,109 B | +31,880,456 B（**+31.88 MB** / +30.40 MiB，×9.19） |

- 增量几乎全是原生库：`libonnxruntime.so` 22.2 MB + `libsherpa-onnx-jni.so` 4.6 MB + `libsherpa-onnx-c-api.so` 4.3 MB + `libsherpa-onnx-cxx-api.so` 0.27 MB（arm64 合计 31.5 MB，release 里被压缩到 ~31.9 MB）。
- **ABI 过滤在 appui**：`appui/build.gradle.kts:19-24` 的 `ndk { abiFilters += "arm64-v8a" }`。库模块的 `abiFilters` 不影响 APK，所以放在 app。四个 ABI 都打会是 ~126 MB 原生库（实测未过滤时 debug APK 160 MB）。
- **模型不在 APK 里**：`unzip -l` 对 debug 与 release 两个 APK 里 `model.int8.onnx`/`tokens.txt` 的匹配数都是 **0**；模型只在首次使用时下载到 `filesDir`（§4、§6）。

## 8. 变异测试（3 个，全部变红后已还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | DeepSeek 也发 `model` 字段 | `CloudAsrTest` **1 failed**：`deepSeekSendsOnlyTheFilePart` |
| 2 | Auto 模式任何云端错误都回退离线 | `VoiceRouterTest` **1 failed**：`autoDoesNotHideAConfigurationError` |
| 3 | 服务器回 200 时仍按续传追加（忽略 Range 语义） | `ModelDownloaderTest` **1 failed**：`aServerIgnoringRangeRestartsTheFile` |

`grep -rn MUTATION voice/src/main` 确认为空，还原后 76 个测试全绿。

## 9. 没做到 / 已知限制（请主控判断）

1. **ModelScope 源没有实现**：spec 要求「先从 ModelScope 下，失败换 GitHub」，但 ModelScope 上没有这个 int8 仓库（多个 owner 路径实测 404，官方文档也只链 HuggingFace）。实际实现是「GitHub tar.bz2 → hf-mirror 两份文件」，同样是双源 + 校验。若要严格按 spec，需要主控给一个可用的 ModelScope 仓库路径。
2. **流式中间结果、VAD 没做**（spec 明确 v1 不做）：录音条只有「录完再识别」。
3. **`VoiceSelfTest` 强制「仅本机」**：为满足本轮离线验收（见 §6 末尾的说明），主控测云端时改一行或走设置页。
4. **录音条 UI 未做**：按分工由主控做；`Recorder` 的 `level`/`elapsedMs`/`recording`/`autoStopped` 四个 StateFlow 就是给它用的，`Recorders.create()` 已按 debug 注入口选择实现。
5. **设置页的语音页未做**：`VoiceSettings`（mode/provider/baseUrl/model）和 `SecretStore.asr` 已就绪，但没有 Compose 界面；「关于」页的 `SenseVoice (FunASR MODEL_LICENSE) · sherpa-onnx (Apache-2.0)` 出处文案在 `SherpaSenseVoice.ATTRIBUTION` 里，等 UI 落地时引用。
6. **云端真实联调**：按分工由主控做；我这边只用 MockWebServer（17 个用例覆盖两条协议与全部错误映射）。
7. **`-no-audio` 模拟器只能走 WAV 注入**：真机麦克风路径（`AudioRecordRecorder`）只有代码级保证（停止/取消/上限/电平有 JVM 测试，AudioRecord 本身无法在 JVM 或 `-no-audio` 模拟器上验证），需要一台真机再跑一次。
8. **下载耗时**：163 MB 的 tar.bz2 在模拟器上约 2 分钟（40 MB/s 级）；模型装好后热启动识别 3.2 s（中文 5.5 s 音频）。若主控嫌大，可换 GitHub 上的 `int8-2025-09-09`（165 MB，但 spec 定的是 2024-07-17 版）。
