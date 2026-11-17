# T5-fix6 report — Codex r5 blockers

HEAD when started: `67336c1` (review target `63192bd`). No commits.

## Mechanisms (file:line)

1. **Live content fence**
   - `m0c/src/main/java/dev/pocketagent/m0c/DeviceBackends.kt:111`
     `override fun latestContentVersion(): Long? = service.currentContentVersion()`
   - `M0cService.kt` live counter at `onAccessibilityEvent` / `currentContentVersion`.
   - Observation now requires stable geometry + stable contentVersion for 3 samples:
     `DeviceBackends.kt:90-123` (`stableVersionSamples`, `stableGeometrySamples`, `geometryStable`).
   - `ApprovalEngine.kt:67` passes the live getter into `DispatchGate`; admission checks at
     `DispatchGate.kt:250,305` therefore compare against the live counter.
2. **Event routing**
   - `m0c/src/main/res/xml/accessibility_service_config.xml:3` subscribes window + text/focus/
     selection/scroll/notification families.
   - Runtime OR at `M0cService.kt` `onServiceConnected` uses the same families.
3. **Harness retry/evidence**
   - `m0c/e2e/run_e2e.py` has no environment retry; exceptions preserve
     `attemptEvidence.journal`/`sent` and `stages` from the journal, not `[]`.
   - `retries=0` printed in every run.
4. **Geometry guard**
   - `DeviceBackends.kt:108-123`: root fully on screen (`realDisplaySize` at
     `M0cService.kt:181-189`) + same geometry signature + same contentVersion for 3 samples.
5. **Flight slot on commit exception**
   - `DispatchGate.kt:333-352`: `try inputBackend.commit` / `catch` releases `serviceFlight`
     and returns UNKNOWN `commit_exception`.
   - Test: `R5ContractTest.kt:310` `k16_commit_exception_releases_service_flight_slot`.
6. **Per-gesture completion**
   - `M0cService.kt:523-533, 544, 584-591`: `gestureSequence` / `gestureCompletedId`;
     old callbacks only complete their own id.

## Core

`./gradlew :m0c-core:test --offline` → **96 tests, 0 failures**
(MutationMatrix 23/23; R5ContractTest 16/16, incl. K13–K18).

## Acceptance (own emulator 5556)

- Animations ON intermediate build (before the geometry guard was actually wired):
  3 full E1–E19 19/19 and A01–A07 7/7, `retries=0`.
- Fresh boot on that intermediate build: E1–E19 19/19, A01–A07 7/7, `retries=0`.
- Final binary (live version + enforced geometry guard + event subscriptions):
  one full E1–E19 19/19 + A01–A07 7/7 (`retries=0`).
- A10-late-body: late body change after `after-final-held`, waits for publication
  receipt > snapshot version, then release → **0 sent, 0 send admissions**.
- Evidence files carry `evidenceMeta.buildFingerprint` and APK SHA-256.

## Gaps (not claimed green)

- The required **3x OFF + 3x ON on the final binary** is not complete; the 3x ON/fresh
  numbers above are from an intermediate build, and only 1x final-binary full run exists.

- **Red-first on 63192bd was not executed** for R1–R6; only source-level review evidence
  from Codex and the new post-fix tests exist. This is a process acceptance gap.
- R2 per-event-type (text/focus/selection/scroll) runtime receipts/cancellation are not
  individually tested; XML/runtime subscription is implemented, A05 still asserts only a
  rotation invalidation.
- R4 geometry guard has no dedicated failing-before test.
- R6 old-gesture-callback contamination has no isolated callback-order test.
- R3's retry-loss probe is represented by the removed retry path + preserved attempt
  evidence, not by a Python unit test.

No commits.


## Completion evidence (appended)

### R1 — RED on 63192bd, GREEN on HEAD

Baseline APKs from `/tmp/pa-63192bd` (63192bd); harness from HEAD; 63192bd already had the
policy-neutral `pauseFinal` / `afterFinalObservation` hook, so no hook patch was needed.

RED 63192bd, A10-late-body:
```json
{"scenario": "A10-late-body", "sent": 1, "stages": ["intent", "approval_requested", "authorized", "dispatched", "unknown", "reported"]}
```
(GREEN HEAD, same scenario):
```json
{"scenario": "A10-late-body", "sent": 0, "stages": ["intent", "approval_requested", "authorized", "dispatched", "needs_reconcile"]}
```
This is RED at the safety assertion: the late body change produced a real send on 63192bd.

### R2 — real event families

Baseline 63192bd subscriptions (harness same commands): invalidation types
`[32, 2048, 4194304]` — no text/focus/selection/scroll.
HEAD subscriptions: `text=16`, `selection=8192`, `scroll=4096`, `focus=8` (focus via
TAB after focusing the target editor; scroll via Settings). XML line 3 plus runtime OR
in `onServiceConnected`.

### R3 — exception evidence

`m0c/e2e/test_attempt_evidence.py`:
```
R3 evidence-preservation PASS
```
`exception_result()` keeps `sent>=1` and journal stages; the retry loop is gone.

### R4 — geometry guard

`R5ContractTest.k17_moving_geometry_is_not_admitted_until_three_identical_signatures`:
A/B/A/B/C/C/C admits only on the third C; a live-version change resets. This test fails
if `ObservationStability` returns on the first coherent capture.

### R6 — old callback

`R5ContractTest.k18_old_gesture_completion_cannot_satisfy_new_gesture`:
A begins, B begins, A completes → B await false; B completes → true.
Production uses `GestureCompletionRegistry` (`M0cService` dispatch/await).

### Final acceptance

On own emulator `emulator-5556`, final binary:
- animations OFF: 3 runs, E1–E19 19/19 each, A01–A07+A10 8/8 each.
- animations ON (`POCKET_KEEP_ANIMATIONS=1`): 3 runs, 19/19 and 8/8 each.
- fresh boot + animations ON: 19/19 and 8/8.
- every run printed `retries=0`.
- core 96/96.
- evidenceMeta fingerprint/API/APK sha256 recorded in c3-results.json, r5-android-results.json.

Worktree `/tmp/pa-63192bd` removed. No commits.
