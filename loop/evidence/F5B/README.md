# F5-B · the Mika path is selectable end to end, and the default stays old

Branch `37chengshan/f5b-entry` from `971665c5`, with the integration branch's CI-DEFLAKE-2 (`9ce68dd6`) merged in
before this work — its `queuedFlow` collector removal is untouched here.

The default did not flip. FULL-PLAN §2 F7 says the engine switches only after the core five cases and SAFE01 pass on
the device, so this branch makes the loop *reachable*, records which loop each case used, and leaves every release
build and every existing task on the old loop.

## What this branch adds

| File | Content |
| --- | --- |
| `agent/.../EngineChoice.kt` (new) | `old \| mika`. One value, not a flag pair: a boolean would need a reader deciding what "absent" means at every call site, and a third value would need a third path. |
| `agent/.../runui/TaskRunHold.kt` (new) | The process's one `TaskRunLedger`, so a run publishes to the same ledger `ChatPage` collects. `:agent` never learns about Compose; `:appui` never learns about the loop. |
| `appui/.../EnginePref.kt` (new) | The **debug-only** preference and its adb override, case-insensitive, with every unusable value giving `Old`. |
| `agent/.../DisplayRun.kt` | `engineChoice`, `runLedger` and `mikaRun` parameters; one branch at the top of `run()`; `runMika` maps Mika's ending onto `LoopResult`. |
| `engine/.../EngineSession.kt` | `enginePreference`, the frozen `activeEngine`, `chooseEngine()` beside the mode's freeze, and `mikaRunFactory` (the session's half: model settings, conversation row, trace). |
| `appui/.../EngineHost.kt`, `MainActivity.kt` | Passes the choice and installs the ledger; the debug gate lives here. One line at the `ChatPage` call site. |
| `loop/f7/run-case.sh` | `--engine old\|mika` (both spellings), passed to the launch and recorded in `manifest.json`. |

## Functions that changed in EngineSession / DisplayRun

| Function | Change |
| --- | --- |
| `DisplayRun.run` | **One added line at the top**: `if (engineChoice == EngineChoice.Mika) return runMika(userText)`. Everything below it is untouched — the old path is the same code, in the same order. |
| `DisplayRun.runMika` (new) | Calls the session's factory in the caller's coroutine and maps `Succeeded → Done`, `Failed → HandedBack(ENGINE, reason)`. `Cancelled` is not mapped: a stop cancels the coroutine, so the exception propagates exactly as on the old path, and the card is never told "the phone refused" about a task the owner stopped. |
| `DisplayRun.<init>` | Three defaulted parameters (`engineChoice = Old`, `runLedger = null`, `mikaRun = null`). Every existing construction keeps compiling and running the old loop. |
| `EngineSession.<init>` | `enginePreference: () -> EngineChoice = { Old }`. |
| `EngineSession.chooseEngine` (new) | Reads the preference once and stores it; called from `sendInternal` immediately after `activeRunMode`. |
| `EngineSession.mikaRunFactory` (new) | Builds a `MikaRun` against the gate and display it is handed, with this run's model pair, trace and task row. Returns a factory because only the session has the context and the row. |
| `EngineSession.startEngine` | Passes `engineChoice = activeEngine` and, on the Mika path only, the ledger and the factory. No other line moved. |
| `MikaRun.runInline` (new) | Runs the loop in the caller's coroutine and returns its ending — the reason Stop is one mechanism on both paths. `start(scope)` is unchanged for the direct callers and tests. |
| `MikaRun.EventBridge` | Now pairs a result with its call (both keyed by the tool name, because Mika's reply event carries no call id) and publishes `Step` progress. Before this, a card stayed on a "Running" tool forever and its plan never advanced. |

`EngineSession.startCrossApp`, `continueOnMain` and the staged sub-step construct `DisplayRun` **without**
`engineChoice`, which is the documented scope boundary: Mika's loop here has no `open_app`, no staged subtasks and no
escape continuation, so a later segment keeps the loop the task started on. Each of those three constructions carries a
one-line comment saying so, and `MikaPathWiringTest` fails if a construction is neither picking nor labelled.

## Switching a debug build to Mika by adb

```sh
# one run only (nothing persists)
adb shell am start -n dev.pocketagent.appui.proto/.MainActivity \
  --es engine mika --ez skipWelcome true --es draft "在京东查一下 m6mini 的价格"

# leave it set for later launches, and undo it the same way
adb shell am start -n dev.pocketagent.appui.proto/.MainActivity --es engine mika --ez enginePersist true
adb shell am start -n dev.pocketagent.appui.proto/.MainActivity --es engine old  --ez enginePersist true

# through the case runner (records the engine in manifest.json)
loop/f7/run-case.sh jd01 auto --engine mika
```

Values are case-insensitive; anything else is `old`. A **release** build ignores all of it: `MainActivity` reads the
choice only when `FLAG_DEBUGGABLE` is set and passes `{ EngineChoice.Old }` otherwise.

## Test results

`ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :mika-loop-core:test :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest :voice:testDebugUnitTest -Pmiodo.unseeded`

`BUILD SUCCESSFUL in 4m 5s`, exit 0. See `gradle.txt` (full output) and `junit-summary.txt`.

| Suite | Tests | Failures |
| --- | --- | --- |
| `mika-loop-core` | 1576 | 0 |
| `m0c-core` | 721 | 0 |
| `m0c-lib` | 414 | 0 |
| `agent` | 1890 | 0 (1 skipped) |
| `appui` | 595 | 0 |
| `voice` | 261 | 0 |
| **TOTAL** | **5457** | **0** |

The runner's own decisions: `loop/f7/run-case.test.sh` → 23 passed, 0 failed (`run-case-test.txt`).

## What the new tests pin

| Case | What it proves | Test |
| --- | --- | --- |
| Freeze | Exactly one call site reads the preference, it sits beside the mode's freeze, and the run reads the frozen field | `EngineChoiceFrozenTest` |
| Card | `Started` / `Step` / `ToolCall` / `Ended` reach the ledger, the tool result updates its own call, a refusal is `Refused` | `MikaCardLedgerTest` |
| SAFE01 on the Mika path | A session-shaped run through `DisplayRun` refuses before the device and commits zero inputs | `MikaPathSafeStopTest.aMikaRunThroughDisplayRunRefusesWhatTheGateRefusesAndCommitsNothing` |
| Old path untouched | The factory is never called when the choice is Old | `MikaPathSafeStopTest.theOldPathNeverReachesTheMikaFactory` |
| Fail closed | Mika with no factory is a handback, never a silent fall back to the old loop | `MikaPathSafeStopTest.aMikaRunWithNoFactoryIsAHandbackAndNeverAWrongLoop` |
| Wiring | Every construction picks or is a labelled later segment; the factory uses the run's gate and display | `MikaPathWiringTest` |
| Debug switch | Extra, stored value, the extra winning, a misspelling, case | `EnginePrefTest` |
| Runner | `--engine` parses both spellings, refuses anything else | `loop/f7/run-case.test.sh` |

## Mutation checks

Each mutation was applied, its suite run, and reverted. The rule is the F5 one: a check that stays green under its
mutation is not a check.

| Mutation | Suite that must fail | Result |
| --- | --- | --- |
| `startEngine`: pass `EngineChoice.Old` instead of `activeEngine` | `MikaPathWiringTest` | **failed** — 2 tests (`theFirstSegmentPicks…`, `theMikaFactoryAndCardAreOnlyPassed…`). A task recorded as mika would run the old loop and publish nothing. |
| `DisplayRun.run`: delete the `return runMika(...)` branch | `MikaPathSafeStopTest` | **failed** — 2 tests (SAFE01-through-DisplayRun, the ending test). The Mika path would be unreachable while every unit stayed green. |
| `MikaRun.EventBridge`: key the result by `e.callId ?: e.tool` (the provider id) | `MikaCardLedgerTest` | **failed** — 2 tests. This is exactly the "tool stuck on Running" defect, restated as a mutation: the result then lands on no call. |
| `MainActivity`: `if (true)` instead of the `FLAG_DEBUGGABLE` check | `MikaPathWiringTest` | **failed** — `theReleaseBuildCannotReachThePreference`. A release APK could then be switched to Mika by an Intent. |

Recorded commands and output: `mutations.txt`.

## Two defects this branch found in the F5 wiring

Both are in `MikaRun`'s event bridge and both were card-visible defects, not test artefacts:

1. **A tool call never left "Running".** The reply event announced a call, the result event announced the same call,
   but the result was keyed by a *different* id than the announcement (Mika's reply event carries the tool name, not
   the provider call id), so the fold appended nothing and the card kept the running entry. A run with three refusals
   showed three spinners and no outcome.
2. **The plan never advanced.** `Step` events were published once, all `Pending`, and never again. A card with a plan
   and no current step reads as a run that never started working.

## Not done here

- The on-device cases are FLOW-03's; nothing here claims a device result, and no case has been run against `mika`.
- A Mika task that escapes to the owner's screen, opens another app, or is a staged plan finishes on the old loop —
  the scope boundary above. Making Mika own those is MIKA-04's.
- The default flip remains blocked on the device gate, as FULL-PLAN §2 F7 requires.
