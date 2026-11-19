# VD-MC-WIRE report

The general loop is the run path. A task's app is opened on the task's display, one step at a time, through the
same gate the owner's approval goes through — for any app the owner has, not just the inbox.

## Commits

| Commit | What it does |
|---|---|
| `095f6e3` | Pins the two launch regressions that shipped without tests (see §3), plus 8 tests and 3 mutations |
| `c23f184` | The launch gate: installed, launchable, not blocked — with `<queries>` for MAIN/LAUNCHER |
| `7307e7a` | `ActionParams.Back` end to end, and a budget that does not charge for waiting on a person |
| `d143aed` | `StepEvent.runId`, and a replay proving the loop has no path around the gate |
| `0b2b8d1` | Every way a run can end, in both shipped languages |
| `bb1c463` | The session runs `DisplayAgentLoop`; `ModelDisplayPlanner`; the inbox stops being special |
| `ee19788` | The mutation record |

## Tests

`./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --rerun-tasks --offline`

```
BUILD SUCCESSFUL in 1m
m0c-core: 216 tests, 0 failures
agent:    443 tests, 0 failures
appui:    300 tests, 0 failures
m0c-lib:    9 tests, 0 failures
```

968 tests, 0 failures.

## Mutations

Six, each applied then reverted; the count is failing test methods. See `vd-wire/MUTATIONS.md`.

| Mutation | Failures |
|---|---|
| Foreground check asks the owner's screen (the shipped bug) | 5 |
| The blocklist is not consulted | 5 |
| The budget charges for approval waiting | 3 |
| `Back` skips the same gate as every other action | 3 |
| A lease that did not resolve falls back to the main display | 3 |
| A bound task launches on the main display | 4 |

## Per item

**1. Entry point.** `EngineSession.startEngine` launches the target once (through `TargetLaunch`), then runs
`DisplayRun`, which wires `DisplayAgentLoop` to one `ApprovalEngine`: the observation comes from the engine's own
backend for the task's display (`ApprovalEngine.observeForLoop`), and every action goes through `submit`. The old
`command("start", scenario = M1-send)` path is gone, and `M0cService` no longer constructs `ScriptedPlan` for a
task. The inbox therefore takes exactly the same path as any other app.

**2. What may be opened.** `LaunchTarget.check` refuses with a reason the owner can read — `NOT_INSTALLED`,
`NO_LAUNCHER`, `BLOCKED` — and `InstalledApps` answers those from PackageManager. The launcher activity is
resolved from the MAIN/LAUNCHER intent, never by appending to the package id (that is how the `Error type 3`
bug started). `appui` declares `<queries>` for MAIN/LAUNCHER; `QUERY_ALL_PACKAGES` is not used.

**3. One launch source.** `TargetLaunch.decide` answers Foreground / OnLeaseDisplay / Refused, and
`ScreenTarget.appInFront` asks the display the task is on. The two bugs are pinned by `TargetLaunchTest`
(8 tests) and by two of the six mutations. `ScreenTarget` lives in `m0c-core` because the session and the plan
both need it and the dependency only runs one way.

**4. The planner.** `ModelDisplayPlanner` makes one tool call per turn: `tap`, `type`, `scroll`, `back`, `wait`,
`done`, `ask_user`. `open_app` is deliberately not offered — the app is chosen from the owner's sentence before
the loop starts. `ModelPrompts.displayLoopSystem` and `displayLoopScreen` are the loop's prompts in both
languages, and neither names M0 Inbox. `NoHardCodedCopyTest` passes.

**5. Budget.** `PausableClock` subtracts the paused stretches, and the loop builds the step so the bracket
around `submit` is part of the loop rather than something a caller can forget. `LoopBudgetTest` asserts that four
25-second approvals (100 s of waiting, more than the whole 90 s budget) still finish with their answer, and that
a run that keeps spending on its own still ends — so the loop cannot be turned into one that never gives up.

**6. Hands-off.** The loop has no path to the device other than the submitter, so every action — including the
target-less `Back` — is exactly one call into the same gate. `StepRunTest.everyActionGoesThroughTheGateExactlyOnce`
drives two taps and a Back and asserts exactly three submits. Hands-off changes who answers the gate, never
whether it runs; the engine-side properties remain covered by `HandsOffRevalidationTest`.

**7. Steps.** `StepEvent` carries `runId` and `applyStep` drops an event whose run is not the live one, so a
stopped run's late reply cannot write a line. `StepRunTest.threeVerifiedActionsBecomeThreeSteps` asserts three
lines in dispatch order.

**8. Refusals.** Done / Ask / HandedBack each map to their own `TextKey`, and each `LoopHandback` has one key of
its own — the enum names never reach the screen. Every key exists in `values/` and `values-en/`, asserted by
`LoopOutcomeTest` and `NoHardCodedCopyTest`.

## Device runs

**Leg A passed its launch half.** Settings opened on display 2, through the lease's shell, and the platform
agrees:

```
EngineSession: target-launch-decision service=true display=2 anyVd=true pkg=com.android.settings
M0C: launch display=2 refused=false output=Starting: Intent { ... cmp=com.android.settings/.Settings } -- exit=0
dumpsys window windows: mDisplayId=2 rootTaskId=164
```

Nothing appeared on the owner's screen, which is the property this leg exists to check. Details and the second
reproduction in `vd-wire/LEG-A-settings.md`.

**The loop half of leg A, and legs B and C, did not complete on this device.** The emulator held 258–310 MB free
on a host at load 14–16, and `lowmemorykiller` reclaimed the process between `am start` and the send
(`procs: 0`), or mid-run (`ForegroundServiceDidNotStartInTimeException` — the framework's 5-second deadline
expiring while the process was already being torn down; `AgentRunService.onStartCommand` calls `startForeground`
on its first line). See `vd-wire/LEG-B-LEG-C.md`, which also records what is proved off-device instead: leg C
depends on no device at all (the refusal happens before any launch), and leg B's properties are the ones leg A's
launch half plus the loop replays already cover.

## What is not done

- The loop half of leg A (≥2 appended steps, a Done answer) and legs B and C need an emulator with ≈1 GB free
  or a real phone. The commands are in `LEG-B-LEG-C.md`.
- The real-model leg is the coordinator's, by design: no key was read and no provider was called.

## Harness notes

- `--ez fixedPlanner true` needs its value; `--ez fixedPlanner` alone makes `am start` fail with
  `Invalid boolean value: --es`.
- `--es replayPlanner` values must not contain spaces (the label match is a substring).
- Register the display and arm the transport **after** the accessibility service is bound; force-stopping the
  app to do either kills the process the run needs.

---

# FIX1

Seven findings from the review, all in `5fc62776`. Tests: 975 total, 0 failures (m0c-core 216, agent 450,
appui 300, m0c-lib 9).

## P0-1 — the loop no longer runs on the main thread

It blocked by design: `submit` waits for the owner, `observe` reads the accessibility tree. On Main the approval
card could not be drawn and answered, so the run deadlocked against the person it was waiting for.

`LoopDispatcher.single` — one thread, so `observe` and `submit` stay ordered — and only the UI writes return to
Main. **Proved on the device**: `ANR in dev.pocketagent` count 0 across a full run, process alive afterwards. The
pre-FIX1 device runs died with `ForegroundServiceDidNotStartInTimeException`.

`LoopDispatcherTest`: the loop is on its own thread, the caller is not blocked while it works, and two pieces of
work on it cannot interleave.

## P0-2 — stop() cancels the loop

It only told the engine, so the loop kept calling `submit`. It now cancels `loopJob` and forgets it; the engine is
still told, because the gate is what holds an approval. `LoopStopTest` pins both halves.

## P1-3 — settle waits for the screen to stop

It captured again immediately, so a slow app produced three identical observations and the run was handed back as
STRANDED. It now polls until the signature (window + visible labels) has been unchanged for 400 ms, ceiling 3 s —
the ceiling is not an error, because a screen that never stops moving is what the loop's own identical rule
reports.

## P1-4 — the planner has history

The loop keeps the verified lines it emitted and passes them as a numbered "already done" list ahead of the
screen, so the model stops repeating itself. `LoopBudgetTest.theModelSeesWhatItAlreadyDid` asserts the first turn
is empty and the list grows.

## P1-5 — the planner is built before the app is launched

Without a model the app was opened anyway, putting a window in front of the owner for a task that was already
over. The planner comes first now.

## P1-6 — the stamp check is real

`stamp` read the cached observation, so the submitter's comparison could never fail. It now peeks the backend's
real stamp (`DisplayObservationBackend.currentStamp`), which the gate then re-checks authoritatively.

## P1-7 — a finished run ends its engine

`M0cService.endEngineFor(taskId)` stops the engine, drops the reference and abandons any pending approval.
`LoopStopTest.aFinishedRunEndsItsEngine` asserts it, including that the display lease is deliberately **not**
closed — a lease outlives a task and is released by the helper or by unregistering.

## Device runs

AVD at `hw.ramSize=4096`: 691–879 MB free, enough for a run to finish. Details in `vd-wire/FIX1-DEVICE.md`.

**Proved:** the launch half of leg A (Settings on `mDisplayId=2`, nothing on the owner's screen), the launch and
approval path of leg B (inbox on the lease display, no send, **0 ANRs**), and P0-1/P0-2's device-observable
consequences.

**Blocked:** every leg stops at `NO_VIEW`. `captureAppWindowsOn(2)` returns nothing while both
`dumpsys accessibility` (`displayId=2, type=TYPE_APPLICATION`) and `dumpsys window` (`mDisplayId=2`,
`ty=BASE_APPLICATION`) report the app's window on that display. The data is in the framework and is not reaching
`M0cService.windowsOnAllDisplays`. That is the observation layer (S2) and it has to land before any leg can
produce steps or an answer.

---

# FIX2

`NO_VIEW` was not one bug but two, and the first one — our own window on the task's display — is fixed.

## What FIX2 changes

`OwnUiDisplay` (in `m0c-core`, so it is assertable without Android) owns the rule: **our UI opens on the owner's
display, always**, and no call site may pass its own. `M0cService.startOwnUi` pins every own-activity start,
including the approval card, and `LiveOverlay.openApp` does the same for the chat. The task's target is
untouched: it reaches a lease's display through the lease shell, which is the only channel that can start an
activity there.

The inbox is our package *and* a legitimate task target, so `isOwnUi` is deliberately only the predicate that
keeps non-target UI off a lease.

## Confirmed on the device

```
title=null,     displayId=0, id=45, taskId=-1,  type=TYPE_SYSTEM
title=Miodo,    displayId=0, id=58, taskId=176, type=TYPE_APPLICATION   <- our UI, on the owner's display
title=Settings, displayId=2, id=60, taskId=173, type=TYPE_APPLICATION   <- the task, on the lease
```

Before FIX2 the same list carried `title=Miodo, displayId=2` next to Settings; now our UI is back on display 0.
`dumpsys activity activities` agrees — display 2 holds only `Task{...com.android.settings.root} t173`.

Also on this run: `launch display=2 refused=false`, process alive, **0 ANRs**.

## What is still open

The run still ends with `I stopped: I could not read the screen of com.android.settings`. The window is listed by
the platform on display 2 and is no longer covered by us, so the remaining filter is
`runCatching { window.root }.getOrNull() ?: continue` in `captureFrom`: a null root drops the window silently, and
`AccessibilityWindowInfo.getRoot()` returns null for a non-default display unless the service can reach that
display's window.

Legs A, B and C all stop there for that one reason. Their assertions remain covered off-device
(`StepRunTest`, `LoopStopTest`, `TargetLaunchTest`, `OwnUiDisplayTest`) and become device-checkable as soon as
`captureAppWindowsOn` returns the window the platform already lists.
