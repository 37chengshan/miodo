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
| `src/main/kotlin/dev/pocketagent/llm/okhttp/OkHttpChatClient.kt` (impl + `RequestJson`) | 987 |
| `src/main/kotlin/dev/pocketagent/llm/okhttp/StrictJson.kt` (strict RFC 8259 validator) | 201 |
| `../contract/src/dev/pocketagent/llm/ChatClient.kt` (contract, included verbatim) | 103 |
| test entry point `OkHttpConformanceTest.kt` | 9 |

## Design decisions / judgment calls

1. **One daemon worker thread per call.** `start()` starts it; `await()` blocks on a latch and
   decides under a lock shared with `cancel()`, re-checking the cancel flag immediately before
   returning a Turn and converting a published error to `Cancelled` when the flag was set.
   `cancel()` is idempotent and its first statement is the `compareAndSet` (its linearization
   point); it also calls `Call.cancel()`, interrupts the worker (aborting retry sleeps), and joins
   the worker for up to 1 s so threads/sockets are released. Interrupting a thread blocked in
   `await()` counts as `cancel()`.
2. **Deadline** = `ChatRequest.timeoutMs` is a *whole-call* budget measured in `PendingCall`'s
   constructor, i.e. from `start()` with request serialization included. It covers every attempt,
   the back-offs between them, and each response body. Each attempt's OkHttp call timeout is set
   (via `Call.timeout()`) to the *remaining* budget; before sleeping a retry back-off the client
   checks that the remaining budget can cover it and otherwise fails with `Timeout` instead of
   sleeping. The deadline is re-checked before a parsed Turn is published. The default client
   disables connect/read/write timeouts so this deadline governs instead of OkHttp's 10 s defaults.
3. **Redirects** are disabled at the client level *and* per call; the `Authorization` header is only
   ever attached to the configured URL.
4. **Retry** exactly per `RetryPolicy`: 429/500/502/503/504 before any 2xx byte, max 3 attempts,
   `Retry-After` parsed strictly as a non-negative integer number of seconds (digits only; 0 =
   immediate; HTTP-dates, negatives, other syntax and overflow fall back to the default), capped at
   2 s, else 200 ms then 400 ms. 408 is not retried. Non-2xx bodies are read (capped) into
   `LlmError.Http.body`. Parse failures and transport failures are never retried. Transport retries
   are disabled (`retryOnConnectionFailure(false)`) and OkHttp's own 503 + `Retry-After: 0` follow-up
   is suppressed by a network interceptor (see 15), so `attempts` equals the requests that reached
   the server.
5. **Error mapping**: the cancel flag is checked before mapping any exception, so cancellation wins;
   `InterruptedIOException` (incl. call timeout) → `Timeout`; an `SSLException` or
   `GeneralSecurityException` anywhere in the cause chain → `Tls` (handshake/certificate failure,
   never retried, never downgraded); any other I/O failure → `Truncated` (the contract has no
   generic "network" type, and it is a connection drop before a finish_reason).
6. **SSE**: hand-rolled at the byte level (`SseLineReader`): strict UTF-8 decoder with
   `CodingErrorAction.REPORT`, CR/LF/CRLF terminators; `data:` lines accumulate into an event that is
   dispatched on a blank line; `:` comments and other fields are ignored; `[DONE]` ends the stream.
   Multi-byte characters split across network flushes decode correctly (lines are decoded only when
   complete). A socket drop *after* a finish_reason is a success, before one it is `Truncated`.
   Limits: 1 MiB per line and 8 MiB per body, both enforced while reading.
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
10. **Tool calls**: stream fragments are merged by `index` into a `TreeMap` (index order). Every
    fragment must carry an integer `index >= 0` (missing/negative/non-integer → `Malformed`).
    `id`/`name` are strings; a non-empty value may appear once per index and a different later value
    is `Malformed` (repeats of the same value and empty/null values are tolerated). `arguments`
    fragments must be strings and are concatenated under a 64 KiB byte cap; the assembled text is
    validated by `StrictJson` as exactly one JSON object. Duplicate ids across calls are
    `Malformed`. Only choice `index == 0` is assembled into the single `Turn`.
11. **Request JSON**: single text part → `content` string; otherwise a content-part array with
    `data:<mime>;base64,` image URLs (`java.util.Base64`; the app is minSdk 34). Assistant reasoning
    is never replayed. `parametersJsonSchema` is parsed into an object; an invalid schema surfaces
    as `Malformed` through `await()`.
12. **Cancellation timing observed**: `cancel()` → `await()` throws in <1 ms; the 200-iteration
    cancel race passes with the Turn-or-Cancelled invariant and no leaked `pocket-agent-llm-call`
    threads.
13. **Strict field types** (no optString coercion): `content`, `reasoning`/`reasoning_content`,
    `finish_reason`, `id`, `name` and `arguments` must be strings (or null/absent where the field is
    optional); tool-call/choice `index` and usage numbers must be integers; any other type is
    `Malformed`.
14. **Arguments validator** (`StrictJson.kt`): a small recursive-descent RFC 8259 scanner (no value
    tree, depth limit 128) that accepts exactly one complete JSON object and rejects trailing data,
    duplicate keys (including escaped spellings), single quotes, unquoted keys, comments, trailing
    commas, leading zeros, `NaN`/`Infinity`, bad escapes and raw control characters. It is
    independent of org.json, so JVM and Android behaviour is identical.
15. **OkHttp's own 503 follow-up is suppressed**: `RetryAndFollowUpInterceptor` re-sends a request
    that gets `503` with `Retry-After: 0`, which would add a hidden request and make `attempts`
    disagree with the contract. A network interceptor (which runs before that decision) moves the
    header to `X-M0D-Retry-After`; the client's retry policy reads it from there and owns the retry.
16. **RouteDatabase isolation**: OkHttp copies its per-client RouteDatabase into clients derived with
    `newBuilder()`. A connect cancelled mid-flight marks that route failed, and with
    `retryOnConnectionFailure(false)` a postponed route is never retried, so later calls to a
    multi-address host (e.g. `localhost` → 127.0.0.1 + ::1) would try only the other address and
    fail. Passing an identity-different delegating `ProxySelector` makes each per-call client create
    a fresh RouteDatabase while preserving the caller's proxy selection exactly.
17. **Whole envelopes are strict too** (v4): every SSE `data:` payload and every non-stream body is
    validated with `StrictJson.requireDocument` (exactly one complete JSON value, strict syntax, no
    duplicate keys) *before* it reaches org.json. Arguments keep using `requireObject` (the root
    must be an object).
18. **Transport details**: `Content-Type: application/json` (exact), POST to `<base>/chat/completions`,
    `Authorization: Bearer <key>` only to the resolved endpoint, redirects disabled, no transport
    retries; `attempts` counts the requests that reached the server.

## Result (v4 oracle, 60 cases)

`./gradlew -p m0/llm/jvm/okhttp test --rerun-tasks` → **60 dynamic tests, 60 passed, 0 failed**
(test XML: `tests=60 failures=0 errors=0 skipped=0`), including the five v4 envelope cases:

| v4 case | Result |
|---|---|
| v4-nonstream-trailing-garbage | PASS (`Malformed`) |
| v4-nonstream-duplicate-key | PASS (`Malformed`) |
| v4-nonstream-single-quoted | PASS (`Malformed`) |
| v4-sse-event-trailing-garbage | PASS (`Malformed`) |
| v4-sse-event-duplicate-key | PASS (`Malformed`) |

The same five cases also pass on the R8-minified Android release APK via the `m0/llm/apk-size`
`verify` flavor (22/22 replay cases), see that directory's NOTES.

New v3 cases:

| Case | Result |
|---|---|
| v3-tool-id-changes | PASS (`Malformed`: id "a" → "b") |
| v3-duplicate-tool-id | PASS (`Malformed`: two calls share id "a") |
| v3-negative-index | PASS (`Malformed`: index −1) |
| v3-missing-index | PASS (`Malformed`: fragment without index) |
| v3-late-error-envelope | PASS (`Malformed`: error object after finish) |
| v3-delta-after-finish | PASS (`Malformed`: content delta after finish) |
| v3-wrong-type-content | PASS (`Malformed`: `content: []`) |
| v3-object-arguments | PASS (`Malformed`: arguments is an object) |
| v3-trailing-garbage-args | PASS (`Malformed`: trailing data) |
| v3-duplicate-key-args | PASS (`Malformed`: duplicate key) |
| v3-lenient-json-args | PASS (`Malformed`: `{ref: 'x' /* c */}`) |
| v3-invalid-utf8 | PASS (`Malformed`: raw 0xFF) |
| v3-oversized-line | PASS (`Malformed` at the 1 MiB line cap) |
| v3-oversized-args | PASS (`Malformed` at the 64 KiB arguments cap) |
| v3-utf8-split-bytes | PASS (1-byte flushes, text `搜😀`) |
| v3-finish-then-socket-drop | PASS (drop after finish = success) |
| v3-408-not-retried | PASS (`Http(408)`, attempts 1, requestCount 1) |
| v3-503-retry-after-zero | PASS (attempts 2, requestCount 2, < 500 ms) |
| v3-retry-after-http-date | PASS (attempts 2, default 200 ms back-off) |
| v3-retry-after-negative | PASS (attempts 2, default back-off) |
| v3-retry-after-overflow | PASS (attempts 2, default back-off) |
| v3-interrupt-await | PASS (`Cancelled` ≤ 500 ms, later awaits `Cancelled`, no worker threads) |
| v3-cancel-races-completion | PASS (200 iterations, Turn-or-Cancelled, no leaks) |
| v3-double-cancel-and-multi-await | PASS (double cancel + 3 awaits, all `Cancelled`) |

The 27 v1 cases and the 4 T3 additions (`usage-tail-chunk`, `nonstream-null-finish`,
`tls-self-signed`, `deadline-spans-retries`) stay green; the earlier measurements are unchanged
(e.g. TLS `Tls` in 46 ms, `deadline-spans-retries` `Timeout` at 1009 ms).

## Limits of this spike

* `Content-Type` of responses is not consulted (`ChatRequest.stream` decides); no gzip/HTTP-2
  specifics exercised (MockWebServer serves HTTP/1.1 plain).
* `Retry-After` as an HTTP-date intentionally falls back to the default back-off (tested by
  `v3-retry-after-http-date`).
* Reasoning is intentionally dropped from replayed assistant turns (contract, not an oversight).
* `StrictJson` validates arguments only; they are still passed through as the server's raw text.
* The RouteDatabase isolation relies on OkHttp 4.12 invalidating its route database when the
  `ProxySelector` identity changes; the cancel-race case is the regression test for it.
* `v3-cancel-races-completion` compares the probe's post-`await()` timestamp with the moment
  `cancel()` was invoked, so a Turn returned just before that moment can be timestamped after it. A
  local 20k-iteration stress harness showed ~0.01% such measurements per iteration (2-4 in 20k),
  unchanged by adding a spin before the return, i.e. the residual is the probe's measurement window;
  the client keeps the publication path lock-free and re-checks the flag immediately before
  returning, which brought the rate down ~10× from the initial implementation.
