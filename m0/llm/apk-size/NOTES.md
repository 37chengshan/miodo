# W3 — what each ChatClient costs in a real R8 release APK

Standalone Android build in `m0/llm/apk-size/` (own settings file; not part of the root build).
Same contract/oracle as W1, included in place (no copies). One app module, three product flavors:

* `baseline` — no LLM client (size floor),
* `okhttp` — `OkHttpChatClient` + contract (`m0/llm/jvm/okhttp`, okhttp 4.12.1),
* `sdk` — `SdkChatClient` + contract (`m0/llm/jvm/sdk`, `com.openai:openai-java:4.105.0`).

Versions: AGP 9.2.1, Kotlin 2.3.0 (AGP built-in Kotlin, pinned through
`org.jetbrains.kotlin.plugin.compose` like the root build), compileSdk 37, minSdk 34, targetSdk 37,
JDK 17. Release: `isMinifyEnabled=true`, `isShrinkResources=true`,
`proguard-android-optimize.txt`, signed with the debug keystore.

## 1. Sizes (release, minified, signed)

| flavor | APK bytes | dex files | dex bytes | dex methods | dex classes | Δ APK vs baseline | Δ dex | Δ methods | Δ classes |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| baseline | 23,518 | 1 | 3,128 | 24 | 3 | — | — | — | — |
| okhttp | 281,209 | 1 | 218,944 | 1,508 | 229 | +257,691 (11.96×) | +215,816 | +1,484 | +226 |
| sdk | 15,425,019 | 2 | 15,151,392 | 120,835 | 23,876 | +15,401,501 (655.9×) | +15,148,264 | +120,811 | +23,873 |

`sdk` minus `okhttp`: +15,143,810 APK bytes, +14,932,448 dex bytes, +119,327 methods.
Dex entries are stored **uncompressed** (AGP default at minSdk 28+), so APK ≈ dex + fixed resources.

Non-dex payload, measured with `unzip -v` (compressed / uncompressed bytes):

| entry | which flavors | compressed | uncompressed |
|---|---|---:|---:|
| `classes*.dex` | all | = dex bytes | = dex bytes |
| `META-INF/native-image/reflect-config.json` | sdk | 201,923 | 5,309,471 |
| `META-INF/native-image/*.json` (jni/proxy/resource/… ) | sdk | 2,412 | 11,607 |
| `okhttp3/internal/publicsuffix/publicsuffixes.gz` | okhttp, sdk | 41,409 | 41,394 |
| `kotlin/*.kotlin_builtins` | all | ~12,200 | ~53,000 |
| `AndroidManifest.xml` + `resources.arsc` + signing block | all | ~6,000 | — |

The 5.3 MB (204 KB compressed) `META-INF/native-image/reflect-config.json` is **dead GraalVM
metadata** shipped inside `openai-java-core`; Android never reads it. Excluding
`META-INF/native-image/**` in `packaging.resources` would remove it (not applied here, so the table
above is the as-shipped default; the entry sizes are measured).

## 2. R8 keep rules

**Manual rules added by this spike: none.** `proguard-rules.pro` contains only comments for all
three flavors.

The build did not print any missing-class/R8 warning, and AGP produced no `missing_rules.txt`.
The libraries' own consumer rules (auto-applied from `META-INF/proguard/`) were enough:

| source artifact | rule file | auto-applied to |
|---|---|---|
| `com.squareup.okhttp3:okhttp:4.12.1` | `META-INF/proguard/okhttp3.pro` | okhttp, sdk |
| `com.openai:openai-java-core:4.105.0` | `META-INF/proguard/openai-java-core.pro` | sdk |
| `com.openai:openai-java-core:4.105.0` | `META-INF/proguard/castiron-legacy-models.pro` | sdk |
| `org.jetbrains.kotlin:kotlin-reflect:1.8.20` (via jackson-module-kotlin) | `META-INF/com.android.tools/r8-from-1.6.0/kotlin-reflect.pro` | sdk |

What they do (verbatim highlights, from `build/outputs/mapping/*/configuration.txt`):

```proguard
# okhttp3.pro (okhttp): javadoc/animal-sniffer opt-outs + one name keep
-dontwarn javax.annotation.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# openai-java-core.pro (openai-java-core): Jackson + Kotlin metadata + model keeps
-keepattributes Exceptions,InnerClasses,Signature,Deprecated,*Annotation*
-keep class kotlin.reflect.** { *; }
-keep class kotlin.Metadata { *; }
-keep class com.openai.models.chat.completions.ChatCompletion { *; }
-keep class com.openai.models.completions.CompletionUsage { *; }
-keep @interface com.openai.core.ExcludeMissing { *; }
-keep class com.fasterxml.jackson.core.type.TypeReference { *; }
-keep @com.fasterxml.jackson.databind.annotation.JsonSerialize class com.openai.** { *; }
-keep @com.fasterxml.jackson.databind.annotation.JsonDeserialize class com.openai.** { *; }
-keepclassmembers class com.openai.** { <init>(...); @com.fasterxml.jackson.annotation.* *; }
```

Cost of these rules is visible in the R8 seeds:

| flavor | unique seed classes | top packages |
|---|---:|---|
| okhttp | 5 | 3 OkHttp enums (`values/valueOf`), `PublicSuffixDatabase`, `MainActivity` |
| sdk | 22,328 | 17,017 `com.openai.models`, 2,853 `com.openai.services`, 1,896 `kotlin.reflect.jvm`, 95 `com.fasterxml.jackson` |

Kept classes after shrinking: okhttp 229, sdk 23,876 (mapping.txt). In other words the SDK's
conservative consumer rules (annotation keeps + `-keepclassmembers class com.openai.**`) preserve
almost the whole generated model catalog and all of `kotlin-reflect`; that is the 15 MB.

## 3. Runtime proof on the emulator (release, minified)

AVD `xiaopiao-phone-4` (API 34, arm64), booted headless; physical phone was not connected/touched:

```sh
emulator -avd xiaopiao-phone-4 -no-window -no-snapshot-save -no-audio -no-boot-anim -port 5554
adb -s emulator-5554 reverse tcp:10100 tcp:10100    # see §4 for why
```

Each APK: `adb install -r`, `logcat -c`, `am start`, wait for `runner-end`, dump `M0D:*`. The
Activity does one real stream call and then one non-stream call, with a tool definition.

### baseline — works

```
I/M0D: activity-create pid=5194 sdk=34 endpoint=http://10.0.2.2:10100/v1/
I/M0D: runner-start
I/M0D: baseline: no LLM client linked in this flavor (endpoint … ignored)
I/M0D: runner-end
```

### okhttp — default endpoint (spec) vs proxy guard

The coordinator-specified endpoint is the app default. It reaches the proxy but OCX rejects the
`Host: 10.0.2.2:10100` header (its cross-origin guard); the app logs the exact body:

```
I/M0D: endpoint=http://10.0.2.2:10100/v1/ model=Opendsign/deepseek-v4.1-flash-eco
I/M0D: stream ERR Http: HTTP 403 body='{"error":{"message":"cross-origin data-plane request blocked","type":"invalid_request_error","code":"origin_rejected"}}'
I/M0D: nonstream ERR Http: HTTP 403 body='…origin_rejected…'
```

(0 model calls; this also proves cleartext + HTTP + error-body reading work in the minified build.)

### okhttp — real calls, works

Runtime overrides: `--es endpoint http://127.0.0.1:10100/v1/ --es model commandcode/deepseek/deepseek-v4.1-flash`
(see §4):

```
I/M0D: client=OkHttpChatClient endpoint=http://127.0.0.1:10100/v1/ model=commandcode/deepseek/deepseek-v4.1-flash
I/M0D: stream OK stop=EndTurn tools=[none] usage=(in=331,out=3,cached=0,reasoning=0) attempts=1 textLen=4 reasoningLen=-1 elapsedMs=1404
I/M0D: nonstream OK stop=EndTurn tools=[none] usage=(in=331,out=16,cached=256,reasoning=13) attempts=1 textLen=4 reasoningLen=48 elapsedMs=1942
I/M0D: runner-end
```

### sdk — works

```
I/M0D: client=SdkChatClient endpoint=http://127.0.0.1:10100/v1/ model=commandcode/deepseek/deepseek-v4.1-flash
I/M0D: stream OK stop=EndTurn tools=[none] usage=(in=331,out=3,cached=256,reasoning=0) attempts=1 textLen=4 reasoningLen=-1 elapsedMs=2714
I/M0D: nonstream OK stop=EndTurn tools=[none] usage=(in=331,out=14,cached=256,reasoning=11) attempts=1 textLen=4 reasoningLen=39 elapsedMs=1721
I/M0D: runner-end
```

No `AndroidRuntime` crash in any run. 4 real model calls total (2 per client), within the limit of 6.
`textLen=4` is `pong`. R8 renames exception classes (`javaClass.simpleName` prints `c4`), so the
harness logs the contract's stable error names instead.

## 4. Environment findings and deviations (not oracle/code problems)

1. **OCX blocks `Host: 10.0.2.2`.** The proxy answers `403 {"code":"origin_rejected"}` to any
   data-plane request whose Host is not `127.0.0.1`/`localhost` (anti-DNS-rebinding guard). So the
   literal `http://10.0.2.2:10100/v1/` endpoint cannot complete a call here. Workaround used for
   verification only: `adb reverse tcp:10100 tcp:10100` + the app's test-only
   `--es endpoint http://127.0.0.1:10100/v1/` (the built-in default remains the specified
   10.0.2.2 URL; `network_security_config.xml` allows cleartext for the two loopback aliases only).
2. **The specified model has no credits.** `Opendsign/deepseek-v4.1-flash-eco` (provider `vela`)
   returns `402 {"message":"The provider account has no remaining quota or credits."}` — again 0
   model calls. The proof run used the funded DeepSeek route
   `commandcode/deepseek/deepseek-v4.1-flash` via the test-only `--es model` override.
3. **The contract/oracle changed mid-task** (`ChatClient.kt` mtime 00:48): `LlmError.Tls` was added,
   cases.json grew 27 → 31 (`usage-tail-chunk`, `nonstream-null-finish`, `tls-self-signed`,
   `deadline-spans-retries`), and new expectation fields `server`/`completedRequestCount` appeared.
   Nothing was changed here. Follow-up for W1/W2: `OkHttpChatClient` currently maps TLS failures to
   `Truncated`, not `Tls`, and the shared runner does not understand the new fields; the Flavor
   `okhttp` APK therefore includes the pre-change client.

## 5. Exact commands

```sh
# build (from repo root)
./gradlew -p m0/llm/apk-size assembleBaselineRelease assembleOkhttpRelease assembleSdkRelease

# per-flavor measurements
APK=m0/llm/apk-size/build/outputs/apk/<flavor>/release/m0-llm-apk-size-<flavor>-release.apk
stat -f%z "$APK"
unzip -l "$APK" | grep classes          # or unzip -v for compressed sizes
D=~/Library/Android/sdk/build-tools/36.0.0/dexdump
# per classes*.dex:      $D -f classes.dex | grep -E 'method_ids_size|class_defs_size'
# merged rules:          build/outputs/mapping/<flavor>Release/configuration.txt
# seeds / kept classes:  build/outputs/mapping/<flavor>Release/{seeds.txt,mapping.txt}

# emulator run
adb -s emulator-5554 reverse tcp:10100 tcp:10100
adb -s emulator-5554 install -r "$APK"
adb -s emulator-5554 logcat -c
adb -s emulator-5554 shell am start -n dev.pocketagent.apksize/.MainActivity \
  --es endpoint http://127.0.0.1:10100/v1/ --es model commandcode/deepseek/deepseek-v4.1-flash
adb -s emulator-5554 logcat -d -v time -s 'M0D:*' 'AndroidRuntime:E'
adb -s emulator-5554 emu kill
```

Build artifacts are under `m0/llm/apk-size/build/` (git-ignored). The app id is
`dev.pocketagent.apksize` for all three flavors (installed one at a time, uninstalled in between).

## 6. Caveats

* One ABI, no native libraries in any flavor; all deltas are Java/Kotlin dex + Java resources.
* `isShrinkResources=true` had nothing to remove (only a string + the NSC XML + boot theme).
* No baseline profile / startup optimization in this spike; timings above are wall-clock on the
  emulator, not benchmarks.
* The runtime proof used runtime overrides for endpoint/model (defaults stay as specified); the
  APKs measured in §1 are exactly the APKs that were installed and run.

## v3 rebuild (T4b, 2026-11-16)

Branch `loop/m0d`, HEAD `ca20287dec95566558ced97d450d94285008c2aa`
("m0-d: OkHttp client passes oracle v3 (55/55); T8 pixel-coordinate grounding").

Clean rebuild of the measured flavors:
`./gradlew -p m0/llm/apk-size clean assembleBaselineRelease assembleOkhttpRelease`
(AGP 9.2.1, Kotlin 2.3.0, R8 + shrinkResources, debug signing). Rebuilding again after adding the
unmeasured `verify` flavor produced the same sizes and hashes, i.e. that flavor does not affect them.

| flavor | APK bytes | sha256 | classes*.dex bytes |
|---|---:|---|---:|
| baseline | 23,518 | `2264d4862254ce7dfd9e61fa47937fd09546c785deb1cf61f7bc778f6960b68c` | 3,128 |
| okhttp (v3 client) | 286,281 | `06697a12bff87d30f7910d00ef6e07d8d71d54c8f84578add9b1ede460e2e966` | 224,016 |

okhttp-vs-baseline delta: +262,763 APK bytes, +220,888 dex bytes. The W3 table above
(281,209 / 218,944) was measured with the pre-v3 client; this rebuild is the current HEAD.
Signing makes byte-identical APK hashes across separate builds non-guaranteed; the sizes and dex
bytes are stable (the clean rebuild and the post-verify incremental rebuild agree on both).

### In-app oracle replay on Android's org.json (release, R8-minified)

A fourth, **unmeasured** flavor `verify` packages `cases.json` + `fixtures/` as read-only assets and
replays the JSON/tool-call cases in-process: `VerifyActivity` starts an in-app `MockWebServer` on
127.0.0.1 (cleartext for that host is already allowed by the NSC) and drives the real minified
`OkHttpChatClient`, comparing against `cases.json` (turn fields, error type, code/body, attempts,
requestCount and the `REQ_TWO_TURN_SHAPE` request body). The flavor's APK is
`assembleVerifyRelease` → 375,742 bytes (test-only, not part of the size table).

Emulator `xiaopiao-phone-4` (API 34, headless); every adb command used `-s emulator-5554` and the
physical phone was never addressed:

```
adb -s emulator-5554 install -r build/outputs/apk/verify/release/m0-llm-apk-size-verify-release.apk
adb -s emulator-5554 shell am start -n dev.pocketagent.apksize/.VerifyActivity
# logcat -s M0D:*
I/M0D: verify-activity create release=true sdk=34
I/M0D: REPLAY cases=17 client=OkHttpChatClient
I/M0D: CASE rec-nonstream-toolcall PASS
... (all 17 PASS, no AndroidRuntime lines)
I/M0D: REPLAY passed=17 failed=0 total=17
```

| case | Android/R8 result |
|---|---|
| rec-nonstream-toolcall | PASS |
| rec-stream-toolcall | PASS |
| rec-stream-text-after-toolresult | PASS (incl. REQ_TWO_TURN request shape) |
| multi-toolcall | PASS |
| bad-args | PASS (`Malformed`) |
| v3-tool-id-changes | PASS (`Malformed`) |
| v3-duplicate-tool-id | PASS (`Malformed`) |
| v3-negative-index | PASS (`Malformed`) |
| v3-missing-index | PASS (`Malformed`) |
| v3-wrong-type-content | PASS (`Malformed`) |
| v3-object-arguments | PASS (`Malformed`) |
| v3-trailing-garbage-args | PASS (`Malformed`) |
| v3-duplicate-key-args | PASS (`Malformed`) |
| v3-lenient-json-args | PASS (`Malformed`) |
| v3-oversized-args | PASS (`Malformed`) |
| v3-invalid-utf8 | PASS (`Malformed`) |
| v3-utf8-split-bytes | PASS (text decoded across 1-byte flushes) |

Conclusion: Android's org.json plus R8 did not change any observed behaviour for these cases, and
`StrictJson` (which does not use org.json) behaves identically on-device. `cases.json`, the
contract and `OkHttpChatClient` were not edited; only `m0/llm/apk-size` gained the verification
flavor. The emulator was killed with `adb -s emulator-5554 emu kill`.

## v4 rebuild (T4c, 2026-11-16)

Codex round 2 #4: the client validated tool arguments strictly but handed whole envelopes to
lenient org.json. `OkHttpChatClient` now calls `StrictJson.requireDocument` (exactly one complete
JSON value, no duplicate keys, strict syntax) on every SSE data payload and every non-stream body
*before* `JSONObject`; `cases.json`, the contract and the fixtures were not edited.

Tree: HEAD `8da13c819e04eb9bd2c8377b6655071a537da314`, plus the coordinator's uncommitted v4 oracle
(`cases.json` + 5 fixtures) and this task's client change. Rebuilt with
`./gradlew -p m0/llm/apk-size assembleBaselineRelease assembleOkhttpRelease assembleVerifyRelease`.

| flavor | APK bytes | sha256 | classes*.dex bytes |
|---|---:|---|---:|
| baseline | 23,518 | `2264d4862254ce7dfd9e61fa47937fd09546c785deb1cf61f7bc778f6960b68c` | 3,128 |
| okhttp (v4 client) | 286,469 | `ee4112756d1122778d9bb483743911ebc2145fd32fdf0793cb8cad9eae3643bc` | 224,204 |

okhttp-vs-baseline: +262,951 APK bytes, +221,076 dex bytes. Versus the v3 rebuild (286,281 / 224,016)
the strict-envelope checks cost +188 APK/dex bytes. The verify APK is 377,488 bytes (test-only).

`./gradlew -p m0/llm/jvm/okhttp test --rerun-tasks` → **60/60** (`tests=60 failures=0 errors=0`),
including the five new v4 cases. The Android R8 replay (same verify flavor, now 22 cases) ran on
emulator `xiaopiao-phone-4` at its own port (`-port 5556`, serial `emulator-5556`; only that serial
was used, the physical phone was not connected):

```
I/M0D: verify-activity create release=true sdk=34
I/M0D: REPLAY cases=22 client=OkHttpChatClient
I/M0D: CASE v4-nonstream-trailing-garbage PASS
I/M0D: CASE v4-nonstream-duplicate-key PASS
I/M0D: CASE v4-nonstream-single-quoted PASS
I/M0D: CASE v4-sse-event-trailing-garbage PASS
I/M0D: CASE v4-sse-event-duplicate-key PASS
I/M0D: REPLAY passed=22 failed=0 total=22
```

| v4 case | JVM (org.json) | Android release APK |
|---|---|---|
| v4-nonstream-trailing-garbage | PASS (`Malformed`) | PASS |
| v4-nonstream-duplicate-key | PASS (`Malformed`) | PASS |
| v4-nonstream-single-quoted | PASS (`Malformed`) | PASS |
| v4-sse-event-trailing-garbage | PASS (`Malformed`) | PASS |
| v4-sse-event-duplicate-key | PASS (`Malformed`) | PASS |

The emulator was killed with `adb -s emulator-5556 emu kill`.
