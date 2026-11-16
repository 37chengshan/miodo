# M0-D: hand-written OkHttp ChatClient — spike notes

Standalone build, **not** part of the root Gradle build. Contract and conformance oracle are
included, never edited.

```
./gradlew -p m0/llm/jvm/okhttp test      # from the repo root
```

## Dependencies (pinned)

| Scope | Artifact | Version | License | Size (unminified jar) |
|---|---|---|---|---|
| runtime | `com.squareup.okhttp3:okhttp` | 4.12.1 | Apache-2.0 | 773 KB |
| runtime (transitive) | `com.squareup.okio:okio-jvm` | 3.6.0 | Apache-2.0 | 351 KB |
| runtime (transitive) | `org.jetbrains.kotlin:kotlin-stdlib` | 1.8.21 (via okhttp) | Apache-2.0 | 1631 KB (already in the app) |
| JSON | `org.json:json` | 20250517 | JSON License | 81 KB — **dev/test only** |
| test | `com.squareup.okhttp3:mockwebserver` | 4.12.1 | Apache-2.0 | — |
| test | `org.junit.jupiter:junit-jupiter` | 5.11.4 | EPL-2.0 | — |

### Why org.json instead of kotlinx-serialization-json

* On Android, `org.json` **is the framework** (AOSP `libcore`, Apache-2.0). Shipping the client
  adds **0 bytes** for JSON: the runtime uses `android.jar`, so `org.json:json` is
  `compileOnly` in main and `testImplementation` only. The JSON-License Maven artifact is used by
  developers' JVM tests and is never distributed in the APK.
* kotlinx-serialization would add the `-json` (272 KB) + `-core` (390 KB) jars, the Kotlin compiler
  plugin, and keep-rules pressure for generated serializers.
* R8 shrinks OkHttp/Okio to the used subset (the jars above are unminified upper bounds); org.json
  needs no keep rules beyond the framework's own.

`org.json`'s API is enough here: build the request tree, read chunks, semantic compare in tests.
On a plain JVM (no Android framework) the client needs `org.json:json` at runtime; `build.gradle.kts`
expresses that as `compileOnly` + test runtime.

## Main sources: LOC

| File | LOC |
|---|---|
| `src/main/kotlin/dev/pocketagent/llm/okhttp/OkHttpChatClient.kt` (impl + `RequestJson`) | 587 |
| `../contract/src/dev/pocketagent/llm/ChatClient.kt` (contract, included verbatim) | 91 |
| test entry point `OkHttpConformanceTest.kt` | 9 |

## Design decisions / judgment calls

1. **One daemon worker thread per call.** `start()` starts it; `await()` joins it; `cancel()` sets a
   flag, calls `Call.cancel()` **and** interrupts the worker (so retry back-off sleeps abort too).
   The cancelled flag wins over any error, guaranteeing `LlmError.Cancelled`.
2. **Deadline** = `ChatRequest.timeoutMs` is a *whole-call* budget covering every attempt, the
   back-offs between them, and each response body. Each attempt's OkHttp call timeout is set (via
   `Call.timeout()`) to the *remaining* budget; before sleeping a retry back-off the client checks
   that the remaining budget can cover it and otherwise fails with `Timeout` instead of sleeping.
   The default client disables connect/read/write timeouts so this deadline governs instead of
   OkHttp's 10 s defaults. `http.newBuilder()` keeps the shared pool/dispatcher.
3. **Redirects** are disabled at the client level *and* per call; the `Authorization` header is only
   ever attached to the configured URL.
4. **Retry** exactly per `RetryPolicy`: 429/500/502/503/504 before any 2xx byte, max 3 attempts,
   `Retry-After` in whole seconds capped at 2 s, else 200 ms then 400 ms. Non-2xx bodies are read
   fully into `LlmError.Http.body`. Parse failures are never retried.
5. **Error mapping**: cancel flag → `Cancelled`; `InterruptedIOException` (incl. call timeout) →
   `Timeout`; an `SSLException` or `GeneralSecurityException` anywhere in the cause chain →
   `Tls` (handshake/certificate failure, e.g. `SSLHandshakeException: PKIX path building failed…`,
   never retried, never downgraded); any other I/O failure → `Truncated` (the contract has no
   generic "network" type, and it is literally a connection drop before a finish_reason).
6. **SSE**: hand-rolled. `data:` lines accumulate into an event which is dispatched on a blank line;
   `:` comments and other fields are ignored; CRLF/LF both handled (`BufferedReader.readLine`);
   `[DONE]` ends the stream; EOF after a finish_reason is a normal end (no `[DONE]` required).
7. **Empty vs Truncated**: finish_reason seen with no text/reasoning/tool calls → `Empty`; EOF with
   no finish_reason → `Truncated`, except a stream that never contained any choice object → `Empty`
   (cases.json: "or no choices at all").
8. **Non-stream**: content may be a string or null; reasoning comes from `reasoning`,
   `reasoning_content`, else `reasoning_details[].summary` joined by `\n`; a missing/null
   `finish_reason` becomes `StopReason.Unknown("")` (contract: the payload is usable but callers
   must not treat it as success); no content, reasoning or tool calls at all is `Empty`.
9. **Usage**: `prompt_tokens`, `completion_tokens`, `prompt_tokens_details.cached_tokens`
   (fallback `cached_read_tokens`), `completion_tokens_details.reasoning_tokens`; missing numbers
   default to 0, a missing usage object yields `usage = null`. Stream usage is taken from the finish
   chunk *and* from a trailing `choices: []` chunk (standard include_usage form).
10. **Tool calls**: stream fragments are merged by `index` into a `TreeMap` (index order);
    `id`/`name` take the first non-null value; arguments are concatenated and must parse as a JSON
    *object* (`Malformed` otherwise). Only choice `index == 0` is assembled into the single `Turn`.
11. **Request JSON**: single text part → `content` string; otherwise a content-part array with
    `data:<mime>;base64,` image URLs (`java.util.Base64`; the app is minSdk 34). Assistant reasoning
    is never replayed. `parametersJsonSchema` is parsed into an object; an invalid schema surfaces
    as `Malformed` through `await()`.
12. **Cancellation timing observed**: `cancel()` → `await()` throws in <1 ms in both cancel cases.

## Result (extended oracle, 31 cases)

`./gradlew -p m0/llm/jvm/okhttp test --rerun-tasks` → **31 dynamic tests, 31 passed, 0 failed**
(test XML: `tests=31 failures=0 errors=0 skipped=0`).

The shared runner also stays green for the SDK implementation (W2):
`./gradlew -p m0/llm/jvm/sdk test --rerun-tasks` → `SdkConformanceTest` **31/31** + `SmokeTest` 1/1.

Fresh measurements for the new / timing-sensitive cases:

* `deadline-spans-retries`: `Timeout` after **1009 ms** (oracle bound 1600 ms). Attempt 1 gets a 503
  after 600 ms, the 200 ms back-off fits the remaining budget, attempt 2 is capped by the remaining
  ~200 ms. Per-attempt timeouts (the old behaviour) would have completed a third attempt instead.
* `tls-self-signed`: `LlmError.Tls` after **46 ms**, detail
  `SSLHandshakeException: (certificate_unknown) PKIX path building failed …`; 1 accepted TCP
  connection, 0 completed HTTP requests — i.e. no retry and no downgrade.
* `nonstream-null-finish`: `Unknown:` with the payload text kept.
* `usage-tail-chunk`: usage read from the trailing `choices: []` chunk.

| Case | Result |
|---|---|
| rec-nonstream-toolcall | PASS |
| rec-stream-toolcall | PASS |
| rec-stream-text-after-toolresult | PASS |
| multi-toolcall | PASS |
| bad-args | PASS |
| bad-chunk | PASS |
| empty | PASS |
| no-choices | PASS |
| cut-stream | PASS |
| cut-mid-body-socket | PASS (observed `unexpected end of stream`) |
| unknown-stop | PASS |
| length | PASS |
| finish-without-done | PASS |
| sse-comments | PASS |
| sse-crlf | PASS |
| nonstream-text | PASS |
| nonstream-empty | PASS |
| 429-then-ok | PASS (2 attempts, 1 s Retry-After honoured) |
| 503-x3 | PASS (3 attempts, 200+400 ms back-off) |
| retry-after-capped | PASS (Retry-After 120 s capped at 2 s) |
| 400-no-retry | PASS |
| timeout-headers | PASS (1 s deadline, headers after 3 s) |
| timeout-slow-body | PASS (1 s deadline, throttled body) |
| cancel-mid-stream | PASS (await threw immediately after cancel) |
| cancel-before-headers | PASS (await threw immediately after cancel) |
| redirect-not-followed | PASS (0 requests to the second server) |
| request-shape-image | PASS |
| usage-tail-chunk | PASS (usage from the trailing `choices: []` chunk) |
| nonstream-null-finish | PASS (`Unknown:` with text) |
| tls-self-signed | PASS (`Tls` in 46 ms, 1 TCP connection, 0 completed requests) |
| deadline-spans-retries | PASS (`Timeout` in 1009 ms ≤ 1600 ms bound) |

## Limits of this spike

* `Content-Type` of responses is not consulted (`ChatRequest.stream` decides); no gzip/HTTP-2
  specifics exercised (MockWebServer serves HTTP/1.1 plain).
* `Retry-After` as an HTTP-date falls back to the 200/400 ms back-off (not covered by the oracle).
* Reasoning is intentionally dropped from replayed assistant turns (contract, not an oversight).
