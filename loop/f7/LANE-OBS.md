# LANE OBS — Observation, Diagnosis, Media/Events & Failure Parity

Branch: `37chengshan/cap-wait` (built on top of `bd141d2a`).  
All device actions continue to funnel exclusively through `GateScreenPort -> ApprovalEngine.submit(...)`.

## 1. What Changed

1. **Gap #3 — `ScreenSnapshot.windows` (`UiWindowTree`)** (`a58aae28`)
   - Added `agent/src/main/java/dev/pocketagent/agent/mika/ObservationWindowTree.kt` to project `Observation.windows` + `Observation.elements` into Mika's `UiWindowTree` / `UiTreeNode` hierarchy (normalizing bounds to 0–999, preserving `@eN` aliases, nesting contained children under parent containers, and redacting `sensitiveField` values).
   - Wired `ObservationWindowTree.build(...)` into `GateScreenPort.render(...)` without touching `GateScreenPort.toElement`.
   - Unlocks `phone_extract` (`text` / `list` / `form`), `phone_dialog`, `phone_query`, and `phone_find` with real structured results.
   - JVM unit tests: `agent/src/test/java/dev/pocketagent/agent/mika/ObservationWindowTreeTest.kt`.

2. **Gap #8 — Actionable Failure Messages & Honest `EffectKind.NoEffect`** (`c3626141`)
   - Added `agent/src/main/java/dev/pocketagent/agent/mika/GateFailureMessages.kt` mapping host refusal/failure codes (`ApprovalEngine`, `DispatchGate`, `DeviceInputBackend`, `HitTest`, `GateScreenPort`, `unknown_outcome`, `snapshot_stale`, `occluded_by_window`, `element_not_actionable`, etc.) to Mika-style actionable hints.
   - Updated `GateScreenPort.submitTarget(...)` so `ActionStatus.COMPLETED` returns `ActionResult.Ok(changed = null)` instead of hardcoding `changed = true`, allowing `ScreenSession.withEffect` to honestly report `EffectKind.NoEffect` when before/after screen state did not change.
   - JVM unit tests: `agent/src/test/java/dev/pocketagent/agent/mika/GateFailureAndEffectTest.kt`.

3. **Gap #7 (Rest) — Media, Diagnosis, Event Waiters & Withholding Unbacked Tools** (`b3202d38`)
   - Added `m0c-core/src/main/kotlin/dev/pocketagent/engine/AccessibilityEventHub.kt` (`AccessibilitySignal` + subscriber-only `AccessibilityEventHub`) and hooked sanitized publishing into `M0cService.onAccessibilityEvent` (zero allocation when idle; strips text for `event.isPassword` and `AppBlocklist.blocked(pkg)`).
   - Added `agent/src/main/java/dev/pocketagent/agent/mika/ScreenObservationMedia.kt` backing:
     - `screenshotPng()` via `M0cService.captureScreenFrame(displayId, allowed)`
     - `isProtected()` via `obs.blockedApp || service.lastCaptureWasProtected()`
     - `frameGrid()` via `BitmapFactory` + `FrameGrid.sample`
     - `readVisibleText()` via `MlKitOcr` with window-origin shift and 0–999 normalization
     - `checkScreen()` via `ScreenDiagnosis.classify(ScreenFacts(...))` (detecting `NORMAL`, `BLANK`, `LOADING`, `PROTECTED`, `CAPTURE_UNAVAILABLE`, `NEEDS_HUMAN`)
     - `awaitChange()`, `nextEvent()`, `watchEvents()` via `AccessibilityEventHub` (with `contentVersion` fallback for `awaitChange`)
   - Wired `ScreenObservationMedia` through `GateScreenPort`, `MikaRun.Options`, and `EngineSession.mikaRunFactory`.
   - Added optional `disabledTools: Set<String> = emptySet()` to `toolDispatcher(...)` (`TaskTools.kt`) and `RunAssembler.assemble(...)` (`RunAssembler.kt`) so existing `mika-loop-core` callers and tests are unaffected.
   - Configured `MikaRun.UNBACKED_PHONE_TOOLS` by default so unbacked tools are never offered to the model.
   - JVM unit tests: `agent/src/test/java/dev/pocketagent/agent/mika/ScreenObservationMediaTest.kt`.

## 2. Mika Parity Reference (`file:line`)

| Item | Host Implementation | Mirrored Mika Behaviour (`file:line`) |
|---|---|---|
| `ScreenSnapshot.windows` (`UiWindowTree`) | `ObservationWindowTree.kt`, `GateScreenPort.render` | `app/src/main/java/com/wangzan101/mika/cap/phone/a11y/ScreenReader.kt:85-128`; `mika-loop-core/.../cap/phone/PhoneAdvancedTools.kt:150-245`; `PhoneAutomationEngine.kt:14-46` |
| Actionable refusal hints | `GateFailureMessages.kt`, `GateScreenPort.kt` | `mika-loop-core/src/main/resources/prompts/feedback/tools.md:111-264`; `ScreenContext.kt:101-106` |
| Honest `EffectKind.NoEffect` | `GateScreenPort.submitTarget` (`changed = null`) | `mika-loop-core/.../uistate/ScreenSession.kt:300-335`; `ActionEffect.kt:145-185` |
| `screenshotPng` / `isProtected` / `frameGrid` | `ScreenObservationMedia.kt`, `GateScreenPort.kt` | `app/src/main/java/com/wangzan101/mika/cap/phone/a11y/ScreenCapture.kt:116-225`; `mika-loop-core/.../visual/FrameGrid.kt:9-33` |
| `readVisibleText` (OCR 0–999) | `ScreenObservationMedia.readVisibleText` + `MlKitOcr` | `app/src/main/java/com/wangzan101/mika/cap/phone/a11y/PhoneOcr.kt`; `ScreenPort.kt:118` |
| `checkScreen` diagnosis | `ScreenObservationMedia.checkScreen` | `mika-loop-core/.../uistate/ScreenDiagnosis.kt:21-92`; `AndroidScreen.kt:544-560` |
| `awaitChange` / `nextEvent` / `watchEvents` | `AccessibilityEventHub.kt`, `M0cService.onAccessibilityEvent`, `ScreenObservationMedia.kt` | `mika-loop-core/.../uistate/ScreenPort.kt:238-246`; `PhoneAdvancedTools.kt:112-149` |

## 3. Withheld Unbacked Tools

Withheld from the model by default via `MikaRun.UNBACKED_PHONE_TOOLS`:
- `phone_gesture` (multi-point path gestures not backed by `GateScreenPort`)
- `phone_set_wheel` (wheel picker automation not backed by `GateScreenPort`)
- `phone_system_command` (direct shell command tool not backed by `GateScreenPort`)
- `phone_share_text` (intent share sheet not wired through `GateScreenPort`)
- `phone_set_alarm`, `phone_set_timer`, `phone_show_alarms`, `phone_add_calendar_event`, `phone_calendar_bulk_insert` (`ScreenPort.systemAction` / `bulkCalendarInsert` not wired through `GateScreenPort`)

Already withheld automatically by Mika when unwired: `phone_sms_login`, `phone_open_link`, `phone_share_audio`, `phone_share_image`, `phone_describe`, `phone_find_visually`.

Kept offered: all backed observation/action tools (`phone_observe`, `phone_tap`, `phone_type_text`, `phone_clear_text`, `phone_scroll`, `phone_back`, `phone_press_key`, `phone_diagnose`, `phone_query`, `phone_find`, `phone_extract`, `phone_dialog`, `phone_wait`, `phone_event`, `phone_app_after_task`) and CAP-2/CAP-3/G4 tools (`phone_list_apps`, `phone_launch_app`, `phone_swipe`, `phone_double_tap`).

## 4. What to Measure on the Emulator

1. **Tool waste & turn count (VD01 Settings / multi-step tasks)**
   - Verify 0 calls to withheld tools (`phone_gesture`, `phone_system_command`, `phone_set_wheel`, alarm/calendar tools) in `model-trace.jsonl`.
   - Verify `phone_extract` (`text`/`list`/`form`), `phone_dialog`, and `phone_query` return non-empty items on Settings and dialog screens.
2. **Honest `NoEffect` & recovery**
   - Tap a non-reactive element or repeat an already-applied toggle and verify the tool result reports `effect.kind == "no_effect"` instead of `done`, and that the model adjusts strategy instead of assuming progress.
   - Trigger a host refusal (e.g. `snapshot_stale` or `occluded_by_window`) and verify the tool result carries the actionable `hint` string.
3. **Media, OCR, Diagnosis & Event Latency**
   - On a `FLAG_SECURE` window (e.g. password/payment screen): verify `phone_diagnose` returns `state = "protected"` / `"needs_human"` with `needsHuman = true`, and `screenshotPng()` returns `null`.
   - On a custom-drawn view: verify `readVisibleText()` returns normalized 0–999 boxes matching on-screen text coordinates.
   - With `phone_event(kind="window"|"content")` and `awaitChange`: verify wake-up latency is sub-200 ms on real UI transitions instead of burning full `timeoutMs`, and verify `eventHub.subscriberCount()` returns to `0` after every call.
