# SC — a device self-check a person can run

Branch `37chengshan/selfcheck` (not pushed). This file is committed with the work it describes.

## What changed

The runner now has the 13 items the task asked for:

| # | key | verdict |
|---|---|---|
| 1 | `device` | real manufacturer/model/Android/SDK/ABI/RAM/screen/wireless-debugging; Android 12 floor; no developer options + no wireless is a failure; no wireless alone is a partial |
| 2 | `permissions` | accessibility off or enabled-but-not-bound fails with its own fix; blocked notifications / restricted battery are partials |
| 3 | `helper` | one bounded 10 s arm, uid, start path, median of five `id -u` round trips; the arm's own `no_adb_port` is named as such |
| 4 | `virtual display` | created, `FLAG_OWN_FOCUS` and `FLAG_TRUSTED` read back; below Android 14 or a missing/unknown flag is a partial |
| 5 | `app launch` | our target on the virtual display, Settings opened there too; Settings on the main screen is a failure; Settings in use on main is a partial |
| 6 | `screen reading` | expected controls present; frame not black, not blank, and contains the page's marker (a mirrored/wrong frame has no marker) |
| 7 | `actions` | tap changes a count, long press changes a word, both typing languages read back, scroll moves row positions, back leaves the page with Mika's keyboard allowance; only Chinese-typing failure is a partial |
| 8 | `stays alive` | 15 s of frames and tree changing; either stopping for over 3 s fails |
| 9 | `model` | the planner snapshot's provider/model/endpoint **host**, plus one minimal chat: HTTP status/latency; a planner that is not `deepseek-v4.1-flash-eco` is named and partial |
| 10 | `main screen` | the owner's top task is unchanged, as before |
| 11–13 | `browser`, `sandbox`, `app copies` | skipped by design, never reported as passed |

The 90 s budget, per-item bounds, dependency skips that name the blocker, `release()` on every way out
and the `[n/13] key status (ms): detail | fix` logcat line are in `SelfCheckRunner`; the tag is
`MiodoSelfCheck`.

## API for the Setup screen

```kotlin
val session = remember(ctx) { dev.pocketagent.agent.selfcheck.SelfCheckWiring.session(ctx) }
val state by session.state.collectAsState()
val report by session.report.collectAsState()
val unavailable by session.unavailable.collectAsState()

Button(onClick = { session.start() }, enabled = !session.busy) { Text("开始自检") }
if (session.busy) TextButton(onClick = session::cancel) { Text("停止") }

state.results.forEach { r ->
    Text("${r.check.number}. ${r.check.key}: ${r.status}")
    if (r.detail.isNotBlank()) Text(r.detail)
    r.fix?.let { Text(dev.pocketagent.selfcheck.SelfCheckReport.fixText(it, "zh")) }
}
report?.let { Text(it) }
```

- `SelfCheckWiring.session(ctx, expectedEcoModel = ..., language = { "zh" })` is the one-call wiring:
  the real `DeviceSelfCheckPort` over `M0cService`, plus the agent's `PlannerSnapshotProbe`.
  Without the planner argument MODEL is skipped, not passed.
- `state.facts` carries the `DeviceFacts` for the device header.
- `state.phase` is `Idle/Running/Done/Cancelled`; statuses are
  `Pending/Running/Passed/Partial/Failed/Skipped`; `blockedBy` names the dependency on a skip.
- The port is built even when accessibility is off: DEVICE, PERMISSIONS and MODEL still answer,
  and HELPER/VIRTUAL_DISPLAY fail with their own sentences. Do not gate the page on `unavailable`;
  it is only “no port could be built”.

Read the run over adb without the screen:

```sh
adb logcat -s MiodoSelfCheck
```

## Verification

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew \
  :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest \
  -Pmiodo.unseeded --offline
```

BUILD SUCCESSFUL, exit 0. JVM tests drive every verdict through a fake `SelfCheckPort`:
device floor/partials, permission states/fixes, no-adb-port, display flags, Settings-on-main,
missing/black/blank/markerless frames, long-press/back effects, Chinese-only partial, 3 s stalls,
model configured/unreachable/not-eco/absent-probe, main-screen change, timeouts, budget, cancellation,
logcat lines and report rendering.

## What only a device can prove

1. That `VirtualOnly` really creates a display whose `FLAG_OWN_FOCUS` / `FLAG_TRUSTED` bits are readable
   on this ROM, and that the flags are what the check thinks they are.
2. That Settings really lands on the virtual display (or that the vivo “on main screen” bug is caught).
3. That the helper arm finds an adbd port, the actual `no_adb_port` path, and the real median latency.
4. That the helper's still of the virtual display is not black/mirrored — the vivo bug — and that the
   page's bright marker is in the captured pixels.
5. That the inbox's `:inbox` process sees the display-scoped self-check marker and draws
   `SelfCheckPage` on that display only.
6. That tap/long press/typing/scroll/back through the real `ApprovalEngine` produce the page's effects,
   including the keyboard-aware back count.
7. That frames and the accessibility tree keep changing for 15 s at the expected rate.
8. That the configured planner endpoint answers one real minimal call and that the model id is the eco
   model. The report prints provider/model/host/status/latency, never a key.
9. The real 90 s budget and release/teardown of the display.

## Device risks / limits to check first

- `SelfCheckTarget` is a **display-scoped, ten-minute file marker** that makes the bundled inbox draw
  the test surface. It is not an Intent extra because the product launch path takes only a component;
  the marker also carries the display id so the owner's main inbox stays normal. `release()` deletes it.
- The exact HTTP status for `BadKey`/`NotFound` is representative (the probe classifies 401/403 and
  400/404 together); the failure text names both.
- `HELPER` reads the arm's `no_adb_port` reason from the existing `e2e.jsonl` evidence. If that file is
  disabled, the item still fails but says “shell did not come up” instead of the specific reason.
- `SCREEN_READING` depends on a bright-green marker block staying visible; if a ROM's capture scales or
  discolours pixels, inspect the frame before changing the tolerance.
- Settings confirmation reads `dumpsys activity activities` per display; a ROM whose dump omits the
  display section yields `Unconfirmed` (partial), not a pass.
- The exact-action effects live on `SelfCheckPage` inside the bundled inbox; a normal task on another
  display is unchanged, and the marker expires after ten minutes even if a run crashed.
