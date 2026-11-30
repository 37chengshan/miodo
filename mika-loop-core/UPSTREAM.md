# MIKA-01 · mika-loop-core upstream record

Verbatim copy of Mika's agent loop into a plain JVM module, except for one seam (below).
Every Kotlin file listed under `src/main/kotlin` and `src/test/kotlin` is byte-identical to the upstream file at the
commit named here; the SHA-256 column is of the copy, which equals the upstream file for all but the seam.

## Upstream

| item | value |
| --- | --- |
| repository | Mika (`wangzan101/mika`, local checkout `/Users/cc/code/esp32/refs/mika`) |
| commit | `6408516c6639e474fbd9953be4c4bf7f0e21b763` |
| commit subject | 让 Mika 更像人 1/3：图片生成与保存到相册 (#436) |
| commit date | 2026-11-20 20:55:27 +0800 |
| license | Apache-2.0 (`LICENSE`, copied unchanged) |
| notice | Mika / Copyright 2026 wangzan101 (`NOTICE`, copied unchanged) |
| source roots | `core/src/main/kotlin`, `core/src/main/resources`, `core/src/test/kotlin`, `core/src/test/resources`, `core/src/testFixtures/kotlin` |

Package names, copyright headers and file contents are kept as upstream. Apache-2.0 §4(b) requires
modification statements; the single modified file is recorded in "Differences from upstream".

## Module layout

| content | files |
| --- | --- |
| `src/main/kotlin` | 526 |
| `src/main/resources` | 262 |
| `src/test/kotlin` | 167 |
| `src/test/resources` | 45 |

`LICENSE` and `NOTICE` sit at the module root. `build.gradle.kts` is Pocket Agent's (not upstream's
`core/build.gradle.kts`): it is the smallest build that compiles the same sources with the same library versions
already in this repository.

## Differences from upstream

### 1. `com/wangzan101/mika/core/trace/RunTrace.kt` rewritten (the only edited file)

Upstream implements this seam by writing OpenTelemetry protobuf spans (`LocalSpan.kt`, `TraceFiles.kt`,
`TraceDisk.kt`, plus `RunTrace.kt`). That needs `io.opentelemetry.proto:opentelemetry-proto:1.11.1-alpha`,
`com.google.protobuf:protobuf-javalite:4.36.2` and a `protoc` binary, none of which are in this repo's offline
Gradle cache, and the plan forbids adding uncached dependencies. The port keeps the seam and every call site
unchanged (`AgentLoop.trace`, `ModelCaller.trace`, `TraceCall`, `TraceCall.Attempt.sending/httpStatus/packet/finish`,
`RunTrace.event/modelCall/toolStarted/begin/httpStatus`) and makes the span writer a no-op that still accepts run
events as a `RunSink`. Consequences:

- `AgentLoop` still subscribes `trace` to its event bus, so nothing about loop control flow or run-record ordering changes.
- Model-request capture, `.pb` span files and the trace archive (`TraceStore`/`TraceArchive`) do not exist in this module.
- `model/HttpSupport.kt` and `model/InferenceRequest.kt` are unchanged and still call `TraceCall`; with no active
  `TraceCall` in the coroutine the `TraceCall` branch of `postInference` never tags a request, so `RawResponse.onPacket`
  stays null and `httpStatus`/`packet` are unreachable. Model traffic behaves exactly as upstream does with tracing off.
- Dropped along with the writer: `trace/LocalSpan.kt`, `trace/TraceFiles.kt`, `trace/TraceDisk.kt`, and the tests
  `trace/RunTraceTest.kt`, `trace/InferenceTraceTest.kt`. `trace/TracePayload.kt` is copied unchanged.

MIKA-02 must bridge `RunEvent` into Pocket Agent's `ModelTrace` JSONL instead; nothing in this module writes `.pb`
span files, so a later phase that needs them must add protobuf and regenerate the writer rather than extend this stub.

### 2. Tests that assert upstream repository layout, not loop behaviour, are not shipped

`DocsConsistencyTest` and `knowledge/BundledScriptsManifestTest` read Mika repo-root `README.md`, `docs/`, `app/src`,
and require a test per shipped Python script. Neither is about the loop; both fail in this repo for missing files,
not for changed behaviour.

### 3. Upstream tests not carried over

280 of the 445 upstream test files are absent. The three required tests
(`agent/AgentLoopReplayTest`, `agent/AgentLoopInputTest`, `agent/PromptSurfaceTest`) plus everything they reach are
shipped; the rest are tests of other Mika subsystems that the seeds never import:

- 263: not reachable from the three required tests (supporting tests for other Mika subsystems)
- 2: reads Mika repo root README/docs and app sources (upstream repo layout)
- 13: drives a real Go relay gateway / Python CLI (not part of the loop)
- 2: needs the OpenTelemetry trace writer (protobuf/otel not in offline cache)

The port ships 167 test sources (all byte-identical to upstream) and runs 1561 tests.

### 4. Build file, module registration, no application change

`mika-loop-core/build.gradle.kts` is new: `org.jetbrains.kotlin.jvm` + `org.jetbrains.kotlin.plugin.serialization`,
JVM toolchain 17, upstream's knowledge-index generator task, and only cached libraries:
`kotlinx-serialization-json:1.8.1`, `kotlinx-coroutines-core:1.10.2`, `okhttp:4.12.1`, `commons-compress:1.27.1`,
test: `junit:4.13.2`, `mockwebserver:4.12.1`, `kotlinx-coroutines-test:1.10.2`, `conscrypt-openjdk-uber:2.8.0`.
Upstream pins `kotlinx-serialization-json 1.7.3`, `coroutines 1.10.2`, `okhttp 4.12.0`, `commons-compress 1.28.0`,
`junit 4.13.2`, `conscrypt 2.7.0`; the cache has no 1.7.3 json artifact, so the nearest cached version (1.8.1) is used and
`kotlinx-serialization` 2.3.0 wires it to this repo's Kotlin 2.3.0. `commons-compress` 1.27.1 replaces 1.28.0 (only
`RootfsExtractor` uses it, and its tar/gzip API is unchanged).
`settings.gradle.kts` gains `include(":mika-loop-core")` and the root `build.gradle.kts` declares the serialization
plugin `apply false`. No existing module depends on the new one, so the application entry point and the old loop are
untouched.

### 5. Assets

`src/main/resources/{prompts,knowledge,skills}` are copied verbatim; `knowledge/index.json` is not committed but
generated into `build/generated/knowledge-index` by the `knowledgeIndex` task, exactly as upstream does.
`src/test/resources/{prompt-surface,loop-snapshots,prompts,read-script,adb}` are the upstream goldens those tests read.

### 6. Owner-facing reason punctuation (U6, 11-29 walk)

`agent/StopRules.kt` and `agent/StopSummary.kt` build the sentences the owner reads on a failed task's card. They
mixed half-width commas into Chinese (`连续 3 次没有读到新数据,任务已停止。` — seen on the 11-29 walk); every
owner-facing string there now uses `，`. `agent/AgentLoopTest.kt` asserts the full sentence, so the punctuation cannot
drift back. Only quoted Chinese sentences changed — no code, prompt, or English copy. Apache-2.0 §4(b) modification
statement: these three files are modified copies of the upstream files listed above.

## File manifest

Paths are relative to the module root on the left and to `core/src/` upstream on the right. `SHA-256` is of the
file as shipped. `upstream path` says which upstream source set it came from.

### `src/main/kotlin`

| module path | upstream path | SHA-256 |
| --- | --- | --- |
| `src/main/kotlin/com/wangzan101/mika/core/access/AppAccess.kt` | `main/kotlin/com/wangzan101/mika/core/access/AppAccess.kt` | `0130bd2a7bfb24cbf3c43fb5034d102f25872462f643d09640108cce2e9d433d` |
| `src/main/kotlin/com/wangzan101/mika/core/access/AppClassifier.kt` | `main/kotlin/com/wangzan101/mika/core/access/AppClassifier.kt` | `238895b9c260cd20d57a6de2cacfbc7fb521c63bb26901e52818b8de32f5c241` |
| `src/main/kotlin/com/wangzan101/mika/core/action/ActionExecutor.kt` | `main/kotlin/com/wangzan101/mika/core/action/ActionExecutor.kt` | `1ff294caae9a1f585e800b4ccfe310233d1118b8650082947f236a910e5ff6ee` |
| `src/main/kotlin/com/wangzan101/mika/core/action/ActionOutcome.kt` | `main/kotlin/com/wangzan101/mika/core/action/ActionOutcome.kt` | `51078ff7b3fa991481af7a7a8024df8905fd26665d7ebaa78252c7bbae3e2b42` |
| `src/main/kotlin/com/wangzan101/mika/core/action/ActionRecorder.kt` | `main/kotlin/com/wangzan101/mika/core/action/ActionRecorder.kt` | `6fbc5b0d9fe83421d92cd2f60c0b4eab5e00049c411c2609c4c13de2a7637891` |
| `src/main/kotlin/com/wangzan101/mika/core/action/ActivityRecord.kt` | `main/kotlin/com/wangzan101/mika/core/action/ActivityRecord.kt` | `6a7e39d8204900b7a6d57d34210a25ac211b51db1e1d60f3ffd29450563c6b88` |
| `src/main/kotlin/com/wangzan101/mika/core/action/Approval.kt` | `main/kotlin/com/wangzan101/mika/core/action/Approval.kt` | `d23916def3e4e538c21365525113b85ce7cca1ea60f65845bf598292e13cfaa5` |
| `src/main/kotlin/com/wangzan101/mika/core/action/ConfirmDecision.kt` | `main/kotlin/com/wangzan101/mika/core/action/ConfirmDecision.kt` | `96ad5c0d3f6619a0fa2f2984772501c8d9ded2760d3adc7b0a49698f2eed26f4` |
| `src/main/kotlin/com/wangzan101/mika/core/action/FollowUp.kt` | `main/kotlin/com/wangzan101/mika/core/action/FollowUp.kt` | `907b5b0a8160561a8b7af8a51a9181c996fd9643dee07102a93af4a87e31f656` |
| `src/main/kotlin/com/wangzan101/mika/core/action/Origin.kt` | `main/kotlin/com/wangzan101/mika/core/action/Origin.kt` | `8494d3d310df20eadb0e5460d5a5b2bf2dfc9edbfde5023e99619407e7bb0987` |
| `src/main/kotlin/com/wangzan101/mika/core/action/OutwardPacing.kt` | `main/kotlin/com/wangzan101/mika/core/action/OutwardPacing.kt` | `f4f5d12277721c7719b79fa7a85a01b2d1058dc4fd7ce2c5cc8eb19fef7e2a31` |
| `src/main/kotlin/com/wangzan101/mika/core/action/RiskJudge.kt` | `main/kotlin/com/wangzan101/mika/core/action/RiskJudge.kt` | `c79547a0db20747be4dd462b447793ea49fb191f3b904c5df1263b2612df2917` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/AdbConnectPort.kt` | `main/kotlin/com/wangzan101/mika/core/adb/AdbConnectPort.kt` | `61719c7d4461a6daa747f384ecc0a1e46a31eb842d69f7825983eb49b822e5a1` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/AdbConnection.kt` | `main/kotlin/com/wangzan101/mika/core/adb/AdbConnection.kt` | `9d4f992c470895c6136839e390fc0f547a17cfe20ae0ad007b73644219771b5d` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/AdbHosts.kt` | `main/kotlin/com/wangzan101/mika/core/adb/AdbHosts.kt` | `34c237faab1c4a28a29dc38351b32104e9cbcd3ff2c6c5255c7faac4491e2fc9` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/AdbIdentity.kt` | `main/kotlin/com/wangzan101/mika/core/adb/AdbIdentity.kt` | `adabc4ca38d071d946ffa105545fb813ce6a929c4aeeb06d685749a4780a52c2` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/AdbMessage.kt` | `main/kotlin/com/wangzan101/mika/core/adb/AdbMessage.kt` | `bd77c6d5dc0ea408e585c6e6b8477b9ba6c5dd47479eac0dc803f5924b56c526` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/AdbPairing.kt` | `main/kotlin/com/wangzan101/mika/core/adb/AdbPairing.kt` | `a25d239662091e114c070c1e64583405aa5d95bd9bb4e92e5f6eda230e71de1d` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/AdbTls.kt` | `main/kotlin/com/wangzan101/mika/core/adb/AdbTls.kt` | `c9c9c6a724c2c09cd1524071f4d2ff98bac2709f91c85744272e9b3fd53ad313` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/Ed25519.kt` | `main/kotlin/com/wangzan101/mika/core/adb/Ed25519.kt` | `d226fafa2177fcad22de4f6d0660c25164895ed1115c5c74ca3ec08759f35d93` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/LocalPortScan.kt` | `main/kotlin/com/wangzan101/mika/core/adb/LocalPortScan.kt` | `70e8077b8d1754badf4efcbdc151ad4c719fa76063126734d685365bfb9e2535` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/PairingAuth.kt` | `main/kotlin/com/wangzan101/mika/core/adb/PairingAuth.kt` | `97730e1ff844a9ffbf7e8f0ccd2b5d172f2aed8c76f96737bf914e3f3936fb58` |
| `src/main/kotlin/com/wangzan101/mika/core/adb/Spake2.kt` | `main/kotlin/com/wangzan101/mika/core/adb/Spake2.kt` | `edf766261d19530b3e0f5ca453f2794dc622b26571e40d77386de49e03d56349` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/AgentLoop.kt` | `main/kotlin/com/wangzan101/mika/core/agent/AgentLoop.kt` | `ebf2e4f248bfe596075e8ae37b3bebcac98ae99ceb92ac4295558daa6926f014` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/AnswerReview.kt` | `main/kotlin/com/wangzan101/mika/core/agent/AnswerReview.kt` | `8568e9764223a0bbac764651042b05a78890ccafef35bdd329d826a3c78cbecb` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/AttachedPage.kt` | `main/kotlin/com/wangzan101/mika/core/agent/AttachedPage.kt` | `d9f7c9f5e6100360d569c6f91b9dfb7544af32ad299155b9478af6627a340baa` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/AttachmentLines.kt` | `main/kotlin/com/wangzan101/mika/core/agent/AttachmentLines.kt` | `7d65863d08501db4bbf2cf1e06a7c13c2c9ffa8554b725aa428c67209943ee2f` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/BatchRunner.kt` | `main/kotlin/com/wangzan101/mika/core/agent/BatchRunner.kt` | `26a1e746542989fd3ed4485b6346b431bbb94e28877524287c53ea3830e25028` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/BeforeAccept.kt` | `main/kotlin/com/wangzan101/mika/core/agent/BeforeAccept.kt` | `ac17033301c8c5f7006d539e50d2e0139d098153fe1509941216457f6b0aeda7` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/CompactionPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/agent/CompactionPolicy.kt` | `8044d5dc49002da02648168a9af78608161509772b7478cc2449535de3770a51` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ContextBuilder.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ContextBuilder.kt` | `c2bfacde7133f96e6e440762225e2e54a29f75eaedbbcebbf90dd85c34abdc5d` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ContextCompressor.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ContextCompressor.kt` | `d547ca70fdef621317e51b60975a8d1a9ac237f2349708d7362ec6c834f1b21a` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ContextLimits.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ContextLimits.kt` | `dab1e6fa00b95dabf1d47ff77aae0ae39dacdf5ae60be68a912cd89e9140d100` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ContextRecovery.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ContextRecovery.kt` | `fd889128b582f74c34cb84b419f6385f24ea4cb841c9207f6b1b980623ccd242` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/Conversation.kt` | `main/kotlin/com/wangzan101/mika/core/agent/Conversation.kt` | `48b0b282f400cae34e815c4d6d0ff5c491aa37847e25b1b924b2d66a83784a3a` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/Failover.kt` | `main/kotlin/com/wangzan101/mika/core/agent/Failover.kt` | `f2aeb357d5507fac719b120de864272a6571095b95d560b59b34cea6b52d9824` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/GuideRecommender.kt` | `main/kotlin/com/wangzan101/mika/core/agent/GuideRecommender.kt` | `6f4e56e8d6a0e7698151d63870cde53a21182b7b05ec2cc6137e1062874f057c` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/HistoryPruner.kt` | `main/kotlin/com/wangzan101/mika/core/agent/HistoryPruner.kt` | `1e1a985226b59fa94610a3838567e2f7a19aa5b67f6cf01a3bd5e94ce968e8bb` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/IntentGate.kt` | `main/kotlin/com/wangzan101/mika/core/agent/IntentGate.kt` | `32a8162eea7849c1f71f25990d0419059a6ce52893b7809972032bbc1e37ad6f` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/LeakedToolCall.kt` | `main/kotlin/com/wangzan101/mika/core/agent/LeakedToolCall.kt` | `31c47dd3c1f92460cd7df057455522f090c0715034e6ee50bc1190e0d71cff14` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/LearnGate.kt` | `main/kotlin/com/wangzan101/mika/core/agent/LearnGate.kt` | `28da39c2b966d011f9c709b02a785ced8d380b1f55ea58093bc3c02cff17e465` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ModelCaller.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ModelCaller.kt` | `894dc88dc238bfedb4a5847751322d4224c4ca3aea1d999f95c5eb8f1a31c856` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ModelRouter.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ModelRouter.kt` | `d89ee37493a319fdcceadc1d75d2940f38fe1a652ef5892d9d958eea5000b5b9` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/NoticePolicy.kt` | `main/kotlin/com/wangzan101/mika/core/agent/NoticePolicy.kt` | `2738c77097cd595eba674073533020c39d2e0dadea52296e82dc3e77a3ebb2d5` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/NoticeTurn.kt` | `main/kotlin/com/wangzan101/mika/core/agent/NoticeTurn.kt` | `a5c9caa7b7c28b0a843833d14b1c041a48ed0b07d32cb5b89d7bb8fa3322b7e3` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/OutcomeJudge.kt` | `main/kotlin/com/wangzan101/mika/core/agent/OutcomeJudge.kt` | `82973244c3b00c431cc31c0b382e3c1c3dab7b82d846a6c9ae17218831fde882` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/QuoteMessage.kt` | `main/kotlin/com/wangzan101/mika/core/agent/QuoteMessage.kt` | `00e90c779aae9afd54b2d09135edb178e8cf2ca785e1738cc4a5bb420620708a` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/RecordOrder.kt` | `main/kotlin/com/wangzan101/mika/core/agent/RecordOrder.kt` | `8fae9491230a73e727c58fc40744d74b7d11164e079b57a14d0683cebe681141` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ReplyCalls.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ReplyCalls.kt` | `44e782d387e2f77bf3cbc611123d07c5c0729a7bc898f41732e939b0e3050bc5` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ReplyLanguage.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ReplyLanguage.kt` | `bb31cf600a9079cea52e9afda6ecd842a5ab35cb83dbfc0b7bc8da91cdd9c269` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/RetryPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/agent/RetryPolicy.kt` | `34d2aa0a92585a4a5cefe912621d35b699ea20df400177175979b031ebb24911` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/RouteReplay.kt` | `main/kotlin/com/wangzan101/mika/core/agent/RouteReplay.kt` | `6bb9dce9f13630bfcfa305ff5cafa51d800ce37e6c59344610f7b3eb8aae977a` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/ScreenElementTable.kt` | `main/kotlin/com/wangzan101/mika/core/agent/ScreenElementTable.kt` | `f209be0ba8bcb3aa4eb4cd61feddcccb5dbe4160b81d536ca171e768f5e0f232` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/SpeedFlags.kt` | `main/kotlin/com/wangzan101/mika/core/agent/SpeedFlags.kt` | `9b9fb26b6810dfed22211b7b5f28894025dba32a6501c56ded4f218d6fe5f67e` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/StopRules.kt` | `main/kotlin/com/wangzan101/mika/core/agent/StopRules.kt` | `bfa6a159118e3f0b1a081067889cde8b0ddc319025265f7f34aa5069b9ce5199` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/StopSummary.kt` | `main/kotlin/com/wangzan101/mika/core/agent/StopSummary.kt` | `6e379043be039ac6f788889f5b0098dec76825c23ef0687b46f08aaa4086eefa` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/StuckAdvice.kt` | `main/kotlin/com/wangzan101/mika/core/agent/StuckAdvice.kt` | `3879f85576851162943eb1cdd6afff8bcd47811d72530b4090058bec2c2f93fe` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/SystemPrompt.kt` | `main/kotlin/com/wangzan101/mika/core/agent/SystemPrompt.kt` | `73e479492a4b8679f17a9430082c5a68038465b3a3a576501e3a2b39f2a762f0` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/TaskProgress.kt` | `main/kotlin/com/wangzan101/mika/core/agent/TaskProgress.kt` | `02fae007667b6a227af0dea6bb05b3f50699713959d2c206fb56ac1141114e19` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/TaskStages.kt` | `main/kotlin/com/wangzan101/mika/core/agent/TaskStages.kt` | `a7acc37ceaac5c2a6591adf67dcf2c5190fd8e498ff3d72e759c842970644e22` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/TaskState.kt` | `main/kotlin/com/wangzan101/mika/core/agent/TaskState.kt` | `acf14964cf90a9739f2f8d56b3b814cda7d3418d4cb0eb6011b9cc5dd9f0caa7` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/TokenEstimate.kt` | `main/kotlin/com/wangzan101/mika/core/agent/TokenEstimate.kt` | `e5c0e8ecad0710855558c1ddfa84228a6c231dfa695c8863fedc817a1cc981da` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/TurnPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/agent/TurnPolicy.kt` | `d89a88a31ee5eb54a731a0a807542c670d20d33cc115124246ba0bdade1d3c4c` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/UsageMeter.kt` | `main/kotlin/com/wangzan101/mika/core/agent/UsageMeter.kt` | `3d3e8fbf9f99e7512ddaa9d60057e271b331687f101784c525d755992a4c33c1` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/UserExchange.kt` | `main/kotlin/com/wangzan101/mika/core/agent/UserExchange.kt` | `95fa9679452684566da2d602e9fe8dd79afda7724d14e24eb033d6149118ed8d` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/UserScreenTurns.kt` | `main/kotlin/com/wangzan101/mika/core/agent/UserScreenTurns.kt` | `0874c41ad9f98d42cb1ec941776af40dba9cdccd75645b8dedecaa85b65ac2a6` |
| `src/main/kotlin/com/wangzan101/mika/core/agent/UserWords.kt` | `main/kotlin/com/wangzan101/mika/core/agent/UserWords.kt` | `cad0d8524d1a5137b81167b3f63ed22bc2e63018d0f030f4f8a6abba2a4fd79e` |
| `src/main/kotlin/com/wangzan101/mika/core/assembly/McpClientProvider.kt` | `main/kotlin/com/wangzan101/mika/core/assembly/McpClientProvider.kt` | `b39f124091b56b7b889fc38414f6bf53302b7f15dcc4b533f2b957b42ca33deb` |
| `src/main/kotlin/com/wangzan101/mika/core/assembly/RunAssembler.kt` | `main/kotlin/com/wangzan101/mika/core/assembly/RunAssembler.kt` | `b21edf2d07b90054ac955d300862863cd0ced96a5c25ce0e53b7bcfb96debecf` |
| `src/main/kotlin/com/wangzan101/mika/core/assembly/TaskTools.kt` | `main/kotlin/com/wangzan101/mika/core/assembly/TaskTools.kt` | `1a28314ac71eac956393860459284ab9f01b67ff87b9f57c9bfc0362ee1f3d7f` |
| `src/main/kotlin/com/wangzan101/mika/core/calls/PhoneCallPort.kt` | `main/kotlin/com/wangzan101/mika/core/calls/PhoneCallPort.kt` | `589c360e0c6d396a61ce275a3338d7b0ce927c88634fc32b1d8d715d7ffa8199` |
| `src/main/kotlin/com/wangzan101/mika/core/calls/PhoneCallTask.kt` | `main/kotlin/com/wangzan101/mika/core/calls/PhoneCallTask.kt` | `816d14c7ec320dcc19948a2ba5e88b7b49ede3cd1642e400b180dd0e8c8390fa` |
| `src/main/kotlin/com/wangzan101/mika/core/calls/PhoneCallsCapability.kt` | `main/kotlin/com/wangzan101/mika/core/calls/PhoneCallsCapability.kt` | `6c8bbcaec5efd3f328e0534d9dcbd2b940a6e6d55f29aec81cb7bf2401911acf` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/audio/AudioCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/audio/AudioCapability.kt` | `f60eea5acc2e3925362231785f214f7d480e07b40f920da735f8c57a74c15548` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/audio/AudioGroup.kt` | `main/kotlin/com/wangzan101/mika/core/cap/audio/AudioGroup.kt` | `0e9d4a1c76d93c2a58d209ddd054bae463646e4a1466ad7c42da6ac6bba36fc9` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/audio/AudioPort.kt` | `main/kotlin/com/wangzan101/mika/core/cap/audio/AudioPort.kt` | `cf7824411608dc15fdcc8c40b6b32f99c3913ff91d91bbd2ee5b7ee5285e85f0` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/audio/AudioTools.kt` | `main/kotlin/com/wangzan101/mika/core/cap/audio/AudioTools.kt` | `930389fc6a0ff628e32944a12f62dbfc38d3c4bb130c437b4cb755e7d986a271` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/devicefiles/DeviceFilesCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/devicefiles/DeviceFilesCapability.kt` | `5bd9cf747a7cfd934d34b82d7a304ef4602e57088b9c05d137077473fad06426` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/devicefiles/DeviceFilesPort.kt` | `main/kotlin/com/wangzan101/mika/core/cap/devicefiles/DeviceFilesPort.kt` | `34488038358fa0d945d0b58be2d2fdd95b0667cc64f51ede39e11142ab5a510c` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/image/ImageCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/image/ImageCapability.kt` | `3cc9688ca375589ffb51cde96390c64263caabd7451d23f7d6a48d2c90ecd76b` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/image/ImageGroup.kt` | `main/kotlin/com/wangzan101/mika/core/cap/image/ImageGroup.kt` | `c4785ef162a62ecaf4fb46d84aeb0e699535a832659eab316d6ea88b1a25976f` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/image/ImagePort.kt` | `main/kotlin/com/wangzan101/mika/core/cap/image/ImagePort.kt` | `b3def79960428724019c17db1cd63b47d3f463175bb9c1a2a7ca41e6b28ad521` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/image/ImageTools.kt` | `main/kotlin/com/wangzan101/mika/core/cap/image/ImageTools.kt` | `8eebe68be8c7f80a400872a6aca1eaaef2244a410b74887ade5fdbe2ef60d707` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/mcp/HttpMcpClient.kt` | `main/kotlin/com/wangzan101/mika/core/cap/mcp/HttpMcpClient.kt` | `6fdb165ea8c85077024029e4ed090a4a551f74f0ed575ff8c5d0f21f925e2f86` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/mcp/LegacySseMcpClient.kt` | `main/kotlin/com/wangzan101/mika/core/cap/mcp/LegacySseMcpClient.kt` | `5fb18657ed1901aa6e6b1b308ce2c7b1138b5d3ddeb006e946dbb1274c4b48fc` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/mcp/McpClient.kt` | `main/kotlin/com/wangzan101/mika/core/cap/mcp/McpClient.kt` | `6898d02f7b10190a286c09716087ad72b664f71f0c9fc2fad0f3d93d6fd811d3` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/mcp/McpHandshake.kt` | `main/kotlin/com/wangzan101/mika/core/cap/mcp/McpHandshake.kt` | `cf01731024b87d05a16593281ad4369641737579c8574faa98957da73d5c6993` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/mcp/McpOAuth.kt` | `main/kotlin/com/wangzan101/mika/core/cap/mcp/McpOAuth.kt` | `fe56558e87505484a65272760a9697de3905af1e737da5012d219ce13e597077` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/mcp/McpProtocol.kt` | `main/kotlin/com/wangzan101/mika/core/cap/mcp/McpProtocol.kt` | `271620a2e7e7c34eebfbe4c02d3a15857ca880ca3f4208cdfb60898f02e021e3` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/mcp/StdioMcpClient.kt` | `main/kotlin/com/wangzan101/mika/core/cap/mcp/StdioMcpClient.kt` | `4fccc3f4cbb069d744d69c0cb4092d75052e9837f14232d8ac7fcc98f785e45c` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/AppDwell.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/AppDwell.kt` | `6913c4634fa44248dba9c4668b1e0e83b7ac87667a314caf5df793b9abecd973` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/AppPacePlan.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/AppPacePlan.kt` | `b5c6fd0a645ff9ece1d894b49e2f9ba61d6f27fe9538d5ede32d890c76cfeb71` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/AppPacing.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/AppPacing.kt` | `35cc857db0754270f88cfd9b3249181cdc355edd5586331b4067539309cdec63` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/AppTempo.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/AppTempo.kt` | `fef51797d9ad177c7ae5e0f2190859850df47ca0a0511ec6ab099f01ac983d8a` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/AppTools.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/AppTools.kt` | `cd6c045b39c6ed3fedbabd76927aa74194dc40ac1e61e6b0bdf38bc396c58614` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/CommandSteer.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/CommandSteer.kt` | `b237c28471f300b74f0ad8bf86fe15075ee0aade66c5344f80f22cf5721aa488` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/GesturePacing.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/GesturePacing.kt` | `3406ccf8ace33797f9c9f9c3963ac180bf2a63733a2ec2dc9f72333b4cda8e78` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/OpenLink.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/OpenLink.kt` | `184728040b0a6765f12cbd5da6c5fc98f90266403673d701ce2026278b53438f` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/OperatingPace.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/OperatingPace.kt` | `dc5b7fe5891743fd16a0c8407f0aae00170187b03a77e06ba141db1f18a3935d` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneAdvancedTools.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneAdvancedTools.kt` | `1b69e5f73118644ba80bd0c98a8ba45bbd216676998cc1a13ecefa05ea7846fc` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneAutomationEngine.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneAutomationEngine.kt` | `0e18a126a5c9f3aed4d4c1404069f207d4936f378059ac074aea6cfa0d1a6671` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneAutomationTools.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneAutomationTools.kt` | `9621d9186ecbf2b78534bdc4466ca402e224caa62a5ca2c74e368880da03ce41` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneCapability.kt` | `9ce53d2acff939681b42de44faeef9c85a2e8a1aadaceeb16758420a4e7fc477` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneGroup.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneGroup.kt` | `39713dbb17661d5ce726d96e27ffd1e9bcca0c92a8a282b53c58e2ed2d75e4df` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneRun.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneRun.kt` | `230f218c338a1782ba8bd85ed6ea1d8be8400d9787675e93687448c2570dec00` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneSmsLogin.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/PhoneSmsLogin.kt` | `ef8528c360ec89c2d840d93d6627702419e0bd11a4dea7697dc177d629bfb47e` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/SetWheel.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/SetWheel.kt` | `8a41775c4e9463442ca1a3c5cad9e4ab5245762bf538450838892838585d62d3` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/ShareAudio.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/ShareAudio.kt` | `5a41a1f29fbd729bab1719fbd154dbed04c4d2ee1dec3f9b65f527abc4f57449` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/ShareImage.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/ShareImage.kt` | `0379a8a4451e3a045871d396b2ddcd43a68d723be72b26710edcfec294158ec9` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/SystemActionTools.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/SystemActionTools.kt` | `0f81dd5379c62987de082881d68aa2585156857b553a517653b01a2ecfba61bc` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/TypingPacing.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/TypingPacing.kt` | `f6bc9131cc7dfe4cd3187ea970b1d8f6b9efa717c0c653d3b40bc010fe2894ad` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/WheelMath.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/WheelMath.kt` | `a9374533614094d43e59e5f63c8085259aee8635f1e49605eb40a6ea17aa5c92` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/sms/SmsLogin.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/sms/SmsLogin.kt` | `f78ca07a9ae0d1a02e3f78c7a268db1eeb3b433f6325250627d03a03bf9b77fa` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/sms/SmsLoginAutomation.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/sms/SmsLoginAutomation.kt` | `10944a22221e5685970819e3ca57856788f6b9c0af08f0bb5edf6805547979ed` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/phone/sms/SmsPrivateScreen.kt` | `main/kotlin/com/wangzan101/mika/core/cap/phone/sms/SmsPrivateScreen.kt` | `8f731fb57705c225dd96086801a1c17c571983e7fc4f3b577f41dc2a67b5f951` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/root/RootCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/root/RootCapability.kt` | `1b0b4a42acfcd6ecebd29f2b928fe683a24f5bbafb514c2de37553cdecdbf043` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/root/RootCommandClass.kt` | `main/kotlin/com/wangzan101/mika/core/cap/root/RootCommandClass.kt` | `aa8fe96aba1e3a2876f279b0db1eec6c8839dee5736fb512eda72dbbf7186d78` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/root/RootGroup.kt` | `main/kotlin/com/wangzan101/mika/core/cap/root/RootGroup.kt` | `615d0a8d497c51d0345f4fc67a07de69535cd07bd632fb77df99ca9c0a07801a` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/CommandResult.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/CommandResult.kt` | `6a615818a2c159c35247d8d574a5a61d61dd418cf0bba962541dbd3412a373e3` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/FolderFiles.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/FolderFiles.kt` | `b30d3996892043b7dd2c823b9aef9b95d93a67ae52eb49d9f07181bcb2653bf0` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/RootfsExtractor.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/RootfsExtractor.kt` | `5394fe11fa98fc5fab6a36bd144bd18836c1264276d911fae469869bcad3ddf9` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxCapability.kt` | `68d815efae1c54421d45c5087ae1517ba5b72d052043bfc4cbbb781b2a4281fb` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxGroup.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxGroup.kt` | `e6938bbbc53e4736109d23ccef0ca01c494b1fe82d4e15a70c6e3d9f67e4163b` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxGuard.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxGuard.kt` | `100a711f7ade45d899c5f25047fa35b928e6db5bd80cef51e7cbee2f607b9905` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPackages.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPackages.kt` | `865649552254961960b1913d135065ae89dbfbe1ef79668522fc5df4c2c9fdac` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPort.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPort.kt` | `e834f86fd9b2407fa3dbea7d19b6ea3c5eee3fdf2d16c9b6be58ceb7ac4856f5` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxTools.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxTools.kt` | `ee6c7bcc8bd06ab052f06cfa6aaf1a0db4de2c60f2a4891a97a18d1e2cdb81ed` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/Sha256.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/Sha256.kt` | `b1c25395e827df6b2009cf434eef1eb16e0619707c7be37b741396f014f9a1e9` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/ShareRules.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/ShareRules.kt` | `70cb3ac89968d6ecfe6e30b5814579ab6a0c228a852910745139c2190fd89d37` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/sandbox/WorkspaceScreenshots.kt` | `main/kotlin/com/wangzan101/mika/core/cap/sandbox/WorkspaceScreenshots.kt` | `fb669eb35fe83a4dd4879a004f6f834c8964afc9a4369eb06167382314051a58` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/transcribe/AudioTranscribe.kt` | `main/kotlin/com/wangzan101/mika/core/cap/transcribe/AudioTranscribe.kt` | `203877d8bf0991ff716b45f4f828adf75cfd63697275841aa623457c0b200e51` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/transcribe/TranscribeCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/transcribe/TranscribeCapability.kt` | `31d1609de0511f890e5176609c5045befb1c5f6fa6a742eb8bfa2b3f4e33a4e3` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/transcribe/TranscribeGroup.kt` | `main/kotlin/com/wangzan101/mika/core/cap/transcribe/TranscribeGroup.kt` | `02bcd74497e81fc3caccfea8848058e179570461ee198c261278009077230612` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/transcribe/TranscribePort.kt` | `main/kotlin/com/wangzan101/mika/core/cap/transcribe/TranscribePort.kt` | `a4abab2f447726c206799db283fe086594416b80b5bb9ecfb764d9202deabbaf` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/BrowserScript.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/BrowserScript.kt` | `5c538a3b18938e92769bc1bcc2f140f3e107d8e0b7928acbf2353817ee38671b` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/DownloadAddressPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/DownloadAddressPolicy.kt` | `f97014363ca8a44bf733519d5266f1d3a6ad4b05375b9be912a22c10a5583e1c` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/ElementFusion.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/ElementFusion.kt` | `f2a0f13cff5b331aefdce21bd3aabaa6d6b8dd0570e1d8c887b78dad10943481` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/ElementProbe.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/ElementProbe.kt` | `6ae59cad7639ecc72c8b2d057656d5da6147088c1bbde82353656f2555319112` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/Interact.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/Interact.kt` | `05f26d80bbc309a595984d1d38012128fae8d90d343a09a604e61783955bb7f0` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/KeepOpen.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/KeepOpen.kt` | `9aa848d57ef6e041b5d3873fc1ab16f7414014576dd5bcaa2d4989a19c704033` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/Navigation.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/Navigation.kt` | `79c53e198870e852ed0d08689a56c0583bb0551ecb42f43d2c2c71126b09e2f4` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/NetworkLedger.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/NetworkLedger.kt` | `4ef2472ee6daf836752fcb646e08d6640df544a59a9b6aef862c56324a346aec` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/PageDialogs.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/PageDialogs.kt` | `b5b696d24d8694ea37b1ee2031a197152a91ca581cc4d72c7327787134eb323a` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/PageDigest.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/PageDigest.kt` | `bf2b9b8cb7a0d5f9af890bab957ce11b775456c678cb1fddd3d5e2e66198e038` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/PageDwell.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/PageDwell.kt` | `0d7b9d298aa37ccde29fd9050139da188de00ad4303231221821e231f43dbdd8` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/PagePacing.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/PagePacing.kt` | `90fb57b365d1b81dff15a0965693f93d1aba332fdbef82dbef0855906032d679` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/PageReads.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/PageReads.kt` | `c1d6191e61bd522c3394c1a55ad7f9b57c64a623bf29df46de8ae1243d33bc9d` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/PageScripts.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/PageScripts.kt` | `327ff6dcdf10721641e44e4bbd1a1eae2a7a95703114d0436d2479198d0b2e61` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/PageTree.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/PageTree.kt` | `65696ba2c82757e4df1ad0ca62284e6a88813693f967f00b7f3c82748290bc2b` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/ReadScript.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/ReadScript.kt` | `05e0f64f3dac6a436792679e6640ab4063d2c21f806a9d8608a7ec67937f563c` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/ReadScriptTool.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/ReadScriptTool.kt` | `88b6178ff99e2f7ccfca1f0ef43c382859254c5fe65167f2facec0cfb960ec3a` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/SelectorPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/SelectorPolicy.kt` | `b899e26a77f81ca313a196b2cf82558caf950d5cc177a786cd3354b980f48664` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/SettlePolicy.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/SettlePolicy.kt` | `aca91403934c38fd8a771736051685724a0043072d798cc58ab1a45f7e83c7d2` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/Upload.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/Upload.kt` | `48de9114c27a098b5c8c928ae07e12be831c02cabfe5036c0ef6555ec2c21e4e` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/WebBarrier.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/WebBarrier.kt` | `36cdcb8bf808040bd897aaee4f023a369e956117ccf5b4b8b12178c89b712f82` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/WebCapability.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/WebCapability.kt` | `a21bf528465a8f12886652476c590cbcf4089238445ffaa9e72bbaa5a5e47293` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/WebLimits.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/WebLimits.kt` | `281e79d7bd7f668b291c853d94c2d298e2f166ded67628ee157f7ee1a84cf837` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/WebPort.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/WebPort.kt` | `3c079ab1fb3a7d7ebf821c9dc242309533d6a69099f9ccd22dfd99cc37780bbe` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/WebScriptTool.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/WebScriptTool.kt` | `8973ee3302251504378b1ec967a536db60e4a4474126eb6a4d1ab02f20d347b3` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/WebTool.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/WebTool.kt` | `af370fc8cd0c2d30e948b5ff6733938819006a89b77d1686f335188b59d7d878` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/WebUrlPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/WebUrlPolicy.kt` | `5eccd1d3ffd9e729476271982517f8aa62f9a9acd394b9c7ed751277c1a62c94` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpCommands.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpCommands.kt` | `104c5634944ecf686f691d41ef837fa23f70925d8d0ea902448781ea6220ed39` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpDoubleClick.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpDoubleClick.kt` | `e7368d0246fb58a23b53c96620bbc0e34e3182abc2080a1ae31aad1353fa342b` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpInput.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpInput.kt` | `90f4ab2c3f950f87fd63acb3d4d23131f4b77e8ab1fcd5cba24ffe443e276789` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpSession.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpSession.kt` | `e372cafea3e4595ef656273787ca9b322af443ff8826042361b5ef3bf19be219` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpTransport.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpTransport.kt` | `2d9d1b0361f854b3b3158b2814676159a1dc8cce8bf598626045290590596494` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/InputPacing.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/InputPacing.kt` | `6e4b719e86d432f42f511f361086ae4076fc756f4c204472113e8bd62a08ad40` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/ReadScriptRunner.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/ReadScriptRunner.kt` | `7746cffe14e08a99686076a503b3ab33759abb9b7cb87ed378fb06f7f2ad9977` |
| `src/main/kotlin/com/wangzan101/mika/core/cap/web/cdp/WebSocket.kt` | `main/kotlin/com/wangzan101/mika/core/cap/web/cdp/WebSocket.kt` | `26e13ff5a2357a363911ef770eaf521d726526aef4b8b41b1c68cce8a9b8a943` |
| `src/main/kotlin/com/wangzan101/mika/core/capability/Capability.kt` | `main/kotlin/com/wangzan101/mika/core/capability/Capability.kt` | `6ac8c93cd439ab644c53dd3fd91e134043ca64a736aa878bf5199980bb68b140` |
| `src/main/kotlin/com/wangzan101/mika/core/chat/GeneratedAudio.kt` | `main/kotlin/com/wangzan101/mika/core/chat/GeneratedAudio.kt` | `93b7419e50365076a937058b5788a5668177b524d743dfcfd9e580fee85ce48b` |
| `src/main/kotlin/com/wangzan101/mika/core/chat/GeneratedPhoto.kt` | `main/kotlin/com/wangzan101/mika/core/chat/GeneratedPhoto.kt` | `c4d68b7ef3b2beb58d24f0d26423e1e80d94ac9a2d2ba725efde765d661e820a` |
| `src/main/kotlin/com/wangzan101/mika/core/chatgpt/ChatGptAuth.kt` | `main/kotlin/com/wangzan101/mika/core/chatgpt/ChatGptAuth.kt` | `b6f9e0b5ce093e1291dd99bd6734e19eb569a2afb5dd59c709d0c00fce4ae3c7` |
| `src/main/kotlin/com/wangzan101/mika/core/chatgpt/ChatGptSession.kt` | `main/kotlin/com/wangzan101/mika/core/chatgpt/ChatGptSession.kt` | `f9152f1d218c7489ca0719e3fb10a6e1fa67458746e00dcd1f02de421cd57016` |
| `src/main/kotlin/com/wangzan101/mika/core/child/ChildRuns.kt` | `main/kotlin/com/wangzan101/mika/core/child/ChildRuns.kt` | `b0dad6280483dfde791ee574d9d94a6a8c9973ed4d57bda351d2725c0939da9d` |
| `src/main/kotlin/com/wangzan101/mika/core/context/StepSummary.kt` | `main/kotlin/com/wangzan101/mika/core/context/StepSummary.kt` | `9d6148bab3530d8dbf5b1ee8aa33fe912bedc8a3c40ad2404f3cc4812fc34bd0` |
| `src/main/kotlin/com/wangzan101/mika/core/decision/DecisionConfig.kt` | `main/kotlin/com/wangzan101/mika/core/decision/DecisionConfig.kt` | `895ffbf392c6ad8a8b1ac482d3ccf98e76cea9d347506898497954d73e5124aa` |
| `src/main/kotlin/com/wangzan101/mika/core/decision/DecisionModel.kt` | `main/kotlin/com/wangzan101/mika/core/decision/DecisionModel.kt` | `fdfad13477b41d7bad0963b8d755f255ba80f8e7759fa7a9ef9fb1ad4c2dd361` |
| `src/main/kotlin/com/wangzan101/mika/core/decision/GoogleDecisionModel.kt` | `main/kotlin/com/wangzan101/mika/core/decision/GoogleDecisionModel.kt` | `ccbd05c95cd462cb26bdf92c2fb6c0d1220f50110700a72c437739d3f3150a9d` |
| `src/main/kotlin/com/wangzan101/mika/core/decision/SystemOneDecisionModel.kt` | `main/kotlin/com/wangzan101/mika/core/decision/SystemOneDecisionModel.kt` | `f2bfd938afe39282897f5d11894c82db27cee093b5be22af02d509a99d1ccf0d` |
| `src/main/kotlin/com/wangzan101/mika/core/device/DeviceAccess.kt` | `main/kotlin/com/wangzan101/mika/core/device/DeviceAccess.kt` | `ff7fe832b8c53bfe131c8680e0284db38a75c3d093a072030c3e3080d7f67771` |
| `src/main/kotlin/com/wangzan101/mika/core/device/DeviceAccessJson.kt` | `main/kotlin/com/wangzan101/mika/core/device/DeviceAccessJson.kt` | `fa1dc2bc7774772ae2fcd0930fb396e81339b5f8970b941811d56fa7c33a8e94` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/BarrierSignals.kt` | `main/kotlin/com/wangzan101/mika/core/eval/BarrierSignals.kt` | `d5777ea56bf12fd9203d548814269e697d4651a71f53a75eb9edce1df8c9556c` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/Checks.kt` | `main/kotlin/com/wangzan101/mika/core/eval/Checks.kt` | `640d867212c235c60be3f068257169ed57e87fdfbf56a2b7d772d93dc6afed8a` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/EvalPairing.kt` | `main/kotlin/com/wangzan101/mika/core/eval/EvalPairing.kt` | `656afc4d681bc691f0f2ca8a726733e28fda48e71186cc8fc2c5321282d18ca7` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/EvalReport.kt` | `main/kotlin/com/wangzan101/mika/core/eval/EvalReport.kt` | `20e4c8b7ca78970c71cd937e3839f0a6b6242e317eaea45a2503469dd6820d4d` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/EvalTask.kt` | `main/kotlin/com/wangzan101/mika/core/eval/EvalTask.kt` | `7bc6fb23c89d24aaf20842471963bab139fdd501bc1a535f98c4c029c5c8bd1c` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/RecordedEvidence.kt` | `main/kotlin/com/wangzan101/mika/core/eval/RecordedEvidence.kt` | `d0e2ad5ea9ecb44c797b4e32faa1169c022349138ac81fbcbbfea05eddc68756` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/RunFacts.kt` | `main/kotlin/com/wangzan101/mika/core/eval/RunFacts.kt` | `1ecbbc8cf3ffff1beb0b47407391540a0d9619025f3b9cf3b05387e201c44bdd` |
| `src/main/kotlin/com/wangzan101/mika/core/eval/Scoring.kt` | `main/kotlin/com/wangzan101/mika/core/eval/Scoring.kt` | `5595122fd31453223f55f38535f9e3d283344207d69eedc84acd7fc026c99a58` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportBackend.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportBackend.kt` | `3fac4ac913ca802b82724ddaac2e79f631d7a1e049dc54f3f3647a0f3a5fbcb0` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportContracts.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportContracts.kt` | `e3a902d43776c8315045acd5663f898a857bb5b80edc6552cd52c8e486b79718` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportDocumentBuilder.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportDocumentBuilder.kt` | `ed5301108d2273a30a0df83db2f554df50d08d503b43083cc0192fca0817681d` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportLabels.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportLabels.kt` | `2c38b280025c7c543a3d629454045c6e31a52c84759faf3db6da77d03f40199e` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportManifest.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportManifest.kt` | `dd91f86966d6cea2991c90b3fe8bf6e398b872bf7e8f9f7b95528c46a47fb217` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportNames.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportNames.kt` | `673ae79f1a92d3ec7f68675cc0a3481fd853addfc95a5c024a802f5a891b96a5` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportPackage.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportPackage.kt` | `05bef06a6149f2044369ca8dfc51a674b52fffff4c4c44bd75538935ae6bd48e` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportRedactor.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportRedactor.kt` | `476ad43e9da0c7c361bc3e1a23d6998dfbc5cc2cfec6b3ff24fdae11d6725ab8` |
| `src/main/kotlin/com/wangzan101/mika/core/export/ExportSource.kt` | `main/kotlin/com/wangzan101/mika/core/export/ExportSource.kt` | `1eaf78e7a9aa6f9a0e161bd70627ba9608d4f61a1102caadc5ed3a38b6cc2d44` |
| `src/main/kotlin/com/wangzan101/mika/core/export/json/JsonExportBackend.kt` | `main/kotlin/com/wangzan101/mika/core/export/json/JsonExportBackend.kt` | `955b9986a28fc0c8336d1a84ba3448f5e55c2e43a498ee901431d4d18ff8bded` |
| `src/main/kotlin/com/wangzan101/mika/core/export/markdown/MarkdownExportBackend.kt` | `main/kotlin/com/wangzan101/mika/core/export/markdown/MarkdownExportBackend.kt` | `528750d6978723323070ed8ff792ddeefe5b9b5a4efe09e5c611ed71d61c7f81` |
| `src/main/kotlin/com/wangzan101/mika/core/export/markdown/MarkdownText.kt` | `main/kotlin/com/wangzan101/mika/core/export/markdown/MarkdownText.kt` | `2ff428f889cda4f578741f688bc9fd91ea579154c7252d6653810dec35b771a0` |
| `src/main/kotlin/com/wangzan101/mika/core/gate/ConfirmationGate.kt` | `main/kotlin/com/wangzan101/mika/core/gate/ConfirmationGate.kt` | `c5d1e2f93bb950d280db174586018d5375d598a8aeb608fb10d3db63916a0851` |
| `src/main/kotlin/com/wangzan101/mika/core/gate/IrreversibleDetector.kt` | `main/kotlin/com/wangzan101/mika/core/gate/IrreversibleDetector.kt` | `6a5a8dce1306695d4a84b5a06479f453d85cc6b71e87d362ce3e961eef11e425` |
| `src/main/kotlin/com/wangzan101/mika/core/gate/NumericKeypadEditing.kt` | `main/kotlin/com/wangzan101/mika/core/gate/NumericKeypadEditing.kt` | `2e67337bccaaa4f29ae507d7d738106171f4109e9092bf454bea4dd8e58f21cf` |
| `src/main/kotlin/com/wangzan101/mika/core/general/GeneralGroup.kt` | `main/kotlin/com/wangzan101/mika/core/general/GeneralGroup.kt` | `eccde4329b9130d11f8570fbc1b8c0d2238e103d04b2c9fc892cb478eadd82ae` |
| `src/main/kotlin/com/wangzan101/mika/core/general/HandleObstacle.kt` | `main/kotlin/com/wangzan101/mika/core/general/HandleObstacle.kt` | `f3375e19ba484cc9409a9ec5366fcce80bdfad25d6a3f7653c544f081c7cc4bd` |
| `src/main/kotlin/com/wangzan101/mika/core/general/HistoryRead.kt` | `main/kotlin/com/wangzan101/mika/core/general/HistoryRead.kt` | `27b0f2d0341b89fc8a773600a1506b04ead7082e246d7cacd86a98a09176f43c` |
| `src/main/kotlin/com/wangzan101/mika/core/general/LookupTools.kt` | `main/kotlin/com/wangzan101/mika/core/general/LookupTools.kt` | `e1d357f304cf1d42268cc5c0186f9d75a527185eb15c2a4cdd72d081966cb6fb` |
| `src/main/kotlin/com/wangzan101/mika/core/general/MemoryTools.kt` | `main/kotlin/com/wangzan101/mika/core/general/MemoryTools.kt` | `a73cf5c7c3148bb927a02354a1aefffd12d90a3a37fd81a6d925947df6191f8f` |
| `src/main/kotlin/com/wangzan101/mika/core/general/NoticesRead.kt` | `main/kotlin/com/wangzan101/mika/core/general/NoticesRead.kt` | `835ccd25693680f9afe781b171aaf40ce5053b4cfb03485893efe8c1d4f761dc` |
| `src/main/kotlin/com/wangzan101/mika/core/general/OutcomeTools.kt` | `main/kotlin/com/wangzan101/mika/core/general/OutcomeTools.kt` | `1373bc3e04c174010477a22094ce2ed94f8ef886fb9ab13b506c84f9f7927eeb` |
| `src/main/kotlin/com/wangzan101/mika/core/general/ProfileEdit.kt` | `main/kotlin/com/wangzan101/mika/core/general/ProfileEdit.kt` | `34a564bbe51e44e5cd20ccf37e6ae7cb9cdd50b2bdbfd8cce6e0f4fcf5f73959` |
| `src/main/kotlin/com/wangzan101/mika/core/general/RequestConfirmation.kt` | `main/kotlin/com/wangzan101/mika/core/general/RequestConfirmation.kt` | `00cbd49e434f3099053a22d1efc828a13de6d7050ab8fe92cddfd8c6d9a65360` |
| `src/main/kotlin/com/wangzan101/mika/core/general/ScheduleTask.kt` | `main/kotlin/com/wangzan101/mika/core/general/ScheduleTask.kt` | `911b3924b3b77796e88ec305a50f3f5cb8318174866957963145c32b52506012` |
| `src/main/kotlin/com/wangzan101/mika/core/general/SkillSave.kt` | `main/kotlin/com/wangzan101/mika/core/general/SkillSave.kt` | `71e6252229b423f4826908e87b6ce502f50baf940a15ce03b2aeee984d88d5bd` |
| `src/main/kotlin/com/wangzan101/mika/core/general/SpawnAgent.kt` | `main/kotlin/com/wangzan101/mika/core/general/SpawnAgent.kt` | `c2466b42424a295f26e2983eebe6e9c7854eadee99c3496b2d5eb75be1278f9d` |
| `src/main/kotlin/com/wangzan101/mika/core/general/SurfaceParam.kt` | `main/kotlin/com/wangzan101/mika/core/general/SurfaceParam.kt` | `a4e68c3f343633daff6ef697b840603ecb083846d45108c920aa8f18f64ee94e` |
| `src/main/kotlin/com/wangzan101/mika/core/general/TaskMemoryTools.kt` | `main/kotlin/com/wangzan101/mika/core/general/TaskMemoryTools.kt` | `2b6b8f4d37d3428efdaf7da2f7e80663da4a4d4b5a0e432eea9a64fa5c8ca79a` |
| `src/main/kotlin/com/wangzan101/mika/core/general/ViewPastScreens.kt` | `main/kotlin/com/wangzan101/mika/core/general/ViewPastScreens.kt` | `f362697121a1b5062734db7d5a7f79fe28cef9ab141690373c6f0aa6d86d1be0` |
| `src/main/kotlin/com/wangzan101/mika/core/general/ViewUserScreen.kt` | `main/kotlin/com/wangzan101/mika/core/general/ViewUserScreen.kt` | `abee6c66744257beb80e05eb39db8bbadb1b61daa8378be5effd60869f51c2ee` |
| `src/main/kotlin/com/wangzan101/mika/core/general/Wait.kt` | `main/kotlin/com/wangzan101/mika/core/general/Wait.kt` | `6815bc1e547f3652cd56d79961a7862298bec8a58f3fb215fcc4eef92dc86b51` |
| `src/main/kotlin/com/wangzan101/mika/core/general/WebSearchTool.kt` | `main/kotlin/com/wangzan101/mika/core/general/WebSearchTool.kt` | `5954ad1d828cee8ec21be8f156a4f551d2d01944b24add6ebc826a21d3bc8b0c` |
| `src/main/kotlin/com/wangzan101/mika/core/guard/Fingerprints.kt` | `main/kotlin/com/wangzan101/mika/core/guard/Fingerprints.kt` | `faa8b0ead125f92e5c8978506f135867aff0cfbbae0da0893587f4637064b900` |
| `src/main/kotlin/com/wangzan101/mika/core/guard/GuardRules.kt` | `main/kotlin/com/wangzan101/mika/core/guard/GuardRules.kt` | `4537d6b0e039d3a2c1711d4371390ad178aee6ec79b9c480a0ad17018bc2ef89` |
| `src/main/kotlin/com/wangzan101/mika/core/guard/OffScreenGuard.kt` | `main/kotlin/com/wangzan101/mika/core/guard/OffScreenGuard.kt` | `2e6564429ad58a459a38f1733651e68c8f094fca4ade0c9d8282a4ae2468707e` |
| `src/main/kotlin/com/wangzan101/mika/core/guard/OperationGuards.kt` | `main/kotlin/com/wangzan101/mika/core/guard/OperationGuards.kt` | `9dc19b511ec743c961cd3ba50ea51b8eec7f756cdfe270727f4d91453b4543b1` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/AppKnowledgeLearning.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/AppKnowledgeLearning.kt` | `7f54636d151bace2458baa3961fee554fae07702819eca7db4069a2c8232da09` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/BundledScripts.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/BundledScripts.kt` | `9a642d3ce3074deb432edbc135aef92c2ca86e9d3a1db0ac7eace1f573052e39` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/ChannelAdvisor.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/ChannelAdvisor.kt` | `e642cb24e1308a4c0024565dcc306cd869161cb3033f96528c899faa70d55d8d` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/FrontMatter.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/FrontMatter.kt` | `0170d185b620f77cd9d0450ed8da7c4698f6e4d4bc8b4b986ca15d1d32cb635a` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/GuideCatalog.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/GuideCatalog.kt` | `6b72b62dfe28cc20f17e0cb07d273ee9d5326ad6b09a7dd5a92fdf0d0eff7abb` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/Knowledge.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/Knowledge.kt` | `cfc25a342e06156bf018d0e2e32c419d0fe2a621c22cf1b094bf9524436e9086` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeIndex.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeIndex.kt` | `90d36290b672fceb425206f0c4ae806f73256299bf0f04356f3b77b97821baee` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeStore.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeStore.kt` | `c9e6e051f245e7d16180f65538aba9954d2f433461258158cba85a1ff18f7a7f` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/ScriptManifest.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/ScriptManifest.kt` | `d2a3fa08bf2b92358e124847c6ac90ed3caa164f7b8efd80b924471812946e2b` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/SiteCommands.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/SiteCommands.kt` | `2e033dad0acf673b72f12a9a52af89c1fe21957e4f5f9c3000e24511fc865357` |
| `src/main/kotlin/com/wangzan101/mika/core/knowledge/SiteMatch.kt` | `main/kotlin/com/wangzan101/mika/core/knowledge/SiteMatch.kt` | `97d06bcabb13ac5e361deaa8fcf3f786e0bb1b55c000cac528ccb15484f19667` |
| `src/main/kotlin/com/wangzan101/mika/core/mcp/McpCallTools.kt` | `main/kotlin/com/wangzan101/mika/core/mcp/McpCallTools.kt` | `320cb01fe7a81aa927f337ce1f7976482e799e7a3560d77bf98368f0824d9060` |
| `src/main/kotlin/com/wangzan101/mika/core/mcp/McpDeviceTools.kt` | `main/kotlin/com/wangzan101/mika/core/mcp/McpDeviceTools.kt` | `1d9fabb5a952e23c6c9e8766528542f08f322cd28baf3c87e72fda5e6cc5d492` |
| `src/main/kotlin/com/wangzan101/mika/core/mcp/McpRpc.kt` | `main/kotlin/com/wangzan101/mika/core/mcp/McpRpc.kt` | `0834e455f5a1b2f2eeda7ec348015920fea2054ba5b6b2fa5a35d98b65d65673` |
| `src/main/kotlin/com/wangzan101/mika/core/mcp/McpServer.kt` | `main/kotlin/com/wangzan101/mika/core/mcp/McpServer.kt` | `815fc84fdbb30f9c8f1802aaa92b4d52220a14c0abb7d6f84ad318190518ddfa` |
| `src/main/kotlin/com/wangzan101/mika/core/mcp/McpTaskTools.kt` | `main/kotlin/com/wangzan101/mika/core/mcp/McpTaskTools.kt` | `c02de4c065a39be5a7612f700d4ff387338772fc2240068684bd17048df4381e` |
| `src/main/kotlin/com/wangzan101/mika/core/mcp/McpUsb.kt` | `main/kotlin/com/wangzan101/mika/core/mcp/McpUsb.kt` | `0a8cf1421abbca14ed99373cf51610a8f6b2ea9d01f845041acf144042bf88df` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/MemoryContext.kt` | `main/kotlin/com/wangzan101/mika/core/memory/MemoryContext.kt` | `3e0e245763c14567480a8008d91d8c69aa37aa3e7e8bccd0dfd2b183f43c02e5` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/MemoryExtractor.kt` | `main/kotlin/com/wangzan101/mika/core/memory/MemoryExtractor.kt` | `27180fd8e8b0bd3fefa0320af4f97a253300978756c38fbc4f5388df7f8335a4` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/MemoryIndex.kt` | `main/kotlin/com/wangzan101/mika/core/memory/MemoryIndex.kt` | `9fa6d8828fc4d3f7de76a93aa46dff5d40ba6d034261a9c80c792f3e765cc076` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/MemoryItem.kt` | `main/kotlin/com/wangzan101/mika/core/memory/MemoryItem.kt` | `031af30f6ea68549cd1f1b3a187ac924c9cd895e461932ae0b8a705c999160bd` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/MemoryStore.kt` | `main/kotlin/com/wangzan101/mika/core/memory/MemoryStore.kt` | `7fb16f9973be81ee301161275c03218ebe9cb2ee67ac10739085d00d607f62cb` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/NumberText.kt` | `main/kotlin/com/wangzan101/mika/core/memory/NumberText.kt` | `fedb6d529a8a213ca7c9a329f871939767fc81929c25dd4d5ecbb3b98ca6e666` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/ProfileStore.kt` | `main/kotlin/com/wangzan101/mika/core/memory/ProfileStore.kt` | `2214153306339a49eb90e0e6bf9dcaf89c05cb623285232f635fee82f32b23d9` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/SensitiveFilter.kt` | `main/kotlin/com/wangzan101/mika/core/memory/SensitiveFilter.kt` | `1ea3080c716fef8186178a4644505397b4d9035e90de37b91aa34a047e1b9bc5` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/TaskMemory.kt` | `main/kotlin/com/wangzan101/mika/core/memory/TaskMemory.kt` | `249592b00c0ad55249d574e036ad825504d42eb1ae9849fd054829c634964330` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/TaskMemoryIndex.kt` | `main/kotlin/com/wangzan101/mika/core/memory/TaskMemoryIndex.kt` | `ae8b70ee97b30499432af665aab75235c0a3c609b6c0d181b5f10b798033391f` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/TaskMemoryRecorder.kt` | `main/kotlin/com/wangzan101/mika/core/memory/TaskMemoryRecorder.kt` | `0e3a80459bf7cf1294aef1612ecbc96063e94442a55be68a00b17ea08db15a37` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/TaskMemoryStore.kt` | `main/kotlin/com/wangzan101/mika/core/memory/TaskMemoryStore.kt` | `58b1ee8338d0cadb73125b430c5d6c8ac89e6b0ed75389bd0b7ec928ed522de1` |
| `src/main/kotlin/com/wangzan101/mika/core/memory/UserUtterances.kt` | `main/kotlin/com/wangzan101/mika/core/memory/UserUtterances.kt` | `fa875a349bd4a872496469f9f018a015acfc5286b0c02534ab4e61b0e6bea50a` |
| `src/main/kotlin/com/wangzan101/mika/core/model/AnthropicModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/AnthropicModel.kt` | `48e01183a7660e2372f2e70a8c9c817bddbabc4546235d83956274769e526f33` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ApiKeyText.kt` | `main/kotlin/com/wangzan101/mika/core/model/ApiKeyText.kt` | `86297cd3a4d44a2e8c15df002bb4d8d9be0c7d14a5d76c9f8d1e1d036eb80825` |
| `src/main/kotlin/com/wangzan101/mika/core/model/Capabilities.kt` | `main/kotlin/com/wangzan101/mika/core/model/Capabilities.kt` | `a92796d0cc8325ca14b9e670f0b0c2eecd22b9d99165dc1a836403537956c36c` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ChatModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/ChatModel.kt` | `0fd437c82e340f2b34bf560e771831bbe14f42c70f0bc7aa58cd50165d458b8f` |
| `src/main/kotlin/com/wangzan101/mika/core/model/CircuitBreaker.kt` | `main/kotlin/com/wangzan101/mika/core/model/CircuitBreaker.kt` | `2559288d61ba45c2ea8b93bdde3bc3cb7b07a44e4087ff27c69a274811be6282` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ClientHeaders.kt` | `main/kotlin/com/wangzan101/mika/core/model/ClientHeaders.kt` | `b50cd16c4f1bdb01083f43ba5d33899311cdb9e232b18bf7e9ab8176d8ff4d73` |
| `src/main/kotlin/com/wangzan101/mika/core/model/GeminiImageModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/GeminiImageModel.kt` | `ecac915aac9ad57fb7fd8b0ed756cb6f923a748c787ad3fec7756eb33620f59b` |
| `src/main/kotlin/com/wangzan101/mika/core/model/GeminiModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/GeminiModel.kt` | `3d228449d80eeeba1fe9daf5ddd12cabb9f6825890f12dd2472a427d14f75dc3` |
| `src/main/kotlin/com/wangzan101/mika/core/model/GeminiTtsModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/GeminiTtsModel.kt` | `46b92c78a55659162b11377b4132f708cb334c2313d5bd21c01f059868f1272a` |
| `src/main/kotlin/com/wangzan101/mika/core/model/HttpSupport.kt` | `main/kotlin/com/wangzan101/mika/core/model/HttpSupport.kt` | `7b504cd412059d199778bc9de97ca5c69ddef2860bcf9fef6f6875945b57cb2a` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ImageModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/ImageModel.kt` | `6c814947189be11712335dc678be40a8eb5cacc2992fb4c1862334dd5027ad2e` |
| `src/main/kotlin/com/wangzan101/mika/core/model/InferenceRequest.kt` | `main/kotlin/com/wangzan101/mika/core/model/InferenceRequest.kt` | `adb02f52b86930f6752756306cd43eedae4e50dc5e12438d5c6b04afdd022a93` |
| `src/main/kotlin/com/wangzan101/mika/core/model/KeyPoolManager.kt` | `main/kotlin/com/wangzan101/mika/core/model/KeyPoolManager.kt` | `fe62e099b006d983d8af88366a79a9c6899498eee058d6a9a28c5c4ebeec62a9` |
| `src/main/kotlin/com/wangzan101/mika/core/model/KeyRotation.kt` | `main/kotlin/com/wangzan101/mika/core/model/KeyRotation.kt` | `386b1215f3c2b7dfc4316c7bf3f8ea7469e293670087e2c397f8e465b8c834b3` |
| `src/main/kotlin/com/wangzan101/mika/core/model/LeakedToolMarkup.kt` | `main/kotlin/com/wangzan101/mika/core/model/LeakedToolMarkup.kt` | `1524b77282e524a4883c5b3fb24494fe989dc2996efba2830d5939728830e6c7` |
| `src/main/kotlin/com/wangzan101/mika/core/model/Messages.kt` | `main/kotlin/com/wangzan101/mika/core/model/Messages.kt` | `8ca845409fbe702e94568e4be34bddd41d7b0194413f8f3b6e0bfb0b15b78352` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ModelAccessErrors.kt` | `main/kotlin/com/wangzan101/mika/core/model/ModelAccessErrors.kt` | `24124bb844526878f785192e2f8a0199d669b9970aefd97b4a726f52e5abcc08` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ModelCatalog.kt` | `main/kotlin/com/wangzan101/mika/core/model/ModelCatalog.kt` | `912b8567fc965db1163b2e2a26464df48d449f3863e0ff78f771dd5dcc7f2b92` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ModelError.kt` | `main/kotlin/com/wangzan101/mika/core/model/ModelError.kt` | `1d3f7b3fdc391a6d0daf1553f393008f8c0707594b45f611c53d77e5f3018f0e` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ModelHttp.kt` | `main/kotlin/com/wangzan101/mika/core/model/ModelHttp.kt` | `1aa0aadb36e334b737a86aa3633064eb8b6edc94f26e3ed8f71532c09bd981b1` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ModelJson.kt` | `main/kotlin/com/wangzan101/mika/core/model/ModelJson.kt` | `2d5a420def2e85d40de7b6c01d9cf235f84ecb727de95260d7a1a5911d562934` |
| `src/main/kotlin/com/wangzan101/mika/core/model/OpenAiCompatModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/OpenAiCompatModel.kt` | `599a1e88d877bcb50a00531e53cc6fc2dbb2a471e74d329455fb9aae7fbfaf8c` |
| `src/main/kotlin/com/wangzan101/mika/core/model/OpenAiImagesModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/OpenAiImagesModel.kt` | `6a993b2d67f66ff4ddaeef97ffea4cb9b25178cdf08f26182ab00bad9e5bfe1e` |
| `src/main/kotlin/com/wangzan101/mika/core/model/OpenAiSpeechModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/OpenAiSpeechModel.kt` | `bff300661e87f2c2776faa4630bb91db24da4e8b1711584daffb84e29bfadbd6` |
| `src/main/kotlin/com/wangzan101/mika/core/model/ResponsesModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/ResponsesModel.kt` | `42d92fe7ae9500f61bab7f3811ab61f4ec060ec86f45bfe511b383652cbb579b` |
| `src/main/kotlin/com/wangzan101/mika/core/model/TtsModel.kt` | `main/kotlin/com/wangzan101/mika/core/model/TtsModel.kt` | `c9f7e242dde85d19b5c942d45015522b80f0acd0be8ff9975d0e52d9375e2885` |
| `src/main/kotlin/com/wangzan101/mika/core/net/AwaitBody.kt` | `main/kotlin/com/wangzan101/mika/core/net/AwaitBody.kt` | `98cf91f36c02bdf38382aabbe0673b2065ec9119ec2dea3eff0efea732f6f7b6` |
| `src/main/kotlin/com/wangzan101/mika/core/net/JsonHttp.kt` | `main/kotlin/com/wangzan101/mika/core/net/JsonHttp.kt` | `7611b9a081ff88ed61b7157473ffe6ddb4961b5b69eb448a16518ba4ebc1e174` |
| `src/main/kotlin/com/wangzan101/mika/core/net/LocalHosts.kt` | `main/kotlin/com/wangzan101/mika/core/net/LocalHosts.kt` | `0e47ec9520cba7c7011fa5ad06693a1571d030e6b0d99303a51284740999d1d4` |
| `src/main/kotlin/com/wangzan101/mika/core/net/NetProxy.kt` | `main/kotlin/com/wangzan101/mika/core/net/NetProxy.kt` | `c0917aedebc2b1de35eb53cc1152e6b08b7170025aee6d2ec9efefff1e00e043` |
| `src/main/kotlin/com/wangzan101/mika/core/net/ProxyAddress.kt` | `main/kotlin/com/wangzan101/mika/core/net/ProxyAddress.kt` | `53ab8ca28b97d233ae14169a74bea1ee9fded672678d100cf24c438ce71f2e18` |
| `src/main/kotlin/com/wangzan101/mika/core/net/RateLimitGovernor.kt` | `main/kotlin/com/wangzan101/mika/core/net/RateLimitGovernor.kt` | `714b532087b11f1c2886dff009dd69e15a7a755c9694d02bcc0d27cb43194160` |
| `src/main/kotlin/com/wangzan101/mika/core/net/UrlHost.kt` | `main/kotlin/com/wangzan101/mika/core/net/UrlHost.kt` | `20606167c1177d42e0dfcc9519f64f4a921d096a21a592f6dac206a596030a9e` |
| `src/main/kotlin/com/wangzan101/mika/core/oauth/AccountSession.kt` | `main/kotlin/com/wangzan101/mika/core/oauth/AccountSession.kt` | `ac5064d29afdeb180464e005c5365a00796b7a1638d2578398c4954ab69d738a` |
| `src/main/kotlin/com/wangzan101/mika/core/oauth/DeviceCode.kt` | `main/kotlin/com/wangzan101/mika/core/oauth/DeviceCode.kt` | `d2021da23503507e5248645acce1dac244dd4d4ee5b8d156b8bad4e77320613c` |
| `src/main/kotlin/com/wangzan101/mika/core/oauth/LoopbackCallback.kt` | `main/kotlin/com/wangzan101/mika/core/oauth/LoopbackCallback.kt` | `808fac8232ff8b02fad7e2d36d929e80956f973e0b11a05b72eb1699761836f3` |
| `src/main/kotlin/com/wangzan101/mika/core/oauth/OpenRouterAuth.kt` | `main/kotlin/com/wangzan101/mika/core/oauth/OpenRouterAuth.kt` | `267ebe203e15e36074f74838fdbbd4e8b02808c3eb446811371669561d8014da` |
| `src/main/kotlin/com/wangzan101/mika/core/oauth/Pkce.kt` | `main/kotlin/com/wangzan101/mika/core/oauth/Pkce.kt` | `8dc046a7e851e8e1dcc5cb5a55454b563f9cb5b5c3f7a87bcb5a6bd7952a71bc` |
| `src/main/kotlin/com/wangzan101/mika/core/oauth/XaiAuth.kt` | `main/kotlin/com/wangzan101/mika/core/oauth/XaiAuth.kt` | `7c3ea6e901bd4a478945bcf8c7e0b825108d2deb15b5d4a9b2ac6c3ce3016247` |
| `src/main/kotlin/com/wangzan101/mika/core/observation/Observation.kt` | `main/kotlin/com/wangzan101/mika/core/observation/Observation.kt` | `eabd15b80e1b7c24bbf837b67f2d08839369292f0076f7103f8085eb2e7235f3` |
| `src/main/kotlin/com/wangzan101/mika/core/observation/Untrusted.kt` | `main/kotlin/com/wangzan101/mika/core/observation/Untrusted.kt` | `96d5bd526620b2441ef66e822a17a3f726200709df85c2813f9fbd8b67c31744` |
| `src/main/kotlin/com/wangzan101/mika/core/personal/PersonalAgent.kt` | `main/kotlin/com/wangzan101/mika/core/personal/PersonalAgent.kt` | `113736d6d0be1e10ed9faaac83ea160129a40ec8191dbe6df75558b918e3db18` |
| `src/main/kotlin/com/wangzan101/mika/core/plugin/PluginTool.kt` | `main/kotlin/com/wangzan101/mika/core/plugin/PluginTool.kt` | `2554bf4ce3f5551a44d546d955c3322806943d850e81abb20f1f86a3d80d686c` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/CatchUp.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/CatchUp.kt` | `16dda139c63aaf1bb5edde00c4cc03b13b3e03df31be63a757c2510e3b81016b` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/CitedLines.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/CitedLines.kt` | `0f9447c4605d546bc2f118960b18c65a50392211ae1cd8fba6278f2aab1bba84` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/ContactIdentity.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/ContactIdentity.kt` | `0194076f8b52246ebe3030a21ecd927508fad49c65acd5ad3a233ae6544a2f89` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/ContactPool.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/ContactPool.kt` | `96e8619218f71951ead5ba24b534cab12939c2fc2c90f48da8edee8ec62f0cc9` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/DigestPool.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/DigestPool.kt` | `695f014dddfe8cb509512c827c56a605d79e69a40464d040ede98958c6244f8e` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/LearnBuffer.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/LearnBuffer.kt` | `67a99ffe8fa022ed7e71ad002941b7ae4ed6244e976a881cc138a4db5bc1507f` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/LearnLevel.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/LearnLevel.kt` | `886951c1c3481c0212ecf75cebf1a5939d7699103c187a9acd54a845ebce7f9a` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/LearnText.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/LearnText.kt` | `960cc4fbf3a045a4091f1df48580d5f821fca336c54ec506c27149c126ad2574` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/LearnTuning.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/LearnTuning.kt` | `d264659c35257354b4e5e192d5fa72d0bf765107a82b495e4a6caf3962a40e7d` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/ListenerGrant.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/ListenerGrant.kt` | `8313637e4dd66bf3c6bd0239f5a627513038b1160d5739b46f1d6ff8e86c3e04` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/LiveUpdates.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/LiveUpdates.kt` | `601062f99df668ba32d549a0f8bbe5582d33f625163abef13c58a9017690a9f4` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeDay.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeDay.kt` | `bdd908e014dadd35e29f9ac21a4f6656b90f2b66c55209a823969c8eca2f94b4` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeDedup.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeDedup.kt` | `47e18be1109140b2c4ee539dcfa401432851acac944f3e5e82f52a2f2f80f791` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeFilter.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeFilter.kt` | `98d1ad7702026a14ae08c2ea4972fbb8a0e1f91a1ebeb0f5e6de44d0adae8e1b` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeHints.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeHints.kt` | `b6acb844b9f8aeb30e185e7b301b16f3729220929db24a6dfc7792ece10caed8` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeInbox.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeInbox.kt` | `8fe49d66b2e7d135837f2f0f37a9e72018b06e43d475496c282793c601703458` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeJournal.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeJournal.kt` | `e30f8e6ef47a2e50f1c281b1681dba485694f1f8e591eee5e86499f05fa79196` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeLearn.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeLearn.kt` | `35c4abbe8df3c591486f60c23e16b5dc181b962c0b728e5f838b95f7f460ff96` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeNotes.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeNotes.kt` | `c2c50504b2ef1a7521dd59c86e6cef026e2eb6f74fc52bc60768cbe93642d7ca` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeRecord.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeRecord.kt` | `c34f1cb1791de4218f6c42df317b5f39b4bc680c99ea4bf3bca311d4914ec8bc` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeRuns.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeRuns.kt` | `ecfeccb8914a1d6bcb48f61a71aa5bcd0cfd4d5be1fc64ac7ce0074a9e9cb563` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeShapes.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeShapes.kt` | `ed9211ef5e8b71d782beee35fd4027ab4038f7acd13865509958aeba86094980` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeSource.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeSource.kt` | `3f624e62886bbd42ef4697d5ef326d76e11d7a949ae0b5eaf33d3d3fdf80a28b` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeSpan.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeSpan.kt` | `007999a86f1f1464dfdc538cbc56371b7fe5fa1202ef31971c4f52dc52f0a392` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeTalk.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeTalk.kt` | `e92dd43b8caa00ac2a0021c6aceb992fb6a6f867100c42aeffbee161da07eaa8` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/NoticeTriage.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/NoticeTriage.kt` | `75c77fdd7828e8ded4ca634073dabf8b86ed7bdebf8bea08249cef01397ac083` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/ObservedContext.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/ObservedContext.kt` | `a6611eecb94b584060bd3b66cbc46cbb727fe5353cb5331c2f7238c15f21cd99` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/ReplyJson.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/ReplyJson.kt` | `5db40f853f5510ba1b735e08220d088012464c4555146c4b3199e3c11718cf14` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/TopicPool.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/TopicPool.kt` | `0df66c70b5c153f294cb7a135bf3e921c7ca7593c84f0ad4e73bc2a683498d34` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/TriageConsent.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/TriageConsent.kt` | `e4cca046aaa00a40986861529d754d1e59e5b68457f0a17a5211ac5f606ea79a` |
| `src/main/kotlin/com/wangzan101/mika/core/proactive/TriagePlanner.kt` | `main/kotlin/com/wangzan101/mika/core/proactive/TriagePlanner.kt` | `c52f92f5d2393a7a6c75e9f6fa14cd9c5b5c30310fb5ff8adbd763693b5b0a14` |
| `src/main/kotlin/com/wangzan101/mika/core/prompt/Feedback.kt` | `main/kotlin/com/wangzan101/mika/core/prompt/Feedback.kt` | `6015a414019864c4314d6381d5f6b1766d78207248cba19a87e42c2b172603ee` |
| `src/main/kotlin/com/wangzan101/mika/core/prompt/PersonaPrompt.kt` | `main/kotlin/com/wangzan101/mika/core/prompt/PersonaPrompt.kt` | `c43b1e225cd615a5e012fcf0feac436ab6f4e70da1be7012619d97440b0d5f7e` |
| `src/main/kotlin/com/wangzan101/mika/core/prompt/PromptVersion.kt` | `main/kotlin/com/wangzan101/mika/core/prompt/PromptVersion.kt` | `5e6840ad1d7c03cb868e07527d16df1b7e6639d77486943a0d7dbf22ba49fb89` |
| `src/main/kotlin/com/wangzan101/mika/core/prompt/Prompts.kt` | `main/kotlin/com/wangzan101/mika/core/prompt/Prompts.kt` | `4dc0e715499b81b38483e95e13fec45fc2e6785767819f383c4803fac1c2d782` |
| `src/main/kotlin/com/wangzan101/mika/core/record/ConversationTokens.kt` | `main/kotlin/com/wangzan101/mika/core/record/ConversationTokens.kt` | `c7ea6b2f5de63c79885cfdc2a954b840d19e21d7d3398d93804ad213497fbc27` |
| `src/main/kotlin/com/wangzan101/mika/core/record/LegacyEvents.kt` | `main/kotlin/com/wangzan101/mika/core/record/LegacyEvents.kt` | `63ae421f69b90b0e9c9fcc4891bc2f1260e4d18b0591ce0c478bf91fd76ffd3b` |
| `src/main/kotlin/com/wangzan101/mika/core/record/Playback.kt` | `main/kotlin/com/wangzan101/mika/core/record/Playback.kt` | `142b70a73ca2f2b09b2056d803890d3bf30b87b55cf0bff3dfe00bbfed35130b` |
| `src/main/kotlin/com/wangzan101/mika/core/record/Redactor.kt` | `main/kotlin/com/wangzan101/mika/core/record/Redactor.kt` | `19341f62fe7ebb1667a5f5f609d029416b2c87886be27a96c25cf7e64bed89b7` |
| `src/main/kotlin/com/wangzan101/mika/core/record/RunEvent.kt` | `main/kotlin/com/wangzan101/mika/core/record/RunEvent.kt` | `3878b4b9fb3da3ea301c0a2643abb4c3bef55c58274eba7b927221bed7ecc166` |
| `src/main/kotlin/com/wangzan101/mika/core/record/RunMetrics.kt` | `main/kotlin/com/wangzan101/mika/core/record/RunMetrics.kt` | `23e4542ea366c8bda7d72d70e1527bdf7ebf8e415a27e0ba313f7a002cb9666c` |
| `src/main/kotlin/com/wangzan101/mika/core/record/RunMetricsStore.kt` | `main/kotlin/com/wangzan101/mika/core/record/RunMetricsStore.kt` | `2cc8eb095039026ee2b4b221bbd40b194e8b59c7fe194274f0cf512aa785ee9f` |
| `src/main/kotlin/com/wangzan101/mika/core/record/RunRecords.kt` | `main/kotlin/com/wangzan101/mika/core/record/RunRecords.kt` | `14a8996d5caf5ab93fc1a7e17c958b8f3f5a8d7fd2935131a020e7c5a0a35674` |
| `src/main/kotlin/com/wangzan101/mika/core/record/RunSink.kt` | `main/kotlin/com/wangzan101/mika/core/record/RunSink.kt` | `49ec5f0c8c8b9a77a2198124819331535075091d5494b8bd78763d7ad1adfb93` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/CompanionApi.kt` | `main/kotlin/com/wangzan101/mika/core/remote/CompanionApi.kt` | `2f8ac54ead527a538355e99f986096deba0074f5a9760e77760b961dc1a388a7` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/HttpServer.kt` | `main/kotlin/com/wangzan101/mika/core/remote/HttpServer.kt` | `d6d27b69b374878b33f5a2da6ca307057411d321409c70e0f0e520b9a9ac3ce7` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RelayClient.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RelayClient.kt` | `73127b2072118abd7711dfe546f26b40dffd1be2388a954500e0d2474457007b` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RelayGateway.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RelayGateway.kt` | `cf1e5680cca635ded04eca5565378d06b0b30ab94395121d9924cb7188f7fe4b` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteAccess.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteAccess.kt` | `b1ac879d1b74ec98e8eb0207336b16a975cdea32feb7aa43328dbc03ac680a99` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteCompanion.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteCompanion.kt` | `bf99c558de0d7656c3b33a0a2c25dca1e84e260e15df4ac52ccde5f19e8c7c5b` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteEndpoints.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteEndpoints.kt` | `8a5942a53077edfc8c8cc59c7522a6430878c3688cf33c6fedf5af877f6c8a8a` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteHistory.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteHistory.kt` | `a591bece7b24304afdd3ccfdbd4360e3df13c42b0639484edb6237ec67b984c2` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteHost.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteHost.kt` | `b9e891beaa21948f272615931613110f94399689e0ce563b3f56b78eeeedfc4b` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteTaskApi.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteTaskApi.kt` | `099e6932483a10dcf482bee8202125dcdf705fc8a2ed70de05c01d4a5f621d1f` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteTaskFiles.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteTaskFiles.kt` | `66f07ed91e3f8ec42f5bc18897bccedffc95720acd4793ae9ba6a51b9e1f3ea5` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteTaskService.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteTaskService.kt` | `4ed56bf71f2c6cc74e611c6d8d6d976ae8d360e639b6fb89dfb1f6f23a01a64e` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RemoteTasks.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RemoteTasks.kt` | `c954698070f1bfc08b3f48327141458c8105815ba2e5396ef8972ec31bec013a` |
| `src/main/kotlin/com/wangzan101/mika/core/remote/RunRecordExport.kt` | `main/kotlin/com/wangzan101/mika/core/remote/RunRecordExport.kt` | `a547a07fda20a1e3a383531eab2bac8549d2a8ce29b7f347b2412b0959586c28` |
| `src/main/kotlin/com/wangzan101/mika/core/replay/Replayer.kt` | `main/kotlin/com/wangzan101/mika/core/replay/Replayer.kt` | `3f5b082eedb1a723eb10a03a9d6a2f2b10cbc7a2e956329d0572afe0bb7a235b` |
| `src/main/kotlin/com/wangzan101/mika/core/replay/Route.kt` | `main/kotlin/com/wangzan101/mika/core/replay/Route.kt` | `01c2f23f2bd40a8822792b5b78a21ad22a4e26c1d7d5cb4216b21d8982b78f05` |
| `src/main/kotlin/com/wangzan101/mika/core/replay/RouteMatcher.kt` | `main/kotlin/com/wangzan101/mika/core/replay/RouteMatcher.kt` | `a2c8100d67f69b3012d5d5b9fb7bd1403cedecc5d089614d9f859e6ac5d07c51` |
| `src/main/kotlin/com/wangzan101/mika/core/replay/RouteRecorder.kt` | `main/kotlin/com/wangzan101/mika/core/replay/RouteRecorder.kt` | `b6c387160c3c59020d05015ab961864075b0044922ed2a990e69d1dcfdc2a17e` |
| `src/main/kotlin/com/wangzan101/mika/core/replay/RouteShare.kt` | `main/kotlin/com/wangzan101/mika/core/replay/RouteShare.kt` | `9dde0ab1360ad0c460da5bb9425817dfe5de2cca1da3faca36566402e823ad50` |
| `src/main/kotlin/com/wangzan101/mika/core/replay/RouteSlots.kt` | `main/kotlin/com/wangzan101/mika/core/replay/RouteSlots.kt` | `b18046d7fb1daea453ae6fa904858304fdc653e3ec9af638fc3336ec44209742` |
| `src/main/kotlin/com/wangzan101/mika/core/replay/RouteStore.kt` | `main/kotlin/com/wangzan101/mika/core/replay/RouteStore.kt` | `f67cae287baf786110cb3d301875a54491a6595537df1a29a1ef1b554882882b` |
| `src/main/kotlin/com/wangzan101/mika/core/resource/ResourceScope.kt` | `main/kotlin/com/wangzan101/mika/core/resource/ResourceScope.kt` | `f55a213402c843a16fd247d43ecad85cac119836aa82a803252d52af1ef1e4e9` |
| `src/main/kotlin/com/wangzan101/mika/core/risk/Irreversible.kt` | `main/kotlin/com/wangzan101/mika/core/risk/Irreversible.kt` | `dff9b6df5cc5205cf4065b178df6a0395e0edf35a48b43bb7aa6d5f81b39c045` |
| `src/main/kotlin/com/wangzan101/mika/core/run/Channel.kt` | `main/kotlin/com/wangzan101/mika/core/run/Channel.kt` | `841cd44ba6e6a3bdca1120995e71642337e51d46962433bf6af9c2ac83d1389b` |
| `src/main/kotlin/com/wangzan101/mika/core/run/ChannelGateway.kt` | `main/kotlin/com/wangzan101/mika/core/run/ChannelGateway.kt` | `bbfceab2fbaa12600dbaa9c10624efd37b6c57afb30e5058114bf8a55fa89592` |
| `src/main/kotlin/com/wangzan101/mika/core/run/Interaction.kt` | `main/kotlin/com/wangzan101/mika/core/run/Interaction.kt` | `ddb2d6bc5553942af95c9928984a1a6fceb4cece10c639b0c03f5022901890ff` |
| `src/main/kotlin/com/wangzan101/mika/core/run/Outbox.kt` | `main/kotlin/com/wangzan101/mika/core/run/Outbox.kt` | `f3b3855c5334b360fe3f4bbec72e954d5fa50900c26e9e79ecf1bd875a3de2b6` |
| `src/main/kotlin/com/wangzan101/mika/core/run/RunContracts.kt` | `main/kotlin/com/wangzan101/mika/core/run/RunContracts.kt` | `e1ca2243c5cab5ac613adc9c421a28e73df768496763d3ec3e10319430327daf` |
| `src/main/kotlin/com/wangzan101/mika/core/run/RunEventBus.kt` | `main/kotlin/com/wangzan101/mika/core/run/RunEventBus.kt` | `ec16aa6e98ce97807e13d6fa6bbed1a367afa8fea4d8185262c7cb0c44a87a6f` |
| `src/main/kotlin/com/wangzan101/mika/core/run/RunHandle.kt` | `main/kotlin/com/wangzan101/mika/core/run/RunHandle.kt` | `cfd0435612bd4d7ba90a730e171462b970dff790776c6ccd9251d30242987250` |
| `src/main/kotlin/com/wangzan101/mika/core/run/RunInbox.kt` | `main/kotlin/com/wangzan101/mika/core/run/RunInbox.kt` | `0b3191035e73b0806bc38e46f26fa51ee5ac0f9abd7497bd30e9a8e89999aee1` |
| `src/main/kotlin/com/wangzan101/mika/core/run/RunProvenance.kt` | `main/kotlin/com/wangzan101/mika/core/run/RunProvenance.kt` | `0af007d7297811d550546d35937d8d09d41c2ddc2c69362fdd1edc7c133942cc` |
| `src/main/kotlin/com/wangzan101/mika/core/run/RunStore.kt` | `main/kotlin/com/wangzan101/mika/core/run/RunStore.kt` | `98cef64276eb9d88f46a5f048256bc519f8402fea86eed72865cb0473c73a593` |
| `src/main/kotlin/com/wangzan101/mika/core/run/SteerSignal.kt` | `main/kotlin/com/wangzan101/mika/core/run/SteerSignal.kt` | `3ed3c14048f10f64fe03786ab9cfa12962a9dfd92c2a0b7976be471205096722` |
| `src/main/kotlin/com/wangzan101/mika/core/script/JsSource.kt` | `main/kotlin/com/wangzan101/mika/core/script/JsSource.kt` | `85cb527313f3a13132d60e0a42ace69c45394cb31908cd4023632d6bba6be9e6` |
| `src/main/kotlin/com/wangzan101/mika/core/search/DeepSeekSearch.kt` | `main/kotlin/com/wangzan101/mika/core/search/DeepSeekSearch.kt` | `e261e62b10876a8896d194b45df5b70278a3d61e3e824cfafee3d4eeecfb2e34` |
| `src/main/kotlin/com/wangzan101/mika/core/search/ExaSearch.kt` | `main/kotlin/com/wangzan101/mika/core/search/ExaSearch.kt` | `70cb84df5df8f811c0e4eb2d7e171df1de26c8e8f2084af09a34c3290ecc473c` |
| `src/main/kotlin/com/wangzan101/mika/core/search/GoogleGroundingSearch.kt` | `main/kotlin/com/wangzan101/mika/core/search/GoogleGroundingSearch.kt` | `5c50b914040ec2f33cc32c26634b39a5f5f0d8b62c404364ee9a4e6c4b9e95be` |
| `src/main/kotlin/com/wangzan101/mika/core/search/JinaSearch.kt` | `main/kotlin/com/wangzan101/mika/core/search/JinaSearch.kt` | `f3fd07399019e9139d34b152cd3d995c3eb7119065d75a2a7f6bc7be9e784352` |
| `src/main/kotlin/com/wangzan101/mika/core/search/SearchHttp.kt` | `main/kotlin/com/wangzan101/mika/core/search/SearchHttp.kt` | `ccd5bdd3cada25b05aae66d6e989ba5e165acffbadb868d5257fe08ca104a1fb` |
| `src/main/kotlin/com/wangzan101/mika/core/search/SearxngSearch.kt` | `main/kotlin/com/wangzan101/mika/core/search/SearxngSearch.kt` | `74fb38283d68c8c9e11e1cfdbc5fc5a5f3466a1aff220c702feb3f2bd03c5cd7` |
| `src/main/kotlin/com/wangzan101/mika/core/search/WebSearch.kt` | `main/kotlin/com/wangzan101/mika/core/search/WebSearch.kt` | `0220d09128acbc9085fda36c1c91c111c8ab80fb3ae8de57720769a41e577509` |
| `src/main/kotlin/com/wangzan101/mika/core/search/WebSearchProvider.kt` | `main/kotlin/com/wangzan101/mika/core/search/WebSearchProvider.kt` | `42511886ffaf7d1d6cd2d3efb97a9ce2ad071a4bfd43edaf443dd022274a115e` |
| `src/main/kotlin/com/wangzan101/mika/core/search/YouSearch.kt` | `main/kotlin/com/wangzan101/mika/core/search/YouSearch.kt` | `dcdfa14b1b1d19cf867344b9a18e3fb43814a6626ed9fd4eaf6f5f00e24dbeb8` |
| `src/main/kotlin/com/wangzan101/mika/core/self/SelfPort.kt` | `main/kotlin/com/wangzan101/mika/core/self/SelfPort.kt` | `229d3193d9a594fab0c0bb1fcac46e590af97b111a9bf0bdd3e91788d030dab5` |
| `src/main/kotlin/com/wangzan101/mika/core/self/SelfTools.kt` | `main/kotlin/com/wangzan101/mika/core/self/SelfTools.kt` | `531ae964bc2d305f9200f455000c01be544dcfb57a0b922088425ca624f74347` |
| `src/main/kotlin/com/wangzan101/mika/core/self/SelfUrlPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/self/SelfUrlPolicy.kt` | `e2b0d633e67a2fafd831481fcfc0cce48a39c2f7bb37b52128e8a16b671b3db0` |
| `src/main/kotlin/com/wangzan101/mika/core/selfcheck/SelfCheck.kt` | `main/kotlin/com/wangzan101/mika/core/selfcheck/SelfCheck.kt` | `c9ca89931a846f7803042105934062e7d57f72186b027936213233ccc11d4ab8` |
| `src/main/kotlin/com/wangzan101/mika/core/selfcheck/SelfCheckReport.kt` | `main/kotlin/com/wangzan101/mika/core/selfcheck/SelfCheckReport.kt` | `967dddd3dfa12a90cf587312b14f021f85ca3119aec6f6db1127e0fd7b4f307b` |
| `src/main/kotlin/com/wangzan101/mika/core/selfcheck/SelfCheckRunner.kt` | `main/kotlin/com/wangzan101/mika/core/selfcheck/SelfCheckRunner.kt` | `411a6bd1c1313037d4ba932f6a1449ded4268858d854097fd72a6b4e8bc96626` |
| `src/main/kotlin/com/wangzan101/mika/core/settings/SelfConfig.kt` | `main/kotlin/com/wangzan101/mika/core/settings/SelfConfig.kt` | `ba0a551cde1e8bc3a70f3163ec8f1066e94077ecdaec463f0bc94e898326de05` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/AccessibilityRepair.kt` | `main/kotlin/com/wangzan101/mika/core/shell/AccessibilityRepair.kt` | `7718f23f56671fd0d1a9584751ac9618e30b6c17f6515bc8b7ab84e264a94e7e` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/BuiltinShell.kt` | `main/kotlin/com/wangzan101/mika/core/shell/BuiltinShell.kt` | `4e0c8d3ac8ddf9dab3127cb3ac3c0b2487bf4f908b1d4861e289628925510486` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/BuiltinShellEngine.kt` | `main/kotlin/com/wangzan101/mika/core/shell/BuiltinShellEngine.kt` | `fce187cefe348eb1ce266cbb65bec3ccc796b02cbb400d83cee0d6c8783baaa9` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/DevtoolsSocket.kt` | `main/kotlin/com/wangzan101/mika/core/shell/DevtoolsSocket.kt` | `4524ee3419c26a0cdf902dde60bc09f4e28a706a2e0a8bbc76ce5f0bfa60feac` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/FakeBuiltinShellControl.kt` | `main/kotlin/com/wangzan101/mika/core/shell/FakeBuiltinShellControl.kt` | `92d274128196e6cf3a0ca9d0984c1bb3b121145e7f7fdb48b11e21c11f8f8f59` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/HelperHandoff.kt` | `main/kotlin/com/wangzan101/mika/core/shell/HelperHandoff.kt` | `71631bbc8ba2d5262fba505d8978afcf378d3cb3fb971040669096ae97e3de50` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/HelperLink.kt` | `main/kotlin/com/wangzan101/mika/core/shell/HelperLink.kt` | `fb28f92ec92133e60d2ed0a13c9ec12f0d0fc5eed2781151afbd949c01a3f79c` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/HelperRestore.kt` | `main/kotlin/com/wangzan101/mika/core/shell/HelperRestore.kt` | `e8172eb25daefb3bd3f45a335585aa67da8114d9e733edc115faf35fd8a0a511` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/PairingScreen.kt` | `main/kotlin/com/wangzan101/mika/core/shell/PairingScreen.kt` | `f4d815706d491521ecdc562caecdc536e71bf89a966221abd6a55954536fa8fe` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/PhoneSetupFlow.kt` | `main/kotlin/com/wangzan101/mika/core/shell/PhoneSetupFlow.kt` | `ec62148345be95e761629d362f17a574fdb324f19002b876cdb45896f692ebc0` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/RecoveryPermissions.kt` | `main/kotlin/com/wangzan101/mika/core/shell/RecoveryPermissions.kt` | `8682b6ecd6acbab61ad936e08171ec6d5aa09f2f58c29dee70bc3477f92d9678` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/RecoveryPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/shell/RecoveryPolicy.kt` | `2d2aff0d7d01595191a03868cc3562ebac31fd0a91722bbc1b955566ae56cd78` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/RootAccess.kt` | `main/kotlin/com/wangzan101/mika/core/shell/RootAccess.kt` | `ec3c9fde43a90bf9b09b165e13702836325c9f8cc90f2582c3c10af5a9ed4209` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/RootCommandSession.kt` | `main/kotlin/com/wangzan101/mika/core/shell/RootCommandSession.kt` | `0bb11164c268e2e0051fcbd5b64783507eacef89fd786f261ad89b943550738a` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/ShizukuTransport.kt` | `main/kotlin/com/wangzan101/mika/core/shell/ShizukuTransport.kt` | `73a690fda57f9dde0b298fd9ce87375142c48a085c10c32e40b218037f138edc` |
| `src/main/kotlin/com/wangzan101/mika/core/shell/WirelessDebuggingAutoOn.kt` | `main/kotlin/com/wangzan101/mika/core/shell/WirelessDebuggingAutoOn.kt` | `d8823cda2371444ac5983c5b1dafafb3df97785d2454a21ee14808437aac3be4` |
| `src/main/kotlin/com/wangzan101/mika/core/skills/PersonalSkills.kt` | `main/kotlin/com/wangzan101/mika/core/skills/PersonalSkills.kt` | `1d5fa3c6aee9fe498a58ef07aa31652c49861ce61e5e40c5d4445bf047d81164` |
| `src/main/kotlin/com/wangzan101/mika/core/skills/PluginSkills.kt` | `main/kotlin/com/wangzan101/mika/core/skills/PluginSkills.kt` | `2af190e7902b2adde3b59a2ca3564f0c511c63ff7e5b957de72e0408e413af3f` |
| `src/main/kotlin/com/wangzan101/mika/core/skills/SkillDrafter.kt` | `main/kotlin/com/wangzan101/mika/core/skills/SkillDrafter.kt` | `49ebca26a9871af1d0d7e2529edf244830716b22b538d6c4bcc256dd34bf8aa3` |
| `src/main/kotlin/com/wangzan101/mika/core/skills/SkillFollow.kt` | `main/kotlin/com/wangzan101/mika/core/skills/SkillFollow.kt` | `91d95dce63b6cf32e772f4ac6fe3e533f5405771b8cb371f3f94043eba630009` |
| `src/main/kotlin/com/wangzan101/mika/core/skills/SkillImport.kt` | `main/kotlin/com/wangzan101/mika/core/skills/SkillImport.kt` | `3303c98648f30d1700412d747789367e1303dec4fdf64fbe4e522a9d0b325c0a` |
| `src/main/kotlin/com/wangzan101/mika/core/skills/SkillOutcomes.kt` | `main/kotlin/com/wangzan101/mika/core/skills/SkillOutcomes.kt` | `85d6db89fe262d2af5263f4c2d67f1a6b6230a60402f6ab921292577c0daf925` |
| `src/main/kotlin/com/wangzan101/mika/core/skills/SkillRedactor.kt` | `main/kotlin/com/wangzan101/mika/core/skills/SkillRedactor.kt` | `0568183c67364b17e415f355c08cf4bbc4dec8f2deb9d9bb73570e8ab258a4c9` |
| `src/main/kotlin/com/wangzan101/mika/core/teach/Teach.kt` | `main/kotlin/com/wangzan101/mika/core/teach/Teach.kt` | `b3eb469a3d2907b0393e03e1fd31bd2f30fbd55222e693c7bf84cf62fc0cf84b` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/ActionPass.kt` | `main/kotlin/com/wangzan101/mika/core/tool/ActionPass.kt` | `e2e74b7654bc3514cc7aa7ec573cc176e6c416c6e2c31cbcc59f7391e6d04037` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/AgentTool.kt` | `main/kotlin/com/wangzan101/mika/core/tool/AgentTool.kt` | `ce18f51d2454f84c84a348defe5ca0b322a84ec634050c1e79a30937a7c825d2` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/Args.kt` | `main/kotlin/com/wangzan101/mika/core/tool/Args.kt` | `bd47919bcc84506c1f709022e0aec31aec3ccb2db76f7018bd84bfdbc26e2651` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/AskPort.kt` | `main/kotlin/com/wangzan101/mika/core/tool/AskPort.kt` | `c7899b8c596e20e811a6439877ec3b7d2d1344afa2b8029e969cbb52f63a9c59` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/CallJson.kt` | `main/kotlin/com/wangzan101/mika/core/tool/CallJson.kt` | `31b0138f181f40a7688bd5c97e034be964aaae8881b8f38ea426504961ec48a9` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/EvidenceLog.kt` | `main/kotlin/com/wangzan101/mika/core/tool/EvidenceLog.kt` | `4d68aa3c801fb1ece91e065ceedc61f3bae9da8589ee3efb60ff454729d67dc0` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/LegacyNames.kt` | `main/kotlin/com/wangzan101/mika/core/tool/LegacyNames.kt` | `97a71068300f26601ac9fc82985d87d26894d15167951dda71ccb4026dba78e6` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/LinkPolicy.kt` | `main/kotlin/com/wangzan101/mika/core/tool/LinkPolicy.kt` | `e7c7acb217b89b9a74071801f2b79b937dbd24970fa861e19fe1d04b8e165fe2` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/OutputClip.kt` | `main/kotlin/com/wangzan101/mika/core/tool/OutputClip.kt` | `4c93d7b71516eca0c5e9821d7b6fab062145b61382248c2358c19669d3a077f1` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/SubActions.kt` | `main/kotlin/com/wangzan101/mika/core/tool/SubActions.kt` | `87e29fc5ca99951113b4caab6e329657ab4269aea3cc876254b2ff13876e5288` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/SurfaceLayer.kt` | `main/kotlin/com/wangzan101/mika/core/tool/SurfaceLayer.kt` | `b74cb0fd7cfaeba68524f8eb91b3d9bf5afdacf0817bcd959db8b835930bb5a3` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/ToolContext.kt` | `main/kotlin/com/wangzan101/mika/core/tool/ToolContext.kt` | `2459ff6f706b6d21a12b9b1635c6a333e82fe0e8b8b3b510a8bdf75dbc5d54fe` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/ToolDef.kt` | `main/kotlin/com/wangzan101/mika/core/tool/ToolDef.kt` | `c644a1bf2a1ec9ab1708fb0acac38c54637a6364e0bebe6b4d8c642a5e3f422b` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/ToolDispatcher.kt` | `main/kotlin/com/wangzan101/mika/core/tool/ToolDispatcher.kt` | `1cd8b698fb93cdccf84c650c127dfe51a673b701598581f7c47aac91ea720257` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/ToolGroups.kt` | `main/kotlin/com/wangzan101/mika/core/tool/ToolGroups.kt` | `23728890113023d94dd5020d19550d22b14fc4ec967695f116a8c3bd2631205f` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/ToolRegistry.kt` | `main/kotlin/com/wangzan101/mika/core/tool/ToolRegistry.kt` | `a30bca5a91edfb66bc8ee94d0e5544a0447b6a8789a21c09c1e29dd7439f914f` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/ToolResults.kt` | `main/kotlin/com/wangzan101/mika/core/tool/ToolResults.kt` | `786746155c9c7424ec5f4d6eb334fda55a0cb00b6ce691b7c57bfada005c9a58` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/Tools.kt` | `main/kotlin/com/wangzan101/mika/core/tool/Tools.kt` | `527a3b16d3c898cff84a4c8c4aaec20c4d8664e477a25985f87caa69563b7ae9` |
| `src/main/kotlin/com/wangzan101/mika/core/tool/Until.kt` | `main/kotlin/com/wangzan101/mika/core/tool/Until.kt` | `5cd3c048297951ef1653a77ab065333d470d3adfa55d7c0f30303ea059479955` |
| `src/main/kotlin/com/wangzan101/mika/core/trace/RunTrace.kt` | `main/kotlin/com/wangzan101/mika/core/trace/RunTrace.kt` | `18eff598d8660e52cd16ee910affd64d6a351d43800c4155d542acf1019e476e` |
| `src/main/kotlin/com/wangzan101/mika/core/trace/TracePayload.kt` | `main/kotlin/com/wangzan101/mika/core/trace/TracePayload.kt` | `439aa71f9e3a21e0799942794545835dce6f646810813cca7d0db0ad09e85fb5` |
| `src/main/kotlin/com/wangzan101/mika/core/trigger/ConditionCheck.kt` | `main/kotlin/com/wangzan101/mika/core/trigger/ConditionCheck.kt` | `f9332988bdd986e45dd1f44f008fbf48236581e657393b2694ab1012a425fab1` |
| `src/main/kotlin/com/wangzan101/mika/core/trigger/ConditionOutcome.kt` | `main/kotlin/com/wangzan101/mika/core/trigger/ConditionOutcome.kt` | `666f991288eef223618682e3eddebf26e80e64200a2743b1b8fd151053309de4` |
| `src/main/kotlin/com/wangzan101/mika/core/trigger/PlanEditor.kt` | `main/kotlin/com/wangzan101/mika/core/trigger/PlanEditor.kt` | `ed01f3bdbd57b91c45445a085cf7348f3b3b24082203fba6bbd751b8a4dac869` |
| `src/main/kotlin/com/wangzan101/mika/core/trigger/ScheduleAdmin.kt` | `main/kotlin/com/wangzan101/mika/core/trigger/ScheduleAdmin.kt` | `26c3d070c3e9599edce046579e520fd055a16d60de3111dbacaece2db2906cc4` |
| `src/main/kotlin/com/wangzan101/mika/core/trigger/Triggers.kt` | `main/kotlin/com/wangzan101/mika/core/trigger/Triggers.kt` | `c0563cdc36ccf6b5bc42adde7f4afc3edfd560c281bc82d674020bf75e8e9097` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/Accuracy.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/Accuracy.kt` | `dff8184ae78f95ab3976cacdce4e5b1741a898114522226df975f85b0d78de93` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ActionEffect.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ActionEffect.kt` | `7ae1c318304fc0ea03a98b7146d18b77542bc4f90119b28c6bcd52f08451b9b4` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/AfterTaskMarks.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/AfterTaskMarks.kt` | `2bb8a7ec6506e5dfd086da5767247c73c8a246a324ea5b3c3475ea20ed099d3d` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/AppAccessFallback.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/AppAccessFallback.kt` | `5197c2d40b9eda0156f8bbfb856fd87194b3de4df22335e9471c94ff39c9442a` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/AppAccessScreenPort.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/AppAccessScreenPort.kt` | `61c48baf8115eef094e2b315d893d73c647457298265830ee4ed69199bb71d75` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/AppCopies.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/AppCopies.kt` | `357670201dcbaf80809b000926b48909adf9cb7e7b8305856a9839d1764ee2ab` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/BackAffordance.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/BackAffordance.kt` | `6aa1513ea9bc57bca7a44a8ac3d7accd7d4bf4d9f29cab1da8255e79a66cb9e2` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/Described.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/Described.kt` | `84c804ea70e6bd231df6fffc626e4630cf8b8fdbd082ba8b054741d9912290df` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/DwellStop.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/DwellStop.kt` | `1d037b4cffb89dd165337abbac430b609b417f7288db850faad7e1e1768ec390` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/EffectTuning.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/EffectTuning.kt` | `08ea779619f50d04a568eae3735aac0844c5bb8745478efc9f692b1ee11af302` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ElementContext.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ElementContext.kt` | `62b3bee8fb2550eefb1295c8d6a291f9e1ed3be4c735a0c70ad125703be8b422` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/GateView.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/GateView.kt` | `da42dbf27247a6405c6996a3917d95e55bbcafe86f74f810bcb62eeb1974d9fb` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/Hant.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/Hant.kt` | `286508e95c145d36f7cce3c8dd9aecd2a6e974989f42c6d3cfcf1f00a814693d` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/IdleScroll.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/IdleScroll.kt` | `a597466ec4888e02981aa696d62cd162d3341f26002f25275a1aa36dd5041790` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/InterfaceUpdate.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/InterfaceUpdate.kt` | `1c79e3074cadf28a4da6f0ac61a5649628290e9e161bd1cf525f14b3e63d821b` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/Interfaces.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/Interfaces.kt` | `49f2d037e834766ec8d85f620a59fc3b9030dd9e5c058db29c7ff95ee9c72ae6` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/KeyCombos.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/KeyCombos.kt` | `d15d4e67713ac033489876d71f621a2cc26b12e9a170ba57fa2ee389fc405f4c` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/LaunchChooser.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/LaunchChooser.kt` | `01c75fa0aa04f50a286cc83929882b9542ad84f0e249687b2921aa16497ff841` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/LimitNotice.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/LimitNotice.kt` | `910e834de10c15e2a79161683c2eda91c7e764498eac5c13c08b007bf1ef0c93` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/Pace.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/Pace.kt` | `8ca27d77f6e54e5f1091e647d254a7ef127fde26457482a8fa776021bdb8825a` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/PageInfo.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/PageInfo.kt` | `9c6b61920a9bdf2b8f13a15a743364e4f4af8ece35bc8e442d45077b4393094f` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/PlacePace.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/PlacePace.kt` | `b69fe8f88e22f1cc452e3fc27b776b478ac640ceace803a0fb9fc9f1540ff50a` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/PressKeys.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/PressKeys.kt` | `2d9d5602f809e277665b19442b09ba14fabceae178a054bf2d0487d1d4058f04` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/RefStabilizer.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/RefStabilizer.kt` | `5a61aaa604f96a93b751b77a4e04583f6dea9fa6f64658cf9ccf6933da01bd54` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenContext.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ScreenContext.kt` | `c6d1c44612b3720af9fbfda29869a2a7307652270459989b04dc76e5d3b4848b` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenDiagnosis.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ScreenDiagnosis.kt` | `19809d1f8efa542df6136244f786701b2d6bf54d775ab924d1950aa18bbd0987` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenMap.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ScreenMap.kt` | `97e285e896136cad545bafabb49bb9a72db131a508fca89278203cd3da2581a3` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenPort.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ScreenPort.kt` | `927a0589ac69074b6ff121f7976c09dedd9c5a182c3b7a00e5166cbaab51f76f` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenSession.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ScreenSession.kt` | `4c87afaeb9c8dc5e7464a7d774022c626e18d90ad4f1e493491d21206ca427f0` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenText.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/ScreenText.kt` | `3f9bb37b31f692315ac6c6453c0011d30ca231d0c9d2cfd5de44142ba108bcf3` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/Surface.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/Surface.kt` | `267f4385665286b0d4bf5799e81051d4e53a35e12df685abf69730e2423f6994` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/SystemAction.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/SystemAction.kt` | `5345a50d35b34ca9532c0e4160310ae4652ca9390994201a943b0ae7e9fd6c91` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/TreeQuality.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/TreeQuality.kt` | `1584fa4f455ca4d1bd5f7684f4c8da2610bca3f3d5dd90caf1e08099eb3c36cb` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/UiTree.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/UiTree.kt` | `65a780faa1bd4271a8114d1adec3c287cee326dfaf78f7fc557e4f7e24e260a3` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/UiTreeJson.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/UiTreeJson.kt` | `c916dbb1ba196abde42f173548b6072ad5e376a8e7b42463e4f8324fec0b5a39` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/UnseenField.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/UnseenField.kt` | `b49220deffee4bca8a3585a37d8c84f91fdba314276171a9355b1f11780584bc` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/UntilWait.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/UntilWait.kt` | `75a1fd573e6519a6d5fa6c86f7fccf3017435cae7f0faec98ce8738820a725e2` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/VisibleText.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/VisibleText.kt` | `fb4d62ee0c7d0000e1556be28423c257d39280856cbf04c02685e8bdd1479e4f` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/WheelOutcome.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/WheelOutcome.kt` | `87d3d0aad81bb693de88a7223186db679e48b2358adfb10d395cfb5941e67dd8` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/Diagnose.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/Diagnose.kt` | `77c523604b2085e2f33e3193412a4582d14dd439f6a327ca1eebd635eda6474a` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/KeyTools.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/KeyTools.kt` | `9cd9fb5cec7aa9a973538975924c250a2cea0b04f549bdaef864140f065e75cb` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/ReadTools.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/ReadTools.kt` | `1d5a73299ce2877df3cffadc5697f58799c9940c1409676d5a457d47c9c381c3` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/ScreenTool.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/ScreenTool.kt` | `a42cb733aff6b3baf7e5cfbb02a597d636d872b1188664b4c3f8d807bc237198` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/ScrollTools.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/ScrollTools.kt` | `8c10ece9e48695acae22951c72ef7d3a6e7cccea2788c211cc752e0e9a2004f2` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/Tap.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/Tap.kt` | `8ddbb694373339bdd4f919ae04e7c4ac29e15c4b93027a90c413f0d20a127bff` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/TextTools.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/TextTools.kt` | `9d82c1259f37188ff4d0a745ac8f5175e00b830396fb7ed4c3cd5c48d77807d7` |
| `src/main/kotlin/com/wangzan101/mika/core/uistate/tools/VisionTools.kt` | `main/kotlin/com/wangzan101/mika/core/uistate/tools/VisionTools.kt` | `2f98123c89a3ad837ef5586939f23e7e89a43bf6c0875162f3bf3d6c83f2e719` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/ConversationUsage.kt` | `main/kotlin/com/wangzan101/mika/core/usage/ConversationUsage.kt` | `ece37696d9017b9b1a785e8389b082862c338d733999837e62739e13ddbadd76` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/DeepSeekPricing.kt` | `main/kotlin/com/wangzan101/mika/core/usage/DeepSeekPricing.kt` | `710870156acaa2d9400258e88488e5174ad88e68b10b0265cb3d840f68faf828` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/MeteredModel.kt` | `main/kotlin/com/wangzan101/mika/core/usage/MeteredModel.kt` | `bd6cb21c353f420c4b70c05eba584ed2c9e476f0e21def2e636eb3f0194792a7` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/ModelHttpAttempts.kt` | `main/kotlin/com/wangzan101/mika/core/usage/ModelHttpAttempts.kt` | `7b570f1e1e4bbeafb47e4a1fd9113300dde140fdc9f136466ec8dbddba27a02e` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/ProactiveBudget.kt` | `main/kotlin/com/wangzan101/mika/core/usage/ProactiveBudget.kt` | `d7979b7c11101ad7d23f470616be3cab256fdbd09dd36d53bc3df1308247d3b4` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/ProviderAllowance.kt` | `main/kotlin/com/wangzan101/mika/core/usage/ProviderAllowance.kt` | `ba3f6d8ca275b33eaed97bba474ad7cd36019139d9215a89a36cdbc1ebf711f8` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/RunUsageTally.kt` | `main/kotlin/com/wangzan101/mika/core/usage/RunUsageTally.kt` | `54d5280558923b067dfa8cd60a8bf9fe40721ea8e950ae569ce94ac89858ce10` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/TokenBudgetLimits.kt` | `main/kotlin/com/wangzan101/mika/core/usage/TokenBudgetLimits.kt` | `236034ef75f3d85a107a1d4d5bbf05043f57b5d1bd82d74b431143597dc86be5` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/UsageLedger.kt` | `main/kotlin/com/wangzan101/mika/core/usage/UsageLedger.kt` | `9cbbd290c8368522a89f2b2dd5713d5e0d945c75944756d61f0de124725f463a` |
| `src/main/kotlin/com/wangzan101/mika/core/usage/UsageQuery.kt` | `main/kotlin/com/wangzan101/mika/core/usage/UsageQuery.kt` | `95ff0926fe4c44b4f35c90b6120386866f4a79dcbaf0c07de440102acceb8bed` |
| `src/main/kotlin/com/wangzan101/mika/core/userscreen/UserScreen.kt` | `main/kotlin/com/wangzan101/mika/core/userscreen/UserScreen.kt` | `a72c4146ced954addb96cf8328cc456798ad3a221c5bcc4736136bfcb6289c65` |
| `src/main/kotlin/com/wangzan101/mika/core/userscreen/UserScreenMessage.kt` | `main/kotlin/com/wangzan101/mika/core/userscreen/UserScreenMessage.kt` | `cab269f2130ea97d0c8660a886d25807fbf5f55d09d2a48247708d5c70c26d2f` |
| `src/main/kotlin/com/wangzan101/mika/core/userscreen/UserScreenPrompt.kt` | `main/kotlin/com/wangzan101/mika/core/userscreen/UserScreenPrompt.kt` | `ccc2c5fae85553e5ee20e76b7ec1b61c1b19e1122e4d63898fa77056a920df5c` |
| `src/main/kotlin/com/wangzan101/mika/core/userscreen/UserScreenText.kt` | `main/kotlin/com/wangzan101/mika/core/userscreen/UserScreenText.kt` | `25bfb0643ce8da732c33e4f989c97a599d8cda110b85b8c9355af8bb486dd354` |
| `src/main/kotlin/com/wangzan101/mika/core/verify/AnswerSources.kt` | `main/kotlin/com/wangzan101/mika/core/verify/AnswerSources.kt` | `55e5e313f4adf2a947ccf5f028a41dd8509021c3a0668950f84c1703be5665c1` |
| `src/main/kotlin/com/wangzan101/mika/core/verify/EvidenceLedger.kt` | `main/kotlin/com/wangzan101/mika/core/verify/EvidenceLedger.kt` | `daa13c9a59dc2457898e24c721335285f1516db9eefe5c37730399357ec1d3b2` |
| `src/main/kotlin/com/wangzan101/mika/core/verify/Grounding.kt` | `main/kotlin/com/wangzan101/mika/core/verify/Grounding.kt` | `1ec1290c6cc70c44a2904089d2efe97d70d196f9408c849f6fa7ca2a6270abb1` |
| `src/main/kotlin/com/wangzan101/mika/core/verify/Verifier.kt` | `main/kotlin/com/wangzan101/mika/core/verify/Verifier.kt` | `74ca73c56c7378f96f524736f4e1a7b1a66285cb1c70aa138ca6a8ed8ec5b7e0` |
| `src/main/kotlin/com/wangzan101/mika/core/vision/ImageOps.kt` | `main/kotlin/com/wangzan101/mika/core/vision/ImageOps.kt` | `9dd915d916f5743e6785635e921952bf8c47f6d24c8a268e5ff1bb9fd1a7d24e` |
| `src/main/kotlin/com/wangzan101/mika/core/vision/LocateRegistry.kt` | `main/kotlin/com/wangzan101/mika/core/vision/LocateRegistry.kt` | `1e6f66eb7ffbaa9f15320d950e4c113e6ff77d03a3226db029b9f1c77b0a2454` |
| `src/main/kotlin/com/wangzan101/mika/core/vision/Locator.kt` | `main/kotlin/com/wangzan101/mika/core/vision/Locator.kt` | `3a9de299887bd57653bd74ed7a1adfdb858176871744bc5bc630917c38f0266f` |
| `src/main/kotlin/com/wangzan101/mika/core/vision/ModelImage.kt` | `main/kotlin/com/wangzan101/mika/core/vision/ModelImage.kt` | `7b3fd9fa8e8bb5f4c2fa43547df813c46c1ccdae78ee5e53240afeb3ab0b5f13` |
| `src/main/kotlin/com/wangzan101/mika/core/vision/VisionService.kt` | `main/kotlin/com/wangzan101/mika/core/vision/VisionService.kt` | `755f7d42be1d2c4040e00c8c38f70d7e9e540c3c387f67e07f3c7be463133591` |
| `src/main/kotlin/com/wangzan101/mika/core/visual/FrameGrid.kt` | `main/kotlin/com/wangzan101/mika/core/visual/FrameGrid.kt` | `faf194222585f8fc9eb58027e3698a0967eceac4103b085e001c78d7d4677dc3` |
| `src/main/kotlin/com/wangzan101/mika/core/visual/FrameTuning.kt` | `main/kotlin/com/wangzan101/mika/core/visual/FrameTuning.kt` | `5a97323a8c78bb9a8d3752b400f030a1b0d41fb67647d58837b10a483827a0f2` |
| `src/main/kotlin/com/wangzan101/mika/core/visual/Shots.kt` | `main/kotlin/com/wangzan101/mika/core/visual/Shots.kt` | `0115221959f52da19d589e358ccea283c0db1047efc7e9455412e6a0f1b949ce` |
| `src/main/kotlin/com/wangzan101/mika/core/wechat/WechatApi.kt` | `main/kotlin/com/wangzan101/mika/core/wechat/WechatApi.kt` | `473ce97867a28dfbce16310532d9e81e93468d05a2b080953eb62c944e82a466` |
| `src/main/kotlin/com/wangzan101/mika/core/wechat/WechatImages.kt` | `main/kotlin/com/wangzan101/mika/core/wechat/WechatImages.kt` | `25f86d72d211bb2922ef5313681db48349cf01decf7277527ec45cceab61e70d` |
| `src/main/kotlin/com/wangzan101/mika/core/workspace/FdSys.kt` | `main/kotlin/com/wangzan101/mika/core/workspace/FdSys.kt` | `4b120a7844698d882aee220fabaa6a773002066e57779f1f123383f19f6334fc` |
| `src/main/kotlin/com/wangzan101/mika/core/workspace/SandboxError.kt` | `main/kotlin/com/wangzan101/mika/core/workspace/SandboxError.kt` | `3fce6175eef02732180bbe536419ea90175b466298dec21c53268eb9e4c9da94` |
| `src/main/kotlin/com/wangzan101/mika/core/workspace/SandboxPaths.kt` | `main/kotlin/com/wangzan101/mika/core/workspace/SandboxPaths.kt` | `1a87fd43ff1a3b53c74c4962583763246a4582c59d5fb7d3f8dc3cca1ad1a3f7` |
| `src/main/kotlin/com/wangzan101/mika/core/workspace/SandboxTree.kt` | `main/kotlin/com/wangzan101/mika/core/workspace/SandboxTree.kt` | `54ddc47ae05e8ff9f44094b20f52324946b4dd7bdeb87b30ebfe427f40d8f563` |
| `src/main/kotlin/com/wangzan101/mika/core/workspace/WorkspaceFileGate.kt` | `main/kotlin/com/wangzan101/mika/core/workspace/WorkspaceFileGate.kt` | `f9d7aeb2e6abfcaef4e99d427829d716cb9eb47ffaeb37956f78880c1f20c6a0` |
| `src/main/kotlin/com/wangzan101/mika/core/workspace/WorkspacePathCheck.kt` | `main/kotlin/com/wangzan101/mika/core/workspace/WorkspacePathCheck.kt` | `37913a8a5fd22d5dc1f19dadc4539bc4fc9d728a30ff68d6c0e714d4ae74630a` |

### `src/test/kotlin`

| module path | upstream path | SHA-256 |
| --- | --- | --- |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopFrameTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopFrameTest.kt` | `51d3284785841f0212324661c5bbe2976d01b4a457041133365a16416f2da518` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopHistoryHintTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopHistoryHintTest.kt` | `6b9848eea656683c58a85f3251f280830890322dac5e05aaac085544a88a27ed` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopInputTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopInputTest.kt` | `2e1d7fa9e941ed22ca5ce76e3b1e4473c10ca73bc296c7524aea79cf482c3e22` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopKnowledgeTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopKnowledgeTest.kt` | `0b75ad87019e824cb808a6372a0ce8ad24b2250c9da82058569055890a59d46f` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopLightTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopLightTest.kt` | `edcdbef5bdffe0ff1f9e319494f9ef83f561789bd19bdb340cba642889189b4e` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopMemoryTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopMemoryTest.kt` | `f57a79a6864d82ba08b41fba89ab9f1822492a3884c86c74489074d3f2630838` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopReplayTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopReplayTest.kt` | `aedd7290a5e304b55bcacbd7e3da51bcea4cbab14234db95c6ab5ac85a3a9963` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopSandboxTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopSandboxTest.kt` | `3bdd744fee6153a63f23093101329de0ee2c79d05767cd65bccc1cbb1289b773` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopSkillTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopSkillTest.kt` | `75535631c050fcdb2004667aa8f1ff00923d5e404dd22355b937782eb24139a9` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopTakeoverTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopTakeoverTest.kt` | `a4b3c55614473f6a7547e602865f4d3d4a7bc4e95f4af247c26b240762cdf7af` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopTest.kt` | `fc96bad7f5d6c7b2a7e9fd41593fa2f9308bbeda918cc087ad99e459f37f909c` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopUserScreenTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopUserScreenTest.kt` | `6f1310f0732d05f6bf40855d55cf26b51a072a998f36f94817c1c283c2f559f4` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopVerifyTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopVerifyTest.kt` | `a63b0a45b610a25b8989e94a737cbacbce7c95cdf63d97b48169464e0e04ac0c` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AgentLoopWebKnowledgeTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AgentLoopWebKnowledgeTest.kt` | `2315f02082d8e5ef0a22cbe892bbee73296531c70e7d17a3e596bf75dd47f224` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AttachedPageTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AttachedPageTest.kt` | `4fbc37b19d2620ae6c2d7b1dd9173d0a5df8119c7a2ea10e787b754738ad51db` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/AttachmentLinesTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/AttachmentLinesTest.kt` | `c6bed3b970e9a2eabc1dda38e58b635a065d01957b02d6ea6e29bfd8351983e2` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/BatchRunnerTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/BatchRunnerTest.kt` | `a03aef8ae8c5aaa997bfbac5385dedb3efb79d37bed4cb6ea712fb5d7ee4c22d` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/BatchWaitTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/BatchWaitTest.kt` | `fec8d654854b7cf121722f555a9163413a0527b790cffb37ca316e016dd23ced` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ContextBuilderTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ContextBuilderTest.kt` | `4df9da95fba872a45660ba99ee4edcc4485ae836770c4f7ad314db8a84db03de` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ContextCompressorTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ContextCompressorTest.kt` | `b3163ee6c533fecc71fac3e025df66d154fa92bc529d5931065f7b1d8e3bcee6` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ContextLimitsTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ContextLimitsTest.kt` | `e38666e4dd143d1f777dbf495c2f99de6a26e529dd37865e2a8b489ff48460a2` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ContextRecoveryTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ContextRecoveryTest.kt` | `bb436dbe37ccc6b6926ea424864b87c6883359890b1cfbca9ce4cea80565c26f` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ContextTestSupport.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ContextTestSupport.kt` | `461afad99a55832482070425e723f77d31fa9b2b2c414a8af8ae0616591678a8` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ConversationTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ConversationTest.kt` | `e71aa0f5ac0acb78de85852a8ab21c7505f72cef6ad69dbdd6908d268d393b06` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/CostBreakdownTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/CostBreakdownTest.kt` | `0f0924b0b20d7e149272c2ce26963c4b083ae943c13b8235692fa77e463b78aa` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ElementListCostTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ElementListCostTest.kt` | `266ea2f32c934901b59f441a84d36775f46476506f3dcaacfd4c1200c4b2cf88` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/FailoverTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/FailoverTest.kt` | `5aa42227893e8f14c39c4ddfb097fdbf9fe84d3eb9b1bb6a2d20c5d8387595c1` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/HistoryPrunerBigReadsTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/HistoryPrunerBigReadsTest.kt` | `4e54101f43e076ed195f69b2ea3eb11c2b1f77ec1c5f6d793862977fde62c167` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/HistoryPrunerTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/HistoryPrunerTest.kt` | `a2ecfb0afc51975f57c21d4b2ced6e5e713a118e1e82bc557288504b7e0e1904` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/IntentGateTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/IntentGateTest.kt` | `fe675692d1fd04abdd3d7234df131f188b8a392f7be6af46724abddeee32f309` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/InterruptedReplyTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/InterruptedReplyTest.kt` | `02f0f76da073b737f3928ed162a4a1bf473556f177d1289b2ba24bc43ea41a29` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/LeakedToolCallTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/LeakedToolCallTest.kt` | `dbbdf5a4e819ef07d64ac21b9b92097269b6266b4e14572259d5a319e8399afe` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/LoopPoliciesTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/LoopPoliciesTest.kt` | `dad3e5f1546d95fae03551d76c2adc879cd361810d06f2d34b60f2160910fe5a` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/LoopScenarioTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/LoopScenarioTest.kt` | `f54473854570d7e62863650e8f46e6e13900e74017ea9d3e4e75ba40dd20b29b` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ModelCallerChainTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ModelCallerChainTest.kt` | `4b4b477c564c88bc738d309f7e358679f37286f0fe5395c42e3f27ab7330af36` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ModelErrorReasonTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ModelErrorReasonTest.kt` | `7de5bb9ca2b82e6231c6c16cedc623589c5cb3301c0368ace709f96a5c05640c` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ModelRouterTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ModelRouterTest.kt` | `353133ac8d7b950e76578753d15191e799db9617eff765fa16dc6da72836fd4b` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/OutcomeJudgeTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/OutcomeJudgeTest.kt` | `82fe924f0dcf299896f1048265eafef35cb784ac0b62bbd4a38e20a098f96f5f` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/PrefixStabilityAdaptersTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/PrefixStabilityAdaptersTest.kt` | `c35f8603c6fadcca610a532bba061d2067c37f72edd81d2f5853e5cf928d7fff` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/PrefixStabilityTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/PrefixStabilityTest.kt` | `152e469bfbe4ab2e97089569e32333015d0f04ff01bcf1535abce565d2a4f757` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ProgressToolCallTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ProgressToolCallTest.kt` | `8e3386516e4907b7674b7b70ad992444336d19b721a96ae0664536e4a523090e` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/PromptSurfaceFeedback.kt` | `test/kotlin/com/wangzan101/mika/core/agent/PromptSurfaceFeedback.kt` | `b9a032bee4f072be4210d76fb302c3517058e3ccc73e2a3cab967a05e39e5186` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/PromptSurfaceTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/PromptSurfaceTest.kt` | `fefa96559fc4bcf8c456ff85d89cc8d614b1458a0d87ee7bde68b424c3e802c6` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/PromptTransformTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/PromptTransformTest.kt` | `c49032626c28e58bba8c736126ed548982801d7d2c9ea08883557ce1b313d9ad` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/QuoteMessageTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/QuoteMessageTest.kt` | `7f8f0fbe5f64aec06fb29eba451592a10420b9061165398777b137576fc38c8b` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/RecordOrderTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/RecordOrderTest.kt` | `715f0d4b49a90b94356e11fa6c4740df45f4ec1623d182f732985344f574f268` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ReplayNoticeSurfaceTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ReplayNoticeSurfaceTest.kt` | `775ad714390e69836cf4b6fa8c7992d48388421d4f9e43a02ba4f3786fc9d545` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ReplyLanguageTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ReplyLanguageTest.kt` | `352709708bb332cfd2978e4ee9949354d985e3f8c9b449037bcff7ec1f2f60da` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ScreenElementTableTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ScreenElementTableTest.kt` | `29e7cf6a0cb744d2208bb31dd3b3738c3b4aba6110f5745dcf1d76b411eb5811` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/ScriptStepsTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/ScriptStepsTest.kt` | `3cdc8582a9c79c43be7289e7333d27b8b0e1e6c1894036ab206357df4b89c535` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/SpeedFlagsTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/SpeedFlagsTest.kt` | `98a190f9880c3414f4327a3da3381f3b83c4b1c8202d19a5e161c6b7ce3f2e02` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/StopRulesTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/StopRulesTest.kt` | `1da409f12dc43d8fe34555073c0c17b05a2d480fe20fae53cb117e65df64e6fc` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/StopSummaryTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/StopSummaryTest.kt` | `372ba799f9166e3f9869a2cad9a3091ec74c9f0ed3775e994cc0dd135cfc8ed9` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/StructuredCompactionTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/StructuredCompactionTest.kt` | `e375b05e97c02908763dd210ff7635283fa45b9bf9821db3f2a182467be869d0` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/SystemPromptTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/SystemPromptTest.kt` | `2f58021b3a6910e7973e42bffa809fe4fe4e1d4f176a9bdeb4d1dda8e895ee7b` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/TaskProgressTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/TaskProgressTest.kt` | `41b8b3737f974a1bab85514d8442b0b2c59061163909b51586be1d1e90c3af3d` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/TaskStagesTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/TaskStagesTest.kt` | `42c7ca9c858b4dbd8368c895e3802585e203b8aedf66d4af3310270cf161c84b` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/TokenEstimateTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/TokenEstimateTest.kt` | `beabac3052c47fb184dd02576df8c1dd32eb6231a8a3bdceb9607c9eb5bff86e` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/TokenProfileTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/TokenProfileTest.kt` | `a58e044132f5954d8c8081e2ca287e8a7d7e70ec06644e745c914fbb1a5b27f2` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/UsageMeterTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/UsageMeterTest.kt` | `e78f906cab931b3a71cabaca7f365c0a816a0e29da607835e514ac1ba659ad75` |
| `src/test/kotlin/com/wangzan101/mika/core/agent/UserWordsTest.kt` | `test/kotlin/com/wangzan101/mika/core/agent/UserWordsTest.kt` | `edd0b264bfc52965cf728b287cdac2992f92f8dfce323c37114592e0909f89f4` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/sandbox/FakeSandbox.kt` | `test/kotlin/com/wangzan101/mika/core/cap/sandbox/FakeSandbox.kt` | `ed080425a6178c2dbfa99f4ea7389a952bfca61fc84a14c943f1af5379a4363a` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/sandbox/FakeSandboxContractTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/sandbox/FakeSandboxContractTest.kt` | `ab72d01f02d2cd993e306a208d0bb96ae737ff1a5df1c0807ff3f37ee44c47cb` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/sandbox/FolderFilesTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/sandbox/FolderFilesTest.kt` | `7d62d4b1f283b1854682544d47dba1361918c919883c706d2918c0c836ccc26f` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPathContract.kt` | `testFixtures/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPathContract.kt` | `bf52b1b775f5e9d2daaf66d2dc9bcbf596c3cf19c66527c436a8134f7d0b9be3` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPhoneCommandTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/sandbox/SandboxPhoneCommandTest.kt` | `2d2af30d61bb2a620e1a6ca9bd5b4d7945fd4076c95baffd5020cbbf4f3e1c4b` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/DownloadAddressPolicyTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/DownloadAddressPolicyTest.kt` | `e1d4bc9c3544aa83dc920f922bedaf085e12357e61eb0bba144ee247a2499f15` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/ElementFusionTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/ElementFusionTest.kt` | `c9242aef5a2d9d269ebbd450a44fa0337bd0578f6e93e074c6d0129da213ca2e` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/ElementProbeTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/ElementProbeTest.kt` | `0b6b3be2f58f6d750ecb8e2a213f886fc79ca1a5edb0b0bef6346ab3d69710fd` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/FakeWebPort.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/FakeWebPort.kt` | `dbe4ed165d31ce5cf861520494b952b1842a296bc171e7b47f872415de6316ad` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/NetworkLedgerTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/NetworkLedgerTest.kt` | `6975a000044956a69b727a9f54ebbe11a2e5f07b51b2f75bf89446b324753dbe` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/PageDialogsTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/PageDialogsTest.kt` | `e203cf90f491b3a4acadac3bd75d33b210010aa2db543d57247265b2b34ebb7e` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/PageDigestTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/PageDigestTest.kt` | `cb221950cfbe0ca290f62c52c24eb6439bb8504d4099d127cee6f256337106e4` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/PagePacingTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/PagePacingTest.kt` | `0522c7990902ff29a224405219b7867dec360c42abc701f508b500f548f3027c` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/PageScriptProtocolTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/PageScriptProtocolTest.kt` | `9e0659297e8cd336aea3b321739c101234a303a986ad12f94fa2b6f65ed70bf1` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/PageTreeTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/PageTreeTest.kt` | `ad07f2fc9b138880c8eeec83852c69a10477bf68bc83fd0228211ec9e6206cb9` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/ReadScriptEnforcementTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/ReadScriptEnforcementTest.kt` | `67a9fc08cbc13e978dbbb693687406383cfe34b48199acf71720492792fa26d2` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/ReadScriptProtocolTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/ReadScriptProtocolTest.kt` | `9bcc9c5f8a1b2d60c9d2a43a68cfc5ca2fb0f69481972a22ac35549a4370be3e` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/SelectorPolicyTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/SelectorPolicyTest.kt` | `7225227db9c1396aea61ee769decaeddcd77591d52d86f6c50666742856d44f1` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/SettlePolicyTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/SettlePolicyTest.kt` | `3a9f8c43075f9f934c6cbefa9f1b050e8e0a01f8fda3f8b5cf2507718f922914` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/WebBarrierTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/WebBarrierTest.kt` | `8d733c7b8e1f3fac3ea127bda181b6c4d38e5ac44ca83d257fb458c040716cf4` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/WebUrlPolicyTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/WebUrlPolicyTest.kt` | `c9869042a50b38b53a96ca47c611c69d748ca067fec92043a82a6c6bc7d4738a` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/WebUrlQueryParamTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/WebUrlQueryParamTest.kt` | `c157e144204c904f54eedcd665c089530535b8459e3503eadece23dfe3946d62` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpDeadlineTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpDeadlineTest.kt` | `76b312bad68b58588d20cd51b59bea78fdfeda80bb7486a2cd9d0df51607af31` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpDiscoveryTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpDiscoveryTest.kt` | `6eb04e963fa39a63581ff5446ed5e66f83b3ae132794cd621979175add714871` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpInputTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpInputTest.kt` | `357732ee95a0d2eba6f4f67eb3142e80599ff077ad525d2f5de814287547812f` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpSessionTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/cdp/CdpSessionTest.kt` | `b941ba4d4f5c5d257e4f7cf32b6bd8bc0acd28f3b6f278fd7a3b10f27767c3f4` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/cdp/FakeDevTools.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/cdp/FakeDevTools.kt` | `4634aa8b498ac295dea3a78bf70471d37ebfcf7005fadade8aa4eb63ff71b2b3` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/cdp/InputPacingTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/cdp/InputPacingTest.kt` | `c95abc36939b088368af67937fb565bac54ae330ab049de6597388b84edbb466` |
| `src/test/kotlin/com/wangzan101/mika/core/cap/web/cdp/ReadScriptRunnerTest.kt` | `test/kotlin/com/wangzan101/mika/core/cap/web/cdp/ReadScriptRunnerTest.kt` | `0d9cae036edf115eb30019547a3a58c79e107bc92201a4f749ef17040533b9a0` |
| `src/test/kotlin/com/wangzan101/mika/core/gate/AgentLoopGateTest.kt` | `test/kotlin/com/wangzan101/mika/core/gate/AgentLoopGateTest.kt` | `5d77f7e0197a78efbd30244b53caaf7d1af972df9c6c142d0086a630f320b9df` |
| `src/test/kotlin/com/wangzan101/mika/core/gate/ConfirmationGateTest.kt` | `test/kotlin/com/wangzan101/mika/core/gate/ConfirmationGateTest.kt` | `ba4e471083713e1fcb78d598284c0e245dd4fd77b5029bcec7c26b264e6e97f5` |
| `src/test/kotlin/com/wangzan101/mika/core/gate/DetectorByName.kt` | `test/kotlin/com/wangzan101/mika/core/gate/DetectorByName.kt` | `1b5196c264ac5dbb711b6dc39d1c6fcaf7bfc3d3ef0d8cc98a0a6844b411efa3` |
| `src/test/kotlin/com/wangzan101/mika/core/gate/FinancialJobTitleTest.kt` | `test/kotlin/com/wangzan101/mika/core/gate/FinancialJobTitleTest.kt` | `f3102f401a730b9ae4c4134f308f68568f408c64327e6e3e415046a723935f0f` |
| `src/test/kotlin/com/wangzan101/mika/core/gate/IrreversibleDetectorTest.kt` | `test/kotlin/com/wangzan101/mika/core/gate/IrreversibleDetectorTest.kt` | `ec5b9737c25331c1dd971cb2c9af8b645a8a75df15260ba12b48a925b7a7df6d` |
| `src/test/kotlin/com/wangzan101/mika/core/gate/NumericKeypadEditingTest.kt` | `test/kotlin/com/wangzan101/mika/core/gate/NumericKeypadEditingTest.kt` | `ee9aafee64d3db5e02001f6daad1d4e6d27c3a552b644515a45279ac4848e7ee` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/AppKnowledgeLearningTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/AppKnowledgeLearningTest.kt` | `d2e881cddc1fd1c2dd2796850d0e5e5860c1c1f9b65570c05d9734b24ab976a6` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/BundledKnowledgeTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/BundledKnowledgeTest.kt` | `f7d207bc81261ba9da5d0df889c90e2dfdbbdceedfb22fd0896985dc4d3c0d50` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/ChannelAdvisorTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/ChannelAdvisorTest.kt` | `9e4e486fdb3e8f2f777e085437d62119e7791c4cdca2d38d9028fc255433a8b9` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/GuideCatalogPluginTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/GuideCatalogPluginTest.kt` | `312280a5a5febdcb4525c8f6f9722a45523e38a92b4b39275671797820c3b372` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/GuideCatalogTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/GuideCatalogTest.kt` | `5e77b06ac90cb33763e48f83569ecd051fc9c243f05959c60d2914576c200bfa` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeFixtures.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeFixtures.kt` | `4ff2827b84acc2640ddffec70792ab697ebf2ee4725c8af7eaf3a1ec13c1c333` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeIndexTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeIndexTest.kt` | `00f41cabb64780c4d6748f67d707417d31ce5ec0cdd4a7f2c75f5b602a1b438b` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeStoreTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeStoreTest.kt` | `c47ce34caf49af4fcbbc00addebe6324bc99c59e307deb392d1c788f1e2e2c5f` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/ScriptManifestTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/ScriptManifestTest.kt` | `38a5d2c20a92c75c5372403e3df4398481ded6077e8814c0c214a4346d58bbd7` |
| `src/test/kotlin/com/wangzan101/mika/core/knowledge/SiteCommandsTest.kt` | `test/kotlin/com/wangzan101/mika/core/knowledge/SiteCommandsTest.kt` | `491e66f254f8f78bfbe1b4677eb8a43f5a410b339ab2c7c9f4a5d5681f4592c4` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/MemoryContextFullModeTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/MemoryContextFullModeTest.kt` | `3105f99bb130ae0a78e6acc796f44785e75f872d6d330e2b7a821b4acb4c543d` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/MemoryContextTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/MemoryContextTest.kt` | `9128ea0572bd1179462ec540eea5c3abb75e578c4b15ecdddc001ab566e531e8` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/MemoryExtractorTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/MemoryExtractorTest.kt` | `139a3babb46abc78e76d3b8c2d4d702358e7f9ec2aad8918288198e569b5432f` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/MemoryFixtures.kt` | `test/kotlin/com/wangzan101/mika/core/memory/MemoryFixtures.kt` | `d27bf71549e44d2b1c3046d003206238a3e3b75338160e799d9a762d32c0f94f` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/MemoryIndexTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/MemoryIndexTest.kt` | `47ab15158a05c3ddd801d55ac04fce00316c42a02e7fd3638aebbbcd199a5a77` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/MemoryStoreTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/MemoryStoreTest.kt` | `2a295f32a0bb0a87f76fe7e14b17285156c8e348ce23b4a75651c16327a94715` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/MemoryToolsTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/MemoryToolsTest.kt` | `3fc568c8533e8611d877b174be2ad2dd68d73e40d841d83c95e1a0d430f6380f` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/ProfileStoreTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/ProfileStoreTest.kt` | `19db9c6bec9ad842cb7a8b025a62f0b4cd934caa5c4511ff7fb42cab98c32d34` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/TaskMemoryIndexTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/TaskMemoryIndexTest.kt` | `395852515bfc9f04f532822b68a7b55f2339550e51768ce32ff75228d5fde00e` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/TaskMemoryRecorderTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/TaskMemoryRecorderTest.kt` | `e5adf48bf12f1b66a5db079813329ef7e2c5fcba07a370f66b6ef66eef6cc30b` |
| `src/test/kotlin/com/wangzan101/mika/core/memory/TaskMemoryStoreTest.kt` | `test/kotlin/com/wangzan101/mika/core/memory/TaskMemoryStoreTest.kt` | `3aace793300d7311173470f447032db7be367a0dc3df5f1a4207cdc188a8eb6c` |
| `src/test/kotlin/com/wangzan101/mika/core/replay/AgentLoopActionTargetTest.kt` | `test/kotlin/com/wangzan101/mika/core/replay/AgentLoopActionTargetTest.kt` | `541c9f0d254614c8502a89dc281c6acfcedcaf21e7f820b8a9fd7cbb97f4c301` |
| `src/test/kotlin/com/wangzan101/mika/core/replay/ReplayerDeniedApprovalTest.kt` | `test/kotlin/com/wangzan101/mika/core/replay/ReplayerDeniedApprovalTest.kt` | `dc0392d551fee5501d860ddedfb0da2f47bf4d973ffb5528ed662b19b5b72f6f` |
| `src/test/kotlin/com/wangzan101/mika/core/replay/ReplayerTest.kt` | `test/kotlin/com/wangzan101/mika/core/replay/ReplayerTest.kt` | `7ee5271d8720f37a134a6c3fdaf5485dae302414ec4875415b5e81b51ede7fbb` |
| `src/test/kotlin/com/wangzan101/mika/core/replay/RouteCodecTest.kt` | `test/kotlin/com/wangzan101/mika/core/replay/RouteCodecTest.kt` | `f8cc1ac0fecca8e8e66d7dc806e8d15c9dd601ffc8bb210e1669c83e76a54ecd` |
| `src/test/kotlin/com/wangzan101/mika/core/replay/RouteMatcherTest.kt` | `test/kotlin/com/wangzan101/mika/core/replay/RouteMatcherTest.kt` | `5e2a3e0d40326b351b7949551c021fe22d401cc5751124beba291bcc8b3b1a7f` |
| `src/test/kotlin/com/wangzan101/mika/core/replay/RouteRecorderTest.kt` | `test/kotlin/com/wangzan101/mika/core/replay/RouteRecorderTest.kt` | `58d85c6c6c1b7fde2fe48432c8fb5c913c93440e156cc7791104f1133e02ace7` |
| `src/test/kotlin/com/wangzan101/mika/core/replay/RouteShareTest.kt` | `test/kotlin/com/wangzan101/mika/core/replay/RouteShareTest.kt` | `3be6750deb0dd3d8a1cb561ae7b7a0f235c2706c62e841caec2667856cb51b17` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/GuideCatalogMergeTest.kt` | `test/kotlin/com/wangzan101/mika/core/skills/GuideCatalogMergeTest.kt` | `5529b8d6e2d488c29bec87e75ef7a5c59b107e0c6d2a011abfd642601cc9cd5f` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/InMemoryPersonalSkills.kt` | `test/kotlin/com/wangzan101/mika/core/skills/InMemoryPersonalSkills.kt` | `488ff4956561a5dfe8d0d4f7c167dc630bf267993f699093f243529053f6ca93` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/SkillDrafterTest.kt` | `test/kotlin/com/wangzan101/mika/core/skills/SkillDrafterTest.kt` | `3ead0d48b135a30a4a72ecc8bbaea9e96520c4b4ed28261c15a229fcfeedebee` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/SkillFollowTest.kt` | `test/kotlin/com/wangzan101/mika/core/skills/SkillFollowTest.kt` | `fda9d1e46741a437b8b286b51f3619fa07e4f73e784d4f69025d7fa16ee6a461` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/SkillImportTest.kt` | `test/kotlin/com/wangzan101/mika/core/skills/SkillImportTest.kt` | `f63c17e4e8bcaa1ff2654eb31a81e6f6ef3a6bf2bfe57d99320cb4160fcc3a4c` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/SkillOutcomesTest.kt` | `test/kotlin/com/wangzan101/mika/core/skills/SkillOutcomesTest.kt` | `158ff3721e13452a0e6ed1cfd9d297c7f24fb0adbceb957c0a2dff746d0061b7` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/SkillRedactorTest.kt` | `test/kotlin/com/wangzan101/mika/core/skills/SkillRedactorTest.kt` | `fbc88869cadd62ef071ea9e6e5da8f578434dfe87301cb861cb26225b3c82569` |
| `src/test/kotlin/com/wangzan101/mika/core/skills/SkillSaveTest.kt` | `test/kotlin/com/wangzan101/mika/core/skills/SkillSaveTest.kt` | `732a85ebab81bb31607f580a709ac1b7d11fd74792f8a5e584265275f04dced7` |
| `src/test/kotlin/com/wangzan101/mika/core/testing/FakeChatModel.kt` | `test/kotlin/com/wangzan101/mika/core/testing/FakeChatModel.kt` | `679c9038d9b10718b1941e9afaa6340da159b2835fc4e04b38c2d29fa5bbc695` |
| `src/test/kotlin/com/wangzan101/mika/core/testing/InterruptibleStream.kt` | `test/kotlin/com/wangzan101/mika/core/testing/InterruptibleStream.kt` | `af162b4ef3769b39ce58f7b6bcb01da92ebc86769e4b2b6f7d5c2833a1f521c5` |
| `src/test/kotlin/com/wangzan101/mika/core/testing/LegacyRecords.kt` | `test/kotlin/com/wangzan101/mika/core/testing/LegacyRecords.kt` | `5b2fa45b2df936d75229928084b53ba9e6750d384302e97675c2897195454343` |
| `src/test/kotlin/com/wangzan101/mika/core/testing/LoopSnapshot.kt` | `test/kotlin/com/wangzan101/mika/core/testing/LoopSnapshot.kt` | `151d138975395d285da78cc244dbb66418f7501e76098098efe1b466ecf7017f` |
| `src/test/kotlin/com/wangzan101/mika/core/testing/PromptSurface.kt` | `test/kotlin/com/wangzan101/mika/core/testing/PromptSurface.kt` | `d4f9b3d389a45df53f418bbb1d6b118c5b6537ca4f9c320ff9a3ef2c897f0377` |
| `src/test/kotlin/com/wangzan101/mika/core/testing/ScriptedScreen.kt` | `test/kotlin/com/wangzan101/mika/core/testing/ScriptedScreen.kt` | `a1a676c8ce7f5caf9be254626f910ec238de5e9083df82e74addd6bf4845acd3` |
| `src/test/kotlin/com/wangzan101/mika/core/testing/Tools.kt` | `test/kotlin/com/wangzan101/mika/core/testing/Tools.kt` | `6f8f8e442b0dfaaf2d276c2b777fdf6f0b51e2295460f01c19de3a720d72a90a` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ArgsCoordTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ArgsCoordTest.kt` | `4d764f1e936927b011d68db8c2da350fcba94e75c82026c43b0a930f72ab9e33` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/BrowserScriptTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/BrowserScriptTest.kt` | `e760aa13158af8c18fe2ceb0cd47becee2780b781382abc1f78f3396ded5ce86` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/CallJsonTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/CallJsonTest.kt` | `cce57570b310272a16dbedacb3d15ee45d86f2a15f6fccd6742e41ea778d1fb8` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/LegacyNamesTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/LegacyNamesTest.kt` | `a3ebd3893e1518d6351a291ef9d25632c724c6e0ebf80609ec972f066a891b51` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/OpenLinkTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/OpenLinkTest.kt` | `9be16e8eb4266ccce8c2f9f7c1daf02c84cabf6794e7917c172f94eac130e13c` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/OutputClipTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/OutputClipTest.kt` | `90f7775b3c1513ea8cb29cd8acd7add3b7abbf1564e38899d1280084b42be14c` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/RealTaskFailuresTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/RealTaskFailuresTest.kt` | `e395ed7d9339b686231538b92226d779a4411e63504cc1d8d2ea47cad8f3b8a7` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ScreenshotExportTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ScreenshotExportTest.kt` | `6c29f06f40a0a1d8214064e87b489ec9eb6b56173da0114495a7894bc42fd748` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/TestExecute.kt` | `test/kotlin/com/wangzan101/mika/core/tool/TestExecute.kt` | `5b603d4ac1b6da7c59104ef53d2a9f8131f97db9deb00c27c3f2401c90aa997d` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherAccuracyTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherAccuracyTest.kt` | `5f11483998653ea904af1a16915c66e9722f91be83a0a2ab3ccd95f34dec6e34` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherActionTargetTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherActionTargetTest.kt` | `986807f0a0fe8cb50e342d82f1061acf64d080c89acbb82ac0754d0ee3716189` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherDiffTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherDiffTest.kt` | `76f73a27b5eead62f23a9ab8ba689c5f8ecb1fd66ea7097c46ecaf53e231c0d3` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherEffectTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherEffectTest.kt` | `89d271ff952789c567e4c9b10f4af421ad56537df02c51cf5336fe9dc53294f3` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherFrameTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherFrameTest.kt` | `4c4fc49bee840583f2f852967b9fd663c73a64b9afb9e2917f7ca35a0e551ebd` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherInteractTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherInteractTest.kt` | `0d127109d7929c414458adfdb0d5244cdd74d410056053845c13cbc86f5fba61` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherRecallTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherRecallTest.kt` | `1af217d6b8586729c912c0c9b6f0ece743be360cdb2083e16747e6e8821d8518` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherSandboxTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherSandboxTest.kt` | `3ca3af052de341f32437ed01d0d99bf6640e21cd86d80117a8691d4d050178d0` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherStableRefTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherStableRefTest.kt` | `f2f8704656131b9e534081872c6b3b317a59e12cc78427cd64b45bd122c8e63c` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherTest.kt` | `86dd649cd60f13010f9230753fa90fc5243c8d74df59c1a082891153a9a9d681` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherVisionTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherVisionTest.kt` | `950ccb0c3b651cb74bf6a02929f2ae41f81901f9bbdb521eaa1488cc014eda01` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherWebTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolDispatcherWebTest.kt` | `e5bb948729bf7edb39ed0f3427c51d419c99672740bed3367167425d125a25fd` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolGroupsTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolGroupsTest.kt` | `3cc4c139262817dda168c5e96928133398fe0e048030b7be105254547ef5e544` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/ToolRiskTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/ToolRiskTest.kt` | `173f038ad5a15d56456175db82c79a139ca2f479b0b62b0cb7977a628aa7844e` |
| `src/test/kotlin/com/wangzan101/mika/core/tool/TypeAtPointTest.kt` | `test/kotlin/com/wangzan101/mika/core/tool/TypeAtPointTest.kt` | `f37c2cb6930668996e4a28f79800b1bdb35201d2d33ce7488654088ead898609` |
| `src/test/kotlin/com/wangzan101/mika/core/vision/JvmTestImageOps.kt` | `test/kotlin/com/wangzan101/mika/core/vision/JvmTestImageOps.kt` | `837362ac78af9d73aa0e256dad03c4379c06d6bc783576168518d2ee82bb902f` |
| `src/test/kotlin/com/wangzan101/mika/core/vision/LocatorTest.kt` | `test/kotlin/com/wangzan101/mika/core/vision/LocatorTest.kt` | `e580db78d9cd2549429b150b2add017ebb65415afb7e62a7faf1a6228b2ff1fd` |
| `src/test/kotlin/com/wangzan101/mika/core/vision/VisionServiceTest.kt` | `test/kotlin/com/wangzan101/mika/core/vision/VisionServiceTest.kt` | `315423501a09983db44d7cf9d9ebf3d39c48ac48b57a3a9112d080d28b18dd10` |
| `src/test/kotlin/com/wangzan101/mika/core/workspace/WorkspaceFileGateContract.kt` | `testFixtures/kotlin/com/wangzan101/mika/core/workspace/WorkspaceFileGateContract.kt` | `1e6d1c9c771c8e8b85d62961f3314ea70e12fdbee63be80147bcf6db709a122d` |

### `src/main/resources`

| module path | upstream path | SHA-256 |
| --- | --- | --- |
| `src/main/resources/knowledge/apps/alibaba-1688/APP.md` | `main/resources/knowledge/apps/alibaba-1688/APP.md` | `32bf46f81938d87a8112638e8cdc5b6ae03a783ab9d9429c9d10dd03fbcf96b7` |
| `src/main/resources/knowledge/apps/alipay/APP.md` | `main/resources/knowledge/apps/alipay/APP.md` | `a95382b146880bd16d0ea7c7448d8ec5240f238688a6ec7f00ea99c9ba7b996d` |
| `src/main/resources/knowledge/apps/android-settings/APP.md` | `main/resources/knowledge/apps/android-settings/APP.md` | `f14da662a251162d53c912619e5c15310250ebadabd3431687cb1cf74925c350` |
| `src/main/resources/knowledge/apps/baidu/APP.md` | `main/resources/knowledge/apps/baidu/APP.md` | `3b1b78cf58f0194feba28a9c0df92f1ce2cace2ed9d8b9be0cc1cef75c567c44` |
| `src/main/resources/knowledge/apps/baijiahao/APP.md` | `main/resources/knowledge/apps/baijiahao/APP.md` | `127b7c1555bbd99fa72566b6758da5f0496b5fdd0b2afb96958fe1d0033cc6a3` |
| `src/main/resources/knowledge/apps/bilibili/APP.md` | `main/resources/knowledge/apps/bilibili/APP.md` | `aa5b2d3d09331c7f9ba32cd9b3f838eb3761365ece0fa5e0800a673d857de4c6` |
| `src/main/resources/knowledge/apps/boss-zhipin/APP.md` | `main/resources/knowledge/apps/boss-zhipin/APP.md` | `c7339a1ea71442f8248c4934aef9cc3caf0bf4b6486e86a80627ecb34c14d759` |
| `src/main/resources/knowledge/apps/boss-zhipin/references/job-application.md` | `main/resources/knowledge/apps/boss-zhipin/references/job-application.md` | `d3f5ba1797e64735220719c67043b2f01a9a4b9c4261f538ec648174c28faa55` |
| `src/main/resources/knowledge/apps/chrome/APP.md` | `main/resources/knowledge/apps/chrome/APP.md` | `e87fe74e3cad922fe54fe303099e36a8022f9b3b2cf99bfa11613d4c22704598` |
| `src/main/resources/knowledge/apps/dedao/APP.md` | `main/resources/knowledge/apps/dedao/APP.md` | `b8d8b748d6a0a635f7e02358b647c966bd77e5e817d6bce586bef10e4dbaa2c9` |
| `src/main/resources/knowledge/apps/dianping/APP.md` | `main/resources/knowledge/apps/dianping/APP.md` | `a7de383666123e4ec19f6427228e69c0db38645d4908c4b852dd484020cde017` |
| `src/main/resources/knowledge/apps/douyin/APP.md` | `main/resources/knowledge/apps/douyin/APP.md` | `f34e919300e5b2b53182b62ceaaaaec6c23faa95a84ad4e14417867d4b8612fd` |
| `src/main/resources/knowledge/apps/feishu/APP.md` | `main/resources/knowledge/apps/feishu/APP.md` | `4fab8d41bd6a51c5c8d7e7e94f194ce4bfd04d86e2878e39ca57cec00d7187e2` |
| `src/main/resources/knowledge/apps/gmail/APP.md` | `main/resources/knowledge/apps/gmail/APP.md` | `5aade43c2799aba8c09fdd7f2070ee0c854e7c07cc102e79c6feed11b9226bb4` |
| `src/main/resources/knowledge/apps/jd/APP.md` | `main/resources/knowledge/apps/jd/APP.md` | `af5d31b9206571400447c61170577c90aea06758b6974cef34bd53cdd201ed7d` |
| `src/main/resources/knowledge/apps/jike/APP.md` | `main/resources/knowledge/apps/jike/APP.md` | `b5f8aa90229af7dbbe9164c1ddf0483c1082a4bbb7b93b46ebf652248df2b0dd` |
| `src/main/resources/knowledge/apps/kuaishou/APP.md` | `main/resources/knowledge/apps/kuaishou/APP.md` | `d173e4dc7b927df8a66d1b339d3b51cffe55037d62078b1f367139a4eb96f0f5` |
| `src/main/resources/knowledge/apps/linkedin/APP.md` | `main/resources/knowledge/apps/linkedin/APP.md` | `9bdae4b6bf085ca76399cb73dc03b71dbeb1c5d56c4e8b889967a9607cc18958` |
| `src/main/resources/knowledge/apps/meituan-waimai/APP.md` | `main/resources/knowledge/apps/meituan-waimai/APP.md` | `b0b6fe513f1976f400c2b351d5c833ec35bdcf8e34f74030cd381ecb332d8931` |
| `src/main/resources/knowledge/apps/meituan/APP.md` | `main/resources/knowledge/apps/meituan/APP.md` | `2d683df2c9b5bc1b3f1d1d97792593b882e0a324a5dd2bab6cf7004283b774d1` |
| `src/main/resources/knowledge/apps/pinduoduo/APP.md` | `main/resources/knowledge/apps/pinduoduo/APP.md` | `865e202191231178eb8e0ccdd9276b0398e1e759ec766cedf2d76fe3fcfec166` |
| `src/main/resources/knowledge/apps/qq/APP.md` | `main/resources/knowledge/apps/qq/APP.md` | `b6f7a598d0b44b0078be5898f4e0056c6d1294b6c3989dc7c54a7843bf9cd628` |
| `src/main/resources/knowledge/apps/qqmail/APP.md` | `main/resources/knowledge/apps/qqmail/APP.md` | `27c8c9b844fba50684fbc243f4c88a7f9bab9cb1d951b548ee2fde06a0503bf3` |
| `src/main/resources/knowledge/apps/qqmusic/APP.md` | `main/resources/knowledge/apps/qqmusic/APP.md` | `99b620e35e359ece3e7ab2a396ec69503f45ed250408e0176228a3ec5c503f4a` |
| `src/main/resources/knowledge/apps/taobao/APP.md` | `main/resources/knowledge/apps/taobao/APP.md` | `5320fa333afa93701d1e3c3f45e0d117c687c831f35c08c0e80a26771d1b3fef` |
| `src/main/resources/knowledge/apps/telegram/APP.md` | `main/resources/knowledge/apps/telegram/APP.md` | `97cd009b83a0f269e939d25491e1104a4ea872210531755cd6b37f732f72c938` |
| `src/main/resources/knowledge/apps/toutiao/APP.md` | `main/resources/knowledge/apps/toutiao/APP.md` | `fd27e055772c64aeea1ce6dd17909eb55416d9f59d45a66dee3dd058470bae00` |
| `src/main/resources/knowledge/apps/uber-eats/APP.md` | `main/resources/knowledge/apps/uber-eats/APP.md` | `b443e1f1a069ef241b2e8b3feb1b62f8110f19d5e6ede6e8865c8e8ef5c4fa6f` |
| `src/main/resources/knowledge/apps/uber/APP.md` | `main/resources/knowledge/apps/uber/APP.md` | `84f48e5bf09305bb411244a69a9d4445335e795c158cf2cfda4ee3a895f7d96c` |
| `src/main/resources/knowledge/apps/wechat/APP.md` | `main/resources/knowledge/apps/wechat/APP.md` | `c7a8e79c73148801f10bb90abbd36354cd84b0e0c7eb474b6a53ff59a3dd4f30` |
| `src/main/resources/knowledge/apps/wechat/references/send-moments.md` | `main/resources/knowledge/apps/wechat/references/send-moments.md` | `e064a1f76a7c4d4b63e179f1a803e1cfa732839c9a48aa50fcf4708a350ceca5` |
| `src/main/resources/knowledge/apps/weibo/APP.md` | `main/resources/knowledge/apps/weibo/APP.md` | `67816c39a0a806a07846b1f004fb0efbf64435a6f9ceb8247ae947a66fa66b56` |
| `src/main/resources/knowledge/apps/whatsapp/APP.md` | `main/resources/knowledge/apps/whatsapp/APP.md` | `10d10514d9b4f03e336d783b9845361be8d12550f7b042aa3b86460fada86eb0` |
| `src/main/resources/knowledge/apps/x/APP.md` | `main/resources/knowledge/apps/x/APP.md` | `994957c0ea34ca1641d2576483301660a985cbc9d2b7d3aa93715ee698237207` |
| `src/main/resources/knowledge/apps/xianyu/APP.md` | `main/resources/knowledge/apps/xianyu/APP.md` | `63ddc41fcd69fa46d5dca053b97e3c1bba54d3d75184ec47b5a7b6992334229a` |
| `src/main/resources/knowledge/apps/xiaoheihe/APP.md` | `main/resources/knowledge/apps/xiaoheihe/APP.md` | `73d5cdb02b63b2e9144945ad41ec45513db076cd74517f992f8e06fd47ed5e4d` |
| `src/main/resources/knowledge/apps/xiaohongshu/APP.md` | `main/resources/knowledge/apps/xiaohongshu/APP.md` | `1294765dabf70252597e15e3cd2714e67a4f980d11942adbd064e7c674d3a213` |
| `src/main/resources/knowledge/apps/zhihu/APP.md` | `main/resources/knowledge/apps/zhihu/APP.md` | `63e4cdcc253a9bf4cc5efcb5b6b4b7864a4d3c778ab856c557eb215a4ffacb6b` |
| `src/main/resources/knowledge/sites/12306.cn/SITE.md` | `main/resources/knowledge/sites/12306.cn/SITE.md` | `f2ec99c02fdd5d63e3a309c9a34f8e5dcf436ac1c6e93d90aa119b227c70b77b` |
| `src/main/resources/knowledge/sites/1688.com/SITE.md` | `main/resources/knowledge/sites/1688.com/SITE.md` | `074da9fc0f3670b662101867c54accf7438a97730968baad350a7a3c8d0e03eb` |
| `src/main/resources/knowledge/sites/amazon.com/SITE.md` | `main/resources/knowledge/sites/amazon.com/SITE.md` | `f4e7ba702b031bb1184a38467e2dd7ca31f535971ddaae8b3cd6cac9d01b26ca` |
| `src/main/resources/knowledge/sites/baidu.com/SITE.md` | `main/resources/knowledge/sites/baidu.com/SITE.md` | `2f88b7f02f0d9b22b48dc77a5254b2c2cd4530c24055d8f54cfc2870443190fe` |
| `src/main/resources/knowledge/sites/bilibili.com/SITE.md` | `main/resources/knowledge/sites/bilibili.com/SITE.md` | `eb63d402b587e88f49742a22c91e023548f49ff7c91ce63386158af38cac41e2` |
| `src/main/resources/knowledge/sites/calendar.google.com/SITE.md` | `main/resources/knowledge/sites/calendar.google.com/SITE.md` | `e47dcf45564a91cd966e778ffaf4a9116b21f214733d63e1ae6bb6065db7d1f7` |
| `src/main/resources/knowledge/sites/ctrip.com/SITE.md` | `main/resources/knowledge/sites/ctrip.com/SITE.md` | `51246d6628a6fd4512db7e880d94bbe3f670c81804d636e367bd3206a89a0ecc` |
| `src/main/resources/knowledge/sites/dianping.com/SITE.md` | `main/resources/knowledge/sites/dianping.com/SITE.md` | `654b8763b53745d00d29663727445b12caf7308d10380c105905ae718c6064f7` |
| `src/main/resources/knowledge/sites/douban.com/SITE.md` | `main/resources/knowledge/sites/douban.com/SITE.md` | `35c8a9a0c10d54ad32c5bd37860e2547ac1be4b5da2ecf4e256c9aa0ca9858c4` |
| `src/main/resources/knowledge/sites/douyin.com/SITE.md` | `main/resources/knowledge/sites/douyin.com/SITE.md` | `348dfbc1a279549d1bc1b5a145f3c3e2511dface713ae3b93e30656c8f24dd30` |
| `src/main/resources/knowledge/sites/github.com/SITE.md` | `main/resources/knowledge/sites/github.com/SITE.md` | `6731268892fa3491020f008a76398f186f44470b1d15ecaf01f0b5fdc3101231` |
| `src/main/resources/knowledge/sites/instagram.com/SITE.md` | `main/resources/knowledge/sites/instagram.com/SITE.md` | `997ee3b91e1a132e36cf6f07d204886321736c804d91880dca1d1a2b34941e79` |
| `src/main/resources/knowledge/sites/jd.com/SITE.md` | `main/resources/knowledge/sites/jd.com/SITE.md` | `951c28a1bd1499edc21d7ed2a657bbd676d09f12901bb73b5f1a0e49f7d9b581` |
| `src/main/resources/knowledge/sites/mail.google.com/SITE.md` | `main/resources/knowledge/sites/mail.google.com/SITE.md` | `5394aba0c0e2b69d13e1d7671bd30d0d28bb54409aea4903e040f191491915a2` |
| `src/main/resources/knowledge/sites/mail.google.com/references/gmail-search-syntax.md` | `main/resources/knowledge/sites/mail.google.com/references/gmail-search-syntax.md` | `7bcbfd631cf3d3bc908034033a957d81a99f161be51740981c2379e457144892` |
| `src/main/resources/knowledge/sites/maps.google.com/SITE.md` | `main/resources/knowledge/sites/maps.google.com/SITE.md` | `69c6394c10efa43ee69c4be5b0969c6c1bc296b5165514e26bb7f873bbc16313` |
| `src/main/resources/knowledge/sites/meituan.com/SITE.md` | `main/resources/knowledge/sites/meituan.com/SITE.md` | `7f25dc7e9a133429df536d86146bd50449419be3262ee2110ded6d4a8d3c77a0` |
| `src/main/resources/knowledge/sites/taobao.com/SITE.md` | `main/resources/knowledge/sites/taobao.com/SITE.md` | `7234e7c9ef275e6af791e491b44bb490c938f7a47b9da33af47d56854099b320` |
| `src/main/resources/knowledge/sites/telegram.org/SITE.md` | `main/resources/knowledge/sites/telegram.org/SITE.md` | `655eb749c2977fee843799ece17c389a107c213e16bdcabb1b7c845c3037b75b` |
| `src/main/resources/knowledge/sites/tieba.baidu.com/SITE.md` | `main/resources/knowledge/sites/tieba.baidu.com/SITE.md` | `8291af6faeb6bb28fb35f11adb787e7ea5d00c2f9500190762300c8fef65f8a3` |
| `src/main/resources/knowledge/sites/top.baidu.com/SITE.md` | `main/resources/knowledge/sites/top.baidu.com/SITE.md` | `978d14a1ad1d94927e6291a5e0a24afe319bac81b0bb3e1367357f406b614087` |
| `src/main/resources/knowledge/sites/weibo.com/SITE.md` | `main/resources/knowledge/sites/weibo.com/SITE.md` | `25dbd392e24f01f5befc4c7669eb9b55e550ab04902fb67df45452dfbfea21c2` |
| `src/main/resources/knowledge/sites/weixin.sogou.com/SITE.md` | `main/resources/knowledge/sites/weixin.sogou.com/SITE.md` | `e2588ad359ab9b21714fd8728d684a6e6a9b5849de3a9b5cf55c583f7f024b55` |
| `src/main/resources/knowledge/sites/weixin.sogou.com/references/article-links.md` | `main/resources/knowledge/sites/weixin.sogou.com/references/article-links.md` | `8b1081b9a4424c0d22454bf2315e37d2c54df75ec6ae7f35cafce42240e77e91` |
| `src/main/resources/knowledge/sites/whatsapp.com/SITE.md` | `main/resources/knowledge/sites/whatsapp.com/SITE.md` | `9caf4982f0749c1daf20a1d16963d5076e9bc024b506fbccaf37775a1d4835f1` |
| `src/main/resources/knowledge/sites/xiaohongshu.com/SITE.md` | `main/resources/knowledge/sites/xiaohongshu.com/SITE.md` | `59a1583498a15a24c1d5b7cb923a9af84ca02c16371fae7a4652253e80619428` |
| `src/main/resources/knowledge/sites/xiaoyuzhoufm.com/SITE.md` | `main/resources/knowledge/sites/xiaoyuzhoufm.com/SITE.md` | `2f7a7cac441dfb849e363ed909fc64ba105f45d3655b003e8f5e515b7d69b04c` |
| `src/main/resources/knowledge/sites/y.qq.com/SITE.md` | `main/resources/knowledge/sites/y.qq.com/SITE.md` | `459f88319711d59131da3bba321c86b08dbb84cf881b8e7551647d5b2c7f99e3` |
| `src/main/resources/knowledge/sites/youtube.com/SITE.md` | `main/resources/knowledge/sites/youtube.com/SITE.md` | `cd13742eab64c666da5af56d3f3bc493613e5353ba12d78b4423b0a4d994cbf2` |
| `src/main/resources/knowledge/sites/zhihu.com/SITE.md` | `main/resources/knowledge/sites/zhihu.com/SITE.md` | `36ff9b50bd0c200ea0d0c153f1297e7a9f2d3a63c2640af807bef580653a6acf` |
| `src/main/resources/knowledge/sites/zhipin.com/SITE.md` | `main/resources/knowledge/sites/zhipin.com/SITE.md` | `455b33df3cab7719705559346a4ebfd99080ccce099753ab2f19689afb225609` |
| `src/main/resources/knowledge/sites/zhipin.com/references/cities.md` | `main/resources/knowledge/sites/zhipin.com/references/cities.md` | `ab8d8e3afecab62ac3fab624da6e3a9183160af3b9d1ddaf982466f79bfb0c41` |
| `src/main/resources/knowledge/sites/zhipin.com/references/filters.md` | `main/resources/knowledge/sites/zhipin.com/references/filters.md` | `1452459181719387cdcf7cbd14f1d356aac7d5e348a72033f654ae34231accd5` |
| `src/main/resources/knowledge/sites/zhipin.com/references/joblist-fields.md` | `main/resources/knowledge/sites/zhipin.com/references/joblist-fields.md` | `989f5e0f37dbc8e9c8f3a6abca9a65ed850d574def1dca8e2f3bc073f20e6ca2` |
| `src/main/resources/prompts/README.md` | `main/resources/prompts/README.md` | `d913ad958ceaa33042ba40381b3751ebd159b686b89a9d1949a36c6bd7499197` |
| `src/main/resources/prompts/capabilities/app-access.md` | `main/resources/prompts/capabilities/app-access.md` | `dd874977ca18e1e8b593c4a7dd6536737b8300d2692cef85d861b9fd0e35178e` |
| `src/main/resources/prompts/capabilities/audio.md` | `main/resources/prompts/capabilities/audio.md` | `1f7e87a37f47bfed5401be9a40c6e7a0c83483b41b981a40a4e5c05af9d864a1` |
| `src/main/resources/prompts/capabilities/batch.md` | `main/resources/prompts/capabilities/batch.md` | `786bb4942ee6c12f434bdfd337ad7947f7de0593d4b603c3604eaa5e23f0170b` |
| `src/main/resources/prompts/capabilities/channels.md` | `main/resources/prompts/capabilities/channels.md` | `770f99d9e00a63919f09268270944ea1f92844d158cb54e0fcfb460fee7bed08` |
| `src/main/resources/prompts/capabilities/device_files.md` | `main/resources/prompts/capabilities/device_files.md` | `79fb84f64b039c34311a75f4444eb3e9c5f2564bc05363d846106505aecc12eb` |
| `src/main/resources/prompts/capabilities/general.md` | `main/resources/prompts/capabilities/general.md` | `23d2aa041f98cc060b15a4fc396584ef5c0ed804c2a3c192f176fa1957bc254a` |
| `src/main/resources/prompts/capabilities/groups.md` | `main/resources/prompts/capabilities/groups.md` | `f8b09fb24373062f708e42523d0d28b31205f54b81dab3e5dd744129ccceaf23` |
| `src/main/resources/prompts/capabilities/handover.md` | `main/resources/prompts/capabilities/handover.md` | `ba082120b70eef6893cceb3743004f4c7d5d58d154a778317f359984efe38880` |
| `src/main/resources/prompts/capabilities/image.md` | `main/resources/prompts/capabilities/image.md` | `33d1b67600e5bf2bd26e985ca0ff4bc63da5428f2663bd072bb348d3cc74fb80` |
| `src/main/resources/prompts/capabilities/inline-screen.md` | `main/resources/prompts/capabilities/inline-screen.md` | `52c2cc6910fe66aaab7dcd598979520362a0bbd74a691d383298e5f3498f47b2` |
| `src/main/resources/prompts/capabilities/phone.md` | `main/resources/prompts/capabilities/phone.md` | `66c331176c88344f95a3caf2f7734f22868044a32dcc6923958e9a81f2a865c6` |
| `src/main/resources/prompts/capabilities/root.md` | `main/resources/prompts/capabilities/root.md` | `9c5f82028cd51c8be679f2d1f97420d9bc3495f9600f8165df53ed00194a0438` |
| `src/main/resources/prompts/capabilities/sandbox.md` | `main/resources/prompts/capabilities/sandbox.md` | `a4f646b383fc9da30c8bc36a7e19f8086900fcc59f31afee4f8fbae70703260a` |
| `src/main/resources/prompts/capabilities/transcribe.md` | `main/resources/prompts/capabilities/transcribe.md` | `b63cfb4bf49968e436de89780a9b637bd7739a67ac50e1420bc4d588340bee9f` |
| `src/main/resources/prompts/capabilities/web.md` | `main/resources/prompts/capabilities/web.md` | `6f14bd606a0c1e05f7bf56954347a75b911feda575564daaa04d4ecd9b35bedb` |
| `src/main/resources/prompts/entries/audio_generate.md` | `main/resources/prompts/entries/audio_generate.md` | `05756aa3b88c021412b7b4a461ab27cf128940a5ff46df6d62f3be506723645e` |
| `src/main/resources/prompts/entries/audio_transcribe.md` | `main/resources/prompts/entries/audio_transcribe.md` | `d12209239cfba95179b8855e8c9ec3132855a0998758c504b58c2a41733d77cb` |
| `src/main/resources/prompts/entries/image_generate.md` | `main/resources/prompts/entries/image_generate.md` | `4ea33d5ea51edc346818f9847ffd2d2876856486178ffcabcc3e2730d60e7f51` |
| `src/main/resources/prompts/entries/list_folder_files.md` | `main/resources/prompts/entries/list_folder_files.md` | `71cf31cad22e69220f88d8ffc1a1182a77c1576412ff47da9d9d7c1fc23c7152` |
| `src/main/resources/prompts/entries/phone_add_calendar_event.md` | `main/resources/prompts/entries/phone_add_calendar_event.md` | `6e280203b3629845debf22b12dc30ea475c073cd889e252676169768974149f9` |
| `src/main/resources/prompts/entries/phone_calendar_bulk_insert.md` | `main/resources/prompts/entries/phone_calendar_bulk_insert.md` | `e33ab92a57c5fff180bfa60dba7c6194a0a2ddec1ee07b85d5fda19df95fd774` |
| `src/main/resources/prompts/entries/phone_launch_app.md` | `main/resources/prompts/entries/phone_launch_app.md` | `44c5de61cc0e9529f83ff62e6182b8a273cac40e211eae227dfa428b879a5ad9` |
| `src/main/resources/prompts/entries/phone_list_apps.md` | `main/resources/prompts/entries/phone_list_apps.md` | `81ea7417af84e3f459b0898c803f571c9dc9f490197e1e337fb75d0986af9f2e` |
| `src/main/resources/prompts/entries/phone_set_alarm.md` | `main/resources/prompts/entries/phone_set_alarm.md` | `8bd16ef177f1ff450c5de2e9f0ad3dd8f66eae56573492ee186f20444d7419bc` |
| `src/main/resources/prompts/entries/phone_set_timer.md` | `main/resources/prompts/entries/phone_set_timer.md` | `45233d277ae0892bb54e0f724648d0f0d421210382ed2000fe74d247e97cc5e5` |
| `src/main/resources/prompts/entries/run_command.md` | `main/resources/prompts/entries/run_command.md` | `4980343653232b895350fd86cb0e0e6323faf43d86d8b2a63039f600b37c384e` |
| `src/main/resources/prompts/entries/speak.md` | `main/resources/prompts/entries/speak.md` | `9c1f3ef7e35145eee2feb74cef90dd53d2b897bd029d7938dced659decc1c99d` |
| `src/main/resources/prompts/entries/web_navigate.md` | `main/resources/prompts/entries/web_navigate.md` | `8481e4631f0c2b2db7790ed25beedf31a2dfe14f8abc5dc91bd9cdf9c2e62308` |
| `src/main/resources/prompts/entries/web_read_page.md` | `main/resources/prompts/entries/web_read_page.md` | `51d16eadf89471e784767f465cf0ec04bc7a2ba745d8f01a6d51956027e3c031` |
| `src/main/resources/prompts/feedback/loop.md` | `main/resources/prompts/feedback/loop.md` | `0553d2572193ac93d16e7cd0b0606cf596e675c093d518beac748c02654bcb70` |
| `src/main/resources/prompts/feedback/tools.md` | `main/resources/prompts/feedback/tools.md` | `77c40f24036e313de3305da7404ea260fcf123ddeb64254605df88ea4a606ec5` |
| `src/main/resources/prompts/persona/layer.md` | `main/resources/prompts/persona/layer.md` | `42deae61e2388a37e5fe5eec6b8f9d9075e3bb922c3fd28c9ce47fdc51e700f8` |
| `src/main/resources/prompts/roles/app_classifier.md` | `main/resources/prompts/roles/app_classifier.md` | `6ec2d0c6f9283d5f0bd77f3155dec5490ebb3c7945d4431d0604b9faa8aec145` |
| `src/main/resources/prompts/roles/app_knowledge.md` | `main/resources/prompts/roles/app_knowledge.md` | `be216d7d6111963072247b4e68471e7c0c94657f726fb4e98e9567efcc279ad0` |
| `src/main/resources/prompts/roles/app_knowledge_input.md` | `main/resources/prompts/roles/app_knowledge_input.md` | `8b2cf33503a0136c51ea5def1b92a6f26e47cba44dff87095283a52d728ecc1e` |
| `src/main/resources/prompts/roles/conversation_title.md` | `main/resources/prompts/roles/conversation_title.md` | `86f8b4ccd00f60a58297fff5b24976baf76c55c018c9b1c8c32aeef28f830595` |
| `src/main/resources/prompts/roles/describe.md` | `main/resources/prompts/roles/describe.md` | `cb37daa427a1b199b71cd5d17fde5cc2275cdb9a2875c04a2592a8262c26833d` |
| `src/main/resources/prompts/roles/intent_decision.md` | `main/resources/prompts/roles/intent_decision.md` | `8fc9bd0aba10d86fbd402c8acbff2d3de02818d64f95fc867d62ff5bca51987e` |
| `src/main/resources/prompts/roles/intent_gate.md` | `main/resources/prompts/roles/intent_gate.md` | `92264897b8729c970663ddc90d6423ac9931d812ec4e4e46b6eb597b90aa7bcd` |
| `src/main/resources/prompts/roles/locate.md` | `main/resources/prompts/roles/locate.md` | `2ed91d59a519b1c44ef064613c4f5ee8d8f7e952e6f34de1036c94bd54a82bc7` |
| `src/main/resources/prompts/roles/memory_extract.md` | `main/resources/prompts/roles/memory_extract.md` | `f7219b49e9143ec84561c63aa1e945e76c2d205f430aa21f4cb303c7a70fec2b` |
| `src/main/resources/prompts/roles/notice_day.md` | `main/resources/prompts/roles/notice_day.md` | `b40ee43ba4d1efc488805cd1702ec1c9736615539dac8ec0ee3acdce1ff9bb2b` |
| `src/main/resources/prompts/roles/notice_learn.md` | `main/resources/prompts/roles/notice_learn.md` | `202a34c9a82805a4feb32f6e0893bdfe10af2b4e9a62bef1a1341a45ffe58947` |
| `src/main/resources/prompts/roles/notice_month.md` | `main/resources/prompts/roles/notice_month.md` | `2fdaf8ee8ec16790e3f5631b5b2e4e785f2305c1ffb8d5af902435e5d6eda520` |
| `src/main/resources/prompts/roles/notice_notes.md` | `main/resources/prompts/roles/notice_notes.md` | `3f3e5ae2dbd1e61605079020d7d6092c6733c7769e985f5f4be15db5168e0d96` |
| `src/main/resources/prompts/roles/notice_triage.md` | `main/resources/prompts/roles/notice_triage.md` | `b3e7d98e88d9fb08ac10f8cfe7f25725d359401771d28ea46b721cb1054fa0f9` |
| `src/main/resources/prompts/roles/notice_week.md` | `main/resources/prompts/roles/notice_week.md` | `4fecca6da688f0e60d0a23fde4e3b95d23b3b014e4b18673ab277d212b6d0811` |
| `src/main/resources/prompts/roles/outcome_judge.md` | `main/resources/prompts/roles/outcome_judge.md` | `8007cc3fdb8a1846cf1dd3fcbdd55403ce99c21d8b9c5f4b2cb23eba6bc15d43` |
| `src/main/resources/prompts/roles/route_decision.md` | `main/resources/prompts/roles/route_decision.md` | `522516d8c6fbe584135567644c12a4ba09d121a4234e0ad90d348f9f79bdcc58` |
| `src/main/resources/prompts/roles/route_match.md` | `main/resources/prompts/roles/route_match.md` | `f766d46f79cc010735f9de5fd03b1aa9eb7aec689206f2d0d21db0ca7d91567d` |
| `src/main/resources/prompts/roles/skill_draft.md` | `main/resources/prompts/roles/skill_draft.md` | `03cc1261ca45ed8f3ebf4ba06d80935dd732239a91c278f0ec29880e5aafef38` |
| `src/main/resources/prompts/roles/stop_summary.md` | `main/resources/prompts/roles/stop_summary.md` | `3de35648458676182043ad7351a8043140918fc68e774acbb6b961d84063910e` |
| `src/main/resources/prompts/roles/task_stages.md` | `main/resources/prompts/roles/task_stages.md` | `8ca93baad174f9d3a7d905489d1a140aa34ddb658631226cf394f4d1b2d361b0` |
| `src/main/resources/prompts/roles/teach_skill.md` | `main/resources/prompts/roles/teach_skill.md` | `e6ff7b45be6d8889e2eef0eb739aa43439ad0269d8978451eae046c6a1158390` |
| `src/main/resources/prompts/roles/user_screen.md` | `main/resources/prompts/roles/user_screen.md` | `9b5221f1caa1e851b239fca8a8dc1a66c21b865148eb2349d5e31e21882cd01a` |
| `src/main/resources/prompts/roles/verifier.md` | `main/resources/prompts/roles/verifier.md` | `7e4c98105a059e9df015c0e223fb72561b71d46ebdc81d0610573d0f40f8f330` |
| `src/main/resources/prompts/roles/view_image.md` | `main/resources/prompts/roles/view_image.md` | `92e17b7060d60269282a90f0bd9e602f93b41189ae464754dd3396da0136e89c` |
| `src/main/resources/prompts/system/identity.md` | `main/resources/prompts/system/identity.md` | `e5adae039cc374b6c2eb684417d45af73036e5950defc8eb4452b201dfa1000f` |
| `src/main/resources/prompts/system/principles.md` | `main/resources/prompts/system/principles.md` | `b39538ee31a7423e889f060afd8e594ff34dfad20dd38303a7d32242c460bfbf` |
| `src/main/resources/prompts/tools/ask_user.md` | `main/resources/prompts/tools/ask_user.md` | `a83a402a9715f2de7a72f425faf752652aaafe82bc5bb72ed7cb736b22c8ac76` |
| `src/main/resources/prompts/tools/audio_generate.md` | `main/resources/prompts/tools/audio_generate.md` | `f202100fa8c22fdb4811bbafd9b720764dd54d240c7f649f3b54d135d9322a5c` |
| `src/main/resources/prompts/tools/audio_save.md` | `main/resources/prompts/tools/audio_save.md` | `88db557b9f5892310b03230c405754de1ac9058786f5ffa83a1362d5f9ef2c10` |
| `src/main/resources/prompts/tools/audio_transcribe.md` | `main/resources/prompts/tools/audio_transcribe.md` | `cbadf6a043ac9afa87d84880490901da49d58dad57388c5d62906b292f77e82f` |
| `src/main/resources/prompts/tools/clear_text.md` | `main/resources/prompts/tools/clear_text.md` | `f29ac40038af6702f11c88547073761e7fcbe2edce18d13336cab83b0b3521ec` |
| `src/main/resources/prompts/tools/copy_device_file.md` | `main/resources/prompts/tools/copy_device_file.md` | `012e7bf2919638fc4b6c80a45760c11ffc2da8e17a157291fe8059e49b6bafac` |
| `src/main/resources/prompts/tools/describe.md` | `main/resources/prompts/tools/describe.md` | `b6509bbcbb366978a5633f30d5f3178cce424ab5e170fbe90415a7074d29426b` |
| `src/main/resources/prompts/tools/diagnose.md` | `main/resources/prompts/tools/diagnose.md` | `5fe45eec26d6d20f97abde1f73d2b99ee1a2de80c0fcbfc56e75090944969747` |
| `src/main/resources/prompts/tools/do_steps.md` | `main/resources/prompts/tools/do_steps.md` | `0f00dbcce65088775b7dca4771daeb2ca4d80b6e6cfbd03418be6525be0688c0` |
| `src/main/resources/prompts/tools/end_not_done.md` | `main/resources/prompts/tools/end_not_done.md` | `c0b9170813410290f623215525c6b36a344653215c11702ce23a09df20aacd1f` |
| `src/main/resources/prompts/tools/find_visually.md` | `main/resources/prompts/tools/find_visually.md` | `6470723b6b68bd9c3d4b0d9a197c58a61b1222bef5cd5543f6671e4fda9316a4` |
| `src/main/resources/prompts/tools/hand_to_user.md` | `main/resources/prompts/tools/hand_to_user.md` | `517794817e1d0c5a7015e11fae20b9737728ad8ee1a97e825b778ce1cbe59062` |
| `src/main/resources/prompts/tools/handle_obstacle.md` | `main/resources/prompts/tools/handle_obstacle.md` | `614a36d6529e9dba675266b2402a2705b6cfd1c16762e01b3980cc28b3c5d8cc` |
| `src/main/resources/prompts/tools/history_read.md` | `main/resources/prompts/tools/history_read.md` | `289bbd725a2eb3396de43d9fa71f82ee79b7471f27c40a35eeb7b62024be1bc9` |
| `src/main/resources/prompts/tools/image_edit.md` | `main/resources/prompts/tools/image_edit.md` | `c9927fce5ca528ef69a4a55c70c8d8a9b07f734f991b774bf45d7ff07b231ed7` |
| `src/main/resources/prompts/tools/image_generate.md` | `main/resources/prompts/tools/image_generate.md` | `634fc1ca30512e1a7d4bef90fd68b0723f7c40555310df7e62b2acfb9ee2ab5b` |
| `src/main/resources/prompts/tools/image_save.md` | `main/resources/prompts/tools/image_save.md` | `728f7ec03fd131a276af4ca4fd5c5d2a44b2276b2f7ee1bba0dd5d48554d2247` |
| `src/main/resources/prompts/tools/knowledge_read.md` | `main/resources/prompts/tools/knowledge_read.md` | `96a481613187777591e66f1cce38e83071eb460cb4717fe57c56b81af093bbe5` |
| `src/main/resources/prompts/tools/knowledge_search.md` | `main/resources/prompts/tools/knowledge_search.md` | `04be293c34418d934bd1252f6e3a82f012d0c7660d719419d5952d0a0cfeab54` |
| `src/main/resources/prompts/tools/list_device_directory_hints.md` | `main/resources/prompts/tools/list_device_directory_hints.md` | `ea49182cc0d015844b40091e9b3febbefddba4557527659b02ebf586cea57f25` |
| `src/main/resources/prompts/tools/list_device_files.md` | `main/resources/prompts/tools/list_device_files.md` | `35603d80be1a6c919dd482939d59a3e3095c02e285ea4904bd19e0a3c5a602ad` |
| `src/main/resources/prompts/tools/list_elements.md` | `main/resources/prompts/tools/list_elements.md` | `18b664e0a2d77d50ce828040220523c3bebc510830c5dca8dae7b5a90cf9768a` |
| `src/main/resources/prompts/tools/list_folder_files.md` | `main/resources/prompts/tools/list_folder_files.md` | `56979ee750030287236d7b9f7cdf4403ac7ee3512f5f376a19f598dd3d0a87a4` |
| `src/main/resources/prompts/tools/memory_edit.md` | `main/resources/prompts/tools/memory_edit.md` | `3c22aa6d9a3347d24a241f4db1da75fe685889cb5458c5100045b3002ddc008e` |
| `src/main/resources/prompts/tools/memory_save.md` | `main/resources/prompts/tools/memory_save.md` | `149a487bf6bf6c5f6bc610e33cbe78fe8201406c922358045fc037789262fb09` |
| `src/main/resources/prompts/tools/memory_search.md` | `main/resources/prompts/tools/memory_search.md` | `41d7c61a095e21cb087ddd22aefbe981f5a744e2c01c6cb2ae4ccbc659fa4a44` |
| `src/main/resources/prompts/tools/mika_confirm_login.md` | `main/resources/prompts/tools/mika_confirm_login.md` | `e48e172409a86fceec24ef95f5b0d49f363fe8691823cbbba3f239ca1e191d70` |
| `src/main/resources/prompts/tools/mika_copy.md` | `main/resources/prompts/tools/mika_copy.md` | `36ac0df004bb2cc86e026a2a1432a2275d6251c0225f71cb32969f76f7b60299` |
| `src/main/resources/prompts/tools/mika_favorites.md` | `main/resources/prompts/tools/mika_favorites.md` | `1f45eb74155a355d549e6abb42a77c8dcd2c22eaa218b4488bd79f05f7998542` |
| `src/main/resources/prompts/tools/mika_login_site.md` | `main/resources/prompts/tools/mika_login_site.md` | `a6302d5d35a23bee03e87a80dc13b11a57594c71a603846f8d3ddc8c04c963ec` |
| `src/main/resources/prompts/tools/mika_notify.md` | `main/resources/prompts/tools/mika_notify.md` | `b463cc10342d9358991e45ac075778f29fa7978ed92cd99eac60a3f7f93f5ca5` |
| `src/main/resources/prompts/tools/mika_open_file.md` | `main/resources/prompts/tools/mika_open_file.md` | `5467f9e16a297586c98c0f1e6b959cfb312e43cabdd2fa05630785760d29d848` |
| `src/main/resources/prompts/tools/mika_open_in_browser.md` | `main/resources/prompts/tools/mika_open_in_browser.md` | `65e46f1300ec23994e13ac55627f686a7e105c5b7a8b5568963a2e8bd6f5dcff` |
| `src/main/resources/prompts/tools/mika_open_screen.md` | `main/resources/prompts/tools/mika_open_screen.md` | `cedd489fb5752ffc01aa76f9c6e32d4b0eec72942eef9f4bdc00c283adc61e0b` |
| `src/main/resources/prompts/tools/mika_search_in_browser.md` | `main/resources/prompts/tools/mika_search_in_browser.md` | `2cce71082492e6bde2fbb36989ca3701975bd4d7d1e27efe19126dc168c1575d` |
| `src/main/resources/prompts/tools/mika_sites.md` | `main/resources/prompts/tools/mika_sites.md` | `f5b4e1135e88be239e4ed4161eef1b01d3571eac8778108ed9212c37d35adbd5` |
| `src/main/resources/prompts/tools/mika_status.md` | `main/resources/prompts/tools/mika_status.md` | `2b1ac75e61a0f76ac156abc8ce6ca4cfd844ca7f5cf594ca00f35e43c3d6a96a` |
| `src/main/resources/prompts/tools/mika_user_page.md` | `main/resources/prompts/tools/mika_user_page.md` | `61328fb500288b0987516c7dbc062d78fbe47d8782b697e41bcca70b53270ddf` |
| `src/main/resources/prompts/tools/notices_read.md` | `main/resources/prompts/tools/notices_read.md` | `8f29c7660fff123625f4d4cbf2968a1cee574ead0e59025abe672d84f77b6754` |
| `src/main/resources/prompts/tools/phone_add_calendar_event.md` | `main/resources/prompts/tools/phone_add_calendar_event.md` | `6ddf54bd7220c65a09dcfac4f9139164972396cb403600979574cb73d5ce46a9` |
| `src/main/resources/prompts/tools/phone_app_after_task.md` | `main/resources/prompts/tools/phone_app_after_task.md` | `3c03cee9be856cbf49d8c8f31a594569e14cee7179eb880f9f3919be6d243b3b` |
| `src/main/resources/prompts/tools/phone_back.md` | `main/resources/prompts/tools/phone_back.md` | `e3b1f4553999637fa6691ef027c7af9b8bb84e8114263181105a7ae350fb038d` |
| `src/main/resources/prompts/tools/phone_calendar_bulk_insert.md` | `main/resources/prompts/tools/phone_calendar_bulk_insert.md` | `66b4cfb28baae2cdb15cd9275e142a9d74120ec1a36e420c4db1a4fe19c58309` |
| `src/main/resources/prompts/tools/phone_call_answer.md` | `main/resources/prompts/tools/phone_call_answer.md` | `cf8ebdbda79ebd942f04cd4f8b60c159a33e92f59f1da662e776a28da4388b78` |
| `src/main/resources/prompts/tools/phone_call_dial.md` | `main/resources/prompts/tools/phone_call_dial.md` | `f505a8463943bc576a3f127077273367149102ff5cd633009db48ac991c41db8` |
| `src/main/resources/prompts/tools/phone_call_hangup.md` | `main/resources/prompts/tools/phone_call_hangup.md` | `318dd372de0cfd7eaff8c91df89ac177352e33b63290ad3602519b5383c6ca4b` |
| `src/main/resources/prompts/tools/phone_call_state.md` | `main/resources/prompts/tools/phone_call_state.md` | `7b2d37091d2d2368bf6448c981e2b2b78520a145c128ca042e96f4323f4785a0` |
| `src/main/resources/prompts/tools/phone_call_takeover.md` | `main/resources/prompts/tools/phone_call_takeover.md` | `8acee2d070abed9604d3000df9903e6c25d846091fe675e65d12c431473fa9c3` |
| `src/main/resources/prompts/tools/phone_clear_text.md` | `main/resources/prompts/tools/phone_clear_text.md` | `0b5c4ff97a6794977557f6fc895dc31c43d3a6af52eeda51b783f392031283e6` |
| `src/main/resources/prompts/tools/phone_collect.md` | `main/resources/prompts/tools/phone_collect.md` | `bbc04b9fff9f5fd583098f4f7318adfc5697c4ea21759149973b0d8d08837732` |
| `src/main/resources/prompts/tools/phone_dialog.md` | `main/resources/prompts/tools/phone_dialog.md` | `50ba2b5de9ceb1dbe5b95df5404ae9ab3efa64b006e5e5e6cea14c7dd1ea2e33` |
| `src/main/resources/prompts/tools/phone_event.md` | `main/resources/prompts/tools/phone_event.md` | `bec4d3e1adf9d702107aefbb86d885937e65fd27a8ec8c915654eed9b4ecafda` |
| `src/main/resources/prompts/tools/phone_extract.md` | `main/resources/prompts/tools/phone_extract.md` | `dbda217de003674997f20d7d91ec045959032e923a2c0993a028390cb603f6c9` |
| `src/main/resources/prompts/tools/phone_find.md` | `main/resources/prompts/tools/phone_find.md` | `156c02135f27a792f79a64aceb7cebae2ae66927b4bdecfa92baf870735c49a2` |
| `src/main/resources/prompts/tools/phone_gesture.md` | `main/resources/prompts/tools/phone_gesture.md` | `f9ede4d8891fe4139fdb79187ab0a21848e51945bcd59fd91a0cc0d676116c31` |
| `src/main/resources/prompts/tools/phone_launch_app.md` | `main/resources/prompts/tools/phone_launch_app.md` | `de83aaeeda7be70dbb1a8bbc285ef7cc76bf47de6ef784f76182a0da7b18043f` |
| `src/main/resources/prompts/tools/phone_list_apps.md` | `main/resources/prompts/tools/phone_list_apps.md` | `e3cc04ecb8bb41f9f6d268766348b235eddafe5da3b7b07ba88ef4c959a633c8` |
| `src/main/resources/prompts/tools/phone_observe.md` | `main/resources/prompts/tools/phone_observe.md` | `129ad81471841c9a92c4e809b39acf091eb934a600a0275258aa12ff7e7da7c1` |
| `src/main/resources/prompts/tools/phone_open_link.md` | `main/resources/prompts/tools/phone_open_link.md` | `9c7e71b0bab673a9386b1672f852de04f3d51b94b7dc9ef95ef05dad0fe8e084` |
| `src/main/resources/prompts/tools/phone_query.md` | `main/resources/prompts/tools/phone_query.md` | `ea604a702670fe123ed26342ab1071d663df53ac9f283663054df388d5dcc1cb` |
| `src/main/resources/prompts/tools/phone_run.md` | `main/resources/prompts/tools/phone_run.md` | `8c8fdc9c00766ed71857d04f88111beaabf76b6cb6e637e75317d531759acf83` |
| `src/main/resources/prompts/tools/phone_scroll.md` | `main/resources/prompts/tools/phone_scroll.md` | `0f0ef74d8a5c6f9d3772b9f0da7de85152b4ffb3fa349232f155a60027e6e58b` |
| `src/main/resources/prompts/tools/phone_set_alarm.md` | `main/resources/prompts/tools/phone_set_alarm.md` | `9964aed403490269eda8faa37c87a61baf175f4c524810273dc275fd8d908c34` |
| `src/main/resources/prompts/tools/phone_set_timer.md` | `main/resources/prompts/tools/phone_set_timer.md` | `e4fbbfc9aa0b1266cbf4b697da7d80cd6b372f1dd97dd728a6b031124ef5ce4f` |
| `src/main/resources/prompts/tools/phone_set_wheel.md` | `main/resources/prompts/tools/phone_set_wheel.md` | `bbf642fed0ed98d3399457e0eb2efde8c8fa9b4e2e57c9b50e52eb66a180e2c1` |
| `src/main/resources/prompts/tools/phone_share_audio.md` | `main/resources/prompts/tools/phone_share_audio.md` | `4df9935189a3f2a7e9421ec49ddeec6269c0f288a7065ad58073dc6ff3d97d9f` |
| `src/main/resources/prompts/tools/phone_share_image.md` | `main/resources/prompts/tools/phone_share_image.md` | `4548a75478259662056405a11bb88ad4a0d24604dc109614de8c2fc4bf20cb3b` |
| `src/main/resources/prompts/tools/phone_share_text.md` | `main/resources/prompts/tools/phone_share_text.md` | `bd26499d8e256c18218b5431755837a3551aa32efabafe1cead23e49c0c512c2` |
| `src/main/resources/prompts/tools/phone_show_alarms.md` | `main/resources/prompts/tools/phone_show_alarms.md` | `92bdc894845bcbaf4d8a18014a5e0260c8b94e3172beca8acbcb8b31547cc5bf` |
| `src/main/resources/prompts/tools/phone_sms_login.md` | `main/resources/prompts/tools/phone_sms_login.md` | `45efd671954c5c1c9c43f0d1b6dd44e4cf5d96a3597712861603839d0f32a26f` |
| `src/main/resources/prompts/tools/phone_system_command.md` | `main/resources/prompts/tools/phone_system_command.md` | `9dccf776a349a98d8a4511b4d962bb933b84ba4967ae12801969e76a260a4182` |
| `src/main/resources/prompts/tools/phone_type_text.md` | `main/resources/prompts/tools/phone_type_text.md` | `38dbb31641ca423d7195bc5263608c1c6fa495f25370e515285f2316eff227a4` |
| `src/main/resources/prompts/tools/phone_wait.md` | `main/resources/prompts/tools/phone_wait.md` | `f616a90bb1c8123fdb3b57b6c5539a417d1fb7bb95ec67dc65c53887b57b29c6` |
| `src/main/resources/prompts/tools/press_key.md` | `main/resources/prompts/tools/press_key.md` | `c011ba51904bc7eb5696be7adc329a60c4890553954d2f2ac8566caf5adc90e0` |
| `src/main/resources/prompts/tools/profile_edit.md` | `main/resources/prompts/tools/profile_edit.md` | `3576076433210ff222139af2a037fb9fd7018f96916fdcd3b75d30feeb0322c2` |
| `src/main/resources/prompts/tools/read_file.md` | `main/resources/prompts/tools/read_file.md` | `9aa21e7a7061019bb52a0762843d3138813ff65658313a0926871a192b43bc97` |
| `src/main/resources/prompts/tools/request_confirmation.md` | `main/resources/prompts/tools/request_confirmation.md` | `0fdf28c3ecf4965c7bae79a983a3dcef30b787b4b5d196e63e87d8512f95ece9` |
| `src/main/resources/prompts/tools/root_run_command.md` | `main/resources/prompts/tools/root_run_command.md` | `a3a263a038bce27f0d246c159f68d9a429241057c2e67e327aff6afaa804ded9` |
| `src/main/resources/prompts/tools/run_bundled_script.md` | `main/resources/prompts/tools/run_bundled_script.md` | `449c73668c6d545d37edfe7e655cee1a47b3dd9844480967b76f4dfd80e962a8` |
| `src/main/resources/prompts/tools/run_command.md` | `main/resources/prompts/tools/run_command.md` | `c5411b82fd12504ed1482f8f522a5f4858b698add29429199a9487085555bbf3` |
| `src/main/resources/prompts/tools/schedule_task.md` | `main/resources/prompts/tools/schedule_task.md` | `ac36ee18e9a30f91b7fb9698cccdb7c45d0ad9dd83fff460446d5bb2293c72a6` |
| `src/main/resources/prompts/tools/screenshot.md` | `main/resources/prompts/tools/screenshot.md` | `91c9d24cd30ae7dbddc4521ca944f988c459300b197ee9dcdfe6b714603e125f` |
| `src/main/resources/prompts/tools/scroll.md` | `main/resources/prompts/tools/scroll.md` | `92f1b647f5413172dd28761e3e539e88fd126852ff0a4293577ab7a29ef00aa0` |
| `src/main/resources/prompts/tools/search_device_files.md` | `main/resources/prompts/tools/search_device_files.md` | `a62626a0d8e59762a685e9e778d90e6e286ca495184f525dcbe0b56122b42e93` |
| `src/main/resources/prompts/tools/search_files.md` | `main/resources/prompts/tools/search_files.md` | `25e55ab23506b880f05bcd2bc81a6d37c58db5845e52404b2e00b16754cc5762` |
| `src/main/resources/prompts/tools/settings_list.md` | `main/resources/prompts/tools/settings_list.md` | `ca51c67fdbf32d9381994e9f2b712e76fbc6c7c882b9508f690d225cf1817ad0` |
| `src/main/resources/prompts/tools/settings_set.md` | `main/resources/prompts/tools/settings_set.md` | `9c18e0b3af8e2633ae4c464d7c2a4ffd303c3521a0514eb24a959e3e14fdf6b9` |
| `src/main/resources/prompts/tools/share_file.md` | `main/resources/prompts/tools/share_file.md` | `66e2a693927135925cfccddd926b589560001029774f0ab386b4d6e78bf22492` |
| `src/main/resources/prompts/tools/skill_read.md` | `main/resources/prompts/tools/skill_read.md` | `37c1988e9e4d52b025d01e0528b5884a9528f63bcd0920a3e743abb7ed4bcc1d` |
| `src/main/resources/prompts/tools/skill_save.md` | `main/resources/prompts/tools/skill_save.md` | `96030c0b934558b3c0834f837526c73371193df4f413034a22fc557a43023186` |
| `src/main/resources/prompts/tools/skill_search.md` | `main/resources/prompts/tools/skill_search.md` | `d329ad605779ae3dc044b6e93c997a4fe07004d25d15686cba89c305127aaded` |
| `src/main/resources/prompts/tools/spawn_agent.md` | `main/resources/prompts/tools/spawn_agent.md` | `e3f4753027df943bdc3e2d78a724f56995456103383d7006c6c69de198ed0803` |
| `src/main/resources/prompts/tools/speak.md` | `main/resources/prompts/tools/speak.md` | `5c7b4bcf11ea4193fa6be31764d3c00dfbc8c5fcbac7ea6fe3e8b59d931ea758` |
| `src/main/resources/prompts/tools/swipe.md` | `main/resources/prompts/tools/swipe.md` | `5cd1a13fb91e578e098b259793d290c1d863045b398d56de14e8dca898249578` |
| `src/main/resources/prompts/tools/tap.md` | `main/resources/prompts/tools/tap.md` | `4ef63cb5f10f44299609d398cea859a732fe4c781c9a1e547b814e282f20a466` |
| `src/main/resources/prompts/tools/task_memory_search.md` | `main/resources/prompts/tools/task_memory_search.md` | `384a0e6bca60fba1ccb512768c5c1bb2167061431952dae6fb6a10a252cb8adb` |
| `src/main/resources/prompts/tools/task_memory_step.md` | `main/resources/prompts/tools/task_memory_step.md` | `e52ee8be00668efb2300905433d9588822717f1da9c4b3009f998cf96bf39a75` |
| `src/main/resources/prompts/tools/task_memory_timeline.md` | `main/resources/prompts/tools/task_memory_timeline.md` | `da8722463308ce44435f1aa060576f2be42930629152505c61e42ccdce4cc7d3` |
| `src/main/resources/prompts/tools/type_text.md` | `main/resources/prompts/tools/type_text.md` | `5463fb9470870a06acc559da11eae51e3f3aeb3cd81558ad6af9aede320953db` |
| `src/main/resources/prompts/tools/update_device_directory_description.md` | `main/resources/prompts/tools/update_device_directory_description.md` | `aa1d4bc17b1e26d170b5b360bc14734495d08c12365047b0198120cebbc55aa7` |
| `src/main/resources/prompts/tools/view_image.md` | `main/resources/prompts/tools/view_image.md` | `18bdf2fd15b982f9bce00ecf7b20ddca0568ffb2bfc774e682e929b24f2ce7e0` |
| `src/main/resources/prompts/tools/view_past_screens.md` | `main/resources/prompts/tools/view_past_screens.md` | `23758f09bf984990e91eaf6cf642f7fb6000cf0035452d101abe682b12b85a96` |
| `src/main/resources/prompts/tools/view_user_screen.md` | `main/resources/prompts/tools/view_user_screen.md` | `1127c39bb6ea80ec04d179e779e7d7d37054343b531d053cfa913aedb0defae1` |
| `src/main/resources/prompts/tools/wait.md` | `main/resources/prompts/tools/wait.md` | `e22a8629acbe412d7caf2f6fb5fbd187b17f6da353db844a929c51649808a8a9` |
| `src/main/resources/prompts/tools/web_back.md` | `main/resources/prompts/tools/web_back.md` | `19d71d0d68c45c8f90b19c9e9ab3d0ad50cd0e21aaf75d6201b618e9f64ed85c` |
| `src/main/resources/prompts/tools/web_capture.md` | `main/resources/prompts/tools/web_capture.md` | `381fa26e84867063c5c705e278f9a83ed9779928a2b65b888de967458acb1fa0` |
| `src/main/resources/prompts/tools/web_downloads.md` | `main/resources/prompts/tools/web_downloads.md` | `96ff3a3ff834d94351ef4c8379e2475086470fe5ca68942acc0b2f20fcd1131b` |
| `src/main/resources/prompts/tools/web_evaluate_js.md` | `main/resources/prompts/tools/web_evaluate_js.md` | `0c09e8dbaf92a7970ac5dde102b588af0fd9973106af883fa4c064cd637eecfd` |
| `src/main/resources/prompts/tools/web_interact.md` | `main/resources/prompts/tools/web_interact.md` | `062e855b0b4963513df4ca29bffc6a82ef87165742c1d2c190f8df41906f2aae` |
| `src/main/resources/prompts/tools/web_keep_open.md` | `main/resources/prompts/tools/web_keep_open.md` | `12dbb836f9b6fc4c5e946532057ad460f38028439faaf1dd5868dbf9431b2cfa` |
| `src/main/resources/prompts/tools/web_navigate.md` | `main/resources/prompts/tools/web_navigate.md` | `3feff0163d3432d3b002f688ca011f2d3ec1acea59a61503c34633669ee53abe` |
| `src/main/resources/prompts/tools/web_observe.md` | `main/resources/prompts/tools/web_observe.md` | `3ffd3ceaa2ad023aa77f11aaa7241535f84a8295d824c3fa045cc004b81a31ca` |
| `src/main/resources/prompts/tools/web_read_page.md` | `main/resources/prompts/tools/web_read_page.md` | `596b6ae2b72bd1a193b254320d0326ecfe7f49e1df928672acee69e6a8a6656d` |
| `src/main/resources/prompts/tools/web_run_site_command.md` | `main/resources/prompts/tools/web_run_site_command.md` | `bac2c80c0d717aa5671a1bef179d1d464fa5d2c51e9861a47c9ac541f15e35bc` |
| `src/main/resources/prompts/tools/web_script.md` | `main/resources/prompts/tools/web_script.md` | `1e9a5eb5d0150476c70bbea70195975c9b80b69ce474e3be653b95dc90beae23` |
| `src/main/resources/prompts/tools/web_search.md` | `main/resources/prompts/tools/web_search.md` | `d4985861baff4d16c6a6598702b1e0b32587005d7e02cd73427c8d4b19e26468` |
| `src/main/resources/prompts/tools/web_site_mode.md` | `main/resources/prompts/tools/web_site_mode.md` | `4f2fffb11cf6c8016258180b44cf0bc45bcad6ae5813d01120261c7a1507cac1` |
| `src/main/resources/prompts/tools/web_tabs.md` | `main/resources/prompts/tools/web_tabs.md` | `9fa701f52acedbec5d6f9aea6da592d8d63b51b17fecc884c2af53aa44d54ef6` |
| `src/main/resources/prompts/tools/web_upload.md` | `main/resources/prompts/tools/web_upload.md` | `07afe5fd9c2bda808662a2be7a8ec1793b0c429b2290579ce002d35b5e27bbb6` |
| `src/main/resources/prompts/tools/web_wait_for.md` | `main/resources/prompts/tools/web_wait_for.md` | `91eb51460f5b1f138a59b5dc11ecd4c55712b06bae742ba79990ac294bcd9d85` |
| `src/main/resources/prompts/tools/write_file.md` | `main/resources/prompts/tools/write_file.md` | `b1ccc78bd466adcd0628e04bf4a3ff6e04c76cd7154150f4c44e2983b5f2ea39` |
| `src/main/resources/skills/configure-mika/SKILL.md` | `main/resources/skills/configure-mika/SKILL.md` | `25560ad126c10263f0c341dd5d25d5e12fe4335a372abe7b8d08895725d97c4f` |
| `src/main/resources/skills/content-transcribe/SKILL.md` | `main/resources/skills/content-transcribe/SKILL.md` | `83737e92fadbc57c20df07296969824c24d51f5023cd496766f5926d17694ca9` |
| `src/main/resources/skills/content-transcribe/references/transcript-output-formats.md` | `main/resources/skills/content-transcribe/references/transcript-output-formats.md` | `bbd7bb15518ecf353d1b26ed8c25a24ee471d0bc7a6dc510b8f8a6153d2dc9e8` |
| `src/main/resources/skills/documents/SKILL.md` | `main/resources/skills/documents/SKILL.md` | `f5cfa97a04bab6fcbfba4b654c9a59018dd339eea83b260ace47928e3abf230c` |
| `src/main/resources/skills/documents/scripts/extract_pdf.py` | `main/resources/skills/documents/scripts/extract_pdf.py` | `41c2e2b51cd23173e0891084d0cd93d54e300e5fd571876740de36ac5968817c` |
| `src/main/resources/skills/documents/scripts/manifest.json` | `main/resources/skills/documents/scripts/manifest.json` | `010bf7bf1102f06e20b29b8b63e0ceedf5b7e6856cb76f67ae8f9e2fa74515cf` |
| `src/main/resources/skills/info-research/SKILL.md` | `main/resources/skills/info-research/SKILL.md` | `75f1bd627136a4e022625f7701fef19f07665b0b52718e0f524997cbf61129c2` |
| `src/main/resources/skills/messaging/SKILL.md` | `main/resources/skills/messaging/SKILL.md` | `030ef07f6708cea769889a039ee7fcaf8ec3d036032692b83006dc84d99886c9` |
| `src/main/resources/skills/skill-authoring/SKILL.md` | `main/resources/skills/skill-authoring/SKILL.md` | `2ca1e847565726ec25b55908e3ecd00d1750664638f8c327d699234ecea37a42` |

### `src/test/resources`

| module path | upstream path | SHA-256 |
| --- | --- | --- |
| `src/test/resources/adb/spake2-vectors.txt` | `test/resources/adb/spake2-vectors.txt` | `0cae0789b2ad2f272015840d78ed83aed8e1fbe7baf842478c94e9048a6555e6` |
| `src/test/resources/loop-snapshots/a_simple_phone.txt` | `test/resources/loop-snapshots/a_simple_phone.txt` | `eb3b6d0328d7dfd0972a51518aebe6990a71b41413f4a96325948b199579b310` |
| `src/test/resources/loop-snapshots/b_web_site_knowledge.txt` | `test/resources/loop-snapshots/b_web_site_knowledge.txt` | `f9a482dac1802f77e003e9f04ea51428ddaeb073ecf14ea11b251b4fe0406269` |
| `src/test/resources/loop-snapshots/c_empty_reply_nudge.txt` | `test/resources/loop-snapshots/c_empty_reply_nudge.txt` | `1fd2dc537b352e33303d9bf0252e9f469c548fa8fe9075d635d498b32f42b66d` |
| `src/test/resources/loop-snapshots/d_ref_expired.txt` | `test/resources/loop-snapshots/d_ref_expired.txt` | `cfdc0a410f70f201a663d4a53223c0dd6fff5085fd91c7499a1dcec82fb63b0e` |
| `src/test/resources/loop-snapshots/e_irreversible_declined.txt` | `test/resources/loop-snapshots/e_irreversible_declined.txt` | `1debd25e102ec1f0134f579253fd3af1764bc455a97c7600dc5a3242311e27de` |
| `src/test/resources/loop-snapshots/f_batch_steps.txt` | `test/resources/loop-snapshots/f_batch_steps.txt` | `8e386d8c219a7133289bfe996234dd3449d7b3d8e2869cb87c9e0db562b547f8` |
| `src/test/resources/loop-snapshots/g_browser_script_gated.txt` | `test/resources/loop-snapshots/g_browser_script_gated.txt` | `e36dd6ef25262129ef8a696a9427dc7812c9960e40830e0a565cba2f8706f37a` |
| `src/test/resources/loop-snapshots/h_provider_errors.txt` | `test/resources/loop-snapshots/h_provider_errors.txt` | `d2f4ac8fafb894f5fc72f90484c96acdbd99b3214630c31b93823abaef2e3b3a` |
| `src/test/resources/loop-snapshots/i_context_overflow.txt` | `test/resources/loop-snapshots/i_context_overflow.txt` | `d9ebc0b66985f4640a2773c1f30553f47c3f02bb77f92b169835a28436db6b57` |
| `src/test/resources/loop-snapshots/j_step_budget.txt` | `test/resources/loop-snapshots/j_step_budget.txt` | `7bd92b4bdfa9ef8017f154824cc9780195a6e4181dbd53c5b0b7d141d0543765` |
| `src/test/resources/loop-snapshots/k_truncated_malformed.txt` | `test/resources/loop-snapshots/k_truncated_malformed.txt` | `279665e68fac2d6ba652b5dfaba3d832c2b2378077d36b2357f12bcdcb5e384b` |
| `src/test/resources/loop-snapshots/l_unconfirmed_labelled.txt` | `test/resources/loop-snapshots/l_unconfirmed_labelled.txt` | `6865b4f431a1bddb6cd86ababf3b38ceebc7a7076ffe375a058269b97ec75691` |
| `src/test/resources/loop-snapshots/m_irreversible_verified.txt` | `test/resources/loop-snapshots/m_irreversible_verified.txt` | `f0a971884ba18475baab579b6b884b71f7351b886d19864881e90705676bbdc7` |
| `src/test/resources/loop-snapshots/n_answer_language_nudge.txt` | `test/resources/loop-snapshots/n_answer_language_nudge.txt` | `3458c5bd92a4146369c5a0b3e3de3cf06d6f2af1263c51a9fe3ee6137372ddf5` |
| `src/test/resources/loop-snapshots/o_tool_call_as_text_nudge.txt` | `test/resources/loop-snapshots/o_tool_call_as_text_nudge.txt` | `47f271ba3ab1ee4476793f77983bea4597915779be833ca92eec474ed303c805` |
| `src/test/resources/loop-snapshots/p_steer_keeps_interrupted_reply.txt` | `test/resources/loop-snapshots/p_steer_keeps_interrupted_reply.txt` | `3d4aca5a851322be3afdf8fd3aa56699cc9ea2a8528bc0e5d48e7e9393aca4e8` |
| `src/test/resources/prompt-surface/feedback-loop.txt` | `test/resources/prompt-surface/feedback-loop.txt` | `5eed40ba04487900c475f42124e4c0509b1582240f9df2fd7b9981be8fbcc57b` |
| `src/test/resources/prompt-surface/feedback-replay.txt` | `test/resources/prompt-surface/feedback-replay.txt` | `402e7cc4d06f3052fcf4b073b3425f9e5a21b3e9357fbed7879283ef6ce3829b` |
| `src/test/resources/prompt-surface/feedback-tools.txt` | `test/resources/prompt-surface/feedback-tools.txt` | `fe6d240247cc2ffe53251fcdf3f223b72642686feb63ef5a90dbfcc2039b5c97` |
| `src/test/resources/prompt-surface/layers/all.txt` | `test/resources/prompt-surface/layers/all.txt` | `da4b97827755e2eb1abb83c5d59849cb86be7092a85a7055433b507c2fe8c825` |
| `src/test/resources/prompt-surface/layers/chat.txt` | `test/resources/prompt-surface/layers/chat.txt` | `82c7ac0af770016506a339043d33a289c88bd9315fb521d3f171af906aac7098` |
| `src/test/resources/prompt-surface/layers/phone.txt` | `test/resources/prompt-surface/layers/phone.txt` | `52ee46ded7b68cb11d43a68f95d34552292d19b9c63b1c20910744d3476d2c24` |
| `src/test/resources/prompt-surface/layers/sizes.txt` | `test/resources/prompt-surface/layers/sizes.txt` | `ecf0b59dc34efecd0792e509a881e21d73114230ff0461eec2d912712efd5ad7` |
| `src/test/resources/prompt-surface/layers/web.txt` | `test/resources/prompt-surface/layers/web.txt` | `03497b496535faf311afe6b25818b531e7274472e9cb38b32b0a6f63e2c9fb8b` |
| `src/test/resources/prompt-surface/persona/layer.txt` | `test/resources/prompt-surface/persona/layer.txt` | `fb837ef1f5fb30be6d308efae143789299bdfdd74b12a938b8dcb730ac87f2e8` |
| `src/test/resources/prompt-surface/roles.txt` | `test/resources/prompt-surface/roles.txt` | `468977448acb57c075df90fca96c4ffaeab3da7345928198077a8b1c0a7484a3` |
| `src/test/resources/prompt-surface/sizes.txt` | `test/resources/prompt-surface/sizes.txt` | `5fd74ebb93e0129a4edf1767190e1e9578dd52ba9d474b5bed43a09216b03ae0` |
| `src/test/resources/prompt-surface/system/everything.txt` | `test/resources/prompt-surface/system/everything.txt` | `4938a0ee1768261e3c8ff6bafde8c8a23cf5923ef55a52e36412868a825c7a83` |
| `src/test/resources/prompt-surface/system/phone-inline-batch.txt` | `test/resources/prompt-surface/system/phone-inline-batch.txt` | `dbb7ee88d475ff0461019cb88af13e78f46cab71befe732123d6823a7b7e4588` |
| `src/test/resources/prompt-surface/system/phone-root.txt` | `test/resources/prompt-surface/system/phone-root.txt` | `ad344a094996b3f7b231608baca63bd4caad7fd4841d80401da40bc4eb48d76e` |
| `src/test/resources/prompt-surface/system/phone-sandbox-offline.txt` | `test/resources/prompt-surface/system/phone-sandbox-offline.txt` | `470d695e8088d7280ed013e9e4ab99d0fb1b3dfdcb83d1fc4b12a623c1120b9c` |
| `src/test/resources/prompt-surface/system/phone-sandbox-preparing.txt` | `test/resources/prompt-surface/system/phone-sandbox-preparing.txt` | `6059ffc9dd43f3e2d9eb3d7e45ec50b89e4a22a9bf18204bc14e04ec7be2f76b` |
| `src/test/resources/prompt-surface/system/phone-web-sandbox-online.txt` | `test/resources/prompt-surface/system/phone-web-sandbox-online.txt` | `5e3996472a08b4aa396a87797134427e82415f08eb56b497b29db6fe2060e090` |
| `src/test/resources/prompt-surface/system/phone-web.txt` | `test/resources/prompt-surface/system/phone-web.txt` | `a79916841b10a26d30f38fd87c8f42c1e542d5ea90231b50b19779dd0a466ccf` |
| `src/test/resources/prompt-surface/system/phone.txt` | `test/resources/prompt-surface/system/phone.txt` | `28211346ee045922c33b62dbfd122ddc2c227d216c8ccb125118b9bf3459b412` |
| `src/test/resources/prompt-surface/tools.txt` | `test/resources/prompt-surface/tools.txt` | `df2bc9b4365af4afe6637e8dac8bc3b71383365854c7312adb648375ccbb8d29` |
| `src/test/resources/prompts/golden/phone-app-access.txt` | `test/resources/prompts/golden/phone-app-access.txt` | `a94ab16f24c391f054d0cc2f51c0112f346ad2d6ea932f4fff3bfc5126d29c2a` |
| `src/test/resources/prompts/golden/phone-inline-batch.txt` | `test/resources/prompts/golden/phone-inline-batch.txt` | `ea582b4c6aa2916dc1203134fff741091caf43fd405313e55cbdac41ff8b6d96` |
| `src/test/resources/prompts/golden/phone-sandbox-offline.txt` | `test/resources/prompts/golden/phone-sandbox-offline.txt` | `0d2c737e1d9381dfc745212db80e85bac749636973a7d69d6900fd32db6caaee` |
| `src/test/resources/prompts/golden/phone-sandbox-preparing.txt` | `test/resources/prompts/golden/phone-sandbox-preparing.txt` | `851e117498f4f2c705eddf408f00b1a93670f4e2af50b1f87e9415ed43861b9c` |
| `src/test/resources/prompts/golden/phone-web-sandbox-online.txt` | `test/resources/prompts/golden/phone-web-sandbox-online.txt` | `c4473b91b1126c03c804d2c1d9d5334b713e1d94153788a655aac732b165c282` |
| `src/test/resources/prompts/golden/phone-web.txt` | `test/resources/prompts/golden/phone-web.txt` | `df870a6efe3e1a1d02c1047f0574f64ccbaf467cf3bc76e75dafc38376db5890` |
| `src/test/resources/prompts/golden/phone.txt` | `test/resources/prompts/golden/phone.txt` | `45cdf33e2afd974c57c64e0daab6ea647c5e2268e7e9d917b749a39f64055e75` |
| `src/test/resources/read-script/harness.js` | `test/resources/read-script/harness.js` | `d3d5870f9f29fc5521c00ba5c4445e3beea9ba2f99b25aa6f8fde08d0aa71735` |

### Module-root files

| file | source | SHA-256 |
| --- | --- | --- |
| `LICENSE` | `LICENSE` | `cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30` |
| `NOTICE` | `NOTICE` | `7d49ef5ff477ad1a79db8050c7242498a03874e9ac70e7c8f741baeea6a33f24` |

