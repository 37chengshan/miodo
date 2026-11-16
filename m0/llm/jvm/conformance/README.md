# Shared M0-D conformance runner

`dev.pocketagent.llm.conformance` is consumed as a **test source dir** by every implementation
build (the OkHttp spike and the official-SDK spike). It is not a Gradle project of its own and
never edits the oracle.

## Wiring a build

```kotlin
sourceSets.test { kotlin.srcDir("../conformance/src") }

tasks.test {
    useJUnitPlatform()
    systemProperty("pocketagent.llm.root", file("../..").canonicalPath) // <repo>/m0/llm
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")
    testImplementation("org.json:json:20250517")
}
```

```kotlin
class MyConformanceTest : ConformanceSuite() {
    override fun client(baseUrl: String, apiKey: String) = MyClient(baseUrl, apiKey)
}
```

The runner reads `<pocketagent.llm.root>/jvm/conformance/cases.json` and fixtures from
`<pocketagent.llm.root>/fixtures/` (paths inside cases.json are relative to `fixtures/`).

## What it does per case

* One `DynamicTest` per `cases` entry, in file order, named by case id.
* A fresh `MockWebServer` per case; `client(baseUrl, "test-key")` gets that server's `/v1/` URL.
  A non-blocking `Dispatcher` replays `responses` in order, so an implementation that makes extra
  requests fails fast with a 500 instead of hanging on an empty queue.
* Behaviours: `disconnect_after_bytes:N` (writes N body bytes, declares the full `Content-Length`,
  then closes the socket), `delay_headers_ms:N`, `throttle_bytes_per_100ms:N`.
* A second `MockWebServer` serves the `OTHER_SERVER/...` placeholder in a `Location` header;
  `otherServerRequestCount` proves redirects are not followed.
* Request checks: `authHeader`, `requestCount`, `requestBody` shapes (semantic JSON comparison,
  key order ignored; key order in arrays preserved). `REQ_TWO_TURN_SHAPE` allows exactly the
  differences cases.json lists: assistant without `reasoning`, assistant `content` null or absent,
  `tool_choice` absent or `"auto"`. `REQ_IMAGE_SHAPE` checks the text part then the
  `data:image/jpeg;base64,` part (`detail` is the only extra key allowed).
* Timing: `minElapsedMs` / `maxElapsedMs` cover `start()` → `await()` returning; after
  `cancelAfterMs`, `maxMsAfterCancel` covers `cancel()` returning → `await()` throwing.
* `attempts` on a non-`Http` `LlmError` is observed as the server's request count, because only
  `LlmError.Http` carries an `attempts` field in the contract.

`await()` runs on a watchdog thread (30 s normally, 5 s after cancel) so a hung implementation
fails instead of hanging the suite.
