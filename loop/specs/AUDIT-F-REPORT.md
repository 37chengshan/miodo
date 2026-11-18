# AUDIT-F 报告：模型设置数据层 + 密钥安全存储（F1–F7）

执行：worker W1（T4 OkHttp 客户端的作者）。分支 `audit/f-model`（**未 push**），工作区 `/tmp/pa-f`。
分工遵守情况：**没有改 `appui/.../ui/Settings.kt` 的界面部分**（只改文件顶部的两个非 UI 适配类：`PrefsPlanner`、`ModelPrefs`，以及下面第 0 条的一行迁移调用）。

## 0. 验收结果（主控可原样重跑）

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :agent:testDebugUnitTest :m0c-core:test :appui:assembleDebug --offline` | **BUILD SUCCESSFUL**，退出码 0（15s，热缓存） |
| `./gradlew -p m0/llm/jvm/okhttp test --offline`（原有 OpenAI oracle） | **60 tests, 0 failed, 0 skipped**（`m0/llm/jvm/okhttp/build/test-results/test/TEST-…xml` = `tests="60" failures="0" errors="0"`） |
| `:agent` 单测总数 | **119 全绿**：原有 9（AgentLogicTest 7 + FakeAgentSessionTest 2）+ **新增 110**（F-fix1 后为 **129**，见 §10.3） |
| 变异测试 | 4 个，**4/4 被测试抓住**（§8） |

OpenAI 路径零改动：`agent/.../llm/okhttp/OkHttpChatClient.kt`、`StrictJson.kt`、`llm/ChatClient.kt` 全部 **未修改**（`git status` 无这两文件的 M 记录），所以 60 个 oracle case 的语义没有变。

新增依赖只有一个：`agent/build.gradle.kts:24` `testImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")`（已在 Gradle 缓存里，`--offline` 可解析）。

---

## 1. F6 SecretStore（`:agent`，包 `dev.pocketagent.secrets`）

| 内容 | 位置 |
|---|---|
| 接口 `SecretCrypto`（`encrypt/decrypt` + `CipherBlob(iv, ciphertext)`） | `agent/src/main/java/dev/pocketagent/secrets/SecretCrypto.kt:1-24` |
| AndroidKeyStore AES-256-GCM 实现（不可导出、不要求用户认证、每次随机 IV、key 失效/被清时重建） | `…/secrets/AndroidKeystoreCrypto.kt:21-75`（生成规格 `:54-66`，取 key + 失效自愈 `:43-51`） |
| `SecretStore.put/get/has/remove` | `…/secrets/SecretStore.kt:24/39/56/58` |
| 密文格式 `v1.<base64 iv>.<base64 ct>` | `…/secrets/SecretStore.kt:64-77`（常量 `:88-91`） |
| id：`llm`、`asr` | `…/secrets/SecretStore.kt:81,84` |
| 解密失败（keystore 被清、密文坏、格式旧）→ 返回 null **并删除坏数据**，永不抛异常 | `…/secrets/SecretStore.kt:41-52`、`:67-77` |
| JVM 可注入的纯 AES 实现（测试用） | `agent/src/test/java/dev/pocketagent/secrets/TestSecrets.kt:36-57`（`RotatedCrypto` 模拟 keystore 被清 `:60-65`，`FailingCrypto` 模拟加密不可用 `:68-72`） |
| `SharedPreferences` 适配（接口化，JVM 单测不碰 Robolectric） | `…/secrets/KeyValueStore.kt:10-34` |
| backup 排除 + `allowBackup=false` | `appui/src/main/AndroidManifest.xml:11-13`；`appui/src/main/res/xml/backup_rules.xml`、`…/xml/data_extraction_rules.xml`（三个 prefs 文件：`pocket_agent_secrets`、`pocket_agent_model`、`llm`，cloud-backup 和 device-transfer 都排除）。合并后的 manifest 已核对：`allowBackup="false"`、两个规则都生效。 |

对应测试（`agent/src/test/java/dev/pocketagent/secrets/SecretStoreTest.kt`，14 个，全绿）：
`roundTripsASecret`、`idsAreIndependent`、`unknownIdIsAbsent`、`removeDeletesTheEntry`、`blankSecretRemovesInsteadOfStoring`、`diskNeverHoldsThePlaintext`、`sameSecretEncryptsDifferentlyEveryTime`、`clearedKeystoreReturnsNullAndDropsTheEntry`、`decryptFailureIsNotAnException`、`corruptCiphertextIsDropped`、`unknownFormatIsDropped`、`encryptionFailureSurfacesWithoutTheSecret`、`toStringAndMessagesNeverCarryTheSecret`、`hasReflectsDecryptability`。

「日志/异常/toString 不带 key」是专测：`encryptionFailureSurfacesWithoutTheSecret`（异常 message 和整条 cause 链都不含 key 和 `sk-test` 前缀）、`toStringAndMessagesNeverCarryTheSecret`（`toString()`、非法 id 的 `IllegalArgumentException` 都不含 key）。另外全模块 `grep Log./println` 在新增包里 **零命中**。

## 2. F7 统一配置 + 明文迁移

| 内容 | 位置 |
|---|---|
| 唯一的配置 store：`provider`、`base_url`、`model` | `agent/src/main/java/dev/pocketagent/model/ModelConfigStore.kt:29-63`（prefs 名 `pocket_agent_model`，`:58`） |
| `ModelSettings`（+ `spec`） | `…/model/ModelConfigStore.kt:6-19` |
| 删除 `LlmConfig.fromPrefs` 和 `pocket_agent_llm` prefs | 全仓 grep `LlmConfig` / `pocket_agent_llm` **零命中**；`LlmPlanner` 改为直接读两个 store（`agent/.../agent/LlmPlanner.kt:22-48`） |
| 明文 key 首启迁移 + 删除明文 | `…/model/LegacyModelMigration.kt:29-57`；启动入口 `appui/src/main/java/dev/pocketagent/appui/MainActivity.kt:71` |
| Android 装配（Context → store） | `…/model/LegacyModelMigration.kt:67-82`（`ModelStorage.secrets/config/settings/apiKey`） |

迁移规则（都有测试）：key 加密进 SecretStore 后**清空整个旧 `llm` prefs**；加密失败时**保留明文**（绝不丢用户唯一可用的 key，下次启动重试）；新设置页已保存的配置和已存的新 key **不会被旧值覆盖**；多次执行幂等。
测试（`LegacyModelMigrationTest`，7 个）：`movesThePlaintextKeyAndClearsTheOldFile`、`migratesConfigEvenWithoutAKey`、`isIdempotent`、`keepsThePlaintextWhenEncryptionFails`、`neverOverwritesANewerConfig`、`aNewerStoredKeyWinsOverTheLegacyOne`、`emptyLegacyStoreDoesNothing`。
`ModelConfigStoreTest`（6 个）：`emptyStoreYieldsTheDefaultProvider`、`saveNormalizesWhatTheUserTyped`、`blankFieldsFallBackToTheProviderDefaults`、`unknownProviderIdBecomesTheDefault`、`readRepairsHandEditedValues`、`forgetClearsEverything`。

## 3. F1 三种协议

| 内容 | 位置 |
|---|---|
| 共享传输层（一个后台线程、cancel/await 线性化、整调用 deadline、RetryPolicy、不跟随重定向、无传输层重试、8 MiB body 上限、严格 UTF-8、TLS 识别、错误映射） | `agent/src/main/java/dev/pocketagent/llm/http/WireClient.kt:45-190`（重试 `:170-183`，deadline `:193-201`，Retry-After `:212-220`，错误映射 `:203-210`） |
| 协议接口（`endpointPath/applyHeaders/encode/parse`） | `…/llm/http/WireProtocol.kt:8-21` |
| 严格字段读取（类型不对 → `Malformed`，不做 optString 强转） | `…/llm/http/JsonFields.kt:10-68` |
| **Anthropic**：`POST {base}/v1/messages`、`x-api-key`、`anthropic-version: 2023-06-01`、顶层 `system`、必带 `max_tokens`、文本/thinking/tool_use 解析、stop_reason 映射、usage（含 `cache_read_input_tokens`） | `…/llm/anthropic/AnthropicChatClient.kt:40-57`（客户端）、`:66-68`（头）、`:69-79`（请求体，`max_tokens` 在 `:73`）、`:81-160`（响应）、`:216-231`（stop 映射） |
| **Gemini**：`POST {base}/v1beta/models/{model}:generateContent`、`x-goog-api-key`、`contents`/`systemInstruction`/`generationConfig.maxOutputTokens`、`thought:true` → reasoning、`functionCall` → toolCall、finishReason 映射、usageMetadata | `…/llm/gemini/GeminiChatClient.kt:40-57`、`:66-68`、`:69-78`、`:80-140`、`:236-241` |
| provider → 适配器路由（唯一入口） | `…/llm/ProviderClients.kt:20-46` |
| 错误映射共用：4xx/5xx → `LlmError.Http(code, body, attempts)`；超时 → `Timeout`；TLS → `Tls`；坏 JSON/坏类型/200 里的 `error` 对象 → `Malformed`；空回复 → `Empty`；断连 → `Truncated`；取消 → `Cancelled` | `WireClient.kt:170-190, 203-210` + 两个协议里的 `Empty/Malformed` 判定 |

测试：**Anthropic 16 个**（`AnthropicChatClientTest`）：`sendsTheMessagesShape`、`parsesTextStopReasonAndUsage`、`mapsMaxTokensAndToolUse`、`thinkingBlocksBecomeReasoning`、`unauthorizedIsAnHttpErrorAndIsNotRetried`、`rateLimitHonoursRetryAfterZeroThenSucceeds`、`serverErrorsRetryThenSucceed`、`givesUpAfterThreeAttempts`、`slowBodyBecomesTimeout`、`badJsonIsMalformed`、`errorObjectInsideA200IsMalformed`、`emptyReplyIsEmpty`、`wrongFieldTypeIsMalformed`、`redirectsAreNotFollowed`、`cancelThrowsCancelledAndDropsTheSocket`、`encodesImagesAndToolSpecs`。
**Gemini 17 个**（`GeminiChatClientTest`）：`sendsTheGenerateContentShape`、`stripsTheModelsPrefixFromThePath`、`parsesTextStopReasonAndUsage`、`mapsMaxTokensAndSafety`、`thoughtPartsBecomeReasoning`、`functionCallsBecomeToolCalls`、`unauthorizedIsAnHttpErrorAndIsNotRetried`、`rateLimitHonoursRetryAfterZeroThenSucceeds`、`serverErrorsRetryThenSucceed`、`givesUpAfterThreeAttempts`、`slowBodyBecomesTimeout`、`badJsonIsMalformed`、`errorObjectInsideA200IsMalformed`、`blockedOrEmptyCandidatesAreEmpty`、`redirectsAreNotFollowed`、`cancelThrowsCancelledAndDropsTheSocket`、`encodesImagesAndFunctionDeclarations`。
每个适配器都覆盖了要求的 9 类：成功、401、429+Retry-After、500 重试后成功、超时、坏 JSON、空回复、不跟随重定向、取消（含 `attempts`/`requestCount` 断言）。
传输层另有 15 个（`WireClientTest`）：`streamRequestsAreRejectedBeforeTheWire`、`resolvesTheProtocolPathAgainstTheBaseUrl`、`aBaseUrlWithoutATrailingSlashStillResolves`、`successfulTurnsCarryTheAttemptCount`、`aDroppedConnectionIsTruncated`、`invalidUtf8IsMalformed`、`anErrorBodyIsKeptForDiagnostics`、`retryAfterSecondsIsHonouredAndCappedAtTwoSeconds`、`aBackoffThatCannotFitTheDeadlineTimesOutInsteadOfSleeping`、`oversizedBodiesAreMalformed`、`tlsFailuresAreRecognisedThroughWrapping`、`theWireClientNeverFollowsRedirects`、`cancelIsIdempotentAndAlwaysCancelled`、`protocolBodiesAreSentVerbatim`、`aClientIsStillUsableAfterACancelledCall`。

## 4. F2/F4 Providers 表 + 地址归一化

| 内容 | 位置 |
|---|---|
| 表：DeepSeek / OpenAI / Anthropic / Gemini / OpenRouter / SiliconFlow / 自定义（OpenAI 兼容） | `agent/src/main/java/dev/pocketagent/model/Providers.kt:39-104` |
| `normalize(provider, rawUrl)` / `normalize(spec, rawUrl)` | `…/model/Providers.kt:127, 149-167` |
| `preview(provider, rawUrl, model)` → 最终请求地址 | `…/model/Providers.kt:169-177` |
| `detect`（迁移用）/ `providerFor`（旧三字段表单用：已知 host 切 provider） | `…/model/Providers.kt:116-125` |
| `isUsable`（testConnection 对垃圾地址直接 NotFound，不发请求） | `…/model/Providers.kt:133-140` |
| `normalizeModel`（Gemini 去掉 `models/` 前缀） | `…/model/Providers.kt:181-186` |

已覆盖的归一化输入（`ProvidersTest`，15 个测试、**30+ 种输入**，远超要求的 15 种）：空/空格/null、无 scheme、有 scheme、`http` 与 `https`、尾斜杠与多重斜杠、已带 `/v1`、粘了 `/chat/completions`、粘了 `/v1/chat/completions`、粘了 `/v1/models`、粘了 Anthropic `/v1/messages`、粘了 Gemini `:generateContent`/`streamGenerateContent`、`?query#frag`、URL 里带 `user:pass@`、`ftp://`、大写 scheme/host、`192.168.x`/`10.x`/`localhost`/`127.0.0.1`（自动 http）、代理子路径 `/openai/v1`、`/v2`、`/v1beta`。另有 `previewShowsTheExactRequestUrl`、`detectsTheProviderFromACopiedUrl`、`providerFor` 用例、`everyTableEntryIsUsable`（表里每一项都能生成合法 baseURL/preview）。

## 5. F3/F5 给界面的 API（纯 suspend，无 Compose 依赖）

| API | 位置 |
|---|---|
| `TestResult`：`Ok(latencyMs)` / `BadKey` / `NotFound` / `RateLimited` / `Network` / `Timeout` / `Tls` / `Unexpected(code)` | `agent/src/main/java/dev/pocketagent/llm/probe/ModelProbe.kt:31-49` |
| `listModels(provider, baseUrl, key): Result<List<String>>`：OpenAI 系 `GET /v1/models`、Anthropic `GET /v1/models`、Gemini `GET /v1beta/models`（过滤掉没有 `generateContent` 的模型、去掉 `models/` 前缀） | `…/probe/ModelProbe.kt:64-84, 136-170` |
| `testConnection(provider, baseUrl, model, key): TestResult`：**用传入的表单值**，发一次最小真实对话（`max_tokens`/`maxOutputTokens` = 16，system + “ping”），2 秒级 UI 可用 | `…/probe/ModelProbe.kt:87-131`（body 构造 `:92-99`，分类 `:113-124`） |
| 结果映射：2xx→Ok；401/403→BadKey；400 且 body 含 `API_KEY_INVALID`/`API key not valid`/… →BadKey；其余 400、404→NotFound；429→RateLimited；其他→Unexpected(code) | `…/probe/ModelProbe.kt:113-134` |
| 取消响应（`enqueue` + `invokeOnCancellation`）/ 2 MiB 响应上限 / 25s call timeout | `…/probe/ModelProbe.kt:172-219` |
| 界面适配层（appui 内，非 UI 代码） | `appui/src/main/java/dev/pocketagent/appui/ui/Settings.kt:53-103`：`provider/baseUrl/model/hasKey`、`save(provider,baseUrl,model,key)`、`forgetKey()`、`preview()`、`models()`、`test()`（保持旧 `Int` 返回：200/401/404/429/0/-1，现有 UI 不用改） |

测试（`ModelProbeTest`，14 个）：`aTwoHundredIsOkAndSendsASmallRealRequest`（含请求体 `max_tokens=16`、`stream=false`、Bearer 头）、`anthropicProbesUseTheMessagesEndpoint`、`geminiProbesUseGenerateContent`、`aBlankKeySendsNoAuthHeader`、`badKeysAreBadKey`（401/403/Gemini 400 `API_KEY_INVALID`）、`addressOrModelProblemsAreNotFound`、`rateLimitAndServerErrorsKeepTheirCode`、`aSlowServerIsATimeout`、`aClosedPortIsNetwork`、`listsOpenAiModelIds`、`listsAnthropicModelIds`、`listsGeminiModelsAndSkipsThoseWithoutGenerateContent`、`modelListErrorsSurfaceAsFailures`、`aBadBaseUrlIsNotFoundWithoutARequest`。

## 6. LlmPlanner 按 provider 选适配器，每次规划现读

`agent/src/main/java/dev/pocketagent/agent/LlmPlanner.kt:22-48`：每次 `plan()` 都 `config.read()` + `secrets.get(LLM)`，再经 `ProviderClients.create`（`ProviderClients.kt:29-39`）按 flavor 选 OpenAI / Anthropic / Gemini；key 缺失 → `PlannerUnavailable`；`PlannerJson.parse` 现在把坏 JSON 也折成 `PlannerUnavailable`（`LlmPlanner.kt:64-71`），不会再往 UI 漏 `JSONException`。
测试（`LlmPlannerTest`，6 个）：`readsTheKeyAndSettingsOnEveryPlan`（换 key/换 provider 后立刻生效）、`withoutAKeyItIsUnavailable`、`sendsThePlannerPromptAndAOneTurnRequest`、`parsesThePlan`、`unfinishedOrBrokenRepliesAreUnavailable`、`aRotatedKeyIsNotRetriedFromAnOldCopy`。

---

## 7. 给主控的界面 API（F3/F5 的调用面）

```kotlin
// 读数
val s = ModelStorage.settings(ctx)          // ModelSettings(provider, baseUrl, model)（已归一化）
val key = ModelStorage.apiKey(ctx)          // String?（解密失败返回 null）
ModelStorage.secrets(ctx).has(SecretStore.LLM)
// 保存（provider 为 Providers.all 里的 id；baseUrl/model 留空则用该 provider 默认值）
ModelStorage.config(ctx).save(provider, rawBaseUrl, model)
ModelStorage.secrets(ctx).put(SecretStore.LLM, key)   // 失败抛 SecretStoreException（message 不含 key）
// 显示 / 测试
Providers.all                              // ProviderSpec(id,label,flavor,defaultBaseUrl,defaultModel,custom,note)
Providers.preview(provider, rawUrl, model) // 最终请求地址，可直接显示
val probe = ModelProbe()
probe.listModels(provider, rawUrl, key)                 // Result<List<String>>
probe.testConnection(provider, rawUrl, model, key)      // TestResult
```
`appui` 里的 `ModelPrefs` 也已提供同名能力（`provider/baseUrl/model/hasKey/save(...)/forgetKey/preview()/models()/test()`），所以即使界面暂时不改也能工作；`save(baseUrl, model, key)` 这个旧签名会自动按 host 识别 provider（`Providers.providerFor`），避免用户填了 Anthropic 地址却仍走 OpenAI 适配器。

## 8. 变异测试（4 个，全部变红后已全部还原）

| # | 变异 | 命令 | 结果 |
|---|---|---|---|
| 1 | `Providers.normalize`：OpenAI 系无条件追加 `/v1`（去掉「已有版本号就不加」） | `:agent:testDebugUnitTest --tests '*ProvidersTest*'` | **5 failed** / 14：`toleratesSpacesCaseAndQueryTails`、`keepsExactlyOneVersionSegment`、`stripsAPastedEndpoint`、`dropsCredentialsAndNonHttpSchemes`、`keepsAProxyPath` |
| 2 | `SecretStore.put` 直接存明文（`store.put(key(id), secret)`） | `--tests '*SecretStoreTest*'` | **5 failed** / 14：`roundTripsASecret`、`diskNeverHoldsThePlaintext`、`sameSecretEncryptsDifferentlyEveryTime`、`idsAreIndependent`、`hasReflectsDecryptability` |
| 3 | 401 被映射成网络类错误（`WireClient` 里 `code == 401` → `LlmError.Truncated("network")`） | `--tests '*AnthropicChatClientTest*' --tests '*GeminiChatClientTest*'` | **2 failed** / 33：两个适配器的 `unauthorizedIsAnHttpErrorAndIsNotRetried` |
| 4 | Anthropic 请求体删掉 `max_tokens` | `--tests '*AnthropicChatClientTest*'` | **1 failed** / 16：`sendsTheMessagesShape` |

（`grep -rn MUTATION agent/src/main` 已确认为空；还原后整套 118 个测试和验收命令重新全绿。）

## 9. 没做到 / 已知限制（请主控判断）

1. **OpenAI 传输层没有复用新传输层**：`WireClient`（新，Anthropic/Gemini 共用）与 `OkHttpChatClient` 的「一个 worker 线程 + cancel/await + deadline + 重试壳」约 200 行是重复的。我没有重构 `OkHttpChatClient`，因为它的 60 个 oracle case 是现有唯一强证据，重排内部结构只为删重复会让这份证据失效或需要重跑/重建基线；代价是两处壳要同步维护。若主控愿意接受一次「oracle 重跑」的结构重构，这 200 行就可以合并成一个内部类。
2. **TLS 只有分类单测，没有端到端握手测试**：离线缓存里没有 `okhttp-tls`，而把 HTTPS 指向明文 MockWebServer 实测是 **Timeout**（服务端不回 TLS 记录 §实测），不能稳定产出 `SSLHandshakeException`。所以 `isTlsFailure`/`tlsDetail` 用合成异常链做纯函数测试（`tlsFailuresAreRecognisedThroughWrapping`），两个适配器和 probe 走的都是这同一个函数。
3. **AndroidKeyStore 实现没有 JVM 测试**：Robolectric/JVM 没有该 provider。`AndroidKeystoreCrypto` 只做编译验证，需要一次真机/模拟器验证（生成 key → 存 key → 杀进程 → 读回 → 清 keystore 后读回 null）。store 逻辑本身用纯 JVM AES 全测了。
4. **非流式 only**：两个适配器收到 `stream=true` 会在发请求前抛 `LlmError.Malformed("…non-stream…")`（`WireClientTest.streamRequestsAreRejectedBeforeTheWire`）；规划器只用非流式，Speech 以后要用流式需要再补。
5. **Gemini 的 tool 结果**：Gemini 的 `functionResponse` 需要函数名而不是 id，所以只有同一请求里出现过对应 `toolCall` 时才能编码，否则抛 `Malformed`；`functionCall` 本身没有 id，`Turn.toolCalls` 用的是合成 id（`gemini-call-<index>`）。规划器不用工具，不影响当前功能。
6. **OpenAI 系 probe 会带 `max_tokens: 16`**（按需求「max_tokens 很小」）。对于只接受 `max_completion_tokens` 的推理模型（o 系/gpt-5 一类），服务端会 400，当前映射为 `NotFound`（会显示成「地址或模型不对」）。预设模型（`gpt-4o-mini`/`deepseek-chat` 等）不受影响。要彻底消除这个假阴性，需要 probe 在 400 且 body 提到 `max_tokens` 时改用 `max_completion_tokens` 重发一次——我没做，怕超出本次范围；一行改动 + 一条测试即可补。
7. **`ModelPrefs.hasKey` 会真解密**（AndroidKeyStore binder 调用，约毫秒级），好处是 keystore 被清后 UI 立刻显示「未配置」并顺手删掉坏数据；调用点是 `Readiness`（已在 `Dispatchers.Default` 上每秒轮询）。如果主控觉得主线程调用有风险，可以加 1 秒缓存。
8. **没有跑**：真机/instrumented 测试、`appui:assembleRelease`（R8）、`m0/llm/apk-size` 的 replay。验收命令要求的 debug 构建已过。
9. `appui` 里 `ModelPrefs.test()` 仍返回旧的 `Int`（200/401/404/429/0/-1），因为**不改界面**；新界面可以直接用 `TestResult` 做更细的文案（Network/Timeout/Tls 现在是同一个 0）。

---

## 10. F-fix1（主控裁决后：probe 要修 + keystore 自愈）

### 10.1 AndroidKeystoreCrypto：key 失效时的自愈

问题确认：`KeyPermanentlyInvalidatedException` / `InvalidKeyException` 是在 **`Cipher.init`** 抛出的，不是 `getEntry`，所以原来的 `key()` 里那段 catch 永远不会触发，`put` 会一直失败。

| 改动 | 位置 |
|---|---|
| `encrypt` 的 init 捕获 `InvalidKeyException`（含子类 `KeyPermanentlyInvalidatedException`）→ `invalidateKey()`（真实现 = `deleteEntry(ALIAS)`）→ 重新 init **一次** | `agent/src/main/java/dev/pocketagent/secrets/AndroidKeystoreCrypto.kt:36-47` |
| 判定函数（只认这两种，其它 `GeneralSecurityException` 原样抛，不重试） | `…/secrets/AndroidKeystoreCrypto.kt:66-67` |
| `decrypt` 行为不变：同样抛出，交给 `SecretStore` 删掉读不了的密文 | `…/secrets/AndroidKeystoreCrypto.kt:48-54` |
| 可注入 seam：`KeystoreSession`（`cipher(mode, iv)` + `invalidateKey()`） | `…/secrets/AndroidKeystoreCrypto.kt:70-79` |
| 真实现：每次一个新 `KeyStore` 句柄；没有 key 就生成；`invalidateKey` 删除别名，下一次 `cipher` 自动生成新 key | `…/secrets/AndroidKeystoreCrypto.kt:82-135`（`invalidateKey :97`，`key() :102`） |
| 公开构造保持不变（`AndroidKeystoreCrypto()`），测试用 `internal` 构造注入 fake session | `…/secrets/AndroidKeystoreCrypto.kt:28-32` |

测试（`agent/src/test/java/dev/pocketagent/secrets/AndroidKeystoreCryptoTest.kt`，6 个全绿）：
`anInvalidatedKeyIsDeletedAndTheWriteSucceeds`（旧 key 失效 → put 成功、alias 删除 1 次、key 变了、能读回）、`theRetryHappensOnlyOnce`（一直失效 → 只重建 1 次，最终 `SecretStoreException`，磁盘无写入）、`otherKeystoreFailuresAreNotRetried`（`GeneralSecurityException` 不触发重建）、`decryptionKeepsThrowingSoTheStoreDropsTheCiphertext`（解密照样抛 → `get` 返回 null 且密文被删、不重建 key）、`aWrongIvLengthIsRejectedBeforeTheKeystore`（IV 长度校验在碰 keystore 之前）、`aSecondWriteAfterHealingUsesOneKey`（自愈后连续两次写用一个新 key）。

**变异**：删掉自愈（`encrypt` 直接 `session.cipher(...)`，不 catch）→ `--tests '*AndroidKeystoreCryptoTest*'` **3 failed**：`theRetryHappensOnlyOnce`、`aSecondWriteAfterHealingUsesOneKey`、`anInvalidatedKeyIsDeletedAndTheWriteSucceeds`。

### 10.2 ModelProbe：`max_tokens` 被推理模型拒绝时改用 `max_completion_tokens` 重试一次

| 改动 | 位置 |
|---|---|
| `testConnection`：仅 OpenAI 系、仅 400、且 body 提到 `max_tokens` 或 `max_completion_tokens` → 用 `max_completion_tokens` 原样再发一次（同一个 URL/模型/最小对话），然后才分类 | `agent/src/main/java/dev/pocketagent/llm/probe/ModelProbe.kt:109-121` |
| 判定 + 请求构造抽成两个小函数 | `…/probe/ModelProbe.kt:133-144` |
| `ProviderClients.requestSpec` 增加 `tokenLimitParam`（默认 `max_tokens`；Anthropic/Gemini 忽略） | `agent/src/main/java/dev/pocketagent/llm/ProviderClients.kt:43-58`、`:66-79` |

语义：重试**只发生一次**；第二次仍 400 → 走原分类（通常 `NotFound`）；非 OpenAI flavor 不会因为 body 里出现这些词而重发；`BadKey`（400 且是 key 文案）优先于重试判定（先看 key 文案的是 `classify`，重试前只判断 token 文案，两者不冲突：key 的 400 body 不含 `max_tokens`）。

测试（`agent/src/test/java/dev/pocketagent/llm/probe/ModelProbeTest.kt`，新增 4 个，该类共 18 个）：
`aReasoningModelRejectionRetriesWithMaxCompletionTokens`（第一次 body 有 `max_tokens:16` 无 `max_completion_tokens`，第二次反之，结果 `Ok`，2 个请求）、`theTokenRetryHappensOnlyOnce`（两次 400 → `NotFound`，共 2 个请求）、`aFourHundredAboutSomethingElseIsNotRetried`（"unknown model" → 只 1 个请求）、`onlyOpenAiFlavorRetriesTheTokenParameter`（Anthropic 400 提到 max_tokens → 不重发）。

**变异**：让 `needsCompletionTokenRetry` 恒 false → `--tests '*ModelProbeTest*'` **2 failed**：`aReasoningModelRejectionRetriesWithMaxCompletionTokens`、`theTokenRetryHappensOnlyOnce`。

### 10.3 复跑结果

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :agent:testDebugUnitTest :m0c-core:test :appui:assembleDebug --offline` | **BUILD SUCCESSFUL**（退出码 0） |
| `:agent` 测试 | **129 全绿**（原 119 + 6 keystore + 4 probe），`AgentLogicTest 7 / FakeAgentSessionTest 2 / LlmPlannerTest 6 / AnthropicChatClientTest 16 / GeminiChatClientTest 17 / WireClientTest 15 / ModelProbeTest 18 / LegacyModelMigrationTest 7 / ModelConfigStoreTest 6 / ProvidersTest 15 / AndroidKeystoreCryptoTest 6 / SecretStoreTest 14` |
| `./gradlew -p m0/llm/jvm/okhttp test --offline` | 仍 **60/0**（OpenAI 路径零改动，任务 up-to-date） |

裁决落实：①OpenAI 传输层重复保留为技术债（§9.1 不变，本次未动）；②TLS 分类单测保留（§9.2 不变）；③probe 已修（§10.2）。仍保留的限制：§9.3（keystore 实现本身仍需真机验证——本次只把「失效后重建」的逻辑变成本可测的 seam，`AndroidKeystoreSession` 里的真 `KeyStore/KeyGenerator` 调用仍只做编译验证）、§9.4、§9.5、§9.7、§9.8。

---

## 11. F-fix2（OCR 密钥/迁移/设置页 11 条）

验收（复跑）：`:agent:testDebugUnitTest :appui:testDebugUnitTest :m0c-core:test :appui:assembleDebug` → **BUILD SUCCESSFUL**；`:agent` **156** 全绿（原 129 + 27），`:appui` **4** 全绿（新增 `BackupRulesTest`）；oracle 未改（OpenAI 路径零改动）。

### 11.1 地址解析（第 1–3 条，最高优先）

| 改动 | 位置 |
|---|---|
| 用 OkHttp 的 `HttpUrl` 解析，只去掉 **authority 里的** userinfo；路径里的 `@` 不再影响 host | `agent/src/main/java/dev/pocketagent/model/Providers.kt:204-221`（`split`），`:223-227`（`origin` 用 `HttpUrl` 重建，IPv6/默认端口交给 OkHttp） |
| 非 http(s) scheme、缺 host、端口非法 → `ProviderUrlException`（消息只描述问题，不含 URL 里的凭据）；**只有空输入**才回落到 provider 默认地址 | `:204-221`，异常类型 `Providers.kt:13-18` |
| `isUsable` 同样走 `HttpUrl`，非法地址 probe 直接 `NotFound`，不再悄悄测默认服务商 | `:143-152` |
| 私网判定只认完整 IPv4 字面量（四段 0–255）与 `localhost`/`::1`；DNS 名一律 https | `:242-275`（`schemePrefix`/`isPrivateHost`/`ipv4`） |
| 已保存配置非法时 `read()` 回落到「归一化后的默认地址」，不抛给规划器；`save()` 先归一化再写，非法地址**一个字节都不写** | `agent/src/main/java/dev/pocketagent/model/ModelConfigStore.kt:31-49`、`:51-66` |

测试（`ProvidersTest` 19 个，新增 5）：`anAtSignInThePathCannotChangeTheHost`（`https://proxy.example/team@other.example/` 的 host 必须仍是 proxy.example，且 preview 同主机）、`aNonHttpSchemeIsRejectedInsteadOfFallingBackToTheDefault`（ftp/file/`https://`/`:abc`/`:99999` 全部抛，空串仍走默认）、`aDnsNameThatLooksLikeAPrivateAddressKeepsHttps`（10.example.com、192.168.1.5.example.com、172.16.example.com、1.2.3.4、256.1.1.1 都是 https；10.1.2.3/172.16.5.4/172.31.255.254 才是 http）、`usableMirrorsTheParser`、`dropsCredentialsFromTheAuthority`。`ModelConfigStoreTest` 新增 `aCorruptStoredAddressFallsBackInsteadOfBreakingThePlanner`、`anInvalidAddressIsRejectedAndNothingIsWritten`。

### 11.2 写入可靠性与迁移（第 4–7 条）

| 改动 | 位置 |
|---|---|
| `KeyValueStore.put/remove/clear` 返回 Boolean；`PrefsKeyValueStore` 用 `commit()` 并返回结果 | `agent/src/main/java/dev/pocketagent/secrets/KeyValueStore.kt:11-35` |
| `SecretStore.put` 只在确认写入成功后返回；失败先清掉半成品再抛 `SecretStoreException`（消息不含值） | `…/secrets/SecretStore.kt:31-49` |
| 迁移同时读 `llm` 和 `pocket_agent_llm`（前者优先），成功后两个文件都清；**只有确认写成功**才清明文（加密失败/写入被拒都保留） | `…/model/LegacyModelMigration.kt:27`、`:41-100`、`:107-117` |
| 配对规则：新设置页已保存配置时，旧 key 只在**地址一致**时挂上；冲突时旧明文保留、配置不动；无地址的裸 key 也不挂 | `…/model/LegacyModelMigration.kt:55-80` |
| 配置文件保存失败返回 null（三个 key 有一个没写成功就算失败） | `…/model/ModelConfigStore.kt:51-66` |
| 备份规则排除 5 个 store 的 `.xml` 和 `.xml.bak`（含 `pocket_agent_llm`），cloud-backup 与 device-transfer 两节 + `backup_rules.xml` + `allowBackup=false` | `appui/src/main/res/xml/backup_rules.xml`、`…/xml/data_extraction_rules.xml`、`appui/src/main/AndroidManifest.xml:11-13` |

测试：`SecretStoreTest` 新增 `aRefusedWriteIsReportedAndLeavesNothingBehind`；`LegacyModelMigrationTest` 重写为 14 个，新增 `keepsThePlaintextWhenTheStoreRefusesTheWrite`、`theSecondLegacyFileIsUsedWhenTheFirstIsEmpty`、`theFirstLegacyFileWinsForTheAddress`、`anInvalidLegacyAddressIsNotMigrated`、**`aKeyFromAnotherAddressIsNotAttachedToTheNewOne`（OCR 给的序列：新页存 B 地址+新 key，旧文件 A 地址+旧 key → 旧 key 留在明文、B 地址不动）**、`aKeyForTheSameAddressJoinsTheSavedConfig`、`aPlaintextKeyWithNoAddressIsLeftAlone`；`ModelConfigStoreTest` 新增 `aRefusedWriteReturnsNull`；`appui/BackupRulesTest`（4 个：manifest 三个属性、每个 store 的 `.xml`/`.xml.bak`、cloud-backup 与 device-transfer 两节都排除、规则里没有值）。

### 11.3 并发与误删（第 8–9 条）

| 改动 | 位置 |
|---|---|
| `AndroidKeystoreCrypto` 的锁提升到伴生对象，所有实例共用（避免两个实例同时生成/删除同一 alias） | `agent/src/main/java/dev/pocketagent/secrets/AndroidKeystoreCrypto.kt:34`、`:46`、`:58` |
| `SecretStore.get` 只在**确定读不出来**时删：`AEADBadTagException`/`KeyPermanentlyInvalidatedException`/`InvalidKeyException`/`UnrecoverableKeyException`/`IllegalBlockSizeException`（截断的 GCM 记录）或格式错误；其它异常（provider 临时出错）保留密文返回 null | `…/secrets/SecretStore.kt:51-67`、`:84-101` |
| 删除走共享锁 + 比较：只有存储里仍是刚才读到的 `raw` 才删，避免删掉刚保存的新 key | `…/secrets/SecretStore.kt:77-82`、`:130` |

测试：`SecretStoreTest` 新增 `aTransientProviderFailureKeepsTheCiphertext`（provider 故障后密文仍在，原 crypto 还能读回）、`aStaleReadNeverDeletesAKeySavedInTheMeantime`（解密过程中另一个线程写入新 key，旧值不得删除新值，新 key 仍可读）。

### 11.4 设置页保存（第 10–11 条）

| 改动 | 位置 |
|---|---|
| 保存顺序固定为「先 key，后地址」；任一失败回滚 key，界面拿到可显示的错误，不崩 | `agent/src/main/java/dev/pocketagent/model/ModelSaver.kt:23-64`（`Rejected` 文案固定，不含 key） |
| 地址非法/密钥格式非法时**什么也不写**（地址与 key 成对生效） | `ModelSaver.kt:28-38` |
| key 只能是可打印 ASCII（0x21–0x7E），保存前校验并给不带密钥的错误 | `agent/src/main/java/dev/pocketagent/model/ApiKey.kt:11-24` |
| probe 里构造请求的异常转成 `Unexpected`，`listModels` 转成固定 `Malformed`（OkHttp 的 `IllegalArgumentException` 消息里带着整个 header 值 = key） | `agent/src/main/java/dev/pocketagent/llm/probe/ModelProbe.kt:80-86`、`:117-123`、`:143-146` |
| appui 的 `ModelPrefs.save` 委托 `ModelSaver`，返回 `ModelSaveResult`（旧 UI 忽略返回值即可编译） | `appui/src/main/java/dev/pocketagent/appui/ui/Settings.kt:57,67-72` |

测试：`ModelSaverTest`（7 个）：`theKeyIsStoredBeforeTheAddress`（写入顺序 `secret.llm` → provider → base_url → model）、`anInvalidKeyIsRejectedBeforeAnythingIsWritten`、`anInvalidAddressIsRejectedBeforeTheKeyIsWritten`、`aRefusedKeyWriteLeavesTheAddressAlone`、`aRefusedConfigWriteRestoresThePreviousKey`、`aBlankKeyKeepsTheStoredOne`、`aSavedPairReadsBackTogether`；`ApiKeyTest`（2 个，含「错误信息里不能出现 key 的任何片段」）；`ModelProbeTest.aKeyOkHttpRefusesIsUnexpectedAndNeverAppears`（带换行的 key → `Unexpected(0)`、0 个请求、`listModels` 的失败信息不含 key）。

### 11.5 变异测试（4 个，全部变红后已还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `Providers.split` 回到「对整串 `substringAfterLast('@')`」→ 改动 host | `--tests '*ProvidersTest*'` **4 failed**，含 `anAtSignInThePathCannotChangeTheHost` |
| 2 | `SecretStore.put` 忽略写入结果 | `SecretStoreTest` **1 failed**：`aRefusedWriteIsReportedAndLeavesNothingBehind` |
| 3 | `SecretStore.get` 任何异常都删密文 | `SecretStoreTest` **1 failed**：`aTransientProviderFailureKeepsTheCiphertext` |
| 4 | `ModelSaver` 先存地址后存 key | `ModelSaverTest` **1 failed**：`theKeyIsStoredBeforeTheAddress` |

`grep -rn MUTATION` 已确认为空；还原后 156 + 4 全绿。

---

## 12. F-fix3（OCR 协议 11 条）

验收（复跑，`--rerun-tasks`）：`:agent:testDebugUnitTest :appui:testDebugUnitTest :m0c-core:test :appui:assembleDebug` → **BUILD SUCCESSFUL**；**agent 180 全绿**（原 156 + 24）、**appui 4**、**m0c-core 99**。OpenAI oracle：`./gradlew -p m0/llm/jvm/okhttp test` **60/60**（含脱敏改动；两份 `OkHttpChatClient.kt` 仍逐字节相同，见下）；说明见 §12.5 的时序用例。

### 12.1 key 泄漏（第 1–3 条）

| 改动 | 位置 |
|---|---|
| `WireRequestSpec.redact(text)` + `redactSecret(text, secret)`（把 key **替换**成 `***`，不是截断） | `agent/src/main/java/dev/pocketagent/llm/http/WireProtocol.kt:18-30` |
| `WireClient` 在**唯一出口** `executeSafely` 对每个 `LlmError` 做脱敏：`Http.body`、`Malformed`、`Truncated`、`Tls` 的 detail 全部替换；重试后的二次构造也包在同一个 try 里；内部异常不再拷贝 `e.message` | `…/llm/http/WireClient.kt:104-155`、`:136-146`（脱敏与 detail 去重前缀） |
| 三个协议实现 `redact`：Anthropic 用 `x-api-key`，Gemini 用 `x-goog-api-key`，OpenAI 请求用 `Authorization` | `…/llm/anthropic/AnthropicChatClient.kt:67`、`…/llm/gemini/GeminiChatClient.kt:68`、`…/llm/ProviderClients.kt:54` |
| `ModelProbe` 的错误边界：`LlmError.Http.body` 脱敏；构造请求的 `IllegalArgumentException` 转成固定文案 | `…/llm/probe/ModelProbe.kt:90-94`、`:80-86` |
| 请求头构造失败 → 固定文案（不拷贝 OkHttp 的异常文本，它的消息里有 header 值） | `WireClient.kt:145-155`；`…/llm/okhttp/OkHttpChatClient.kt:193-219`（`redact` + 固定文案），同一份改动同步到 `m0/llm/jvm/okhttp/src/main/kotlin/…/OkHttpChatClient.kt`，两份仍 `diff` 为空 |

测试：`AnthropicChatClientTest.aServerThatEchoesTheKeyCannotLeakIt`（400 body 回显 key → `Http.body` 无 key 且有 `***`；200 里的 error 对象 → `Malformed` 无 key）、`GeminiChatClientTest.aServerThatEchoesTheKeyCannotLeakIt`、`OpenAiRedactionTest`（3 个：400 body 回显、200 非对象 body 回显、坏 key 固定文案）、`AnthropicChatClientTest.aKeyOkHttpRefusesIsAFixedProtocolError`、`GeminiChatClientTest.aKeyOkHttpRefusesIsAFixedProtocolError`、`OpenAiRedactionTest.aKeyOkHttpRefusesIsAFixedProtocolError`（都断言 message/toString/cause 链无 key，且没有 `malformed: malformed:` 双前缀）。

### 12.2 快照与地址（第 4、11 条）

| 改动 | 位置 |
|---|---|
| `ModelPair`：配置 + key 的一次读，`ModelSaver` 的整次写都走同一把 `ModelPair.LOCK`，规划器读不到「A 的地址 + B 的 key」；`toString` 不含 key | `agent/src/main/java/dev/pocketagent/model/ModelPair.kt:12-30`；写侧 `…/model/ModelSaver.kt:27-29`；读侧 `agent/src/main/java/dev/pocketagent/agent/LlmPlanner.kt:31-35` |
| `Providers.normalize`：先 trim 路径再匹配 `MODEL_ACTION`（粘贴的 Gemini 完整 endpoint 末尾带 `/` 也能剥掉）；非法端口由 `HttpUrl` 拒绝 | `…/model/Providers.kt:160-165` |

测试：`ModelPairTest`（3 个：`aReaderNeverSeesTheNewAddressWithTheOldKey`（每次 store 调用 sleep 2ms 放大窗口，20 轮双写 + 并发读，任何「地址与 key 不配套」都算失败）、`noKeyMeansNoPair`、`thePairNeverPrintsItsKey`）；`ProvidersTest.aModelEndpointWithATrailingSlashStillStripsToTheBase`；端口用例在 §11.1（`https://api.example.com:abc/v1`、`:99999`）。

### 12.3 合同一致性（第 5–8 条）

| 改动 | 位置 |
|---|---|
| Gemini `finishReason=STOP` 且带 functionCall → `StopReason.ToolUse` | `…/llm/gemini/GeminiChatClient.kt:135-142` |
| Gemini `functionCall.args` 缺失 → `{}` | `:124` |
| Gemini `thought` 严格布尔（字符串 → `Malformed`） | `:111`；读取器 `…/llm/http/JsonFields.kt:44-51` |
| Anthropic/Gemini 单个 tool call 参数 > 64 KiB → `Malformed`（与 OpenAI 同一规则） | `JsonFields.kt:57-64`（`requireToolArguments`，含 UTF-8 计数）；调用点 `AnthropicChatClient.kt:132`、`GeminiChatClient.kt:126` |
| Anthropic usage：`inputTokens = input + cache_read + cache_creation`，`cachedInputTokens = cache_read` | `AnthropicChatClient.kt:152-166` |
| Gemini 2.5+ 规划请求关闭 thinking（`thinkingBudget: 0`），2.0 等不支持该字段的模型不发送 | `GeminiChatClient.kt:164-170`、`:267-273`（`gemini-2.5`/`gemini-3` 才发） |

测试：`GeminiChatClientTest` 新增 `stopWithAFunctionCallIsToolUse`、`aFunctionCallWithoutArgsGetsAnEmptyObject`、`thoughtMustBeABoolean`、`toolArgumentsAreCappedAtSixtyFourKiB`、`thinkingIsDisabledOnlyWhereTheModelSupportsIt`（2.5 → 有、3.0 → 有、2.0 → 无）；`AnthropicChatClientTest` 新增 `toolArgumentsAreCappedAtSixtyFourKiB`、`usageCountsEveryInputToken`（10+5+3=18）、并把 `parsesTextStopReasonAndUsage` 的期望改成「input + cache_read」。

### 12.4 probe 与地址（第 9–10 条）

| 改动 | 位置 |
|---|---|
| 注入的 `OkHttpClient` 也派生一个**关闭重定向**的副本（`followRedirects`/`followSslRedirects` 都关），3xx 不跟 | `…/llm/probe/ModelProbe.kt:61-72` |
| 2xx 必须结构正确才算 `Ok`：按 flavor 校验（OpenAI `choices[0].message`、Anthropic `content` 数组、Gemini `candidates` 非空），且 200 里带 `error` 对象不算 Ok；HTML/204 解析失败也不算 | `:200-206`、`:249-270` |
| 模型列表分页：Gemini `nextPageToken`（`?pageToken=`）、Anthropic `has_more`+`last_id`（`?after_id=`），最多 10 页 | `:96-121`、`:219-247` |

测试：`ModelProbeTest` 新增 `anInjectedClientCannotTurnOnRedirects`（注入一个默认会跟随重定向的 client → 302 判 `Unexpected(302)`、只有 1 个请求）、`aTwoHundredMustHaveTheReplyShapeToBeOk`（HTML/204/error 对象/空 choices 都不是 Ok）、`aTwoHundredWithTheRightShapeIsOkForEveryFlavor`、`anthropicModelListsFollowLastIdPages`（断言第二个请求 `/v1/models?after_id=claude-a`）、`geminiModelListsFollowNextPageToken`（`/v1beta/models?pageToken=page2`）、`aRepeatingPageTokenDoesNotLoopForever`（10 页上限）。

### 12.5 变异测试（4 个，全部变红后已还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `redactSecret` 退化成恒等（不脱敏） | Anthropic/Gemini **2 failed**：`aServerThatEchoesTheKeyCannotLeakIt` |
| 2 | 删掉「STOP + 有 toolCall → ToolUse」分支 | `GeminiChatClientTest` **1 failed**：`stopWithAFunctionCallIsToolUse` |
| 3 | probe 任何 2xx 都判 Ok（去掉结构校验） | `ModelProbeTest` **1 failed**：`aTwoHundredMustHaveTheReplyShapeToBeOk` |
| 4 | 去掉 64 KiB 参数上限 | Anthropic/Gemini **2 failed**：`toolArgumentsAreCappedAtSixtyFourKiB` |

**oracle 的时序用例**：`v3-cancel-races-completion` 在机器负载高时偶发失败（message 是「0ms after cancel started」，即探针的两个时间戳几乎同时）。我做了对照测量：同一台机器交替跑「未改动的基线副本」和「本单改动」各 3 次，**基线也失败过 1 次**，我的改动 3 次全过（此前高负载下失败过 2 次）。该失败点只读 `await()` 的返回时间，而本单没有改 `await()`/发布路径（diff 只有错误文本格式化、请求构造包装、以及协议解析）：`m0/llm/jvm/okhttp/NOTES.md` §13 已记录这个测量窗口残差。其余 59 个 case 每次都过。

### 12.6 仍保留的限制

§9.3（keystore 实现需真机验证）、§9.4（非流式）、§9.5（Gemini tool 结果需同请求内有对应 call）、§9.7、§9.8 不变；新增一条：OpenAI 客户端的脱敏只覆盖它自己的错误文本，`RequestJson`/`StrictJson` 的「不合法 JSON」消息本身不含原始 payload（`StrictJson` 只报字符位置），所以那条路径不会回显 key——需要 `JSONObject` 拒绝时才引用 payload（已有测试覆盖）。

---

## 13. F-fix4（OCR 第二轮 18 条）+ 合并 audit/f-ui-agent

验收（`--rerun-tasks`）：`:agent:testDebugUnitTest :appui:testDebugUnitTest :m0c-core:test :appui:assembleDebug` → **BUILD SUCCESSFUL**；**agent 224 全绿**、appui 4、m0c-core 99；OpenAI oracle **60/60**（两份 `OkHttpChatClient.kt` 与 `StrictJson.kt` 仍逐字节相同）。

### 13.1 脱敏（第 1–3 条）

| 改动 | 位置 |
|---|---|
| `redactSecret`：先对**完整文本**替换（明文、JSON 转义 `\\`/`\/`/`\uXXXX`、以及任意位置的 ≥8 字符 key 前缀），再处理被上限截断的**结尾**前缀（≥6 字符） | `agent/src/main/java/dev/pocketagent/llm/http/WireProtocol.kt:26-98` |
| 各诊断一律「先脱敏、后 `abbreviate`/`take`」：`rejectErrorObject(root, redact)`、协议里的 `abbreviate(redact(payload))`、`StrictJson.requireDocument/Object(..., redact)`（重复键名先脱敏再 `take(40)`） | `…/llm/http/JsonFields.kt:104-110`；`AnthropicChatClient.kt:87,93,132`；`GeminiChatClient.kt:85,91,126,205`；`okhttp/StrictJson.kt:18-35,75` |
| 两份 OpenAI client 的重复 helper 同改（含 JSON 转义与前缀），`SSE data`/`response body`/tool 参数都传 `::redactSecret` | `agent/.../okhttp/OkHttpChatClient.kt:197-199,411-419,529-533,615`，镜像 `m0/llm/jvm/okhttp/...` |
| probe：listModels 先脱敏再 `take(4000)`；传输异常在边界换成**同族**安全异常（`SocketTimeoutException`/`InterruptedIOException`/`SSLException`/`IOException`），不带原消息、不带 cause | `…/llm/probe/ModelProbe.kt:96-110,126-136` |

测试：新增 `RedactionTest`（7 个：明文、`\\`/`\/` 转义、任意位置 10 字符前缀、≤5 字符不误伤、幂等、尾部前缀）、`AnthropicChatClientTest.aKeyStraddlingTheAbbreviateBoundaryIsStillGone` / `aKeyCutByTheByteCapIsRedactedAsATail`、`GeminiChatClientTest.aKeyStraddlingTheErrorMessageBoundaryIsStillGone`、`ModelProbeTest.anEchoStraddlingTheDisplayLimitKeepsNoKeyPrefix` / `aStatusLineThatEchoesTheKeyIsNotSurfaced`（裸 ServerSocket 回 `HTTP/1.1 999 <key>`，断言同族类型、无 key、无 cause）。

### 13.2 合同一致性（第 4–6 条）

| 改动 | 位置 |
|---|---|
| Gemini thinking 按型号家族：2.5 flash/flash-lite → `thinkingBudget 0`；2.5 pro → **128**（Pro 不能关闭思考、拒绝 0）；2.0/3.x 不发该字段 | `…/llm/gemini/GeminiChatClient.kt:164-183,287` |
| `thought` 对**每个** part 严格布尔校验（含 functionCall part） | `:109-113` |
| probe 2xx 结构校验到嵌套：OpenAI 需要 `choices[0].message` 对象且 content 为字符串/null；Anthropic `content` 为非空对象数组；Gemini `candidates[0].content.parts` 数组；token 截断的正常回复仍算 Ok | `…/llm/probe/ModelProbe.kt:265-286` |

测试：`GeminiChatClientTest.theThinkingBudgetFollowsTheModelFamily`（flash 0 / flash-lite 0 / **pro 128** / 2.0 无 / 3-pro 无）、`aThoughtFieldOnAFunctionCallPartIsValidatedToo`、`ModelProbeTest.nestedEnvelopesAreCheckedNotJustTheirPresence`、`aTokenLimitedReplyIsStillOk`。

### 13.3 配对与写入（第 7–9 条 + 追加的 origin 守卫）

| 改动 | 位置 |
|---|---|
| `KeyValueStore.putAll` 单事务；配置三项一次 commit，绝不半写 | `…/secrets/KeyValueStore.kt:19-24,44-50`；`…/model/ModelConfigStore.kt:67-80` |
| `ModelSaver`：只回滚**本次真正写过**的 key；空白 key 的配置保存失败绝不 remove/重写密钥；拒绝路径改用 `SaveProblem` 枚举（合并 audit/f-ui-agent） | `…/model/ModelSaver.kt:44-104` |
| origin 守卫：换 origin 且没带新 key → `Rejected(NewAddressNeedsKey)`；守卫判断**条目存在**（`SecretState != Absent`，含 Unreadable），不是「能解密」；`keyForProbe` 只把已存 key 给同 origin | `…/model/ModelSaver.kt:63-68,118-130` |
| 已存地址非法 → `ModelSettings.invalid`，`ModelPair.state` 返回 `NeedsRepair`，规划器报「model settings need repair」，**绝不回落到 provider 默认地址** | `…/model/ModelConfigStore.kt:44-60`；`…/model/ModelPair.kt:13-54`；`agent/LlmPlanner.kt:33-40` |

测试：`ModelConfigStoreTest.anUnusableStoredAddressIsMarkedInsteadOfReplaced` / `aRefusedWriteReturnsNullAndLeavesTheOldValues`、`ModelSaverTest.aConfigOnlySaveNeverRollsBackTheKey` / `aRefusedKeyWriteRestoresThePreviousKey` / `anUnreadableStoredKeyStillBlocksMovingToAnotherOrigin`（**解密失败一次的 crypto 桩**）/ `aSameOriginMoveNeedsNoNewKey` / `movingToAnotherOriginWithANewKeyIsAllowed` / `keyForProbeOnlySharesTheStoredKeyWithItsOwnOrigin`、`ModelPairTest.anUnusableStoredAddressNeedsRepair` / `anUnreadableStoredKeyNeedsRepair`、`LlmPlannerTest.anUnusableAddressRefusesToPlanInsteadOfUsingADefault` / `anUnreadableKeyRefusesToPlan`。

### 13.4 密钥状态与迁移（第 10–11 条）

| 改动 | 位置 |
|---|---|
| `SecretState`（Absent/Unreadable/Readable，`toString` 不含值）；`state()` 只读不删；`put` 被拒时**在同一把锁里**把旧密文写回（`commit(false)` 可能已清掉内存值）；只有 `AEADBadTagException`/`KeyPermanentlyInvalidatedException`/`UnrecoverableKeyException`/格式损坏才删，`KeyStoreException` 在链上一律保留 | `…/secrets/SecretStore.kt:11-30,47-83,100-125,163-183` |
| 迁移持 `ModelPair.LOCK`；地址/名称取**key 所在记录**；两文件地址不同 → 不合并、两份都保留；裸 key 不写默认地址（永不被首次失败卡死）；已存 key 为 Unreadable 时推迟迁移 | `…/model/LegacyModelMigration.kt:52-120` |

测试：`SecretStoreTest.stateDistinguishesAbsentUnreadableAndReadable` / `aGenericInvalidKeyExceptionKeepsTheCiphertext` / `aRefusedReplacementKeepsThePreviousCiphertext` / `aRefusedWriteRestoresTheCiphertextEvenWhenTheCommitClearedMemory`（真实的 `commit(false)` 语义桩）/ `aRefusedWriteNeverDeletesAnotherInstancesValue`、`AndroidKeystoreCryptoTest.aTransientDecryptionFailureKeepsTheCiphertext`、`LegacyModelMigrationTest.addressesFromDifferentFilesAreNotCombined` / `theSameAddressInBothFilesCanBeCombined` / `aKeyOnlyRecordDoesNotWedgeTheNextRun` / `anUnreadableStoredKeyDefersTheMigration`。

### 13.5 地址（第 12 条）

| 改动 | 位置 |
|---|---|
| 私网推断的 host 取自 `HttpUrl`（临时 https），query/fragment/userinfo 不再影响协议；IPv4 八位组只认 ASCII `'0'..'9'` | `…/model/Providers.kt:242-252,270-280` |

测试：`ProvidersTest.queryAndUserinfoCannotMakeAPublicHostLookPrivate`（`?next=@10.0.0.1` 仍 https、路径里的 `@` 保留、真 `10.0.0.1` 才 http）、`nonAsciiDigitsAreNotAnIpv4Literal`（阿拉伯-印度数字被 IDNA 成 `xn--…`，保持 https）。

### 13.6 变异（6 个，全部变红后已还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `SecretStore.put` 失败时无条件 remove（不写回旧密文） | `SecretStoreTest` **1 failed**：`aRefusedWriteRestoresTheCiphertextEvenWhenTheCommitClearedMemory` |
| 2 | 迁移不检查两文件地址冲突 | `LegacyModelMigrationTest` **1 failed**：`addressesFromDifferentFilesAreNotCombined` |
| 3 | probe 先 `take(4000)` 再脱敏 | `ModelProbeTest` **1 failed**：`anEchoStraddlingTheDisplayLimitKeepsNoKeyPrefix` |
| 4 | 把普通 `InvalidKeyException` 当永久损坏删掉 | 3 failed：`aGenericInvalidKeyExceptionKeepsTheCiphertext`、`anInvalidatedKeyIsReportedUnreadableInsteadOfCrashing`、`aTransientDecryptionFailureKeepsTheCiphertext` |
| 5 | `ModelPair.state` 忽略 `invalid` | 2 failed：`anUnusableStoredAddressNeedsRepair`、`anUnusableAddressRefusesToPlanInsteadOfUsingADefault` |
| 6 | 2xx 只判数组存在（旧的浅校验） | `ModelProbeTest` **1 failed**：`nestedEnvelopesAreCheckedNotJustTheirPresence` |

### 13.7 合并 audit/f-ui-agent（1dd00ad）

保留双方语义：`SaveProblem` 枚举 + `ApiKey.Problem` + `Providers.previewOrNull`/`sameOrigin` + `ModelSaver.keyForProbe` 来自 UI 分支；只回滚真正写过的 key、`putAll` 单事务、`NeedsRepair` 失败关闭、迁移规则来自本单。冲突只有 `ModelSaver.kt` 与 `ProvidersTest.kt`，两边测试集合都保留。

### 13.8 记债（按主控指示不改）

- `KeyValueStore` 用 `commit()`（同步磁盘 I/O）：设置页保存由 F-UI 挪到 IO；迁移一次性，暂留。
- `Settings.kt` 的保存回调由 F-UI 重写（本次未动 UI 层）。

---

## 14. F-fix5（OCR-F3 5 条，最后一轮）

验收（`--rerun-tasks`）：`:agent:testDebugUnitTest :appui:testDebugUnitTest :m0c-core:test :appui:assembleDebug` → **BUILD SUCCESSFUL**；**agent 241 全绿**（+17）、appui 4、m0c-core 99；OpenAI oracle **60/60**（两份 `OkHttpChatClient.kt` 仍逐字节相同）。

### 14.1 `\uXXXX` 转义绕过脱敏（第 1 条）

| 改动 | 位置 |
|---|---|
| 文本替换后**再按 JSON 语义解码** `\uXXXX` 重新检查：解码后仍含 key 或 ≥8 字符 key 前缀 → 整段换成固定文案 `<provider body omitted>`（放弃诊断，而不是放弃安全） | `agent/src/main/java/dev/pocketagent/llm/http/WireProtocol.kt:30-84`（`OMITTED_BODY` `:38`、判定 `:56`、`containsAfterDecoding` `:60`、`decodeUnicodeEscapes` `:69`） |
| 出口仍是同一个 `redact`：两份 OpenAI client 各自实现同步改（同样的解码+omit） | `agent/.../okhttp/OkHttpChatClient.kt:933-975`，镜像 `m0/llm/jvm/okhttp/...`（`diff` 为空） |
| 2xx 的 `Malformed` 不携带原始 body：各协议 `abbreviate(redact(payload))`，脱敏判定为不安全时整段成 omit 文案 | `AnthropicChatClient.kt:91`、`GeminiChatClient.kt:89`、`okhttp/OkHttpChatClient.kt:415,533` |

测试（按 OCR 的复现步骤）：`RedactionTest.aUnicodeEscapedEchoIsOmittedEntirely`（`["\u0073k-test-123456789"]` → `OMITTED_BODY`）、`aMixedLiteralAndEscapedEchoIsOmitted`（字面+转义混用）、`anEscapeFreeDiagnosticIsKept`、`anUnrelatedEscapeDoesNotTriggerOmission`（不误伤）、`AnthropicChatClientTest.aUnicodeEscapedKeyInA200BodyIsOmitted`（200 数组 body → Malformed 里没有 key、含 omit 文案）、`ModelProbeTest.aUnicodeEscapedKeyInAModelListErrorIsOmitted`（400 body → `LlmError.Http.body == <provider body omitted>`）、`OpenAiRedactionTest.aUnicodeEscapedEchoDropsTheWholeBody`。

### 14.2 保存事务：快照密文 + Unreadable 拒绝（第 2 条）

| 改动 | 位置 |
|---|---|
| `SecretStore.snapshot/restore` + `SecretSnapshot`（Absent / Unreadable / Stored(raw)）：快照的是**原始密文**，回滚时按字节写回，不做解密/再加密 | `agent/src/main/java/dev/pocketagent/secrets/SecretStore.kt:32-45,116-140` |
| `snapshot` 在解密失败时返回 `Unreadable`（条目存在但此刻读不出） | `:116-133` |
| `ModelSaver`：保存前取快照；快照为 `Unreadable` 时直接 `Rejected(KeyNotSaved)`（不盲替换）；写入失败与配置写入失败两条路径都用 `restore(快照)` | `agent/src/main/java/dev/pocketagent/model/ModelSaver.kt:66-92` |

测试：`ModelSaverTest.aFailedConfigSaveKeepsTheCiphertextOfAnUnreadableKey`（OCR 序列：A 暂不可解 → 存 B → 配置写失败 → 密文逐字节不变）、`anUnreadableStoredKeyIsNeverReplacedBlindly`（暂不可读时拒绝保存）、`aFailedConfigWriteRestoresTheCiphertextWhenTheStoresAreSeparate`（两个 store，真实布局）、`SecretStoreTest.snapshotAndRestoreRoundTripTheExactCiphertext`、`anAbsentSnapshotRemovesTheEntryOnRestore`。

### 14.3 `commit()` 失败但内存已改（第 3+5 条）

| 改动 | 位置 |
|---|---|
| `ModelConfigStore.save` 先 `snapshot()` 三项，`putAll` 失败后 `restore(previous)`；`restore` 不看写入返回值，而是**读回三项**判断是否真的恢复 | `agent/src/main/java/dev/pocketagent/model/ModelConfigStore.kt:38-64,110-125` |
| 恢复也失败 → `poisoned = true`，`read()` 返回 `invalid = true`，`ModelPair.state` → `NeedsRepair`，规划器拒绝发送（fail closed） | `:67-73`、`:71`；`ModelPair.kt:41-50`；`LlmPlanner.kt:35-39` |
| 测试替身 `MemoryKeyValueStore.failAfterApplying`：**先写内存再返回 false**（真实 `commit(false)` 语义） | `agent/src/test/java/dev/pocketagent/secrets/TestSecrets.kt:14-37` |

测试：`ModelConfigStoreTest.aCommitThatPublishedItsValuesIsRolledBack`（三项回到原值、read() 仍是旧地址）、`aRollbackThatAlsoFailsMarksThePairUnusable`（回滚拒绝且内存留着新地址 → `invalid`）、`ModelSaverTest.aCommitThatChangedMemoryIsRolledBack`（旧 key 不会配到新地址）。

### 14.4 Android `KeyStoreException`（第 4 条）

| 改动 | 位置 |
|---|---|
| 同时识别 `java.security.KeyStoreException` 与 `android.security.KeyStoreException`（**按类名**判断，Android 类只在 API 33+ 设备上存在，JVM 侧不可加载）；链上出现任一个即视为「后端此刻失败」→ 保留密文，即使外层是 `UnrecoverableKeyException` | `agent/src/main/java/dev/pocketagent/secrets/SecretStore.kt:170-240`（`isKeystoreBackendFailure` `:194`、按名判定 `:235`） |

测试：`SecretStoreTest.anAndroidBackendFailureWrappedInUnrecoverableKeepsTheCiphertext`（`UnrecoverableKeyException -> KeyStoreException` 链，读失败后密文仍在、`state()` 为 Unreadable）、`bothKeystoreExceptionClassesCountAsBackendFailures`（同时覆盖 `android.security.KeyStoreException` 这个拼写）。测试替身 `AndroidBackendCrypto`（`TestSecrets.kt:134-143`）构造 OCR 描述的异常链。

### 14.5 变异（5 个，全部变红后已还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `redactSecret` 不做转义解码（直接返回） | 4 failed：`RedactionTest` 两条、`Anthropic…aUnicodeEscapedKeyInA200BodyIsOmitted`、`ModelProbe…aUnicodeEscapedKeyInAModelListErrorIsOmitted` |
| 2 | 只认 `java.security.KeyStoreException` | 2 failed：`anAndroidBackendFailureWrappedInUnrecoverableKeepsTheCiphertext`、`bothKeystoreExceptionClassesCountAsBackendFailures` |
| 3 | 配置写失败不回滚 | 2 failed：`aCommitThatPublishedItsValuesIsRolledBack`、`aRollbackThatAlsoFailsMarksThePairUnusable` |
| 4 | Unreadable 时仍替换 | 1 failed：`anUnreadableStoredKeyIsNeverReplacedBlindly` |
| 5 | 配置失败时不回滚密文 | 1 failed：`aFailedConfigWriteRestoresTheCiphertextWhenTheStoresAreSeparate` |

`grep -rn MUTATION agent/src/main` 为空；还原后 241 + 4 + 99 + 60 全绿。
