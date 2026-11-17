# VOICE：语音输入（离线模型 + 云端 API 双引擎）

主控：Claude（录音条 UI，照 AUDIT H 节的 Muse 式：输入框原地变成录音条，删除 · 计时 · 波形 · 停止 · 发送）。
执行：worker（数据层和引擎）。**依赖 AUDIT-F 的 SecretStore 合入之后才开工。**
tt 的决定（2026-11-17）：用户自己配置语音识别 API；在此之上加离线模型，两条路都要。

## 已经实测的事实（主控，2026-11-17 15:05）
- DeepSeek ASR：`POST https://api.deepseek.com/v1/tools/asr`，multipart 只有一个字段 `file`，**没有 model 字段**；Bearer key。
  - 用 16kHz 单声道 PCM16 WAV 测了中英文各一句，都一字不差，约 1 秒返回 `{request_id,text,duration_ms}`，不需要指定语言。
  - 限制：最长 120 秒、最大 8 MiB，只收 WAV 或 Ogg Opus（m4a 不行），立体声只识别左声道。
- 离线：sherpa-onnx v2.0.1，AAR 从 GitHub release 下载放进 libs/，用 abiFilters 只留 arm64-v8a（native 约 31 MB，没压缩前）。模型用 SenseVoice int8（zh/en/ja/ko/粤语，2024-07-17 版，tar.bz2 约 163 MB），**首次使用时下载**，绝不打进 APK。
  - SenseVoice 没有逐字的中间结果，所以 v1 两个引擎都是「录完再识别」，不做流式、不做 VAD。
  - 模型许可是 FunASR MODEL_LICENSE，要求注明出处，所以「关于」页要加一行出处。

## 模块和接口（新 Android library `:voice`，包名 `dev.pocketagent.voice`）
- `Recorder`：AudioRecord，16kHz 单声道 PCM16；暴露 `level: StateFlow<Float>` 给波形用；到 120 秒自动停；提供 stop() 和 cancel()。
- `Wav.encode(pcm: ShortArray, rate=16000): ByteArray`（44 字节的 WAV 头）。
- `interface AsrEngine { suspend fun transcribe(pcm: ShortArray): AsrResult }`。
  - `AsrResult` 包含 text、engine（Cloud(provider) 或 Offline）、ms。
  - 错误统一为 `AsrError`：NotConfigured / BadKey / Network / Timeout / TooLong / ModelMissing / Unexpected(code)。
- `CloudAsr`：
  - 预设 **DeepSeek**：`{base}/v1/tools/asr`，只传 file。
  - 预设 **OpenAI 兼容**：`{base}/v1/audio/transcriptions`，传 file 和 model，response_format=json，读 `text`。内置几组：OpenAI `gpt-4o-mini-transcribe`、Groq `whisper-large-v3-turbo`、SiliconFlow `FunAudioLLM/SenseVoiceSmall`，外加自定义。
  - key 存在 SecretStore 的 `asr` 下。如果语音服务商选的是 DeepSeek，而且没有单独设 asr key，同时聊天模型也是 DeepSeek，就复用 `llm` 的 key。界面上要说明「和聊天共用一个 DeepSeek key」。
  - 超时 15 秒。只有 429、5xx 重试 1 次。日志里绝不出现 key。
- `OfflineAsr`：sherpa-onnx 的 OfflineRecognizer 加 SenseVoice 配置；第一次用时在 IO 线程懒加载；不用了要释放。
- `ModelDownloader`：
  - 先从 ModelScope 下，失败了换 GitHub release；支持断点续传（Range）；下完校验 sha256（写成常量）；解压到 filesDir/models/sensevoice/。
  - 暴露 `progress: StateFlow`，支持取消；空间不足时提前报错；还要能删除模型。
- `VoiceRouter(mode)`，三种模式：
  - **自动（默认）**：配了云端并且有网 → 走云端；云端失败（Network、Timeout、5xx）并且离线模型在 → 退到离线，结果里标明是「离线识别」。没配云端 → 离线模型在就走离线，不在就报 NotConfigured（界面会引导用户去设置）。
  - **仅本机**：只走离线，音频不出手机。
  - **仅云端**：只走云端。
  - 决策表要单测覆盖全部组合。
- **只在 debug 里有的注入口**：MainActivity 收到 `--es voiceWav <设备上的路径>` 时，Recorder 换成读 WAV 文件的实现，走同一条识别链路。原因：模拟器是 `-no-audio` 启动的，没法录音。

## 测试和验收
- JVM 单测：WAV 头；120 秒和 8 MiB 上限；DeepSeek 的 multipart 里没有 model 字段（MockWebServer 断言）；OpenAI 兼容的 multipart 里有 model 字段；错误映射；Router 决策表；key 不出现在任何异常 message 里。
- 模拟器 5554（先 lease）：
  - 用 `say -v Tingting "打开微信，给妈妈发一条消息，说我今晚七点到家" -o zh.aiff && afconvert -f WAVE -d LEI16@16000 -c 1 zh.aiff zh.wav` 生成测试音频，英文同理（`say -v Samantha "Open Settings and turn on dark mode"`），push 到 /sdcard/Download/。
  - 在「仅本机」模式下用注入口识别，结果里要包含「微信」「妈妈」「七点」（英文要有 settings 和 dark mode），并记录耗时。
  - 云端的真实调用**只由主控来跑**（主控持有 key），worker 只跑 MockWebServer。
- 记录 APK 体积：加 sherpa 之前和之后的 release APK 大小。
- 报告：每条改动给 file:line 和对应的测试名，再列出没做到的地方。在分支上 commit，不要 push。
