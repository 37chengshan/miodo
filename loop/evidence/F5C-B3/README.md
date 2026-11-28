# F5C-B3: a bad tool call must not kill the run, and two F7 harness bugs

Branch `37chengshan/f5c-b`, from `a2d035a7` (B2 merged). Device runs: `loop/evidence/F7/vd01/20261128-121033`
(`m1-55157920`, manually re-pulled) and `.../20261128-120705`.

| commit | item |
| --- | --- |
| `f00f26ff` | 1: malformed tool-call arguments pass through on the Mika path |
| `0c7a0913` | 2 and 3: the wait ignores a stale probe state; the logcat stop cannot kill the script |

## 1. A tool call with unparsable arguments

### Fact: the chain, before the fix

1. `OkHttpChatClient.validateArguments` called `StrictJson.requireObject` on every tool call's `arguments`.
2. A reply whose arguments were `{"reason" "x"}` (missing colon) therefore threw `LlmError.Malformed`.
3. `MikaChatModel.toMikaError` maps that to `ModelError.BadResponse`, and `AgentLoop` treats any `ModelError` from
   the model call as `ModelError` -> `StopRules.modelFailed` -> the run ends.
4. Measured: `m1-55157920`, screen turn 11, `BadResponse: tool call call_00_u1lv4to6jb32rrn0imwg5fl7 arguments:
   expected ':'`, `firstTokenMs=null`, after ten good turns including taps.

### Fact: what Mika does instead

- `.refs` is not in this checkout; the ported upstream is `mika-loop-core/.../tool/CallJson.kt`'s `parseArgs`:
  `Json.parseToJsonElement(json)` inside a `try`, and a `SerializationException` yields `JsonObject(emptyMap())`.
  The transport never inspects the arguments.
- `ToolDispatcher.dispatchTool` then catches `ArgError` **and** `SerializationException` and returns
  `invalid(ArgError("arguments", "not valid JSON"))` -> `fail("invalid_arguments", …)` (`ToolResults.kt`).
- `Interfaces.kt:209-210` treats `invalid_arguments` as a normal result, not a dead session.
- `AgentLoop` puts that result in the tool message; the model reads it and corrects itself next turn.

### Change

`ChatRequest.lenientToolArguments` (new, default `false`): when set, `validateArguments` still enforces the 64 KiB
cap and then **returns without parsing**. `MikaChatModel` sets it; nothing else does, so the old engine's strict
check is untouched (a malformed reply there is still a provider fault reported as `Malformed`).

Nothing new was invented: no new error code, no retry policy, no rewriting of the arguments.

### What the trace row for such a turn should be, and what it is

A bad call is evidence about the **model**, not a failure of the exchange, so it is recorded as a normal row:

```json
{"runId":"...","phase":"screen","turn":11,"attempt":1,"firstTokenMs":null,"reasoning":"",
 "reply":"","toolCalls":[{"id":"call_00_u1lv4to6jb32rrn0imwg5fl7","name":"phone_back",
 "arguments":"{\"reason\" \"x\"}"}],"callIds":["call_00_u1lv4to6jb32rrn0imwg5fl7"],"httpAttempts":1}
```

No `error` key, the raw arguments (already through `ModelTrace.scrub`), and the call id, so the next row's
`invalid_arguments` tool result pairs back to it. Pinned by
`MikaMalformedArgumentsTest.theTraceRowCarriesTheRawArgumentsAndNoError`.

### Tests (red before, green after)

`agent/src/test/resources/sse/malformed-arguments.sse` is a real-shaped reply: the tool call above, then
finish_reason=tool_calls, then [DONE] and a blank line.


| test | asserts |
| --- | --- |
| `aMalformedCallIsAToolCallNotAProtocolFailure` | the real `MikaChatModel` over that fixture yields one `Part.ToolCall`, id and name intact, `argsJson` unvalidated |
| `theStrictClientStillRefusesTheSameFixture` | the same bytes through a strict client are still `LlmError.Malformed` |
| `theLoopShowsInvalidArgumentsAndStillAnswers` | the loop shows the next turn `invalid_arguments` and still answers |
| `theTraceRowCarriesTheRawArgumentsAndNoError` | the trace shape above |

Mutation: `lenientToolArguments = false` in `MikaChatModel` -> `aMalformedCallIsAToolCallNotAProtocolFailure` red.

## 2. The wait accepts the previous task's state

### Fact

- `MainActivity`'s debug entry writes `probe.txt` from `session.state.rows.lastOrNull { it is Row.Task }`, once per
  loop iteration, 800 ms after `send`.
- A process restart reads the saved conversations back (B3 `FileChatStorage`), so **before the new task row
  exists** that expression returns the previous task, which is usually `Failed`.
- The script deleted `probe.txt`, then polled every 2 s and stopped on the first `Succeeded|Failed|Cancelled`.
  20261128-120705 read a stale `Failed` at about 10 s and stopped; its run went on for another minute.
  20261128-023002 (13 s, 0 observations) is the same failure, so B2 had no valid device result at all.

### Change (the smallest one that is provably sufficient)

`seen_live`: a terminal state only counts once the probe has reported a **non-terminal** state at least once.
`none` counts as live (the probe exists and no task row is current yet, which is the moment right after a start),
and so does any `Running`.

- The first poll is immediate, so a genuinely short run is still seen before it ends.
- A run that never shows itself is a **start failure** with state `none`, which the verdict already reports as
  BLOCKED. It is not a PASS (nothing ran) and not a `Failed` (that would blame this run for the last one's state).

Deliberately not chosen: putting a run id in `probe.txt` and comparing it in the script. That needs a change to
`MainActivity`'s debug entry **and** a script that learns the id from somewhere (logcat), and a run id that is not
yet written is exactly the window this bug lives in. The live-then-terminal rule needs no new field.

### Tests

`loop/f7/run-case.test.sh` extracts the shipped wait block and drives it with a scripted probe. All three new cases
fail against the old script (verified with `git stash`), and pass against the new one:

| case | probe sequence | expected |
| --- | --- | --- |
| a stale terminal state is not this run's | Failed, Failed, Failed | `0:none:<start failure>` (never seen alive) |
| a run seen alive then finished is accepted | none, Running, Succeeded | `1:Succeeded:` |
| a short run that only reads none then Succeeded | none, Succeeded | `1:Succeeded:` |

## 3. `F7_SKIP_START=1` died at exit 144

### Fact

`kill "$(cat "$OUT/.logcat-pid" 2>/dev/null || echo 0)"` appears in the artifact section, but `.logcat-pid` is
written **inside** `if [ "$F7_SKIP_START" != "1" ]`. On a re-pull the file does not exist, so the command is
`kill 0`, and `kill 0` signals the caller's own process group.

A shebang-executed script *is* its process group's leader, so the script killed itself immediately after printing
"skip-start". Reproduced on this machine: a two-line shebang script reports `pgid == $$` and exits **143** at
`kill 0` (144 is the same signal with the wrapper's +1).

### Change

One helper, `stop_logcat`, used by both call sites: read the pid, and return early unless it is all digits and
`> 0`. Guarding on the pid rather than on the file also covers an empty file and a corrupted one.

### Tests

Four harness cases: no file, empty file, `0`, and `not-a-pid` are all no-ops; a real pid is still signalled. They
run inside the harness's own shell, so a regression would kill the harness rather than pass silently.

## Uncertain / not verified here

- **The device leg was not run by me** (per the rules). The two script fixes are proven by the harness against the
  shipped text, and by `git stash` mutations; the on-device effect is the main agent's next run.
- **Mika's `.refs/mika` tree is absent from this checkout**, so "what Mika does" is read from the ported
  `mika-loop-core` sources (`CallJson.kt`, `ToolDispatcher.kt`, `ToolResults.kt`, `Interfaces.kt`) rather than from
  upstream directly. The port is the same code the loop runs, so this is the behaviour that matters here.
- **`m0/llm/jvm/**` holds an older copy of the same client** with its own `validateArguments`. It is not on the
  Mika path and was left alone; if something ever builds against it, it keeps the strict check.
- **No retry added.** A bad call costs one turn and an `invalid_arguments` message, exactly as Mika has it. If the
  model keeps producing unparsable arguments, `AgentLoop`'s own guards (not a new one) end the run.
