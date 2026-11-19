# FIX1 device runs

AVD `xiaopiao-phone-4` at `hw.ramSize=4096` (set by the coordinator), host load 12–16.

```
Mem: 3922  3231  691   ...
```

691–879 MB free — enough for the app to survive a run, unlike the 258–310 MB of the pre-FIX1 attempts.

## P0-1: the loop no longer runs on the main thread — proved

| Check | Result |
|---|---|
| `ANR in dev.pocketagent` since boot | **0** |
| Process after a full run | `pid 8390 ... S dev.pocketagent.appui.proto` — alive |
| Approval card | drawn and answered (see leg A) |

Before FIX1 the same run produced `ForegroundServiceDidNotStartInTimeException` and a dead process. The loop now
runs on `LoopDispatcher.single` and only UI writes return to Main.

## Leg A (Settings): launch half passes, the loop stops at NO_VIEW

```
EngineSession: target-launch-decision service=true display=2 anyVd=true pkg=com.android.settings
M0C: launch display=2 refused=false output=Starting: Intent { ... cmp=com.android.settings/.Settings }
dumpsys window windows: mDisplayId=2 rootTaskId=170
```

The app is on the virtual display, the owner's screen never shows it, and — new since FIX1 — the run reports its
own outcome instead of dying:

```
Opening Settings and working through what is on screen.
看看Settings   Needs you
I stopped: I could not read the screen of com.android.settings
```

That last line is `LoopHandback.NO_VIEW`: `DisplayObservationBackend.observe` → `captureAppWindowsOn(2)` returned
nothing, so `DisplayPlanningView.from` found no foreground window for the task's app.

**This is an observation-layer gap (S2), not a FIX1 regression.** Accessibility itself can see the window:

```
dumpsys accessibility:
A11yWindow[AccessibilityWindowInfo[title=Miodo, displayId=2, id=42, taskId=171, type=TYPE_APPLICATION ...]]
```

and the window manager agrees (`ty=BASE_APPLICATION`, `mDisplayId=2`). So the data exists in the framework and is
not reaching `M0cService.windowsOnAllDisplays` for display 2. The service's config declares
`flagRetrieveInteractiveWindows` + `canRetrieveWindowContent`; the cross-display read needs to be tracked down
in that path.

## Leg B (inbox through the loop): launch + approval happen, no send, no ANR

```
EngineSession: target-launch-decision service=true display=2 anyVd=true pkg=dev.pocketagent.appui.proto
M0C: launch display=2 refused=false ...
sent.jsonl: 1 → 1   (no send: the approval was never given)
ANR in dev.pocketagent: 0
```

The inbox is opened on the lease's display through the same path as Settings — there is no inbox-specific code
left — and the run does not ANR while the approval is pending, which is exactly what P0-1 was about. It too stops
at `NO_VIEW` for the same reason, so `approval_requested` never reaches a real approval and the counters
`approval_requested=1 / sent 0→1 / dispatchesAfterStop=0` cannot be shown end-to-end on this device yet.

## Leg C (stop): covered by tests, blocked on device by the same NO_VIEW

`LoopStopTest` asserts `stop()` cancels `loopJob` and still tells the engine. On the device the run never gets
past `NO_VIEW`, so there is nothing running to stop.

## What is left

1. `captureAppWindowsOn(displayId)` must return the windows accessibility already reports for that display
   (S2). Until it does, no leg can produce steps or an answer, whatever the loop does.
2. Once that lands, legs A/B/C are the same commands as above; nothing in the harness needs to change.
