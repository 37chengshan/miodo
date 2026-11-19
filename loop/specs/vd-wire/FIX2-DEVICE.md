# FIX2 device run — the own-window theory was half right

## What FIX2 changed on the device

After `am start --display 2` in the *old* build, display 2 carried one of our own windows
(`A11yWindow[title=Miodo, displayId=2, taskId=171]`) next to the task's
(`Settings, rootTaskId=170`). `captureFrom` correctly drops own windows as own UI, so the observation came back
empty and the run reported `NO_VIEW`.

With FIX2 (every own-activity start pinned to `OwnUiDisplay.OWNER`), that no longer happens. Display 2 now
carries the task's window and nothing else:

```
dumpsys activity activities, Display #2:
  * Task{3189c9f #173 ... com.android.settings.root}
    topResumedActivity=ActivityRecord{809efcc u0 com.android.settings/.Settings t173}
    * Hist #0: ActivityRecord{809efcc u0 com.android.settings/.Settings t173}
```

and no `title=Miodo` window appears on display 2. So the fix is right and the own-window bug is gone.

## NO_VIEW persists, and its cause is now narrower

The device run still ends with

```
Opening Settings and working through what is on screen.
看看Settings   Needs you
I stopped: I could not read the screen of com.android.settings
```

while accessibility itself lists the window:

```
A11yWindow[AccessibilityWindowInfo[title=Settings, displayId=2, id=60, taskId=173, type=TYPE_APPLICATION,
            layer=0, ...]]
```

The authoritative window list, taken in the same run, shows the split cleanly:

```
title=null,     displayId=0, id=45, taskId=-1,  type=TYPE_SYSTEM
title=Miodo,    displayId=0, id=58, taskId=176, type=TYPE_APPLICATION   <- our UI, on the OWNER's display
title=Settings, displayId=2, id=60, taskId=173, type=TYPE_APPLICATION   <- the task, on the lease
```

and `dumpsys window windows` agrees (`Window #9 ... mDisplayId=0` for our package). So FIX2 does exactly what it
was meant to: our UI is on the owner's display and the task's display carries only the task.

`captureAppWindowsOn(2)` still returns nothing. The remaining filter in that path is
`runCatching { window.root }.getOrNull() ?: continue` — a null root drops the window silently.

`AccessibilityWindowInfo.getRoot()` returning null for a non-default display is the next thing to check: it is the
documented behaviour when the service cannot reach the display's window, and it is the only remaining place
between "the platform lists the window" and "the capture returns nothing".

## What did pass on this run

| Check | Result |
|---|---|
| `target-launch-decision` | `display=2 anyVd=true` |
| lease shell launch | `launch display=2 refused=false` |
| own window on the task's display | **none** (FIX2) |
| app process after the run | alive (`procs: 1`) |
| `ANR in dev.pocketagent` | **0** |

## Legs B and C

Both still end at the same `NO_VIEW`, for the same reason — the loop never gets a readable screen, so there is
nothing to approve, send, or stop. Their assertions are covered off-device (`StepRunTest`, `LoopStopTest`,
`TargetLaunchTest`) and become device-checkable as soon as `captureAppWindowsOn` returns the window the platform
already lists.
