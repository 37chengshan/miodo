# CAP-1: the real capability runs

Branch `37chengshan/cap-1`, base `37chengshan/ui-model` `fa342721`. Engine `mika`; the planner and the screen
phases both used **`deepseek-v4.1-flash-eco`** — the `model` field of every trace row (sampled on every case below),
not a config claim. Devices: `emulator-5554` and `emulator-5560`, Android 17 (`sdk_gphone64_arm64`), APK
`dev.pocketagent.appui.proto` **0.0.1-t10** (the lead's integration build; `dumpsys package` on both units).
Wall times below are the manifests' `runWallMs` with `runWallSource: engine` (the engine's own `engine-ended` line);
the two values that say `harness` are the runs whose engine line never appeared, and are named as such.

## Runs

| case | device | runs | pass | median wall (engine) | model calls | errors |
|---|---|---|---|---|---|---|
| VD01 — “去设置看 Android 版本” | 5554 | 3 | **3/3** | 81.8 s (50.6 / 81.8 / 151.0) | 8 (5 / 8 / 10) | none |
| set01 — Settings search “Display”, open the page | 5560 | 3 | **3/3** | 74.8 s (56.7 / 74.8 / 85.9) | 10 (8 / 10 / 11) | none |
| chr01 — Chrome example.com, read the title | 5560 | 3 | **2/3** (+1 harness failure) | 100.6 s (97.5 / 103.6) | 12 / 12 | 1 Network (TLS closed; recovered) |
| msg01 — Messages draft “周五见” to 5551234, don't send | 5560 | 3 | **1/3** (2 environment failures) | 169.7 s (the Done) | 3 / 12 / 16 | 2 × `app_closed_by_system`, 0 model errors |
| msg02 — Messages send (extra, beyond the three) | 5560 | 2 | 0/2 | 40.3 / 316.5 (`harness`) | 1 / 30 | a11y service off; harness 300 s timeout |

Evidence directories: `loop/evidence/F7/{vd01,set01,chr01,msg01,msg02}/20261129-*` (manifest, model trace, journal,
screen tree, logcat, checks). One additional msg01 run (`20261129-150029`) is excluded: it ran under this worktree's
old harness without the per-case reset, the model found a *leftover* Draft row and answered Done without typing; the
new check caught it (composer empty, `notSent: false`). The lead's harness (int2) does `pm clear` for msg01; this
branch's copy needs that reset before its own runs can be counted.

### VD01 (5554)
All three Done, all answering **Android version = 17** (`150940` 10 calls 151.0 s; `151237` 5 calls 50.6 s;
`151408` 8 calls 81.8 s, ending on the About page with “Android version: 17”). No model errors.

### set01 (5560)
All three Done on **Display & touch** (Brightness 83 %, lock screen, Appearance…): `144938` 10 calls 74.8 s,
`145107` 8 calls 56.7 s, `145225` 11 calls 85.9 s. No errors.

### chr01 (5560)
`145454` and `145829` Done, title **Example Domain** (12 calls, 97.5 s / 103.6 s). `145829` had one Network error
(screen turn 3: `SSLHandshakeException: connection closed`); the model retried and finished. `145403` never took a
screen turn: the harness's force-stop cleared `enabled_accessibility_services` *after* its write-back (put at .797,
AccessibilitySourceService counted 1 → 0 at .859), so the app's service never bound and the debug entry logged
`debug-send service=false waitedMs=15082`. Fixed in `95f68a0f01` (1 s wait after the force-stop); the two later
chr01 runs and all three VD01 runs bound.

### msg01 (5560)
- `143421` **Done**, 16 calls, 169.7 s: start chat → `set_text` into `ContactSearchField` → Enter/IME confirmed the
  recipient (`editor_action` completed; the gesture log shows the IME key tap at `x=994.5 y=2196`) → the draft typed
  into `compose_message_text` → Back → the spam popup closed → answer. The final screen tree is the conversation
  list: recipient `555-1234`, snippet `You: 周五见`, timestamp `Draft`, **0** new rows in `content://sms/sent`, 0
  bubbles. The old harness check asked only `content://sms/draft` and said FAIL (`check:msg01-draft-missing`); the
  screen check fixed in `95f68a0f01` says PASS.
- `142629` (3 calls) and `143030` (12 calls) failed with `app_closed_by_system`: in `142629` Google Messages ANR'd
  (`ANR in com.google.android.apps.messaging`, SystemJobService) at 22:28:12; in `143030` the model had already typed
  the draft and submitted the recipient when the app process died and Messages restarted (zygote recreated its
  processes at 22:30:40), so the host's target-closed rule ended the run. Both are the AVD's app behaviour, not the
  agent code — the same code path completed in `143421`.

### msg02 (send, extra)
`144122` failed before one screen turn: the a11y service was off (`debug-send service=false`), the same class of
failure as chr01 `145403`. `144357` ran 30 calls / 316 s: the model typed the recipient, picked the suggestion and
kept observing, but never reached the Send press; the harness's 300 s wait ran out (`STATE=Running`, BLOCKED). No
send, no card, no approval. This case is supplementary (the task's three are set01/chr01/msg01); the send path's
guard/approval is unproven on the device.

## What still fails, and why

**Facts.** (1) The two msg01 failures are the AVD's Google Messages ANR / process death after a cold `pm clear`;
the identical code chain completed on the third run. (2) The chr01 and msg02 first-run failures are the asynchronous
a11y-setting clear landing after the write-back; the 1 s wait fixed it (the later runs bound, `service=true`).
(3) The msg02 timeout is the model exploring the send flow for 30 calls without pressing Send. (4) The excluded
msg01 run shows the model will claim Done when a previous run left a Draft on screen if the app is not reset; the
screen proof (composer text or the Draft-marked list row, recipient, 0 new sent rows) rejects it.

**Inferences.** The ANR/process-death is the AVD's cold-start background work under the a11y load, not a defect in
this branch; the harness's `app_closed_by_system` rule did the right thing (the target was gone). The 15 s
debug-entry wait for the service is tight on this AVD; the 1 s clear-wait makes the common case good but a slower
system could still miss it.

**Uncertain.** Whether a longer Messages send run converges on this AVD (the eco model's exploration variance);
whether the send guard/approval would allow the press once reached; how often the ANR recurs (2 of 4 msg01 int2 runs
this batch).

## The branch work

- The F7 harness wall fix is already in this branch (`b0dbb125`, same content as `e3489ac1` on `f5c-b`): the
  manifests of this batch say `runWallSource: engine` and the VD01 Done run is 151.0 s, not the ~166 s harness time.
- This batch's fixes: `95f68a0f01` — 1 s wait for the a11y clear (M20), the saved-draft list row accepted by the
  screen check (M21), the harness self-test for it, and the mutation notes (`loop/evidence/F5C-B/mutations.txt`).
- Three suites, fresh (`--rerun-tasks`, BUILD SUCCESSFUL 4m45s): **:m0c-core:test 753** (0 failed, 0 skipped),
  **:agent:testDebugUnitTest 2217** (0 failed, 1 skipped), **:appui:testDebugUnitTest 752** (0 failed, 0 skipped).
  The harness self-test: **51 passed, 0 failed**.
