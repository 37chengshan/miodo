# F6c evidence — SCHED01 / QUEUE01 / VOICE01

Branch `37chengshan/f6c-sched`, base `8db3623b` (F6b merge into mika-port).
No device this round: every result below is JVM unit tests over fakes and synthetic audio, plus one static
argument for the wiring. Nothing called a real model, read a secret, or touched `exam/`.

## What exists now

| Case | Where | Tests |
| --- | --- | --- |
| QUEUE01 intake order, answer-not-queue, refusal reasons | `agent/.../queue/QueueIntake.kt` | `QueueIntakeTest` |
| QUEUE01 edit/cancel boundary, drain gate, window not replayed | `agent/.../queue/QueueIntake.kt` (`QueueEdits`, `QueueDrainGate`) | `QueueIntakeTest` |
| SCHED01 attempt ledger, four endings, unknown blocks replay, restart | `agent/.../trigger/ScheduleAttempts.kt`, wired in `TriggerRuntime.kt` | `ScheduleAttemptsTest` |
| VOICE01 spoken answer is the same wait reply, explicit + current approval | `appui/.../voice/CallConsentRouteTest.kt` | `CallConsentRouteTest` |
| VOICE01 a replaced approval is asked again (bug found and fixed) | `appui/.../voice/RealCallController.kt:398` | `CallConsentRouteTest.aRequestThatReplacesTheOpenOneIsAskedAgain` |

## The one production defect this round fixed

`RealCallController.ask()` ended by clearing `confirmRound` and publishing — and never re-asked. If the engine replaced
`Waiting.Approve` while the first prompt was being read or its window was open, `answer()` correctly refused the tap
(the request on screen was not the one the tap named), but the replacement had no round: its card was drawn, its
buttons did nothing, and no prompt was ever spoken for it. `maybeAsk()` at the end of `ask()` closes that, and it is
idempotent for an unchanged request, so the ordinary path (one card, answered or timed out) returns at once.

## Mutation record

Each mutation was applied to the real source, the named test class was run, and the source was restored. `RED` means
the mutant is killed — the test failed, so the test really covers the line.

| # | Mutation | Target | Result |
| --- | --- | --- | --- |
| M1 | `acceptsAnswer` ignores `Action.Answer` (any wait takes a sentence) | `:agent:` `*QueueIntakeTest*` | RED, 2 failed |
| M2 | `decide` checks `busy` before the answer | `:agent:` `*QueueIntakeTest*` | RED, 2 failed |
| M3 | `QueueDrainGate.mayDrain` ignores the open wait | `:agent:` `*QueueIntakeTest*` | RED, 1 failed |
| M4 | `QueueEdits.cancel` drops the claimed boundary | `:agent:` `*QueueIntakeTest*` | RED, 1 failed |
| M5 | `AttemptLedger.recover` leaves open attempts unsettled | `:agent:` `*ScheduleAttemptsTest*` | RED, 1 failed |
| M6 | `AttemptLedger.mayReplay` always true | `:agent:` `*ScheduleAttemptsTest*` | RED, 2 failed |
| M7 | `ConfirmGate.consume` lets a second answer through | `:appui:` `*CallConsentRouteTest*` | RED, 3 failed |
| M8 | `bargeIn()` also calls `session.stop()` | `:appui:` `*CallConsentRouteTest*` | RED, 1 failed |
| M9 | drop `maybeAsk()` from the tail of `ask()` | `:appui:` `*CallConsentRouteTest*` | RED, 1 failed |

## Not done / limits

- **Nothing here ran on a phone.** QUEUE01's H9 (an answer overtaking the queue) and SCHED01's restart behaviour are
  asserted against the ledger and the intake rule, not against a killed process on the vivo.
- `QueueIntake` / `QueueEdits` / `QueueDrainGate` are rules with tests but **not yet called from `EngineSession`**:
  that file is outside F6c's list. `EngineSession.sendInternal` already implements the same answer-first rule inline
  (line 1681), and `drainQueue` already refuses while `state.busy` — `busy` includes `waiting != null` — so the
  behaviours are the same today by two different spellings. Consolidating them is a follow-up that needs
  `EngineSession.kt` in scope.
- The voice tests drive `onHeard` directly; no microphone, no recognizer, no real TTS.
- M2's ordering is currently unreachable in production because `busy` is true during a wait, so `busy` and the answer
  branch can never both be live in `EngineSession`. The test still guards the rule for the day the two are merged.
