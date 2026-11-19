# FIX3 findings — where the empty observation actually comes from

The coordinator was right that `root = null` is not a platform limit. This is what the probes showed, in order.

## 1. `getRoot()` is not null, and the capture is not empty

`obs-probe` samples `windowsOnAllDisplays` per display and takes `root` at 0 s / 1 s / 3 s:

```
obs-probe at=0s displays=[0, 2]
  rows=[{display:0,id:40,type:3,active:false,focused:false,rootNull:false},
        {display:0,id:34,type:1,active:true, focused:true, rootNull:false},
        {display:2,id:35,type:1,active:false,focused:false,rootNull:false}]
```

So on display 2 the window exists, is `TYPE_APPLICATION`, and **`root` is readable**. The `root_null` branch I
added to `captureFrom` never fired once.

`captureAppWindowsOn(2)` through the real path:

```
obs-probe-capture count=1 pkgs=[com.android.settings] active=[false] elements=32 windowIds=[82]
```

**32 elements.** The observation layer returns the target's content.

## 2. What the backend then produces

```
obs-probe-observation displayId=2 windows=[com.android.settings/101/2] elementCount=0
```

`DisplayObservationBackendImpl.observe` reads the same capture and gets **0 elements**. The window is there, the
capture has content, and the observation has nothing.

## 3. The helper's own note names the cause

`m0c-lib/src/main/helper/com/pocketagent/helper/Main.java`:

```java
// canHostTasks is not a setter: DisplayManager derives it from the config. Without a
// home-capable display, `am start --display N` creates a task that never becomes active,
// windows stay focused=false/active=false, and an accessibility service gets a null root
// for every window on it.
```

The `active=false, focused=false` in the probe rows is exactly that state.

## 4. I had been running the wrong helper

The device runs pushed `/Users/cc/code/esp32/refs/phonego/build-helper/pa-helper.jar`. The repository's own helper
is built by `:m0c-lib:buildHelperDex` and lives at `m0c-lib/build/generated/helperAssets/pa-helper.jar`; its main
class is `com.pocketagent.helper.Main`, not `com.phoneagent.helper.Main`.

With the repository's helper on display 3, the display does become focused:

```
Display: mDisplayId=3
  mFocusedApp=ActivityRecord{... com.android.settings/.Settings t178}
Display: mDisplayId=0 (organized)
```

That is further than the old jar ever got. The backend still reports `elementCount=0`, so a focused display is
necessary but not sufficient, and the next thing to check is `root.childCount` on that window with the
repository's helper running.

## What changed in this round (and is worth keeping)

| Change | Why |
|---|---|
| `obs-drop` trace in `captureFrom` | tells "our window covered it" from "the platform gave no root", instead of guessing |
| `obs-probe` debug command | per-display `id/type/active/focused/rootNull` at 0/1/3 s, plus the capture and the backend observation |
| `DisplayObservationBackendImpl` prefers a window **with elements** over the `active` flag | on a virtual display nothing marks the task's window active, so choosing by that flag alone picked an empty window |
| `observe` waits up to its ceiling for content | an app that has just opened answers with a layout-less root |

## What is left

The remaining gap is between `captureAppWindowsOn` returning 32 elements and `observe` getting 0 — with the
repository's helper running on a focused display. That is one call, one line apart, and it is where the next probe
should go (`root.childCount` on the window the capture returns, taken from inside `observe`).
