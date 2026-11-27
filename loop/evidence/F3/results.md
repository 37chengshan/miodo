# F3 · 模型、历史与证据 — 结果

Task: MIKA-02 + FULL-PLAN F3. Worktree `/Users/cc/orca/workspaces/pocket-agent/mika-port` at `2b5086d8`.

## What was built

All new code lives under `agent/src/main/java/dev/pocketagent/agent/mika/` plus one new writer on
`ModelTrace`; no upstream (`mika-loop-core/`) file was touched, and `EngineSession`/`DisplayRun`
wiring is left for F5 as instructed.

| File | Role |
| --- | --- |
| `mika/MikaChatModel.kt` | `ChatClient` → Mika `ChatModel`. Roles, tool-call ids, result order, attachment MIME, one retry layer, effective-output clock. |
| `mika/MikaGoalPinning.kt` | The resolved goal as an owner message pinning cannot fold; the turn text order that keeps a notice below it; the argument-failure shape. |
| `mika/MikaEvidenceBridge.kt` | Mika `RunEvent` → `EvidenceLedger` + `Grounding`, and model/tool rows for the trace. |
| `mika/MikaTraceEvent.kt` | The attempt-level evidence row handed to `ModelTrace`. |
| `agent/ModelTrace.kt` | New `mika()` writer; existing `begin()/finish()` rows unchanged, shared file rotation extracted. |
| `agent/build.gradle.kts` | `api(project(":mika-loop-core"))` — the adapter's public surface names Mika types. |

## Root causes from `loop/evidence/2026-11-27-jd-m6mini/model-trace.jsonl`

| # | Trace evidence | Fix | Test |
| --- | --- | --- | --- |
| 1 | Screen turns 2–4 begin with `m6mini` alone; title/app/steps absent | Goal travels as one `Author.User` message; `ContextCompressor` keeps user messages verbatim | `MikaGoalPinningTest`, `MikaJd01FixtureTest.everyTurnSeesTheResolvedGoal…` |
| 2 | Record 4: `swipe({})` produced a Notice, not a result for its call | Typed `invalid_arguments` result per call id; zero device input | `MikaToolErrorTest`, `MikaJd01FixtureTest.anEmptySwipeArguments…` |
| 3 | Record 4 opens with `## Notice`; model says "没有明确任务" | Notice always below the goal in the same turn text | `MikaToolErrorTest.aNoticeComesAfterTheGoal…` |
| 4 | No row can distinguish a keepalive from a first token | Non-empty text/reasoning only; tool fragments never mark | `MikaChatModelTimingTest` |

## Mutation verification

Each mutation was applied to production code, the named test run, the file restored. Every one turned
red; logs are `mutation-N-*.log` in this directory.

| # | Mutation | Caught by | Result |
| --- | --- | --- | --- |
| 1 | Notice prepended above the goal (reproduces the device defect) | `MikaToolErrorTest` (2 tests) | RED |
| 2 | Goal message authored `Mika` instead of `User` | `MikaGoalPinningTest` (3 tests) | RED |
| 3 | Empty content piece starts the first-token clock | `MikaChatModelTimingTest` | RED |
| 4 | Empty argument object accepted | `MikaToolErrorTest` (2 tests) | RED |
| 5 | Tool results lose their call id | `MikaChatModelWireTest` (2 tests) | RED |
| 6 | 429 carries its own `retryAfterMs` (two back-off layers) | `MikaChatModelTimingTest.aRateLimitDoesNotCarryItsOwnBackoffIntoTheLoop` | RED |

## Test counts

Final run, `--offline`, `2m` wall clock, `BUILD SUCCESSFUL`:

| Target | Result |
| --- | --- |
| `:mika-loop-core:test` | 1561 tests / 153 classes, 0 failures |
| `:agent:testDebugUnitTest` | 1658 tests / 210 classes, 0 failures, 1 skipped (a pre-existing `assumeTrue` device test) |

| Target | Result |
| --- | --- |
| `agent/.../mika/*` (7 classes) | 45 tests, 0 failures |
| `:mika-loop-core:test` | 1561 tests, 0 failures |
| `:agent:testDebugUnitTest` | 1658 tests, 0 failures, 1 skipped |

## Notes and limits

- **`NoHardCodedCopyTest` still guards the new files.** It scans quoted CJK literals; two KDoc phrases were
  rewritten to ASCII rather than exempting the files.
- **`MikaChatModel.cancel()` is not yet called by anything.** It exists for F5, which owns the run
  lifetime; today the loop's coroutine cancellation already reaches the transport through `PendingTurn.await()`.
- **`ContextCompressor` was not modified.** The pinning guarantee comes from upstream's existing rule that
  `Author.User` messages are never folded; F3 is the first code in this repo to rely on it, and
  `MikaHistoryTest.aCompressedHistoryKeepsOneGoalMessageAndNoDuplicate` pins the consequence.
- **`Grounding` receives real observations only when the loop emits `RunEvent.Observed`**, which requires the
  loop to be constructed with a screen port (F5). The bridge is tested against synthetic events in the
  upstream event shape.
- **The Gradle dependency cache was emptied by something outside this task** mid-session (`modules-2` fell to
  24 KB). It was rebuilt online; the final run is `--offline` green, and that is what the table above reports.
