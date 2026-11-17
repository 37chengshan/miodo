# AUDIT-F：模型设置的数据层 + 密钥安全存储（F1–F7）

主控：Claude。执行：worker W1（T4 OkHttp 客户端的作者）。分支 `audit/f-model`，工作区 **/tmp/pa-f**（只在这里改，用绝对路径）。
分工：**你做数据层、协议和测试**。模型设置页的 Compose UI 由主控来做，你只需要提供下面第 5 条的 API，不要改 `appui/.../ui/Settings.kt` 的界面部分（`ModelPrefs` 这个类可以删，或者改成调你的新 API）。

## 禁区（硬性）
- 不读、不打印任何真实密钥文件，也不读 local.properties，尤其是 /Users/cc/code/esp32/refs/ 下的文件。测试一律用 MockWebServer 和假 key（`sk-test-…`）。
- 日志、异常的 message、toString 里都不能出现 key。要有一条测试专门断言这一点。
- 不改 `ChatClient.kt` 的现有合同语义。OpenAI 路径的 60 个 oracle case 必须照旧全过。

## 要做的（按顺序，F6 最先，因为语音功能也要用它）
1. **F6 SecretStore**（放在 :agent，包名 `dev.pocketagent.secrets`）：AndroidKeyStore 生成 AES-256-GCM 密钥（不可导出，不要求用户认证），用它加密 API key，密文和 IV 存进 SharedPreferences。接口：`put(id, secret)`、`get(id): String?`、`has(id)`、`remove(id)`。
   - id 至少要有：`llm`，以及给语音预留的 `asr`。
   - 解密失败（比如 Keystore 被清过）时返回 null 并删掉坏数据，不能崩。
   - Robolectric 里没有 AndroidKeyStore，所以把加解密抽成接口，测试注入纯 JVM 的 AES 实现。
   - appui 加 `android:dataExtractionRules` 和 `fullBackupContent`，排除 secrets 和 llm 的 prefs，并且设 allowBackup=false（A 也会加，冲突时以 false 为准）。
2. **F7 统一配置**：只留一套 `ModelConfigStore`（:agent），存 provider、baseUrl、model 三项；key 走 SecretStore。删掉 `LlmConfig.fromPrefs` 和 "pocket_agent_llm" 这套 prefs。旧的 "llm" prefs 里如果已经有明文 key，**首次启动迁移进 SecretStore 后删掉明文**（要有测试）。
3. **F1 三种协议**：在 ChatClient 接口下加两个适配器，只要求非流式的纯文本回复（规划器只用到这个）：
   - **Anthropic Messages**：`POST {base}/v1/messages`，请求头 `x-api-key` 和 `anthropic-version: 2023-06-01`，必须带 `max_tokens`，system 放在顶层字段。
   - **Gemini**：`POST {base}/v1beta/models/{model}:generateContent`，请求头 `x-goog-api-key`。
   - 两个适配器都要映射到同一个 Turn 和 StopReason，错误映射到同一套 LlmError（4xx、5xx、超时、TLS、Malformed）。重试策略照 RetryPolicy 走。
   - 每个适配器至少 12 个 MockWebServer case：成功、401、429 带 Retry-After、500 重试后成功、超时、坏 JSON、空回复、不跟随重定向、取消。
4. **F2、F4 地址和预设**：`Providers` 表，包含 DeepSeek（OpenAI 兼容，`https://api.deepseek.com`，默认 deepseek-chat）、OpenAI、Anthropic、Gemini、OpenRouter、SiliconFlow、自定义（OpenAI 兼容）。
   - `normalize(provider, rawUrl)` 负责补全 `/v1`，去掉用户多粘的 `/chat/completions`，去掉多余的斜杠。
   - `preview(...)` 返回最终请求地址，给界面显示。
   - 单测覆盖 15 种以上用户常见输入（带不带 /v1、带不带尾斜杠、粘了完整 endpoint、http 和 https、带空格）。
5. **F3、F5 给界面用的 API**（纯 suspend 函数，不依赖 Compose）：
   - `listModels(provider, baseUrl, key): Result<List<String>>`：OpenAI 系和 Anthropic 用 GET /v1/models，Gemini 用 GET /v1beta/models。
   - `testConnection(provider, baseUrl, model, key): TestResult`：用**表单里的值**，不是已保存的值；发一次最小的真实对话（max_tokens 很小）。结果分成 Ok(延迟毫秒) / BadKey / NotFound（地址或模型不对）/ RateLimited / Network / Timeout / Tls / Unexpected(code)。
6. LlmPlanner 改成按 provider 选适配器，并从 ModelConfigStore + SecretStore 读配置（每次规划都现读，key 改了马上生效）。

## 验收（主控会重跑）
- `./gradlew :agent:testDebugUnitTest :m0c-core:test :appui:assembleDebug --offline` 全部 BUILD SUCCESSFUL（以退出码为准）。原有 OpenAI 的 oracle 照旧全过。新加的测试数量和名字写进报告。
- 变异测试，至少做 3 个并回报结果：把 normalize 改坏、让 SecretStore 存明文、让 Anthropic 把 401 映射成 Network，测试都必须变红。
- 报告写到 /tmp/pa-f/loop/specs/AUDIT-F-REPORT.md：每条改动给 file:line 和对应的测试名，再列出没做到的地方。在分支上 commit，不要 push。
