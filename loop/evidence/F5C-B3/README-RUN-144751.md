# VD01 main 20261128-144751: a finished task reported through the failure tool, one silent call, one misleading refusal

Evidence: `loop/evidence/F7/vd01/20261128-144751`, commit `55c7e365` (mika-port, includes `dbc3ab65`), main mode,
eco model. Every number below is recomputed from that directory.

The run did work: 15 turns, 5 observation rows, 2 journal actions. Everything below is about its **conclusion**.

## 1. The task was done and the card said it was not

### What happened

| turn | what the model did |
| --- | --- |
| 13 | `phone_observe` — the page shows 「Android version 14」 (`03-result.png` stops here) |
| 14 | `phone_app_after_task {"action":"close"}` and reasoned "Android version = 14. Report to user." |
| 15 | first call timed out (see 2), retried with **`end_not_done`** |

The `end_not_done` arguments, verbatim from `model-trace.slice.jsonl`:

```json
{"message": "已完成查看：在系统设置 → 关于模拟设备 → Android 版本 页面读到 Android 版本为 14。…",
 "subtype": "interaction_failed", "recoverable": false,
 "reason": "任务已完成，无法标记应用关闭设置"}
```

It used the failure tool **to report success**, and said why in `reason`: it wanted to record "close the app after the
task" and could not. The card said 「没办成 / 我自己停下的」 for a task that was finished.

### Why (fact, from the loop's own code)

**Mika has no success tool.** `AgentLoop` ends a task when the model replies **with text and no tool call**
(`conclude`). Upstream's retired-tool table says it outright:

```
"finish" -> "reply to the user with your answer as text, without calling any tool"
```

The only ending *tool* in `GeneralGroup` is `end_not_done`, whose description begins "End the task **without the
requested result**". `TurnPolicy.FINAL_VERBS = setOf(Verb.EndNotDone)` — nothing else closes a run.

**So the prompt was the defect.** `MikaRun` sent a one-line base prompt:

```
"You are working one Android screen at a time, on behalf of the owner. Call exactly one tool."
```

True for every step but the last, and silent about how the last one ends. Mika's own principles say "give the
answer"; ours said "call exactly one tool", so the model reached for the only tool that ends anything.

### Change

`MIKA_BASE_PROMPT` now states both halves and names the difference:

> While the task needs another step, call exactly one tool. When you have the answer, reply to the owner in plain
> text with no tool call — that reply is what finishes the task and is shown as its result. Do not call
> `end_not_done` to report a finished task: it means the task could not be done.

No new tool, no new ending, no new copy: it says what the loop already accepted.

### Tests (`MikaEndingContractTest`, 5)

| test | asserts |
| --- | --- |
| `thePromptSaysATextReplyFinishesTheTask` | the prompt names a plain-text, tool-free finish — **red against the old prompt** |
| `thePromptSaysEndNotDoneIsNotForAFinishedTask` | and distinguishes it from the failure tool — **red against the old prompt** |
| `mikaOffersNoSuccessToolAtAll` | the fact the prompt describes: `end_not_done` is the only ending tool |
| `aPlainTextReplyEndsTheRunAsSucceeded` | a one-turn prose reply ends the run as `Succeeded` with that answer |
| `endNotDoneStillEndsAsAFailure` | the failure tool still fails the run |

## 2. The 34 875 ms call with no tool call and no reply

### What the trace says now (and could not say before)

```json
{"turn":15,"attempt":1,"firstTokenMs":null,"durationMs":34875,"httpAttempts":1,
 "error":"Network: timeout","toolCalls":[]}
```

The `error` text is from B2's change, and it answers the question's first half: it was a **timeout**, not an empty
response (`BadResponse: empty response`) and not a cut stream (`StreamCut`). Retried once at turn 15 attempt 2, which
succeeded (3 704 ms), because `ModelError.Network` is transient to `RetryPolicy`.

### Which timeout it was: an inference, with the arithmetic

- `MikaChatModel.timeoutMs` defaults to **60 000**, so the whole-call budget did not run out at 34.9 s.
- `DEFAULT_HTTP_CLIENT` sets connect/read/write to **0** (infinite). Only a streaming request narrows it:
  `readTimeout(idleTimeoutMs = 15 000)`, which is **per socket read** and restarts on every byte.
- So 34.9 s cannot be one 15 s read deadline: the body was moving, and one read took 34.9 s.

**Inference:** the request was made, headers arrived, and then a single body read sat for ~35 s before failing.
`httpAttempts: 1` agrees (one request). I could not measure which socket stage from the artifacts available.

### What I fixed

The row said `Network: timeout` for all of a total-budget expiry, a mid-body silence, a late first byte and a retry
that could not fit — four different facts, one string. `LlmError.Timeout` now carries a **phase** (`total`, `idle`,
`first-byte`, `backoff`) in its message, and `MikaChatModel.toMikaError` keeps it on the cause, so the trace reads
`Network: timeout (idle)`.

The type is unchanged, so every catch and every retry decision is unchanged. Pinned by `MikaTimeoutPhaseTest` (3):
each phase names itself, all four stay `Network`, and the trace text carries it.

**Not fixed:** the 35 s stall itself. Making a single body read respect the 15 s budget means moving the deadline into
`nextByte()`/`OkHttp`'s read loop; that is a transport change with its own risk, and I would rather the next run's
phase (`idle` vs `first-byte`) name it first.

## 3. "scrolling failed earlier with point_not_addressable"

### What it referred to

Turn 11's reasoning: *"scrolling failed earlier with point_not_addressable. Let me try phone_swipe instead."* The
words were true but they were not about scrolling:

- `phone_scroll` **worked** — turns 7 and 8 scrolled, and the element count changed 29 → 25 → 17 across the
  observations, i.e. the screen moved.
- The refusal it remembered was `GateScreenPort.tapXY`'s: `point_not_addressable`, when a point has nothing
  actionable under it. Turn 4's `phone_tap` was such a point (the model taps by coordinates).
- `GateScreenPort.swipe` returned **the same string**: `refused("point_not_addressable")`. Two different tools, one
  code — so a refused *gesture* was remembered as a refused *scroll*.

### Change

`swipe()` refuses with `gesture_not_addressable`. A tool that cannot do something now says which tool cannot, and the
journal's `reason` distinguishes them. Pinned by
`Safe01GatePortTest.aSwipeSaysAGestureWasNotAddressedNotThatAPointWasNot` (the gesture is refused, nothing reaches the
device, and `tapXY` keeps its own code).

`phone_swipe` still does not reach the device — that is a deliberate scope boundary (the host models a swipe as its
own kind and judges it by the landing point), not a bug this item fixes.

## Uncertainty

- **The 34.9 s stall's stage is inferred**, not measured: one request, streaming, a single long body read. The new
  phase will name it on the next run.
- **I did not run the emulator.** All three fixes are assertable offline; the device leg is the main agent's.
- **`end_not_done`'s `reason` mentions closing the app.** `phone_app_after_task` is a real tool and it was called at
  turn 14; whether its refusal (if any) pushed the model towards `end_not_done` is plausible but not evidenced — the
  reasoning at turn 15 is empty (`Just report.` is the retried call's).
