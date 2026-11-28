# VD01 main 20261128-170544 (PASS): why two answers, and where 306 s went

Evidence: `loop/evidence/F7/vd01/20261128-170544`, commit `890e3100` (includes `1e31a3c1`), main mode, eco model.
Final state **Done**, verdict PASS. Numbers below are recomputed from that directory.

Six screen turns, 2 observations, 0 journal rows (nothing was submitted — the page was already open), 7 model calls
including the planner.

## 1. Why the first plain-text answer did not end the run

**It is Mika's own verification step, and it fires once. Not our wrapper.** Source:

- `AgentLoop.conclude` (`mika-loop-core/.../agent/AgentLoop.kt:1016`) — a reply with no tool call is about to become
  the final answer; it first calls `review.review(...)`, and
  - line 1026: `if (missing.isNotEmpty() && history != null && !gapsNudged) { gapsNudged = true; …; return null }`
    — one nudge, then the loop continues and the model answers again.
- The sentence the model received is `TurnPolicy.unconfirmed` (`TurnPolicy.kt:50-55`), built from
  `feedback/loop.md`'s `unconfirmed_nudge` + `unconfirmed_gaps`.

The trace matches that path exactly:

| turn | what it said | why |
| --- | --- | --- |
| 4 | 「已经查到了。…「Android 版本」显示为 **14**（Android 安全更新日期为 2023年9月5日）」 | claims a page title ("设置 → 关于手机") and a date that were **not** in anything it read |
| 5 | — (calls `phone_observe`) | reasoning: "The check says «设置 → 关于手机» and «2023年9月5日» not in read content — because they were in English" |
| 6 | rephrased answer, now admitting "页面上没有显示页面标题，因此我不能确定它是否名为「关于手机」" | accepted |

So the first answer was **rejected for a real reason**: it attributed a title the tree did not contain. `gapsNudged`
is per-run, so this can happen at most once — turn 6's answer went through. That is Mika's design, and it is the one
reason the run's answer is honest about what the screen said versus what the page is called.

No change made. Nothing of ours caused it.

## 2. Where the 306 271 ms went

### Fact: the run did not last 306 s

`logcat.full.txt`:

```
01:05:44.000  (case start; .logcat-from)
01:05:52.031  plan-ok ms=3453
01:05:53.0    first observation   (main-wait stable=true admitted=true)
01:06:12.9    second observation
01:06:19.647  M0C: engine-ended task=m1-4b2c5dd6      <-- the run is over
```

**The run itself took 35 647 ms.** After `engine-ended`, the log has 159 lines from our PID and none of them are
engine work (JIT "Method exceeds compiler instruction limit", `OpenGLRenderer`, `MediaCodecList`, Compose).

### Fact: `runWallMs` measured this script, not the run

`loop/f7/run-case.sh` computed

```sh
total_ms=$(( $($A date +%s%3N) - $(cat "$OUT/.logcat-from") ))
```

at manifest time — i.e. start → **after** two traces, the journal, screenshots and `files/runs` were pulled. The
remaining **270 624 ms** is artifact collection (two `run-as cat` of multi-hundred-KB traces, `screencap` ×2, a
directory walk), not anything the run did. `results.md`'s "run wall time" is therefore not a model or device figure
at all.

### Fact: what the run's own 35.6 s was made of

| segment | value | source |
| --- | --- | --- |
| 7 model calls, summed `durationMs` | 25.3 s | model-trace rows |
| of which time-to-first-token | 21.0 s | same rows |
| observation reads (2 `phone_observe`) | 8.1 s | turns 3 and 5 `durationMs` |
| launch + first settle (`main-wait stable=true` at +8.7 s) | ~8.7 s | `connected=` in logcat, which counts from the service attaching at 01:05:44.368 |
| second settle (9.6 s gap between observations) | 9.6 s | `capturedAt` of the two observe rows |
| the rest | ~2 s | first `main-wait` retry at 01:05:52.9 → 01:05:53.0 |

The two large non-model blocks are the **settle before each read** (the loop waits for the screen to stop changing)
and the **plan → launch** wait; both are real device time and both are inside the 35.6 s.

### Fix

`runWallMs` now comes from `engine-ended` in the logcat this script already records, minus `.logcat-from`; when that
line is absent it falls back to the old measurement and the manifest says which one it used
(`timings.runWallSource`: `engine` / `harness`). Pinned by `run-case.test.sh`: fed this case's own numbers
(1795856744000 → 01:06:19.647) the block must yield **35647:engine**, not 306271. The regex is asserted against the
real line, which is `11-28 01:06:19.647 I/M0C …` — `logcat -v time` prefixes the date, so an anchored `^HH:MM` never
matches (mutation M16).

Nothing else changed: no model path, no observation path, no device behaviour. The 35.6 s is accounted for and none
of it was wasted work.

## Not fixed / uncertain

- **The settle budgets are not measured separately.** The ~9.6 s between observations is a sum of "wait for stable"
  and one `phone_observe`; the loop does not record the split, so I report the sum rather than invent one.
- **`phone_list_apps` returned an empty list and `phone_launch_app` was refused** (`launch_not_an_input`), which is
  what turns 2–3 worked around: the app was already open. Both are A's/host seam, unchanged here.
