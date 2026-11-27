# F5C-B · Mika run trace, card pairing and ending reasons (items 4-card side, 5, 6, 7, 8)

Branch `37chengshan/f5c-b`, rebased onto `37chengshan/f5c-port` (`55850f29`, includes F5C-A). Base `dfece7c0`. Offline, fake model only, no device, no network.
The other items of `loop/specs/F5C-MIKA-REF-CONTRACT.md` (the port's `@eN` alias layer, point taps,
`back()`/`pressKey()`, `GateScreenPort.toolCallId`) belong to a parallel worker on the same spec; this branch does
not touch `GateScreenPort.kt`.

## What changed, per item

### 4 (card side only) — the card pairs a tap with its own call id
`RunEvent.ModelReply` did not carry the model's call id, so `MikaRun.EventBridge` keyed the running card entry by
the tool *name*. Two consecutive `phone_tap` calls share a name, so the second overwrote the first and one action
disappeared from the card.

**Field name: `toolCallId`, shared with F5C-A.** F5C-A (`20acab96` on `37chengshan/f5c-port`) added the same field
under the name `toolCallId`; this branch originally called it `callId`. After the rebase onto `f5c-port` there is
one field, A's, and this branch's `callId` is gone:

- `mika-loop-core/.../record/RunEvent.kt`: `ModelReply.toolCallId` (A's field — this branch deleted its duplicate).
- `mika-loop-core/.../agent/AgentLoop.kt`: A fills it in the per-step `recordReply` lambda; this branch fills the
  **closeout `finalTurn`** emit point, which was the one place nobody filled it (`toolCallId = call?.id`).
- `agent/.../mika/MikaRun.kt`: the `ModelReply` arm keys the entry by `e.toolCallId ?: name`; the `ToolResult` arm by
  `e.callId ?: e.tool` (that is `ToolResult.callId`, a pre-existing field of a different type). The fallback is only
  for a producer with no id (a batch child, an old record), where the name is the only key there is.

`GateScreenPort.toolCallId` is A's half and untouched here: this item is the *card* pairing, not the action id.

### 5 — the trace says the loop's real turn
`mikaRunFactory` built `MikaRunContext(turn = 0, phase = "screen", attempt = 1)` as a constant, so all nineteen
rows of F7 attempt 4 said turn 0.

- New `agent/.../mika/MikaTurnSource.kt`: the run binds it to the loop's own `TaskState` before the first call;
  the model asks it per row. `turn` = the loop's `Running(step)`; `attempt` = the nth call at that step (Mika's
  `ModelCaller` retries inside a step and does not report which try it is, so the only honest count is this one).
- `MikaRun.Options` gains `turnSource` and `maxSteps`; `runLoop` binds the source, and `maxSteps` now comes from
  the options rather than a private constant the run could not see.
- `EngineSession.mikaRunFactory`: one `MikaTurnSource` per run, passed to both the model and the run.

### 6 — observe-trace on the Mika path
Attempt 4 wrote **0** observation rows. New `agent/.../mika/MikaObserveTrace.kt` writes one row per
`phone_observe` / `phone_list_elements` / `phone_query` / `phone_extract` result, at the moment that result reaches
`EventBridge`:

| stage | source |
| --- | --- |
| raw | the service's one-shot `takeTrace()` capture, via F2's `ObserveTraceWriter` |
| filtered | one row per element of that observation, rendered by `ModelPrompts.rowOf` (the same renderer the old loop uses) |
| prompt | the exact clipped `resultJson` the model received, verbatim |

Everything is under the observation's own stamp (`taskId/epoch/displayId/incarnation/generation/contentVersion/
capturedAt`), taken from the observation the port handed the loop.

**Gap, named rather than papered over:** the `filtered` stage is the observation's *element list*, not Mika's own
rendered element table — `ScreenSession.observe` applies its visibility rules and `modelElementsLimit` *after* the
port builds the snapshot, and that table never passes through this host. So a row here can list an element Mika's
table dropped. The other two stages are exact.

`mikaRunFactory` passes the session's `ObserveTraceWriter` and the run's lease id (null on the owner's screen).

### 7 — ending reasons
Every `TaskState.Failed` used to map to `LoopHandback.ENGINE` ("the phone would not carry out the step"). A run that
ended because the model call failed or the step budget ran out said the phone refused — a different fact and a
different next step.

| code | Mika `FailKind` | where it surfaces | sentence key |
| --- | --- | --- | --- |
| `LoopHandback.MODEL_FAILED` | `Model` | `DisplayRun.runMika` → `LoopResult.HandedBack` | `ReasonModelFailed` |
| `LoopHandback.STEP_BUDGET` | `StepLimit`, `TokenLimit`, `TimeLimit` | same | `ReasonStepBudget` |
| `LoopHandback.LOOP_GAVE_UP` | `Guard`, `GaveUp`, anything else, and a stray `Cancelled` | same | `ReasonLoopGaveUp` |
| `LoopHandback.ENGINE` | *not produced by the Mika path any more* | gate refusals only | `ReasonEngine` (unchanged) |

The mapping is `mikaEndingOf(Finished)` in `DisplayRun.kt`, a top-level function so it can be asserted without a
device. Each code has its own `TextKey` → resource string in `values/` and `values-en/` → `FixedTexts` fallback.

### 8 — check only: is F3's ~15 s timer on `MikaChatModel`'s path?
**Yes, and nothing needs wiring.** `ProviderClients.create` builds every OpenAI-flavour client with
`idleTimeoutMs = STREAM_IDLE_TIMEOUT_MS` (`15_000`: 15 s to the first byte *and* 15 s of silence after it), and
`MikaChatModel` is constructed from exactly that `create(...)` call. The 34.5 s `Network` row in attempt 4 is
therefore not a missing timer: that call received its first token at 4.5 s and then failed later inside the client's
own retry/deadline budget (the whole-call `timeoutMs` is 60 s across attempts). No one-place wiring gap exists, so
nothing was changed — as the spec asked.

## Tests

All offline: `ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew <targets> -Pmiodo.unseeded --offline`.

| test | item | asserts |
| --- | --- | --- |
| `MikaCardLedgerTest.twoTapsInARowAreTwoCardEntries` | 4 | two `phone_tap` calls with different ids → two card entries keyed `call-a`, `call-b` |
| `MikaTurnSourceTest.everyRowNamesTheStepItRanIn` | 5 | three model calls report turns 1,2,3; run id and phase on every row |
| `MikaObserveTraceTest.oneReadWritesOneRowWithRawFilteredAndPrompt` | 6 | one `phone_observe` → exactly one row; run id + generation; raw nodes, filtered lines, `prompt` = the result JSON |
| `MikaObserveTraceTest.aNonReadToolResultWritesNothing` | 6 | a launch writes no observation row |
| `MikaEndingReasonTest` (7 cases) | 7 | Model → `MODEL_FAILED`, StepLimit → `STEP_BUDGET`, GaveUp/Guard → `LOOP_GAVE_UP`; none is `ENGINE`; each has its own sentence; `Succeeded` still answers |
| `MikaFlow02ReplayTest` (4 cases) | FLOW-02 | attempt 4's four recorded calls replay in the recorded order, one result per call id; a second run is byte-identical; zero taps, zero scrolls; the slice stops before the About tap |

Full runs: `:mika-loop-core:test` + `:agent:testDebugUnitTest` green after items 4–6; `:agent:testDebugUnitTest`
green after items 6–7 (1200+ tests).

## Mutations (`loop/evidence/F5C-B/mutations.txt`)

| id | item | change | red test |
| --- | --- | --- | --- |
| M1 | 4 | key the reply arm by tool name again | `twoTapsInARowAreTwoCardEntries` (+2 more in that class) |
| M2 | 5 | drop `turnSource.bind` (never connected) | `everyRowNamesTheStepItRanIn` |
| M3 | 6 | remove the `observeTrace.result(...)` call | `oneReadWritesOneRowWithRawFilteredAndPrompt` |
| M4 | 7 | every `Failed` → `ENGINE` (the old mapping) | 4 of 7 in `MikaEndingReasonTest` |
| M5 | FLOW-02 | swap two recorded call ids in the fixture | `theRecordedCallOrderIsReproduced...` |

## Open risks

1. **`filtered` is the observation's elements, not Mika's rendered table** (item 6). Element limits and Mika's own
   visibility rules are applied after the port, inside `ScreenSession`, and are not visible to this host. A row can
   therefore list an element the model never saw. Closing it needs a seam in the loop's session, not in this branch.
2. **`attempt` is a per-turn call count**, not `ModelCaller`'s own retry index (item 5). It is the only number the
   adapter can observe; if the loop ever exposes its retry index, that should replace it.
3. **The `toolCallId` field name is now shared with F5C-A.** Anything built before the rebase that read
   `RunEvent.ModelReply.callId` is wrong after it; `grep -rn "ModelReply" ... .callId` is the check, and
   `ToolResult.callId` is a *different* field that legitimately still exists.
4. **The About tap is not replayed** (FLOW-02). It needs the `@eN` alias layer; the replay stops at the scroll and
   says so in the test, so it cannot silently claim coverage it does not have.
5. **`Cancelled` maps to `LOOP_GAVE_UP`** as a defensive fallback. In practice a cancelled run rethrows through
   `DisplayRun.run`, so the branch is unreachable; it exists so a future host cannot report a stop as success.
