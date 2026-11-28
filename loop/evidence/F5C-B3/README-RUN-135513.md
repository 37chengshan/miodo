# VD01 `--engine mika` 20261128-135513: why it "did nothing", and where the evidence went

Evidence: `loop/evidence/F7/vd01/20261128-135513`, commit `2365d20f`, emulator-5554, eco model.
Everything below is quoted from that directory; the numbers were recomputed from the files, not read off `results.md`.

## What the run actually was

`manifest.json` says `"mode": "auto"` — **not** `main`. `results.md`'s title line (`vd01 · auto · mika`) agrees. So
this run needed a **virtual display**, which is a different preflight than a main-screen run.

## a) Why the Mika loop left no trace

Because **the loop never ran.** The timeline from `logcat.full.txt` (all times PST):

| when | line | meaning |
| --- | --- | --- |
| 21:55:13.355 | `Start proc … dev.pocketagent.m0c.M0cService` | app + service |
| 21:55:22.251 | `M0C: plan-ok ms=4350 thought=199 wrote=125 quiet=3141 at=0 end=22` | the **planner** ran and answered |
| 21:55:15.748 | `M0C: transport-arm refused reason=no_adb_port` | there is no adb transport |
| 21:55:22.498 | `M0C: task-display arm ok=false` | the virtual display could not be armed |
| 21:57:22.511 | `EngineSession: task display refused reason=disconnected` | the run was **refused** |
| 22:00:19 | (script deadline, `F7_WAIT_MS`) | `final state: Stopped` |

`EngineSession.refuseRun` logs that last line and ends the run before a `DisplayRun` exists — so there is no
`MikaChatModel` call, no observation, no tool call, and therefore **no trace rows**: the loop had nothing to record.

That is why the counts were 1 model row and 0 observation rows: the one model row is the planner
(`runId m1-544a5dd0`, `phase planner`, `firstTokenMs 3140`), and it is the *only* row for this run in either file.

**The gap that is a real defect:** a refused run and a run whose loop was silent look identical in the evidence.
`refuseRun` now writes one row to the run's own trace (`phase "refusal"`, `error "RunRefused: <detail>"`), pinned by
`RefusalIsEvidenceTest.aRefusedRunWritesWhyItWasRefused`. It records the refusal; it does not invent a loop row.

**A second, separate defect: the artifacts were not this run's.** `journal.jsonl` holds 41 rows spanning
`11-27 05:30` to `11-27 20:08`, and this run started `21:55` — the newest row predates it by **107 minutes**. All 41
rows belong to `m1-89ed1769`, `m1-00c613b0`, `m1-f9b7e210` and `m1-55157920`; **zero** belong to `m1-544a5dd0`.
`observe-trace.jsonl` is the same: 8 rows, all from earlier runs. `run-case.sh` recorded
`.old-journal-bytes` and never subtracted it, so `results.md`/`manifest.json` reported the device's cumulative
history as this run's actions. Fixed (the journal is now sliced like the two traces), and pinned by a
`run-case.test.sh` case.

## b) Where the 27 s per action went

**That 27 s figure is the previous run's.** The 11 actions the report counts are `m1-55157920`'s, and their real
timing is in `model-trace.jsonl`:

| segment | total | per action |
| --- | --- | --- |
| `durationMs` (11 loop calls, whole logical call) | 47.4 s | 4.3 s |
| of which `firstTokenMs` (time to first effective output) | 30.6 s | 2.8 s |
| of which after the first token (streaming tail) | 16.8 s | 1.5 s |
| journal dispatch → completed (11 actions) | 11.1 s | 1.0 s |

So one action was ~4.3 s of model time plus ~1 s of dispatch — not 27 s. `m1-55157920` lasted 306 s because it made
11 calls **and** the case ran to the script's deadline afterwards; the run's own wall time is not 11 × 27.

For **this** run (`m1-544a5dd0`), the 306 s breaks down as: planner 4.3 s, then **~297 s of waiting for a virtual
display that was never armed** (refusal logged 129 s in, the script waiting out `F7_WAIT_MS`). There is no model or
observation time to attribute, because none happened.

## c) Was the observation too poor, or was it the model?

Both, but they are separable, and only one of them is this case's:

**The observation was adequate.** From `observe-trace.jsonl`, the four observations of `m1-55157920`
(`generations 1, 16, 22, 27`):

- none was truncated (`truncated: false`, `captureNote: "ok"`, one window `com.android.settings`),
- 27–34 elements reached the model per read (109/107/51/46 nodes dropped by the filter, deliberately),
- **generation 16 contains the target row verbatim**: `About emulated device` / `sdk_gphone64_arm64` /
  `About emulated device sdk_gphone64_arm64`, next to `System`, `Google`, `Tips & support`.

**The model's own reasoning is the failure**, and the trace shows it going the wrong way from turn 4:

- turn 4: "Settings is open. Need to scroll down to find 'About phone'" — it assumed the row was below,
- turn 6: "There's no 'About phone' directly … Let's **tap System**, which usually contains 'About phone'",
- turn 10: "No 'About phone' in System … Let's go back and tap that" — it had already seen it at turn 5,
- turn 11: died on a malformed tool call, an unrelated defect that B3 `f00f26ff` already fixes.

**One real observation weakness, which is not what stopped this run:** the prompt tells the model
`currentApp: com.android.settings` but never *which page* of Settings it is on, and the only evidence of "we are back
on the root list" is the row set itself. On a five-level app like Settings that is the difference between "scroll
down" and "you are here". No page title or breadcrumb is available in the tree, so this is a design gap to record,
not a bug to fix in this item.

## What I changed, and what I did not

| change | file | proof |
| --- | --- | --- |
| a refused run writes `phase "refusal"` / `error "RunRefused: …"` to its own trace | `EngineSession.refuseRun` | `RefusalIsEvidenceTest` |
| the journal is sliced to this case, like the two traces | `loop/f7/run-case.sh` | `run-case.test.sh` (32/32) |

Not changed: the display/transport refusal itself (`no_adb_port`, then `disconnected`) — that is the emulator's
transport, and the fix is a real device or a paired emulator, not code in this branch. `auto` mode is also why this
case could not run at all; the `main`-mode runs of the same case (e.g. `20261128-121033`) did reach the loop.

## Uncertainty

- **The refusal's own detail is only `disconnected`.** Which of `NO_TRANSPORT`/`DISPLAY_FAILED` it maps to is not
  in the log; `no_adb_port` at 21:55:15 and `task-display arm ok=false` are the two adjacent facts I have.
- **Why the display took 129 s to refuse** is not recorded. Only the refusal time is.
- **`m1-55157920`'s 306 s vs 11 actions** is explained above as model time + the script's own wait, but I did not
  have per-action start timestamps from that run's probe, so the "waiting after the last action" part is an
  inference from the case's total wall time, not a measured segment.
