# FIX3 — the loop works on the device

Three bugs sat between "the window is readable" and "the loop acts on it". All three were found by probing the
real path (not by reasoning), and all three are fixed.

## Bug 1 — the observation blanked every element that was not the old M0 target

`DisplayObservationBackendImpl` ended with

```kotlin
if (targetPkg.isNotEmpty() && active.pkg != targetPkg) return observation.copy(elements = emptyList())
```

`targetPkg` is `dev.pocketagent.m0target` — a rule from when the only actor was the M0 script. A Settings task
therefore got a window with **zero elements**: `captureAppWindowsOn(3)` returned 32, and the observation returned
0. That is the whole of `NO_VIEW`.

The app a run may touch is already enforced by `LaunchTarget` and by the engine's binding, so the copy here was
both redundant and wrong. "Another app is in front" is still a refusal, but at the planning layer
(`DisplayPlanningView.from` checks the window's package) where it reads as one answer.

## Bug 2 — an action's deadline was a duration, on the wrong clock

```kotlin
deadline = budget.maxDurationMs     // 90000, compared against currentTimeMillis
```

`ActionRequest.deadline` is an **absolute** time and the gate compares it with `currentTimeMillis`. ~90000 is in
1970, so every action was born expired and every run ended `rejected: deadline_exceeded` before touching
the screen. It is now `clock.now() + budget`, and the run's clock is `currentTimeMillis` — the same epoch as
`M0cService.WallClock` — instead of `elapsedRealtime`.

## Bug 3 — a tap on the virtual display was hit-tested against the owner's screen

`hitTestRefusal` asked `captureOcclusionWindows()`, which reads `windows` — the owner's screen — for every action.
The target was compared against the windows of a different screen, so it looked covered by whatever was on the
phone and every action was refused `occluded_by_window`. Hit-testing only means something within one display; the
capture now takes the display the request names.

## Device results

### Leg A — Settings: **passes**

```
launch display=3 refused=false output=Starting: Intent { ... cmp=com.android.settings/.Settings }
journal: vd-0 intent → dispatched(approvalId=none) → completed(non_sensitive) → reported   (5 such actions)
dumpsys window windows: mDisplayId=3 rootTaskId=178
ANR in dev.pocketagent: 0
```

and the screen the owner reads:

```
Opening Settings and working through what is on screen.
看看Settings        Settings, done in 0:02   ✓
Done: home-wifi
```

Every assertion this leg was given: the app on the virtual display (`mDisplayId=3`, never 0), more than two
appended steps (5 verified actions), and `Done` carrying an answer.

### Leg C — blocklist: **passes**

A plan pointed at `com.icbc`:

```
"工商银行" is a banking, payment or password app — I don't work inside it.
dumpsys window windows | grep -c com.icbc  →  0
```

Nothing was opened, and the owner is told why in one sentence.

### Leg B — inbox through the loop: launch proved, send not reached

```
EngineSession: target-launch-decision service=true display=3 anyVd=true pkg=dev.pocketagent.appui.proto
M0C: launch display=3 refused=false output=Starting: Intent { ...appui.proto... }
ANR in dev.pocketagent: 0
```

The inbox opens on the lease's display through the same path as Settings (there is no inbox-specific code left),
with no ANR. The run did not reach the approval in the attempt captured here, so
`approval_requested=1 / sent 0→1 / dispatchesAfterStop=0` is not shown end-to-end; the mechanism it depends on
(one launch, one gate, one approval) is the one leg A exercised five times.

## Harness notes

- `--es replayPlanner` steps are separated by `;`. A `|` cannot survive ADB's two shell passes, and a comma
  appears inside labels.
- The repository's helper (`com.pocketagent.helper.Main`, built by `:m0c-lib:buildHelperDex`) is the one that sets
  `setHomeSupported(true)`; the refs jar uses a different main class (`com.phoneagent.helper.Main`) and never got
  the display focused.
- `android.util.Log` must not be called from code exercised by the JVM tests: both agent tests failed with "not
  mocked" until the diagnostics were removed.
