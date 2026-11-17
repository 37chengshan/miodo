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
