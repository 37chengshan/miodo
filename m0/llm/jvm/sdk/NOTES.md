# M0-D spike: openai-java SDK `ChatClient`

Worker W2. Repo: `/Users/cc/code/pocket-agent`. Date: 2026-11-16.

This directory is a standalone Gradle build (Kotlin 2.3.0, JDK 17, JUnit 5). It includes
`../contract/src` as main source and `../conformance/src` as test source, and implements the
M0-D `ChatClient` contract on top of the official `com.openai:openai-java` SDK.
Nothing here talks to a real provider; every test uses `okhttp3.mockwebserver`.

## A. SDK version and license (looked up, not guessed)

| Item | Value |
|---|---|
| Artifact | `com.openai:openai-java` |
| Latest stable version | **4.105.0** (`<latest>` and `<release>` in Maven Central metadata; `lastUpdated=20261114000841`) |
| License | **Apache-2.0** (POM `<licenses>`; repository `LICENSE` is the Apache License 2.0) |
| Version metadata source | https://repo1.maven.org/maven2/com/openai/openai-java/maven-metadata.xml |
| POM source | https://repo1.maven.org/maven2/com/openai/openai-java/4.105.0/openai-java-4.105.0.pom |
| License source | https://raw.githubusercontent.com/openai/openai-java/master/LICENSE |
| Repository | https://github.com/openai/openai-java |

The `openai-java` jar itself only contains `META-INF/MANIFEST.MF`; the code lives in
`openai-java-client-okhttp` (160 KB) and `openai-java-core` (~76.3 MB, 37,650 entries).
That size is worth noting for an Android build even though it is not a correctness issue.

### Full runtime dependency tree

Command (run from repo root):
`./gradlew -p m0/llm/jvm/sdk dependencies --configuration runtimeClasspath`

Resolved artifacts (Gradle 9.5.0, Kotlin plugin 2.3.0 upgrading kotlin-stdlib to 2.3.0):

```text
+--- org.jetbrains.kotlin:kotlin-stdlib:2.3.0
|    +--- org.jetbrains:annotations:13.0
|    +--- org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.0 -> 1.9.10 (c)
|    +--- org.jetbrains.kotlin:kotlin-stdlib-common:2.3.0 (c)
|    \--- org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.0 -> 1.9.10 (c)
\--- com.openai:openai-java:4.105.0
     +--- com.openai:openai-java-client-okhttp:4.105.0
     |    +--- com.openai:openai-java-core:4.105.0
     |    |    +--- org.jetbrains.kotlin:kotlin-reflect:1.8.20
     |    |    |    \--- org.jetbrains.kotlin:kotlin-stdlib:1.8.20 -> 2.3.0 (*)
     |    |    +--- com.fasterxml.jackson.core:jackson-annotations:2.18.9
     |    |    |    \--- com.fasterxml.jackson:jackson-bom:2.18.9
     |    |    |         +--- com.fasterxml.jackson.core:jackson-annotations:2.18.9 (c)
     |    |    |         +--- com.fasterxml.jackson.core:jackson-core:2.18.9 (c)
     |    |    |         +--- com.fasterxml.jackson.core:jackson-databind:2.18.9 (c)
     |    |    |         +--- com.fasterxml.jackson.datatype:jackson-datatype-jdk8:2.18.9 (c)
     |    |    |         +--- com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.18.9 (c)
     |    |    |         \--- com.fasterxml.jackson.module:jackson-module-kotlin:2.18.9 (c)
     |    |    +--- com.fasterxml.jackson.datatype:jackson-datatype-jdk8:2.18.9
     |    |    |    +--- com.fasterxml.jackson.core:jackson-core:2.18.9
     |    |    |    |    \--- com.fasterxml.jackson:jackson-bom:2.18.9 (*)
     |    |    |    +--- com.fasterxml.jackson.core:jackson-databind:2.18.9
     |    |    |    |    +--- com.fasterxml.jackson.core:jackson-annotations:2.18.9 (*)
     |    |    |    |    +--- com.fasterxml.jackson.core:jackson-core:2.18.9 (*)
     |    |    |    |    \--- com.fasterxml.jackson:jackson-bom:2.18.9 (*)
     |    |    |    \--- com.fasterxml.jackson:jackson-bom:2.18.9 (*)
     |    |    +--- com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.18.9
     |    |    |    +--- com.fasterxml.jackson.core:jackson-annotations:2.18.9 (*)
     |    |    |    +--- com.fasterxml.jackson.core:jackson-core:2.18.9 (*)
     |    |    |    +--- com.fasterxml.jackson.core:jackson-databind:2.18.9 (*)
     |    |    |    \--- com.fasterxml.jackson:jackson-bom:2.18.9 (*)
     |    |    +--- com.fasterxml.jackson.module:jackson-module-kotlin:2.18.9
     |    |    |    +--- com.fasterxml.jackson.core:jackson-databind:2.18.9 (*)
     |    |    |    +--- com.fasterxml.jackson.core:jackson-annotations:2.18.9 (*)
     |    |    |    +--- org.jetbrains.kotlin:kotlin-reflect:1.8.10 -> 1.8.20 (*)
     |    |    |    \--- com.fasterxml.jackson:jackson-bom:2.18.9 (*)
     |    |    +--- com.github.victools:jsonschema-generator:4.38.0
     |    |    |    +--- com.fasterxml:classmate:1.7.0
     |    |    |    +--- com.fasterxml.jackson.core:jackson-core:2.17.2 -> 2.18.9 (*)
     |    |    |    +--- com.fasterxml.jackson.core:jackson-databind:2.17.2 -> 2.18.9 (*)
     |    |    |    \--- org.slf4j:slf4j-api:2.0.16
     |    |    +--- com.github.victools:jsonschema-module-jackson:4.38.0
     |    |    |    \--- org.slf4j:slf4j-api:2.0.16
     |    |    +--- com.github.victools:jsonschema-module-swagger-2:4.38.0
     |    |    |    \--- org.slf4j:slf4j-api:2.0.16
     |    |    +--- com.fasterxml.jackson.core:jackson-core:2.18.9 (*)
     |    |    +--- com.fasterxml.jackson.core:jackson-databind:2.18.9 (*)
     |    |    +--- com.google.errorprone:error_prone_annotations:2.33.0
     |    |    +--- io.swagger.core.v3:swagger-annotations:2.2.31
     |    |    \--- org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.0 -> 1.9.10
     |    |         +--- org.jetbrains.kotlin:kotlin-stdlib:1.9.10 -> 2.3.0 (*)
     |    |         \--- org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.10
     |    |              \--- org.jetbrains.kotlin:kotlin-stdlib:1.9.10 -> 2.3.0 (*)
     |    +--- com.squareup.okhttp3:okhttp:4.12.0
     |    |    +--- com.squareup.okio:okio:3.6.0
     |    |    |    \--- com.squareup.okio:okio-jvm:3.6.0
     |    |    |         +--- org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.10 (*)
     |    |    |         \--- org.jetbrains.kotlin:kotlin-stdlib-common:1.9.10 -> 2.3.0
     |    |    |              \--- org.jetbrains.kotlin:kotlin-stdlib:2.3.0 (*)
     |    |    \--- org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.21 -> 1.9.10 (*)
     |    \--- org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.0 -> 1.9.10 (*)
     \--- org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.0 -> 1.9.10 (*)
```

### Runtime dependency licenses

All checked against the published POM or the jar's `META-INF/LICENSE*`:

| Artifact | License | Evidence |
|---|---|---|
| com.openai:openai-java / -client-okhttp / -core 4.105.0 | Apache-2.0 | POM `<licenses>`, repo `LICENSE` |
| com.squareup.okhttp3:okhttp 4.12.0 | Apache-2.0 | POM |
| com.squareup.okio:okio / okio-jvm 3.6.0 | Apache-2.0 | POM |
| org.jetbrains.kotlin:kotlin-stdlib / -common / -jdk7 / -jdk8 / -reflect | Apache-2.0 | POM |
| com.fasterxml.jackson.core:jackson-core / -databind / -annotations 2.18.9 | Apache-2.0 | POM |
| com.fasterxml.jackson.datatype:jackson-datatype-jdk8 / -jsr310 2.18.9 | Apache-2.0 | POM |
| com.fasterxml.jackson.module:jackson-module-kotlin 2.18.9 | Apache-2.0 | POM |
| com.fasterxml:classmate 1.7.0 | Apache-2.0 | POM |
| com.github.victools:jsonschema-generator / -module-jackson / -module-swagger-2 4.38.0 | Apache-2.0 | parent POM `<licenses>` |
| org.slf4j:slf4j-api 2.0.16 | MIT | `META-INF/LICENSE.txt` in jar (QOS.ch MIT text) |
| com.google.errorprone:error_prone_annotations 2.33.0 | Apache-2.0 | POM |
| io.swagger.core.v3:swagger-annotations 2.2.31 | Apache-2.0 | `META-INF/LICENSE` in jar |
| org.jetbrains:annotations 13.0 | Apache-2.0 | POM |

Test-only dependencies (not in the runtime tree): JUnit 5 `junit-jupiter` 5.11.4 (EPL-2.0),
`okhttp3:mockwebserver` 4.12.0 (Apache-2.0), `org.json:json` 20240303 (JSON License,
required by the shared conformance runner).

## B. Implementation

- `src/main/kotlin/dev/pocketagent/llm/sdk/SdkChatClient.kt` — `SdkChatClient(baseUrl, apiKey) : ChatClient`.
- Builds one `OpenAIOkHttpClient` with `maxRetries(0)`, `followRedirects(false)`,
  `logLevel(OFF)` and one interceptor used only to capture the in-flight OkHttp `Call` for
  cancellation.
- Non-streaming uses `client.chat().completions().create(params, options)`; streaming uses
  `createStreaming(params, options)` and iterates `StreamResponse.stream()`. The SDK's
  blocking API returns a `java.util.stream.Stream`, which the adapter drains on its own
  daemon thread so `PendingTurn.await()`/`cancel()` stay contract-shaped.
- Per-attempt timeout: `RequestOptions.builder().timeout(Duration.ofMillis(remaining))`.
  The adapter owns the whole-call deadline across retries/back-offs and maps expiry to
  `LlmError.Timeout`. Before sleeping for a retry it checks that the remaining deadline can
  cover the back-off; if not it fails immediately with Timeout instead of sleeping.
- Retry: adapter loop, only on 429/500/502/503/504 and only when the failure happened before
  a 2xx body existed. Max 3 attempts, `Retry-After` seconds capped at 2 s, otherwise
  200 ms / 400 ms backoff. Attempts are counted by the adapter and reported in `Turn.attempts`
  / `LlmError.Http.attempts`.
- Cancellation: `cancel()` sets the flag, closes the `StreamResponse`, cancels the captured
  OkHttp `Call` and interrupts the worker. `cancel-before-headers` passes, so the capture
  works for the blocking path.
- Mapping:
  - `tool_calls` / legacy `function_call` → `StopReason.ToolUse`; `stop` → `EndTurn`;
    `length` → `MaxTokens`; `content_filter` → `ContentFilter`; any other raw value →
    `StopReason.Unknown(raw)`. A missing/null non-stream `finish_reason` is
    `StopReason.Unknown("")`; the adapter inspects `choice._finishReason()` before touching the
    required `finishReason()` accessor, which would otherwise throw.
  - Non-2xx `OpenAIServiceException` → `LlmError.Http(statusCode, body, attempts)`; the SDK
    exposes both `headers()` (used for `Retry-After`) and `body()`.
  - SDK `SseException` / `OpenAIInvalidDataException` / Jackson parse failures →
    `LlmError.Malformed`; dropped socket or EOF before `finish_reason` → `LlmError.Truncated`.
  - `SSLException` / `CertificateException` anywhere in the cause chain →
    `LlmError.Tls`; TLS failures are never retried.
  - Tool arguments are validated as a JSON object; missing id/name is `Malformed`.
  - Usage maps `prompt_tokens`, `completion_tokens`, cached tokens and reasoning tokens.
- Request shape: system/user/assistant/tool messages, tools with `parameters` as a JSON
  object, `tool_choice: "auto"`, and `stream_options.include_usage=true` when streaming.
  Single-text-part user messages are serialized as a plain string (matching the recordings);
  messages with images use the `[{type:text,...},{type:image_url,...}]` array.
- `createStreaming()` in 4.105.0 injects `"stream": true` as an additional body property
  itself; `ChatCompletionCreateParams` no longer has a `stream` field. This was verified by
  bytecode and by the recorded request shape.

### Non-standard fields via `_additionalProperties()`

How awkward: moderately. `_additionalProperties()` returns `Map<String, JsonValue>`; every
read requires unwrapping Jackson/Optional layers (`JsonValue.asString()` returns
`Optional<String>`, `asArray()` returns `Optional<List<JsonValue>>`, nested detail objects are
another `JsonValue` map). Missing and explicit `null` both become empty `Optional`, so the
adapter cannot distinguish them (the contract does not require it).

- Streaming `delta.reasoning` (and `delta.reasoning_content`) are not modeled on
  `ChatCompletionChunk.Choice.Delta`; read from `delta._additionalProperties()`.
- Non-stream `message.reasoning_content` / `message.reasoning` and `message.reasoning_details`
  are not modeled; read from `message._additionalProperties()`. `reasoning_details[]` entries
  of `type=reasoning.summary` are joined with `"\n"`, ignoring encrypted entries.
- Note: `_additionalProperties()` is deprecated in 4.105.0 in favour of `_allProperties()`
  (declared + additional). The adapter keeps `_additionalProperties()` because the task
  explicitly asks for that mechanism; the deprecation is only a compiler warning.
- `prompt_tokens_details.cached_tokens` **is** a first-class SDK field (`cachedTokens()`), so it
  does not appear in `_additionalProperties()`. The proxy's duplicate `cached_read_tokens` does
  appear there. The adapter prefers the additional-property spelling when present and falls
  back to `cachedTokens()`. `completion_tokens_details.reasoning_tokens` is likewise first-class
  (`reasoningTokens()`); the adapter still consults additional properties first.

## C. Testing

Command (from repo root, exact command used):

```sh
./gradlew -p m0/llm/jvm/sdk test
```

Result: **32 tests, 0 failures, 0 errors, 0 skipped** — `BUILD SUCCESSFUL`.

- `SmokeTest.replays recorded stream tool call` — 1 test. Replays
  `fixtures/recorded/t1-stream-toolcall.response.sse` and asserts the parsed turn plus the
  outgoing request shape/auth header.
- `SdkConformanceTest` — 31 dynamic tests, the full shared oracle
  (`m0/llm/jvm/conformance/src`, worker W1). `pocketagent.llm.root` is set to `m0/llm` by the
  build.

| # | Case | Result |
|---:|---|---|
| 1 | rec-nonstream-toolcall | PASS |
| 2 | rec-stream-toolcall | PASS |
| 3 | rec-stream-text-after-toolresult | PASS |
| 4 | multi-toolcall | PASS |
| 5 | bad-args | PASS |
| 6 | bad-chunk | PASS |
| 7 | empty | PASS |
| 8 | no-choices | PASS |
| 9 | cut-stream | PASS |
| 10 | cut-mid-body-socket | PASS |
| 11 | unknown-stop | PASS |
| 12 | length | PASS |
| 13 | finish-without-done | PASS |
| 14 | sse-comments | PASS |
| 15 | sse-crlf | PASS |
| 16 | nonstream-text | PASS |
| 17 | nonstream-empty | PASS |
| 18 | 429-then-ok | PASS |
| 19 | 503-x3 | PASS |
| 20 | retry-after-capped | PASS |
| 21 | 400-no-retry | PASS |
| 22 | timeout-headers | PASS |
| 23 | timeout-slow-body | PASS |
| 24 | cancel-mid-stream | PASS |
| 25 | cancel-before-headers | PASS |
| 26 | redirect-not-followed | PASS |
| 27 | request-shape-image | PASS |
| 28 | usage-tail-chunk | PASS |
| 29 | nonstream-null-finish | PASS |
| 30 | tls-self-signed | PASS |
| 31 | deadline-spans-retries | PASS |

Earlier, before W1 finished `Cases.kt`, the suite failed to initialize with
`unsupported response behavior 'throttle_bytes_per_100ms:200'`. After W1 added it, the whole
suite above passed. No test was weakened, skipped or special-cased in this directory.

### Shared-runner extension (follow-up)

The coordinator authorised extending `m0/llm/jvm/conformance/src`; W1's own client was not
touched. Changes kept the runner implementation-agnostic:

- `CaseSpec.server` (default `"http"`; `"https_self_signed"` supported) and
  `Expect.completedRequestCount`.
- `ScriptedBackend.completedRequestCount` counts requests for which the HTTP request was fully
  parsed (a TLS handshake failure yields 0).
- For `"https_self_signed"` the primary `MockWebServer` is configured with `useHttps(...)` and
  a fresh self-signed certificate; the client under test is unchanged and therefore uses the
  platform default trust store. The certificate is generated with the JDK's own `keytool`
  (`SelfSignedTls.kt`) rather than `okhttp-tls`: the runner is compiled inside every consumer
  build, and adding `okhttp-tls` would force the hand-written OkHttp build to change its
  dependencies. Observable behaviour is identical: HTTPS served with a certificate the
  platform trust store rejects.
- `attempts` for non-Http errors is observed as parsed requests normally; for the TLS case it
  is observed as accepted TCP connections (`CountingServerSocketFactory`), because no HTTP
  request can be parsed after a failed handshake.
- `stop: "Unknown:"` already compared correctly; no change was needed.

### OkHttp suite run (information for W1; not modified)

Command: `./gradlew -p m0/llm/jvm/okhttp test` → 31 tests, 3 failed, 28 passed.
The three new-case failures are:

| Case | Observed |
|---|---|
| nonstream-null-finish | `Malformed: non-stream response has no finish_reason` (expected `Unknown("")`) |
| tls-self-signed | `Truncated: ... PKIX path building failed ...` (expected `LlmError.Tls`) |
| deadline-spans-retries | returned a turn (`attempts=3`, `MaxTokens`) instead of `Timeout` |

The other 28 cases passed against W1's client at this revision.

## D. Size and safety findings

- Main source (adapter): **584 lines** (`src/main/kotlin/dev/pocketagent/llm/sdk/SdkChatClient.kt`),
  plus the 88-line contract included from `../contract/src`. Tests: 9 lines
  (`SdkConformanceTest.kt`) + 86 lines (`SmokeTest.kt`).
- **Does the SDK retry on its own?** Yes by default: `ClientOptions.Builder` initializes
  `maxRetries = 2` and wraps the transport in `RetryingHttpClient`, which retries connection
  errors/timeouts/408/429/5xx and honors `Retry-After` (with its own backoff/jitter). The
  adapter disables this with `maxRetries(0)` and implements the contract policy itself, so
  `attempts` and the 2 s `Retry-After` cap are exact. Otherwise the SDK's hidden retries would
  make `attempts` wrong and could exceed 3 HTTP requests.
- **Does it follow redirects?** OkHttp's default is to follow; the SDK exposes
  `OpenAIOkHttpClient.Builder.followRedirects(boolean)`. The adapter sets it to `false`, so a
  307 becomes `UnexpectedStatusCodeException` → `LlmError.Http(307)`. The oracle's
  `redirect-not-followed` case passes and the second server receives zero requests.
- **Authorization cross-origin?** With redirects disabled there is no cross-origin follow-up,
  so the Bearer credential only goes to the configured base URL. Note the SDK itself attaches
  `Authorization: Bearer <key>` via `SecurityOptions.bearerAuth` to whatever `baseUrl` is
  configured; it does not scope credentials by host beyond that. Passing a user-controlled
  base URL therefore still ships the key to that URL by design.
- **Does it log bodies?** The SDK has `LoggingHttpClient` and a `LogLevel`; at `DEBUG` it
  writes request/response metadata and a body logging wrapper to `System.err`, and the default
  level is `LogLevel.fromEnv()` (environment variable `OPENAI_LOG`, else `OFF`). The adapter
  pins `logLevel(OFF)`, so an `OPENAI_LOG=debug` environment cannot turn body logging on for
  this client.
- **Does it swallow unknown `finish_reason`?** No. `FinishReason` is a generated value class
  with `asString()`; unknown wire values become `Value._UNKNOWN` internally but
  `asString()` preserves the raw token. `unknown-stop` returns
  `StopReason.Unknown("weird_new_reason")` and passes. The adapter still treats any value
  outside the four known ones as `Unknown`, i.e. not success.
- `finish-without-done` and `sse-comments` pass: the SDK's SSE handler tolerates comments,
  keep-alives, CRLF and a missing `[DONE]`; a `finish_reason` is sufficient for success.
- `no-choices` passes: the SDK does not reject a chunk with missing `created`/`model`/`object`
  (only required members actually accessed are validated), so the adapter can classify it as
  `LlmError.Empty`.
- Whole-call deadline: `deadline-spans-retries` passes because the adapter computes one
  deadline for all attempts and uses each attempt's remaining budget as the SDK request
  timeout; the SDK's own retry logic is disabled, so it cannot spend time behind the
  adapter's back.
- The SDK's blocking streaming API has no explicit cancel handle. The adapter's thread-local
  OkHttp `Call` capture plus `StreamResponse.close()` is what makes the contract's
  `cancel-before-headers` (≤500 ms after cancel) pass. This is an adapter workaround, not an
  SDK guarantee; if the SDK switches to `enqueue`/virtual threads internally, cancellation
  will need to be revisited.
- Kotlin compatibility: the SDK was compiled against Kotlin 1.8.0/1.8.20; this build's
  Kotlin 2.3.0 stdlib is binary-compatible for the exercised paths, but the dependency tree
  shows Gradle upgrading `kotlin-stdlib-jdk8` to 1.9.10 and `kotlin-stdlib` to 2.3.0.
- Maven Central's `openai-java` aggregator is an empty jar; consumers need
  `openai-java-client-okhttp` (or another client transport) explicitly if they do not use the
  aggregator's POM dependencies.

## Oracle concerns

None. No case or contract file in `m0/llm/jvm/contract` or `m0/llm/jvm/conformance` was
modified; the shared runner was extended only as authorised by the follow-up task.
