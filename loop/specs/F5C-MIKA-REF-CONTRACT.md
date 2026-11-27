# F5C · Mika path: the port speaks Mika's ref contract (device-found, 2026-11-27)

仅改所列文件与测试。设 `ANDROID_HOME=/Users/cc/Library/Android/sdk`，执行 `./gradlew <targets> -Pmiodo.unseeded --offline`。用假模型；`loop/evidence/F5C/` 存命令、日志及 JUnit/变异。

**Branch:** `git checkout -b 37chengshan/f5c-port 8021a597` (head of `37chengshan/mika-port`, includes F5-B and the F7 runner fixes).

## Why

The first real run of the Mika path (emulator, VD01 「去设置看 Android 版本」, main-screen mode) opened Settings, scrolled
to "About emulated device" and then could not tap it. Read `loop/evidence/F7/emu-39030874/README.md` and attempt 4's
`model-trace.slice.jsonl`, `journal.jsonl`, `screen-tree.xml` before changing anything. 5457 green tests never pushed a
real host observation through Mika's real argument parsing; this task's tests must.

## Must fix

1. **Ref contract — alias layer, not a looser regex.** Do NOT relax `mika-loop-core/.../tool/Args.kt`'s `@eN` check.
   Host refs are not unique (every Settings row has `android:id/title`) and `GateScreenPort.submit` resolves with
   `firstOrNull { it.ref == ref }` — a looser regex would tap the wrong row. Instead the port mints `@e1..@eN` per
   snapshot and keeps a table keyed by `snapshotId`: alias → the unique host element (path ref + window + generation).
   Every surface the model reads refs from (`phone_observe`, `phone_list_elements`, `phone_query`, `phone_extract`)
   shows the aliases. A stale or unknown `snapshotId` / alias is refused with **zero** submits (SAFE01 wrong-epoch rule).
   First look in `mika-loop-core/.../uistate/` for where upstream Mika mints `@eN`; feed the host observation
   through that code if it exists rather than writing a parallel scheme.
2. **Point taps** (`GateScreenPort.kt:97-99, 119`). Map the model's point to the observation frame it was given
   (the model divided by 2337 on a 2400-high screen in attempt 4 — pin the frame the observation advertises with a
   test), hit-test the bound snapshot, choose the smallest clickable element containing it, submit as an element tap;
   refuse `point_not_addressable` only when nothing contains it.
3. **back() / pressKey()** (`GateScreenPort.kt:121-123`) are refused today, so Mika navigation is one-way. Wire them
   through the same global-action path the old loop uses for back, behind the same gate.
4. **Call ids.** Thread the model's tool call id into `GateScreenPort` → `ActionRequest.toolCallId` / actionId and into
   `MikaRun.EventBridge`. Today toolCallId is the target ref (two taps on one ref collide; at-most-once-per-callId
   breaks) and the card pairs by tool name (two consecutive `phone_tap` overwrite each other).
5. **Trace context.** `EngineSession.mikaRunFactory` builds `MikaRunContext(turn = 0, phase = "screen")` as a
   constant; every trace row says turn 0. Use the loop's real turn/attempt.
6. **observe-trace on the Mika path.** Attempt 4 wrote 0 observation rows; JD01 needs raw → filtered → prompt rows with
   one stamp. Wire F2's `ObserveTraceWriter` for Mika observations.
7. **Ending reasons.** A run that ended because the model call failed, the step budget ran out or the loop gave up
   must not reach the card as the gate's "phone refused this step". Give `LoopResult.HandedBack` distinct reason
   codes for model/loop endings vs gate refusals (agent layer only; the main agent owns the UI wording — list the
   codes and where they surface in your report).
8. **Check only:** a `Network` error landed after 34.5 s. Report whether F3's ~15 s no-valid-output timer is on
   `MikaChatModel`'s path; fix only if it is a one-place wiring miss.

## Files

`agent/src/main/java/dev/pocketagent/agent/mika/*`, `EngineSession.kt` (mikaRunFactory only), `DisplayRun.kt`
(runMika only), the Mika adapter's tool wiring, and tests. Do not touch `appui/.../ui/`.

## Acceptance tests (offline, fake model)

- Fixture from attempt 4's `screen-tree.xml` (duplicate `android:id/title`) → observation → Mika `Args` → port →
  gate: tapping the alias the model saw for "About emulated device" submits exactly that element.
- Same fixture, point tap at that row's centre in the advertised frame → same element.
- Stale `snapshotId` and unknown alias → zero submits, typed refusal.
- `back()` reaches the gate as one back action.
- Two `phone_tap` calls on the same element → two distinct toolCallIds, two card entries.
- FLOW-02 replay of attempt 4's `model-trace.slice.jsonl` up to the About tap: deterministic call order and tool I/O.
- Mutations: alias table ignoring snapshotId; hit-test picking the largest element; toolCallId back to the ref — each
  must turn a test red. Record them in `loop/evidence/F5C/mutations.txt`.

Gradle: `:mika-loop-core:test :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest`.

Report in `loop/evidence/F5C/README.md`: what changed per item 1–8, test table, mutations, open risks. Commit on the
branch; do not merge, do not push.
