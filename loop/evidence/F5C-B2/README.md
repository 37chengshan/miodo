# F5C-B2 · VD01 fails on BadResponse at the answering turn

Branch `37chengshan/f5c-b`, started from `677172fb` (F5C-A + F5C-B merged by the main agent).
Device evidence: `loop/evidence/F7/vd01/20261128-014511` (`runId m1-00c613b0`, turn 5) and
`.../20261128-014704` (`runId m1-f9b7e210`, turn 8). Emulator `emulator-5554`, eco model, `--engine mika`, main mode.

Two commits:

| commit | item |
| --- | --- |
| `da64b89f78` | 1 — the trace row names *which* failure it was |
| `58064dda68` | 2 + 3 — a finished-but-empty stream is an empty reply, as Mika's own parser has it |

## Chronology of the two failed runs (from their own traces)

Both runs did the hard part first and died on the turn that was supposed to answer.

| run | turns that worked | turn that failed |
| --- | --- | --- |
| `m1-00c613b0` | 1 `phone_list_apps`, 2 `phone_launch_app`, 3 `phone_observe`, 4 `phone_tap` (all with `firstTokenMs` ≈ 2.3–4.0 s) | **5**: `error=BadResponse`, `firstTokenMs=null`, `durationMs=6289`, `reasoning=""`, `reply=""`, `toolCalls=[]` |
| `m1-f9b7e210` | 1–7, including `phone_system_command`, `phone_tap` on `@e23`, two `phone_observe` | **8**: `error=BadResponse`, `firstTokenMs=4392`, `durationMs=7182`, `reasoning="Page unchanged. Let me try scrolling…"`, `reply=""`, `toolCalls=[]` |

The two failures are **not the same shape**, and that matters:

- `f9b7e210` produced reasoning and no text, no call. It is a reply the model *made*.
- `00c613b0` produced nothing at all — no first token, no reasoning.

An earlier run in the same file (`m1-89ed1769`, from the F7 attempt-4 era) also shows a `BadResponse` with reasoning
present, 12.9 s, no calls.

## Item 1 — the trace row now says which failure it was (fact)

`MikaChatModel.toMikaError` maps **three** unrelated transport outcomes onto `ModelError.BadResponse`:
a rare HTTP 4xx (`LlmError.Http` in 400..499 outside the mapped codes), `LlmError.Malformed`, and `LlmError.Empty`.
The row used to record `it::class.simpleName`, which is `"BadResponse"` for all three, so the evidence could not say
what happened even to the person debugging it.

Now: `"<Class>: <transport detail>"`, e.g.

```
BadResponse: empty response
BadResponse: HTTP 400
BadResponse: SSE data is not a JSON object
Server: HTTP 503
StreamCut: stream ended before any finish_reason
```

The detail is the **`LlmError`'s own message**, deliberately not `ModelError.message` — the latter is owner-facing
translated copy (`模型返回了无法解析的内容: …`) and would make the file unreadable to whoever debugs from it. The prefix
a `Malformed`/`Truncated` puts on its own message is stripped (`malformed: …` → `…`) because the class name already
says it.

Redaction: the text never contains a request body (`LlmError` is built from a status code plus a capped error body, a
structural note, or nothing), and `ModelTrace.scrub` runs it through the same credential/URL/bearer redaction as every
other field. A test feeds a key into the detail and asserts it does not survive.

## Item 2 — what the parser actually does (facts, then inferences)

**Fact — a reasoning-only stream is NOT `Empty`.** `OkHttpChatClient.parseStream` throws `LlmError.Empty()` only when
**all three** of text, reasoning and tool calls are absent:

```kotlin
val finalText = if (textSeen) text.toString() else null
val finalReasoning = if (reasoningSeen) reasoning.toString() else null
if (finalText == null && finalReasoning == null && calls.isEmpty()) throw LlmError.Empty()
```

Pinned by `MikaReasoningOnlyStreamTest.theTransportReturnsTheReasoningInsteadOfFailing`: the real `MikaChatModel`
over a real-shaped fixture (reasoning deltas, `content:null`, `finish_reason:"stop"`, `[DONE]`) returns a reply whose
`Part.Thinking` holds the reasoning and whose text and calls are empty. **So the VD01 `BadResponse` on
`m1-f9b7e210` turn 8 was not `Empty`** — that run had reasoning (`firstTokenMs=4392`), so `Empty` was unreachable
there.

**Fact — `LlmError.Empty` is what produces the `00c613b0` shape.** That turn had `firstTokenMs=null`, no reasoning,
no reply, no calls, and took 6.3 s — a stream that arrived and finished with nothing in it.

**Fact — what Mika's own parser does with that input.** `OpenAiCompatModel`'s `OpenAiStream.finish()`:

```kotlin
if (!done && reason == null) throw ModelError.StreamCut()
if (chunks == 0) throw ModelError.BadResponse("流式响应没有内容")   // zero chunks: a real failure
val parts = buildList { … }                                       // otherwise: whatever arrived
```

A stream that delivered *any* chunk and a `finish_reason` but produced no text, no reasoning and no call is returned
as an **empty `ModelReply`** — not an error.

**Fact — how Mika expects a task to end.** Neither a `finish` tool nor an `answer` tool: a plain assistant reply with
**text and no tool call** is the answer (`AgentLoop.conclude`), and `task_progress` is the one call that is not an
action. A reply with **nothing** is handled by `TurnPolicy.afterEmpty`: one nudge
(`history += ctx.notice(...)`), then `StopRules.noAnswer()` only if the next one is empty too. Pinned by
`MikaReasoningOnlyStreamTest.theLoopTreatsAReasoningOnlyTurnAsATurnNotAFailure` and
`theLoopSurvivesAnEmptyReplyAndStillAnswers`.

**Inference (stated as such):** our transport throwing `Empty` where Mika returns an empty reply is *sufficient* to
explain `m1-00c613b0` turn 5. For `m1-f9b7e210` turn 8 — reasoning present, so not `Empty` — the remaining candidates
are `LlmError.Malformed` and a 4xx; item 1's `error` text in the next device run distinguishes them, and it would be
wrong to guess between them now. Both trace rows existed only as `"BadResponse"`, which is exactly the gap item 1
closes.

## Item 3 — the fix (ported, not invented)

`MikaChatModel.send` gains an explicit `catch (e: LlmError.Empty)` arm that builds an empty `Turn`
(text null, reasoning null, no calls, `EndTurn`, the attempt count) and returns it as the reply, recording a normal
row instead of a failure. Every other `LlmError` still maps to a `ModelError` exactly as before.

The test `aFinishedButEmptyStreamIsAnEmptyReplyNotAFailure` was **red before** —
`ModelError$BadResponse: 模型返回了无法解析的内容: empty response` — and is green after. Removing the catch arm again
(mutation M7) turns it red.

What this buys on the device: the turn-5 shape stops ending the run. The loop nudges and asks once more, which is what
Mika's own loop would have done.

Left deliberately alone: `LlmError.Malformed`/`Truncated` and 4xx still fail the call, because they are facts about a
broken exchange, not about the model having nothing to say. `toMikaError` still maps `Empty` for any *future* caller
that does not go through `send` — the mapping is not deleted, only no longer the path the screen loop takes.

## Tests

| test | asserts |
| --- | --- |
| `MikaTraceErrorDetailTest` (4) | `BadResponse: empty response` / `BadResponse: SSE data …` / `BadResponse: HTTP 400` / `Server: HTTP 503` reach the file; a key in the detail is scrubbed; a class with no detail still names the class |
| `MikaReasoningOnlyStreamTest.theTransportReturnsTheReasoningInsteadOfFailing` | real client + real fixture: reasoning-only → a reply carrying the reasoning, no text, no call |
| `MikaReasoningOnlyStreamTest.aFinishedButEmptyStreamIsAnEmptyReplyNotAFailure` | **the fix**: a finished empty stream returns an empty reply, not `BadResponse` |
| `MikaReasoningOnlyStreamTest.theLoopTreatsAReasoningOnlyTurnAsATurnNotAFailure` | a reasoning-only turn costs a turn; the run still answers |
| `MikaReasoningOnlyStreamTest.theLoopSurvivesAnEmptyReplyAndStillAnswers` | an empty reply costs a turn; the run still answers |

Updated contract assertions: `MikaChatModelTimingTest` (2) and `Time01SseBytesTest` (1) now expect the class **and**
detail (`Network: timeout`, `Server: HTTP 503`) instead of the bare class name.

## Mutations

| id | change | red test |
| --- | --- | --- |
| M6 | `error = failure?.let { it::class.simpleName }` (class-name only) | all 4 of `MikaTraceErrorDetailTest` |
| M7 | delete the `catch (e: LlmError.Empty)` arm | `aFinishedButEmptyStreamIsAnEmptyReplyNotAFailure` |

## Open risks

1. **`m1-f9b7e210` turn 8 is not fully explained.** Reasoning was present, so it was not `Empty`. Its `error` text is
   only recoverable by rebuilding with item 1 and re-running the device — which is the next device run's job.
2. **`LlmError.Malformed` on a legitimate provider quirk is still a hard failure.** The strict rules (a choice delta
   after `finish_reason`, a second index-0 choice) are deliberate hardening; if the next run's `error` text names one
   of them, that is a separate decision, not this fix.
3. **The empty-reply path spends a step.** Mika nudges once; a provider that answers empty twice still ends the run via
   `StopRules.noAnswer()` (`FailKind.Model` → `MODEL_FAILED`). That is correct but means a persistently broken endpoint
   still ends as a model failure — by design, now with an `error` row that says `BadResponse: empty response` on the
   first one.
