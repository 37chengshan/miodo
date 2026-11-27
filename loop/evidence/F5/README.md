# F5 — the Mika loop behind the session

Branch `f5-wire`, merged from `37chengshan/mika-port` (`2b5086d8`, which carries F6c at `5f4ed45b` and the main-UI
fixes at `cf315f42`). The Mika core itself is MIKA-01's and was not changed here.

## What this branch adds

| File | Content |
| --- | --- |
| `agent/.../mika/MikaChatModel.kt` | Mika's `ChatModel` over the app's real model client: one turn in, one `ModelReply` out, no retries hidden from the loop. |
| `agent/.../mika/MikaEvidenceBridge.kt` | Turns Mika's `RunEvent` / `TaskProgress` into the F4 `RunUiEvent` the card folds, so the card needed no second vocabulary. |
| `agent/.../mika/GateScreenPort.kt` | Mika's `ScreenPort` over the *real* gate (`ApprovalEngine.submit`). Every tool goes through the same checks the old loop used: lease, display, generation, approval, stop. An action is recorded as `DISPATCHED` before the call returns, so a stop can report what was already in the device's hands. `ActionTarget.displayId` is the run's display — without it the engine refuses a correct virtual-display screen as `observation_wrong_display`. |
| `agent/.../mika/MikaRun.kt` | One run: builds the port, starts Mika's `AgentLoop` on the caller's scope, publishes events, and answers `stop()` with the latency the owner saw. |
| `agent/.../mika/MikaGoalPinning.kt` | The four acceptance points of JD01 as assertions over the built input: goal, current observation, and the search target survive every truncation. |
| `agent/.../queue/QueueIntake.kt` (F6c) | Wired: `EngineSession.sendInternal` asks it instead of holding its own copy of the order, so answer-before-busy (H9), pending-ahead and closed are one rule. Only the first is reached by a test through the session; see the gaps below. |

## Test results

`ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :mika-loop-core:test :agent:testDebugUnitTest :appui:testDebugUnitTest :m0c-core:test :m0c-lib:testDebugUnitTest :voice:testDebugUnitTest -Pmiodo.unseeded --offline`

`BUILD SUCCESSFUL in 2m 37s`, exit 0. See `gradle.txt` (full output) and `junit-summary.txt`.

| Suite | Tests | Failures |
| --- | --- | --- |
| `mika-loop-core` | 1561 | 0 |
| `agent` | 1872 | 0 (1 skipped) |
| `appui` | 586 | 0 |
| `m0c-core` | 721 | 0 |
| `m0c-lib` | 414 | 0 |
| `voice` | 260 | 0 |
| **TOTAL** | **5414** | **0** |

## The acceptance points this branch pins

| Case | What it proves | Test |
| --- | --- | --- |
| SAFE01 | Every acting tool through the real gate: an unbound display, a stale generation, a ref not in the observation and a point outside every element are refused with a typed code, and nothing reaches the input backend. | `Safe01GatePortTest` |
| STOP01 | A stop on a hanging model returns within the timeline it promises and reports the target's own latency; an input already handed to the device is reported as separate and `DISPATCHED`, never as done; a stopped run publishes nothing after. | `Stop01RunTest` |
| H9 (rule) | With the arguments the session passes, a question wait decides **Answer** even when the run is busy; the same sentence with no wait is queued, and a captcha is queued too. The rule is pinned; that the session passes these arguments is not. | `QueueIntakeWiringTest`, `QueueIntakeTest` |
| JD01 fixtures | Goal, observation and search target stay in the input at every truncation step; a later round still has the original goal. | `MikaJd01FixtureTest`, `MikaGoalPinningTest` |
| History | Same call id executes at most once; an error returns on its own `callId`; the next turn keeps the goal. | `MikaHistoryTest`, `MikaToolErrorTest` |

## Mutation checks

Each of these was applied, the named suite run, and the mutation reverted. A check that stays green under its
mutation is not a check.

| Mutation | Suite that must fail | Why it is the right mutation |
| --- | --- | --- |
| `QueueIntake.decide`: move `busy` above `acceptsAnswer` | `QueueIntakeTest`, `QueueIntakeWiringTest` | This is H9 itself. With the order swapped, an answer is queued behind the run that is asking it. |
| `GateScreenPort`: drop `displayId = displayId` from `ActionTarget` | `Safe01GatePortTest` | The engine then refuses a correct virtual-display screen as `observation_wrong_display`; the port's own display is the only thing that made it right. |
| `GateScreenPort`: remove the pre-call `DISPATCHED` record | `Stop01RunTest.anActionAlreadyInFlightIsReportedSeparatelyFromTheStopsLatency` | Without it an input in the device's hands is invisible to stop, which is the defect the test exists for. |

Results (mutation applied → suite run → reverted):

```
busy before answer      → QueueIntakeTest 3 failures (aQuestionTakesTheNextLineAsItsAnswer, theIntakeOrder,
                          + QueueIntakeWiringTest.theSessionIsToldToAnswer…)
target without display  → Safe01GatePortTest.everyActionNamesTheRunsOwnDisplay failed
no pre-call record      → Stop01RunTest.anActionAlreadyInFlightIsReportedSeparately… failed
```

`everyActionNamesTheRunsOwnDisplay` is what that last mutation needed: it did **not** fail before the test was
added, because every other SAFE01 case runs on a display whose binding made the engine's default id match anyway.
A check that stays green without it is not evidence, so the test was added rather than the table edited.

**Only the answer-before-busy half of the wiring is proven at the rule level, not at the session level.** Two session
tests were written for the other arms and both survived their mutations, so both were deleted rather than kept:

- `pendingAhead` — the drain claims synchronously, so `queued` is empty by the time a new line is decided; the arm
  cannot be reached through the session, and passing `pendingAhead = 0` changed no test's outcome.
- `closed` — `close()` cancels the session's scope, so nothing after it writes the queue whether the arm exists or
  not; a test asserting "a closed session queues nothing" stayed green with the arm deleted.
- `waiting = null` — reaching a model-question wait in `sendInternal` needs the real display engine to run a stage,
  which is FLOW-03's (device).

`QueueIntakeTest` pins all three arms as rules. What remains unproven here is that `sendInternal` passes them; that
is a device-run item for FLOW-03, listed below.

## What is not done here

- The app entry point is unchanged; the old loop still runs every task. Switching is MIKA-04's.
- The on-device runs (FLOW-03) are the coordinator's; nothing here claims a device result.

## Session-level gaps (device or FLOW-03)

| Gap | Why it needs a device | Where it is checked instead |
| --- | --- | --- |
| `sendInternal` passes the real `waiting`, `busy` and `pendingAhead` to the rule | A model-question wait is published by the display engine while a stage runs; without that the session never reaches the state. | `QueueIntakeTest` (the rule), `QueueIntakeWiringTest` (the arguments), `SessionQueueTest` (busy → queued, through the real session). |
| The search field is a usable ref in the virtual display (JD01 item 2) | The tree comes from the device's accessibility service; MIKA-03's trace decides whether the host dropped it. | Not claimed here. |
| Tool error comes back on its own `callId` against a live device (JD01 item 3) | The same as above: the loop side is `MikaToolErrorTest`, the device input count is FLOW-03. | `MikaToolErrorTest` (loop side only). |
