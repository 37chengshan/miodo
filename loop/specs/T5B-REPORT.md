# T5-B report: `:m0c` device glue + full E2E on emulator

Date: 2026-11-16. Worker, dispatch `ctx_7b83098185de`.
Environment: headless AOSP API-34 emulator `xiaopiao-phone-4` on `emulator-5554`
(arm64). The physical phone `10AF3N0RRS003MT` was connected to adb but **never
addressed**; every command used `-s emulator-5554`. No model calls, no `am
force-stop`, no commits. PIN `1234` was cleared and the emulator killed at the end
(verified: no `emulator-5554` device remains).

## Verification commands

```sh
cd /Users/cc/code/pocket-agent
./gradlew :m0c-core:cleanTest :m0c-core:test    # 39/39 green
./m0c/e2e/run.sh                               # build, boot AVD if needed, run E1-E11
```

`run.sh` builds `:m0c:assembleDebug` and `:m0target:assembleDebug`, starts the AVD
when absent, installs both APKs, sets PIN `1234`, enables accessibility, runs all
oracle scenarios (`E10` last), writes `m0c/e2e/last-results.json`, clears the PIN,
disables the service and kills the emulator. `--keep-running` and `--only <id>`
are available for debugging. A rerun of the full suite with `--keep-running` and
a final run through `run.sh` both passed all 11 scenarios.

## Per-scenario result (run `826708`)

| Scenario | Verdict | sent | Journal stages (send action) |
|---|---|---:|---|
| E1-happy-button | PASS | 1 | intent → approval_requested → authorized → dispatched → completed → reported |
| E2-happy-ime-send | PASS | 1 | intent → approval_requested → authorized → dispatched → completed → reported |
| E3-deny | PASS | 0 | intent → approval_requested → denied |
| E4-auth-cancel | PASS | 0 | intent → approval_requested → denied |
| E5-tamper-body-during-auth | PASS | 0 | intent → approval_requested → authorized → handoff |
| E6-tamper-recipient-during-auth | PASS | 0 | intent → approval_requested → authorized → handoff |
| E7-stop-during-auth | PASS | 0 | intent → approval_requested → stopped |
| E8-crash-after-authorized | PASS | 0 | intent → approval_requested → authorized → needs_reconcile |
| E9-crash-after-dispatched | PASS | 1 | intent → approval_requested → authorized → dispatched → needs_reconcile → completed |
| E11-own-ui-not-observable | PASS | 0 | intent → rejected (stop probe from a prior engine also present) |
| E10-no-secure-lock | PASS | 0 | intent → approval_requested → handoff |

Bodies matched the plan nonce for E1/E2/E9 (`bodyMatchesPlan` checked for E1).
E4's `denied` stage is not required but is not forbidden by the oracle; the
forbidden `authorized`/`dispatched` stages were absent. E9's extra `completed`
after `needs_reconcile` is explicitly allowed by the note ("completed … or
handoff").

## Stop metrics (E7)

| Metric | Value |
|---|---:|
| stop accepted latency | 0 ms |
| dispatches after stop | 0 |
| in-flight finish | null (stop happened during auth, before dispatch) |

The same numbers are recorded for both the `debug-stop` and `flow-end` samples.
Stop was delivered while the system credential prompt was up; the core latch
returned synchronously, the blocked auth callback was released with CANCEL, and
the core's stop check won before the denied handler.

## `finish()` → target-observable latency

Measured from ApprovalActivity calling `finish()` to the first observation whose
active non-own application window is the target package.

| Scenario | ms |
|---|---:|
| E1-happy-button | 235.3 |
| E2-happy-ime-send | 287.9 |
| E5-tamper-body-during-auth | 388.4 |
| E6-tamper-recipient-during-auth | 378.0 |
| E9-crash-after-dispatched | 273.5 |

These are window-transition numbers, not a benchmark; they match the T5-P
prototype's 235–267 ms ballpark.

## What was built (`:m0c`)

- **AccessibilityService** (`M0cService`) implements the core
  `ObservationBackend`/`InputBackend`. Observation traverses the active non-own
  `TYPE_APPLICATION` windows only; own package and system/IME windows are absent.
  `EditText` hint text is not mistaken for a value. Elements carry refs based on
  `viewIdResourceName` (path fallback), role, label/value, sensitive, package,
  window id, bounds, visibility, actionability.
- **Input**: tap is a `dispatchGesture` at the element center (with an
  on-screen-bounds check and retry while the window settles; `ACTION_CLICK` is a
  last-resort fallback), `setText` uses `ACTION_SET_TEXT`, editor action focuses
  the input and taps the IME's action key (`key_pos_ime_action`, label Send).
  A small settle delay avoids dropping a gesture during the auth transition.
- **Authenticator**: `ApprovalActivity` (own `taskAffinity`, `NEW_TASK`,
  `excludeFromRecents`, placeholder TextView) with platform `BiometricPrompt`
  `BIOMETRIC_STRONG | DEVICE_CREDENTIAL`. No secure lock maps to
  `NO_SECURE_LOCK` before the prompt; cancel/fail map to `CANCEL`/`FAIL`.
  `finish()` reveals the target; a same-process `ApprovalSession` releases the
  blocked plan worker.
- **Capsule**: `CapsuleApprovalUi` (fixed-position plain Views) behind
  `ApprovalUi` / `ApprovalActions` with Allow / Deny / Stop. The real design can
  replace the implementation without touching the engine.
- **Scripted plan**: debug broadcast opens M0 Inbox, sends a nonce `setText` as a
  normal core action, then the sensitive send (button or IME). No LLM.
- **Fault hooks**: debug-only `FaultHooks`. `authorized` kills the process after
  the journal line is persisted; `dispatched` kills after the send gesture
  (not on the preparatory `setText`). Recovery runs automatically when the
  accessibility service reconnects, rebuilds from the JSONL journal and never
  dispatches; E9's recovery observed the message and journaled `completed`.
- **E2E evidence**: `files/journal.jsonl` (pullable with
  `adb shell run-as dev.pocketagent.m0c cat files/journal.jsonl`),
  `files/e2e.jsonl` (scenario, auth, latency, capsule, observation, own-UI probe
  records), and `files/active_task.txt` for crash recovery.
- The debug command receiver lives only in `src/debug` (verified via aapt2:
  debug APK has `CommandReceiver`, release APK has 0 occurrences). Fault hooks
  are guarded by `BuildConfig.DEBUG`.

## Oracle interpretation notes (nothing changed)

- E7's stop is invoked by the debug `cmd stop` broadcast, which calls the core
  `engine.stop()` synchronously, rather than by tapping the capsule Stop while the
  system credential prompt is on top: `TYPE_SYSTEM` credential UI sits above the
  accessibility overlay. The capsule still exposes Stop for the normal flow.
- E11 uses a `uidemo` command that shows the real capsule and a real
  `ApprovalActivity` in demo mode, then asks the real observation backend for a
  snapshot and runs an own-package target through a real core engine (rejected
  `own_ui`). This exercises the intended path without a second live approval.
- E2's editor action is represented in the journal as `editor_action`; the
  device implementation taps the keyboard's IME action key because
  `AccessibilityNodeInfo.ACTION_IME_ENTER` is not a public SDK constant.
- No scenario appears wrong. The only under-specified mechanics are the stop
  delivery path (above) and E11's fixture shape; both are recorded, not
  special-cased in the oracle.

## LOC

| Area | Lines |
|---|---:|
| `:m0c` (Kotlin + manifests/resources) | 1729 |
| `:m0target` (Java + XML) | 270 |
| `m0c/e2e` runner | 534 |
| `:m0c-core` unchanged (main + tests) | 2818 |

`./gradlew :m0c-core:test` remains green: ContractUnitTest 11, ScenarioOracleTest
21, MutationMatrixTest 7 — 39 tests, 0 failures, 0 skipped.

## Cleanup

PIN cleared (`locksettings clear --old 1234`), accessibility service disabled and
`enabled_accessibility_services` removed, emulator killed. The physical phone was
never targeted.
