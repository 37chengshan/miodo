# VD01 main 20261128-152547: forced tool choice, DSML in the arguments, and a tool that could never work

Evidence: `loop/evidence/F7/vd01/20261128-152547`, commit `73e29e9b` (includes `8bbe9e54`), main mode, eco model.
Verdict FAIL, run ended `STEP_BUDGET`. Every quote below is from `model-trace.slice.jsonl`.

The three hypotheses in the report were all correct, and each had a different root cause.

## (a) `tool_choice: "required"` made the text hand-off impossible — **confirmed, fixed**

### The fact

`MikaChatModel` built every request with `requireToolUse = tools.isNotEmpty()`, and `RequestJson.encode` turns that
into `tool_choice: "required"` for any request that carries tools — i.e. for **every** step of the screen loop.

Mika's loop finishes on a reply with **text and no call** (`AgentLoop.conclude`), which is exactly what `8bbe9e54`
wrote into the prompt. These two could not both be true. The trace shows the wire winning:

| turn | reasoning | what it did |
| --- | --- | --- |
| 4 | "already shows About phone page with Android version 14. Done. Report." | `phone_app_after_task` |
| 5–12 | "Just report." | `phone_observe`, `view_past_screens`, `phone_query`, `phone_tap`, `phone_app_after_task` |
| 13 | — | `end_not_done` (subtype `interaction_failed`) → budget |

Eleven turns of "report" and no plain-text reply, because there was no legal way to send one.

### Change

`requireToolUse = false`. The prompt already says "while the task needs another step, call exactly one tool", which
is what the flag was standing in for; the transport must not override the loop's own ending. Tools stay offered.

### Test

`MikaToolChoiceTest` (3): asserted on the **encoded body** — `tool_choice` is `"auto"`, the tools are still in
`tools[]`, and the request shape is `ANY` rather than `CALL_ONLY`. Two of the three go red if the flag returns
(verified by mutation).

## (b) DSML leaked into the call's arguments — **confirmed, rejected with the real reason**

### The fact

Verbatim from turns 4, 5 and 13:

```
phone_app_after_task: {"package">com.android.settings\n<｜DSML｜: "com.android.settings", "action": "close", …}
phone_app_after_task: {"package">com.android.settings</parameter>\n<parameter: "com.android.settings", …}
end_not_done:         {"message">已确认：…: "读取到 Android 版本", "subtype": "interaction_failed", …}
```

Each was refused as `invalid_arguments` with "not valid JSON" — and turn 7's reasoning drew the wrong conclusion:
*"The app_after_task tool isn't available. Fine, just report."* The tool was available. The model had written its
call as text, which is Mika's own diagnosis to make (`leaked_call_nudge` exists for the same thing in *reply text*).

### Decision: reject with the true reason, do not repair

Repairing would mean guessing which fragments were meant as arguments — the B3 rule is the model's mistake, named
so it can recover. Two things changed:

1. `LeakedToolMarkup.hasMarkup(text)` — the marker's own classifier, extended for the two tag-less shapes the device
   produced (`"key">value` where `:` belongs, and bare `<parameter`/`</parameter>`); the existing regexes only
   matched a full DSML wrapper, and `scan()` recovers **0** calls from all three strings (measured with a throwaway
   probe, since deleted).
2. `ToolDispatcher` distinguishes it: `Feedback["leaked_markup_args"]`, whose message names the mistake and both
   ways out — call again through tool calling, or finish in plain text and call nothing.

### Test

`MikaLeakedMarkupArgsTest` (2): drives the real loop with the three recorded argument strings byte for byte and
asserts the model is told the markup leaked, that nothing ran, that both recoveries are offered, and that plain bad
JSON keeps its shorter message. Red before (the probe showed `hasMarkup=false` for two of three), green after.

## (c) `phone_app_after_task` — **the model was right: the tool could never work**

### The fact

Mika's `AppAfterTask` is offered unconditionally by `PhoneGroup` and answers `after_task_unavailable` when the port
provides no `AfterTaskMarks` (`ScreenPort.afterTask` defaults to `null`). `GateScreenPort` never overrode it, so on
this path every call failed — turns 4, 5, and two at turn 6.

### Change

The port now provides one `AfterTaskMarks` per run: a marker table only (`mark`/`keepKeys`/`closeKeys`), nothing is
touched on the phone. Pinned by `MikaAfterTaskTest`.

## Uncertainty / not fixed

- **Who consumes `AfterTaskMarks` at the end of a run.** Nothing in `MikaRun` reads `port.afterTask` yet, so the
  marks are recorded and dropped. Supplying them stops the tool from failing; honouring them is a separate change
  (it would close an app at task end, which is a behaviour this branch should not add unasked).
- **Turn 10's `Network: timeout (idle)` at 33.5 s** is the phase label from `8bbe9e54` doing its job. The stall
  itself is the known transport item, not this run's blocker: attempt 2 succeeded.
- **I did not run the emulator.** The next F7 run is the main agent's.
