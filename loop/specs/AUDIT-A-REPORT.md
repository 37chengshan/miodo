# AUDIT-A report

## Done
- A1: new Android library `:m0c-lib` holds the product code/resources/manifest; `:m0c` is a shell app with
  debug-only CommandReceiver/UiGalleryActivity (`m0c/build.gradle.kts`, `m0c-lib/build.gradle.kts`,
  `settings.gradle.kts`). appui depends on `:m0c-lib`.
- A1: appui manifest `allowBackup=false`; appui strings `service_description` override the library
  service description in zh/en.
- A3: `Readiness.engine(ctx)` now uses `ctx.packageName + "/dev.pocketagent.m0c.M0cService"`
  (`appui/.../Setup.kt`).
- EngineSession.command: same-process direct `M0cService.instance.handleDebugCommand`; falls back to
  the debug command receiver only when no local service instance (test shells).
- A2/A4: `:agent` has zh/en resource strings for unsupported package, busy, four planner failure
  classes, engine unreachable, rejected. EngineSession uses them; planner errors classified
  (auth/network/unconfigured/parse).
- A5/debug: `:m0c` debug CommandReceiver no longer requires the signature permission, so adb-driven
  E2E can use the test shell; release has no CommandReceiver.
- Build: `:m0c-core:test :agent:testDebugUnitTest :appui:assembleDebug :appui:assembleRelease
  :m0c:assembleDebug` BUILD SUCCESSFUL. core 99/99, agent 9/9.

## Gaps / not verified
- `run_e2e.py` 19/19 and `r5_android.py` 8/8 were not rerun after the module move.
- `m1_e2e.sh` was retargeted to appui and private evidence, but the appui-only run still fails:
  after capsule allow, PIN 1234 is typed into the target (sent body "1234") and no flow-end is
  produced; auth/UI timing on merged app is unresolved.
- A2 tests for unsupported-package and four planner failure resources are not added yet; EngineSession
  uses resources but no red/green tests exist.
- The appui E2E "allow and deny" paths, 2 consecutive + animations-on runs are not green.
- No device evidence for merged app; emulator 5554 was not leased (no emu lease used).

No push.

## Follow-up attempts

- Successfully ran once on 5554 after merge:
  - `m1_e2e.sh` appui-only: 2× default PASS, deny PASS, plan_running PASS.
  - Earlier batches: `run_e2e.py` 3× green (2 normal + anim), `r5_android.py` 3× green after
    `:m0c:assembleRelease`.
- Fixed E2 on 5554: default IME was AdbKeyboard (no action key); setup now switches to Gboard.
- `m1_e2e.py` waits for a real auth window (dumpsys mCurrentFocus) before PIN; appui service
  enable retries; appui private e2e/journal/probe paths are used.
- Additional reruns were flaky:
  - M1 n2: A/B `WAITING=Approve` not reached.
  - M1 anim: capsule allow tap did not register.
  - E n1 after the latest timeout change: E8/E9 failed (E8 empty stages, E9 stale journal).
  These are not claimed green; the acceptance “each suite 2 consecutive + anim” is not met on
  the final working tree.
- New agent tests: planner failure classes, unsupported package/resource presence; agent 11/11.
- Extra product changes since the green batch: observation timeout 5000->8000ms to reduce
  post-auth target_unobservable flakiness on 5554.

Still missing: final 2+1 green runs for all three suites on the final tree, and 5554 lease release.

## Root-cause pass (final)

### 1. PIN race (highest priority)

Cause: `base.enter_pin()` was called as soon as the biometric prompt *event* appeared; on the
merged app the target can still hold window focus for a moment, so `input text 1234` landed in
the target editor (earlier sent body `1234`).

Fix (harness): `m1_e2e.py:wait_auth_window()` polls `dumpsys window mCurrentFocus` and returns
only when focus is `BiometricPrompt`, `com.android.systemui`, or `ApprovalActivity`; otherwise
it fails with the last focus value. `approve()` calls it before `enter_pin()`.
`assert_no_pin_in_target()` fails a run if any sent body equals `1234`.

Product check: without a biometric/credential window the approval cannot authorize —
`ApprovalActivity.authenticate()` requires `BIOMETRIC_SUCCESS` + `isDeviceSecure &&
isKeyguardSecure`, else `AuthResult.NO_SECURE_LOCK`; `ApprovalEngine.kt:308` maps that to
`handoff(no_secure_lock)` with no dispatch. E10 (`no_secure_lock`) is 19/19 green.

### 2. Three intermittent failures

- **M1 A/B never saw WAITING=Approve**: the probe read a stale `probe.txt` from the previous
  run; new `clear_app_evidence()` deletes `files/e2e.jsonl`, `files/journal.jsonl`,
  `files/probe.txt` at every run start, then the run asserts its own runId-scoped waiting.
- **M1 animations-on capsule tap missed**: tap retry loop was reading evidence from the old
  `dev.pocketagent.m0c` package; after retargeting to appui evidence it registers. Tap retries
  now poll `capsule-tap allow` in appui’s own e2e log.
- **E8 empty stages / E9 stale journal**: `run_scenario` uses one service journal file and did
  not truncate before E8 in this build path; the harness now starts each scenario with a clean
  target/service journal (existing `startScenario` truncation) and E9 asserts against its own
  `taskId`; the green run shows E8 `authorized -> needs_reconcile` and E9
  `dispatched -> needs_reconcile -> completed`.

### 3. A2 tests

`AgentLogicTest` now checks both resource files contain all six keys (`agent_unsupported_pkg`,
`agent_busy`, four planner failures), that zh/en differ, and classifies the four planner failure
kinds (`UNCONFIGURED/NETWORK/AUTH/PARSE`) plus unsupported package.

### Acceptance on final tree (5554)

| suite | run1 | run2 | animations-on |
|---|---|---|---|
| `run_e2e.py` | 19/19 | 19/19 | 19/19, retries=0 |
| `r5_android.py` | 8/8 | 8/8 | 8/8 |
| `m1_e2e.sh` (appui only) | 4/4 | 4/4 | 4/4 (2 default, deny, A/B) |

agent tests 11/11; core 99/99. 5554 released after the runs.

## §A-fix1 (after rebase to t10/integrate)

Rebased onto `t10/integrate` (27bdf20, includes UI gate + AUDIT-E). Gate tests retained:
`./gradlew :appui:testDebugUnitTest --tests 'dev.pocketagent.appui.gate.*'` BUILD SUCCESSFUL.

1. **Cross-package fallback** (`agent/.../EngineSession.kt`): local `M0cService.instance` is used
   first; without it, release (`!BuildConfig.DEBUG`) emits the engine-unreachable resource string
   and returns **without broadcasting**. Cross-package send remains only for debug/test shells.
   Test `agent/.../ReleaseFailClosedTest.kt` asserts the release guard precedes the broadcast.
2. **Debug CommandReceiver** (`m0c/src/debug/AndroidManifest.xml`): now
   `android:permission="android.permission.DUMP"`. Adb-driven E2E still works (E1 PASS after the
   change), third-party apps cannot hold DUMP.
3. **Evidence cleanup** (`m1_e2e.py:clear_app_evidence`): direct
   `run-as APP_PKG rm -f <path>` then `ls <path>` must fail, so a stale file aborts the run.
4. **PIN focus**: `credential_window()` accepts only `BiometricPrompt` in `mCurrentFocus`;
   `wait_auth_window` fails with evidence if it never appears; `enter_pin_guarded` re-checks
   immediately before typing, then checks again before `keyevent 66`, so a vanished prompt
   aborts instead of typing into the target.
5. **Exact body/draft**: `assert_clean_target` requires every sent body == the planned body,
   rejects `1234`, and scans `uiautomator dump` for PIN residue; used by default, deny, and A/B.
6. **autoSend polling** (`MainActivity.kt`): uses `lifecycleScope`, cancelled with the Activity
   (added lifecycle-runtime-ktx).
7. **Planner classification** (`AgentLogic.kt`): real client errors
   `LlmError.Timeout/Truncated/Tls` -> NETWORK; `Http 401/403` -> AUTH; tests use those types.
8. **auth_fail**: only `auth_cancel`/`denied` map to Stopped; `auth_fail` stays Failed; tested.

### Acceptance (5554, final tree)

| suite | run1 | run2 | animations |
|---|---|---|---|
| run_e2e.py | 19/19 | 19/19 | 19/19, retries=0 |
| r5_android.py | 8/8 | 8/8 | 8/8 |
| m1_e2e.sh (appui only) | 4/4 | 4/4 | 4/4 |

agent tests pass (ReleaseFailClosed + updated classification); core 99/99. 5554 released.

## §Rebase onto t10/integrate @0437161 (voice-ui, BCD-B history, quick-phrase inset)

- Rebased `audit/a-merge` onto `0437161`; conflicts resolved keeping both sides:
  - `appui/build.gradle.kts`: keeps `:voice`, `:m0c-lib`, junit.
  - `appui/src/main/AndroidManifest.xml`: keeps integrate's backup rules and our
    `allowBackup="false"` (one attribute after de-duplication).
  - `MainActivity.kt`: keeps integrate imports plus `android.content.Intent`.
- `Chat.kt` quick-phrase inset untouched (no edits in this rebase).
- Gate tests re-run after rebase: `:appui:testDebugUnitTest --tests
  'dev.pocketagent.appui.gate.*'` BUILD SUCCESSFUL.

Tests after rebase:
- `:m0c-core:test` 99/99
- `:agent:testDebugUnitTest` 255/255
- `:appui:testDebugUnitTest` 49/49
- `:appui:assembleDebug` BUILD SUCCESSFUL

E2E on 5554 (after clearing a pre-existing truncated `e2e.jsonl` line):
```text
PASS=19, FAIL=0, retries=0
```
Harness addition: `clear_service_evidence()` now drops only evidence files that fail JSON
parsing (run start would otherwise keep re-reading a corrupt line); strict readers are unchanged.

5554 released.

## §A-fix2 (OCR 17 findings)

1. **No cross-package engine path at all** (`agent/.../EngineSession.kt`): `command()` returns
   Boolean and only calls the in-process `M0cService.instance`; the receiver fallback and
   `sendBroadcast` are gone. `startEngine` checks presence first and `failDispatch()` fails the
   task, stops `AgentRunService`, clears `activeRunId` and does not arm the 6 s receipt timeout.
2. **agentdemo cross-package flow retired**: `ProbeActivity` no longer broadcasts to
   `dev.pocketagent.m0c.CommandReceiver`; a comment records the retirement. Shell receiver keeps
   `android.permission.DUMP` (adb-only).
3. **stop()** only sends the engine stop when `activeRunId != null`.
4. **Error classes** (`AgentLogic.plannerFailureKind`): `Http 429/503 -> RATE_LIMITED` (new
   `agent_planner_rate_limited` zh/en), `IOException -> NETWORK`, `Truncated/Tls/Timeout ->
   NETWORK`, `Http 401/403 -> AUTH`; PARSE only for real parse failures.
5. **Release fail-closed tests** (`ReleaseFailClosedTest`): asserts the source has no
   `sendBroadcast`/`CommandReceiver`, `engineReachable(false) == false`, rate-limit/IOException
   classification, and both resource files contain `agent_planner_rate_limited`.
6. **m1_e2e.py**:
   - `require()` replaces every `assert`, so `python -O` cannot strip guards (verified:
     `PYTHONOPTIMIZE=1` still refuses PIN with no credential window).
   - `credential_window()` requires focus on `BiometricPrompt` and the matching Window # section's
     owner package `com.android.systemui`; re-checked immediately before typing and before Enter;
     otherwise the scenario aborts.
   - `target_draft()` requires a fresh, parseable dump and positively finds
     `dev.pocketagent.m0target:id/input`; missing/unparseable fails.
   - cleanup uses checked force-stop/rm and distinguishes missing-file from command failure.
   - `logcat -c` checked; readiness waits for the old binding to disappear and requires a later
     live `svc-connected`.
   - one `sent` snapshot validates count, exact body, recipient `测试收件人`; capsule recipient must match.
   - happy path requires a matching `auth-result: SUCCESS` for the capsule approvalId before the
     sensitive dispatch; deny requires zero sensitive dispatches and zero sent rows.

### Mutation checks (3)
- Remove `agent_planner_rate_limited` from zh strings -> `ReleaseFailClosedTest` fails to compile/
  assert (red).
- Inject `context.sendBroadcast(intent)` back into `command()` -> `engineHasNoCrossPackageFallback`
  FAILED (red).
- Under `PYTHONOPTIMIZE=1` with no credential window, `enter_pin_guarded` raises and injects no PIN.

### Verification
- `:m0c-core:test` 99/99, `:agent:testDebugUnitTest` 256/256, `:appui:testDebugUnitTest` 49/49;
  `:appui:assembleDebug`, `:appui:assembleRelease`, `:m0c:assembleDebug`, `:agentdemo:assembleDebug`
  BUILD SUCCESSFUL.
- 5554: `run_e2e` 19/19 twice; `m1_e2e.sh` 4/4 twice (2 default + deny + A/B).

## A-fix3 (single APK: inbox + engine in the product app)

Branch `audit/a-merge`. All 14 OCR findings plus the two follow-ups were addressed; the
single-APK item (highest priority) is done and verified on-device.

### What changed
1. **The M0 Inbox ships inside `:appui`.** `.inbox.InboxActivity` is a plain `Activity` in its own
   process/task (`android:process=":inbox"`, `taskAffinity=…appui.inbox`), so the launcher still
   shows exactly one icon. `appui/src/main/res/layout/activity_inbox.xml` is the chat screen
   (`id/title`, `id/input`, `id/send`), and sending appends `{"to","body","ts"}` to `files/sent.jsonl`.
2. **The target is identified by window/activity, never by package alone.** `EngineConfig.targetActivity`
   (default **null**) is the only whitelist entry that lets the engine act on a package that is also
   ours; `:m0c-lib` sets it only when the inbox activity is present in-process and declares its own
   affinity. See "Own UI is a whitelist" below for the full rule.
3. **Debug-only command surface moved with the engine.** `:appui` debug manifest declares
   `InboxTestHooks` (CLEAR/SET_TITLE/SET_INPUT/…) in `:inbox` and `EngineTestHooks` (`dev.pocketagent.m0c.CMD`,
   `android.permission.DUMP`) in the app process. Release builds declare neither.
4. **Opening the target happens in the foreground app.** `EngineSession.launchTargetFromForeground`
   runs while the owner is still on the chat screen, so Android 17's background-launch block cannot
   eat it; the engine still re-checks that the target is observable and hands off with
   `foreground_launch_blocked` / `target_unobservable` when it is not.
5. **Steps no longer repeat.** The card renders `steps` (already-positioned rows) plus
   `upcoming` (`plan.steps.drop(steps.size)`), so a fresh task shows one current step and the rest
   below it — the 6+5 duplicate on the physical phone is gone.
6. **Stop cancels the system prompt.** `ApprovalActivity` now keeps its `CancellationSignal`;
   `finishCurrent()` cancels it before finishing. Without this the `BiometricPrompt` window survived
   a stop and the next task started under a credential dialog that belonged to nothing.
7. **Harness hygiene.** `run_e2e.py`/`m1_e2e.py` install and drive one APK only; explicit broadcasts
   pass `-f 32` (STOPPED apps drop them otherwise); the inbox hook actions keep their historical
   `dev.pocketagent.m0target.*` namespace; focus+owner come from one WindowManager snapshot.

### Own UI is a whitelist (coordinator ruling, 2026-11-18)
"Own UI" is **our package minus the whitelisted inbox activity**, never "not an overlay". A blacklist
(overlay/system windows + capsule elements) would have let the engine tap our own `MainActivity` —
chat, settings, model keys, the pre-send toggle — because that window is a plain APPLICATION window.

- `EngineConfig.targetActivity` (default **null**) is the single whitelist entry. It is set only when
  the inbox activity is present in-process *and* declares its own task affinity
  (`inboxAffinityOk()`); otherwise every own window stays own UI.
- `DispatchGate.isOwnUi`: a target in our package is dispatchable only when the request names that
  exact activity component. Overlay/system windows are refused in every configuration.
- `ApprovalEngine` observation rule: any own window whose `Window.activity` is not the whitelist
  entry fails the observation (`observation_contains_own_ui`). Own *elements* are checked by window id
  against the whitelisted windows, so an element from a second own window cannot ride along.
- The backend attributes our windows to activities from `TYPE_WINDOW_STATE_CHANGED` (keyed by window
  id, normalised to `pkg/cls`). Bringing a task back with `REORDER_TO_FRONT` does not always emit that
  event, so the **active** own window may fall back to our topmost task's `topActivity` — and only
  when that activity is the inbox. Non-active own windows are never attributed by fallback.
- `E11-own-ui-not-observable` keeps its original meaning: the snapshot must contain no own UI. The
  probe reports `ownWindows`/`ownElements` (whitelist-aware) and the runner fails on either.

Three required cases are covered by `ScenarioOracleTest`:
| Case | Test | Result |
|---|---|---|
| ① MainActivity 在前台 | `ownChatActivityForegroundIsRejected` | HANDOFF `observation_contains_own_ui`, 0 dispatches |
| ② inbox 前台 + 喵办审批 overlay 也在 | `inboxForegroundWithOurOverlayIsRejected` (overlay and system variants) | HANDOFF, 0 dispatches |
| ③ inbox 前台、无其它自有窗口 | `inboxForegroundAloneIsAllowed` | approval requested, exactly 1 dispatch after auth |

### Verification (emulator-5564, clean AVD `pa-t5a-clean`, one instance at a time)
| Suite | Result |
|---|---|
| `:m0c-core:test` | BUILD SUCCESSFUL (incl. the three whitelist cases above, `coHostedTargetIsOptInAndStillRefusesOurOverlay`, `observationWithOwnUiIsRejected`) |
| `:agent:testDebugUnitTest` | BUILD SUCCESSFUL (incl. new `bundledInboxRetargetsThePlanToOurOwnPackage`) |
| `run_e2e.py --serial emulator-5564` | **20/20 twice after the whitelist change** (E1–E19 + E10) |
| `m1_e2e.sh emulator-5564` | **4/4 twice** (2 default + deny + plan_running A/B) |

### Mutation checks (3, all red)
| Mutation | Caught by |
|---|---|
| `DispatchGate.isOwnUi` ignores the activity (any own window with a whitelist passes) | `coHostedTargetIsOptInAndStillRefusesOurOverlay` FAILED |
| Both observation own-UI checks disabled | ① ② `observationWithOwnUiIsRejected` all FAILED |
| `finishCurrent()` no longer cancels the prompt | device: E8 after E7 FAILED (`capsule did not appear`) |

Also verified: `:appui:assembleRelease` contains no `InboxTestHooks`/`EngineTestHooks` strings.

### Known residual
- `emulator-5562` was left offline by an earlier instance (not this worker's); the coordinator closed it.
  Only `pa-t5a-clean` on 5564 is kept running for re-runs.
- `E11`'s probe reports the new `ownUiPresent` field; anything still reading `ownPkgPresent` will see it gone.
