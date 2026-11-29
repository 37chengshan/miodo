# LANE FRAME — Reliable Screen Capture & Specific Unreadable Diagnosis on vivo

Branch: `37chengshan/frame` (based on `a34588bf`).  
Scope boundaries respected: zero edits to `DisplayRun.runMika`, `mikaEndingOf`, `EngineSession.kt`, `selfcheck/**`, or `appui/src/main/java/dev/pocketagent/appui/ui/**`.

## 1. Root Cause Verdict (Be Honest)

### Provable bugs found and fixed in code
1. **`stillThread` blocked by `Encoder.draw` + `synchronized (latest)` lock contention (`Main.java`)**:
   - `stream` and `keyframe` posted `synchronized (latest) { if (latest[0] != null) encoder.draw(latest[0], true); }` onto `frameWrites` (`stillThread`), re-introducing the exact encoder-upload stall that `stillThread` was meant to avoid and contending with `frameThread` on `latest`.
   - `frame` also held `synchronized (latest)` across the entire `Bitmap.compress(PNG)` and `FileOutputStream.write(...)`.
2. **Broken `recapture` fallback (`Main.java`)**:
   - `recapture` only read `lastStill[0]`, which stayed `null` whenever `frame` had never succeeded — even while `latest[0]` was actively feeding the H.264 stream.
   - `recapture` emitted `FRAME <path>` without `<w>x<h>`, which `HelperProtocol.parse` rejected as `Reply.Failed("bad_frame_reply")`.
3. **Swallowed helper write/encode errors (`LeaseVirtualDisplayDevice.kt`)**:
   - `readNoFrame` only checked `Reply.NoFrame` and ignored `Reply.Failed` (`ERROR frame-write ...` / `ERROR frame-encode ...`). Any write failure on Android 17 spun for the full 5 s deadline and misreported `file_never_appeared`.
4. **Non-atomic in-place PNG write (`Main.java` + `LeaseVirtualDisplayDevice.kt`)**:
   - Writing directly to `/data/local/tmp/pa-frame-*.png` forced a mandatory 1,200 ms size-stability wait on every capture.

### What only the vivo can prove
- We **cannot** prove from code alone whether `/data/local/tmp/pa-frame-*.png` on vivo Android 17 failed solely because of the `stillThread` / `Encoder.draw` contention above, OR because `app_process` on vivo Android 17 hits a filesystem/SELinux/toybox `stat` restriction on `/data/local/tmp`.
- That is why **Item 2** implements a completely file-free fallback (`frameb64`) over the existing helper shell channel, and **Item 1** surfaces exact `ERROR frame-write` / `frame-stat-diag` lines so tomorrow's vivo run proves the cause in one pass.

## 2. What Changed

1. **Commit `ec90ccaa` — Static capture fixes (`Main.java`, `LeaseVirtualDisplayDevice.kt`)**
   - Moved `stream` / `keyframe` `encoder.draw(..., true)` onto `frameHandler` outside `synchronized (latest)`.
   - Copied `latest[0]` under lock, released lock immediately, compressed PNG, and wrote atomically via `.tmp` + `renameTo` (`writeAtomically`), emitting explicit `ERROR frame-write <Class>:<msg>` on failure.
   - Fixed `recapture` to compress `latest[0]` when `lastStill[0]` is null and emit `FRAME <path> <w>x<h>`.
   - Added `LeaseVirtualDisplayDevice.probeFrameReply` to end waits immediately on `NOFRAME` or `ERROR frame-*` (`helper_error:...`) and fast-path reads when atomic `FRAME` is confirmed.
   - JVM tests: `m0c-lib/src/test/java/dev/pocketagent/m0c/display/CaptureStaticErrorAndFastPathTest.kt`.

2. **Commit `7d652f01` — File-free `frameb64` inline capture fallback (`HelperProtocol.kt`, `Main.java`, `LeaseVirtualDisplayDevice.kt`, `M0cService.kt`)**
   - Added `frameb64` command in `Main.java` and `FRAMEB64_BEGIN <bytes> <w>x<h>` / `FRAMEB64_DATA <4096-char chunk>` / `FRAMEB64_END` in `HelperProtocol.kt`.
   - Reuses the helper's in-memory `latest[0]` bitmap (same pixels feeding the H.264 stream), requires zero `/data/local/tmp` I/O, opens zero extra video streams, and enforces a strict 4 MiB memory bound (`MAX_INLINE_PNG_BYTES`).
   - Added `LeaseVirtualDisplayDevice.captureInlinePng` (skipping interleaved `HB`/`NOTE` lines and verifying `isPng`) and `captureBestStillPng` (wired into `M0cService.captureDisplayStill`): once the file path fails for any reason other than `helper_noframe` and `frameb64` succeeds, `preferInlineCapture` is promoted for that device so subsequent `screenshotPng` / `readVisibleText` / `checkScreen` / `frameGrid` calls skip the broken file path immediately.
   - Updated `LeaseVirtualDisplayDevice.readReply` to skip stray `FRAMEB64_*` lines so `startStream` / `fps` / `keyframe` can never desync.
   - JVM tests: `m0c-lib/src/test/java/dev/pocketagent/m0c/display/CaptureInlineFallbackTest.kt`.

3. **Commit `fe9c7cdc` — Specific, actionable "cannot read the screen" diagnosis on Mika path (`ScreenObservationMedia.kt`, `GateFailureMessages.kt`, `GateScreenPort.kt`)**
   - `ScreenObservationMedia.checkScreen` and `unreadableCode` now distinguish:
     - `escaped_to_main`: virtual display is empty while `ownerScreenTop` is the target package (vivo H17: Taobao).
     - `display_lost`: `displayExists(displayId)` is false (wireless debugging or helper disconnected).
     - `app_process_gone`: virtual display is empty, display exists, and target app is not on main screen (vivo H8: Notion killed/closed).
     - `protected` / `screenshot_secure` / `blocked_app`: `FLAG_SECURE` or blocklisted app (`ScreenSnapshot.protected = true`).
     - `capture_unavailable`: window exists with 0 accessibility nodes (vivo C3/H3: WeChat) and capture failed, including the exact capture refusal code in both `ScreenCheck.cause` and `ScreenSnapshot.captureError`.
   - Added actionable hints in `GateFailureMessages.kt` for every unreadable/capture code (`escaped_to_main`, `display_lost`, `app_process_gone`, `capture_unavailable`, `screenshot_secure`, `helper_noframe`, `file_never_appeared`, `helper_error:*`, etc.).
   - Updated `GateScreenPort.submitGlobalWithFlow` to emit `media.unreadableCode(obs)` instead of generic `no_foreground_window`, and `GateScreenPort.render` to populate `protected` and `captureError`.
   - JVM tests: `agent/src/test/java/dev/pocketagent/agent/mika/ScreenUnreadableDiagnosisTest.kt`.

## 3. Exact Logcat Lines to Grep on vivo Tomorrow

Run on the vivo while executing WeChat (0-node OCR), Notion, and Taobao virtual-display tasks:

```bash
adb logcat -v time | grep -E "M0C.*(frame-stat-diag|frame-refused|frame-ok|frame-reply-ready|frame-inline-ok|frame-inline-promoted|frame-inline-refused|ERROR frame-)"
```

How to read the output:
- **`frame-ok ... confirmed=true`** -> Fix #1 (`stillThread` unblock + atomic write) resolved the static file path directly.
- **`frame-refused why=helper_error detail=ERROR frame-write ...` followed by `frame-inline-promoted` and `frame-inline-ok bytes=...`** -> Proves vivo Android 17 blocks `app_process` writes to `/data/local/tmp`, AND confirms the file-free `frameb64` fallback took over and delivered PNG frames for OCR/vision/`checkScreen`.
- **`frame-stat-diag path=... err=... raw=...` followed by `frame-inline-promoted`** -> Proves `stat -c %s` failed on vivo, AND confirms `frameb64` bypassed it cleanly.
- **`frame-inline-refused why=helper_noframe`** -> Means `ImageReader` itself has not received a frame yet (e.g. empty virtual display after app jumped to main screen or process died), in which case `phone_diagnose` should report `escaped_to_main` or `app_process_gone` instead of spinning.
