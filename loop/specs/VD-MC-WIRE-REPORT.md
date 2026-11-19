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
