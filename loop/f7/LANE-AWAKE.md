# LANE AWAKE — Virtual Display Keep-Awake & vivo Watch Script

Branch: `37chengshan/awake` (based on `95626c49`).  
Scope boundaries respected: zero edits outside `/Users/cc/code/miodo/.wt/awake`, zero UI files touched (`appui/src/main/java/dev/pocketagent/appui/ui/**`), no secret/key files opened, no `git push`.

## 1. Virtual Display Keep-Awake (`DisplayAwake`, Apache-2.0 Port from Mika)

### Why it was needed
A trusted virtual display created with `VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP` (Android 13+) owns its own display group and has its own independent screen-off timer. Injected touch/key input does not count as user activity for that timer, so after the display timeout the virtual display sleeps: SurfaceFlinger stops compositing, captured frames freeze, and injected taps do nothing.

### What changed
- **Attribution**: Ported from Mika's `app/src/main/java/com/wangzan101/mika/cap/phone/shell/DisplayAwake.kt` and `ShellService.kt:130-166` (Apache-2.0, Copyright Mika authors — see `third_party/mika/LICENSE` and `NOTICE`).
- **`m0c-lib/src/main/java/com/pocketagent/helper/DisplayAwake.java`** (pure Java 8, compiled into both `pa-helper.jar` and JVM test classpath):
  - `needed(flags, ownGroupFlag, groupId)`: returns `true` only when `OWN_DISPLAY_GROUP` is set in `flags` AND `groupId != DEFAULT_DISPLAY_GROUP` (`0`); falls back to the flag bit when `groupId` is unreadable (`null`). Never pokes display group `0` (owner's main screen).
  - `userActivityMethod(Class<?>)`: matches only the Android 12+ 4-argument per-display overload `IPowerManager.userActivity(int, long, int, int)` (`EVENT_TOUCH = 2`), rejecting the legacy 3-argument overload.
  - `boundPeriodMs(long)`: bounds the poke interval to `[1000ms, 10000ms]` (default `4000ms`, well below Android's 15 s minimum screen timeout).
  - `start(displayId)` / `stop(displayId)` / `stopAll(reason)`: refuses `displayId <= 0`, cancels immediately and marks `unavailable` if the first poke fails, and logs one line at start and one line at stop under tag `MiodoAwake`.
- **`m0c-lib/src/main/java/com/pocketagent/helper/DisplayFlags.java`**:
  - Added `ownDisplayGroupFlag(Constant)` so the helper resolves `VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP` using the same platform reflection + `1 << 11` fallback as `DisplayFlags.build`.
- **`m0c-lib/src/main/helper/com/pocketagent/helper/Main.java`**:
  - Calls `startDisplayAwakeIfNeeded(global, displayId, usedFlags)` right after creating the virtual display (reading `DisplayInfo.displayGroupId` via `DisplayManagerGlobal.getDisplayInfo` and poking `IPowerManager` via `ServiceManager.getService("power")`).
  - Stops `DisplayAwake` and shuts down its daemon `ScheduledExecutorService` inside `releaseOwnedDisplay()`, covering every exit path (`stop`, `abandonBecauseOwnerGone`, teardown).
- **JVM Unit Tests**: `m0c-lib/src/test/java/dev/pocketagent/m0c/display/DisplayAwakeTest.java` (6 tests, each documenting its red-before mutation: own-group vs. default-group guard, bounded period clamping, start/stop idempotency and single-line logging, `displayId <= 0` refusal, synchronous first-poke failure give-up, and 4-arg vs. 3-arg `userActivity` overload matching).

### Verification
- Compiled `DisplayAwake.java`, `DisplayFlags.java`, `FrameCopy.java` with `javac --release 8` (JDK 17): exit `0`.
- Executed all 13 `@Test` methods in `DisplayAwakeTest` (6) and `DisplayFlagsTest` (7): `TOTAL_PASSED=13`, exit `0`.

### What only a real device can prove
1. That `ServiceManager.getService("power")` + `IPowerManager$Stub.asInterface` exposes the 4-argument `userActivity(int, long, int, int)` method to `uid 2000` (`shell`) on vivo Android 17 without throwing `SecurityException` or `NoSuchMethodException`.
2. That `DisplayManagerGlobal.getDisplayInfo(displayId).displayGroupId` returns a non-zero group ID for our trusted virtual display on vivo (or returns `null` and cleanly falls back to the `OWN_DISPLAY_GROUP` bit).
3. That holding a virtual display idle past the vivo's configured screen-off timeout (e.g. 15–30 s) keeps frames updating and taps responsive without waking or keeping the owner's main display awake.
4. That `MiodoAwake` prints exactly one `start display=<id> periodMs=4000` line on display creation and one `stop display=<id> reason=released` line on release in real `logcat`.

## 2. Tomorrow's Device Watch Script (`loop/tools/vivo-watch.sh`)

### Usage
- **Live watch during vivo testing** (streams filtered, labeled `logcat -v time` to stdout and writes a copy to `loop/evidence/vivo-1129/<HHMMSS>.log`):
  ```bash
  loop/tools/vivo-watch.sh <adb-serial>
  ```
- **Summarize a saved log** (prints counts per label + last ending reason; works on both saved labeled logs and raw `logcat -v time` logs):
  ```bash
  loop/tools/vivo-watch.sh --summary loop/evidence/vivo-1129/<HHMMSS>.log
  ```

### Collected Labels & Sources
- `[AWAKE]`: `MiodoAwake` (helper `DisplayAwake` start/stop/unavailable/poke-failed)
- `[CHECK]`: `MiodoSelfCheck` (`loop/specs/SC-SELFCHECK-REPORT.md`)
- `[END]`: `mika-end`, `engine-ended`, `run-ended`, `model-failed`, `plan-failed`, `loop failed`, `staged task failed`, `task display refused`
- `[FRAME]`: `frame-refused`, `frame-ok`, `frame-stat-diag`, `frame-reply-ready`, `frame-inline-ok`, `frame-inline-promoted`, `frame-inline-refused`, `ERROR frame-`, `capture display=`, `live-stream` (`loop/f7/LANE-FRAME.md`)
- `[OBS]`: `vd-observe`, `planning-view`, `vd-escape`, `vd-linger`, `observation-bracket-held`, `fg-event`, `main-capture`, `main-wait` (`loop/f7/LANE-OBS.md`)
- `[LAUNCH]`: `MiodoLaunch`, `MiodoLink`, `open_app`, `target launch`, `launch-main-display-path`, `plan-open-target`, `plan-open-refused`
- `[MUTE]`: `mute outcome=`, `muted apps still to restore`, `mute release failed` (`loop/specs/VIVO-BUGS-1128-REPORT.md`)
- `[SHELL]`: `transport-arm`, `adb-port`, `shell cleared`, `svc-interrupt`, `svc-destroy`, `gesture-enqueue`, `double-tap-enqueue`, `swipe-enqueue`, `physical-event`, `debug-send`
- `[SYS]`: `ActivityManager` freezer/kill/death lines and `AccessibilityManager` unbind/disconnect lines
- `[MIODO]`: any remaining `M0C` / `EngineSession` / `M0TARGET` lines

### Verification
- Tested with `/opt/homebrew/bin/bash loop/tools/vivo-watch-test.sh` against a fake logcat stream containing unrelated noise, all 9 label categories, and multiple ending lines: `PASS: vivo-watch-test.sh (all assertions passed)`, exit `0`.
