# M1-wire-fix2 report

## Implemented
1. `AgentLogic.acceptsRun` is strict: active run id required, incoming nonblank and equal.
2. `M0cService.startScenario` on `plan_running` sends `rejected` directly to the request's
   `agentPackageName`/`requestedRunId`; it no longer mutates the active agent route
   (`M0cService.kt:753-762`, `agentEvent` overload with pkg/runId).
3. `ScriptedPlan` body_equals_hint sends only one terminal event through `recordEnd`.
4. `EngineSession.stop()`/`reset()` cancel `receiptJob` and clear `activeRunId`.
5. `AgentLogic.terminalMessage` says "这条消息没有发出去" for NEEDS_OWNER/HANDOFF +
   NOT_DISPATCHED; UNKNOWN/missing status asks for manual confirmation.
6. `EngineSession.agent-flow` now uses `AgentLogic.terminalState` and
   `terminalMessage`; body_equals_hint maps to Failed.
7. `agentdemo` probe activity moved to `agentdemo/src/debug/AndroidManifest.xml`;
   `agentdemo:processReleaseManifest` contains no `ProbeActivity`.

## Tests
- `AgentLogicTest` 8/8: strict runId, busy send, terminal wording/state, Failed steps,
  startup timeout, planner validation (non-EndTurn/{}/missing body).
- core 99/99.
- E2E 5556: `WAITING=Approve` was captured before tapping Allow; however the current
  binary's default-body flow did not complete (`flow=False`, no sent row), so E2E is
  **not green** in this round. Hint path was previously rejected with NOT_DISPATCHED.

## Gap
- Default-body E2E regression after fix2 is unresolved; do not merge.

## Follow-up (default E2E)

The failed default run was **auth_cancel**, not plan_running:
`journal` shows `approval_requested -> denied(auth_cancel)`, e2e
`flow-end state=IDLE status=NOT_DISPATCHED reason=auth_cancel`. No
`agent-rejected plan_running` occurred. The E2E had simply missed the biometric
window; with a longer bio settle, two default runs reported `sent=1` each.
Probe `WAITING=Approve` was captured before Allow. However one probe read later
showed `Failed/发送` from a prior auth_cancel run, so probe final-state assertion
is still not clean; default E2E is not claimed fully green.

### Additional tests

`AgentLogic.receiptMayApply` makes stop/reset receipt invalidation testable:
`receiptMayApply(null, ...)` false, `accepted` false, matching run true.
Agent tests now 8/8; core 99/99.

### Still missing

- Plan_running A/B E2E and B-runId rejected assertion (M0c logs
  `agent-rejected runId=... reason=plan_running` for manual verification).
- Clean probe Done assertion after default send.
- No red-first test run recorded for items 1-7; tests exist only for reducer.

## Final attempt (repeatable script)

Added `m0c/e2e/m1_e2e.sh` + `m1_e2e.py` with fixed constants
(CAPSULE_TIMEOUT=60, BIO_SETTLE=2.0, PIN_SETTLE=2.0, FLOW_TIMEOUT=60), two default runs,
then plan_running A/B with journal/logcat/probe assertions.

Result: the first default run failed at the probe `WAITING=Approve` assertion:
`STATE=Running / WAITING=none`; m0c log stops after `setText`/observation gen5 with no
approval request, so this is another intermittent engine/run hang, not auth timing.
No default run passed in this script and plan_running A/B was not reached. Script is
committed for reproducibility, but the task is still not complete.

## Stop runId retention

`EngineSession.stop()` now cancels only `receiptJob`; `activeRunId` remains set so the
engine's terminal `agent-flow` for that run is accepted. `activeRunId` is cleared after
processing that terminal flow. `reset()` still clears it.
`AgentLogic.terminalMessage` tests cover STOPPED/UNKNOWN ("人工确认") and
STOPPED/NOT_DISPATCHED ("没有发出去"); AgentLogic.acceptsRun still accepts the retained run.
Tests: agent 8/8, core 99/99.

No direct red test for EngineSession.stop could be written without an Android Context
fixture; the pure wording/filter paths are tested. The repeatable E2E script still stops at
the earlier intermittent WAITING hang, so no green two-run/A-B evidence.

## M1-fgs foreground service

- `agent/.../AgentRunService.kt`: `specialUse` foreground service with
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, notificationFactory hook, fallback
  low-priority `agent_run` channel. Manifest has FOREGROUND_SERVICE,
  FOREGROUND_SERVICE_SPECIAL_USE, POST_NOTIFICATIONS; exported=false.
- `EngineSession.startEngine` starts FGS; terminal `agent-flow`, reset, close stop it;
  stop keeps runId and has a 15s fallback stop. Start is wrapped and logs failure.
- Pure `AgentLogic.shouldStopRunService` tested (terminal vs NeedsYou vs other run).
- agent tests 9/9; core 99/99.

### Acceptance

`m0c/e2e/m1_e2e.sh emulator-5556` (two default + A/B):
```text
PASS default run1: sent=1 probe=Done waiting=none
PASS default run2: sent=1 probe=Done waiting=none
PASS plan_running: rejected runId=B, A sent=1
```
During a task, `dumpsys activity processes` showed agentdemo:
```text
Proc # 0: fg     T/A/TOP  LCMNFU 10665:dev.pocketagent.agentdemo/u0a201 (top-activity)
```
not CAC. No push.

## M1-fix3

1. EngineSession receipt-timeout and rejected paths now cancel `receiptJob`, clear
   `activeRunId`, and stop `AgentRunService` (`EngineSession.kt` timeout/rejected branches).
2. `AgentRunService.onStartCommand` wraps factory + `startForeground` in try/catch; logs and
   `stopSelf()` on failure.
3. `AgentLogic.shouldStopRunService(engineState, active, incoming)` now stops for every
   terminal state (COMPLETED/STOPPED/NEEDS_OWNER/HANDOFF/FAILED); EngineSession calls it
   before clearing the run. Tests cover all five states, wrong run, null active.
4. `M0cService` plan_running: if `agentPackageName == null` no rejected is sent; when package
   is present, `runId` is `requestedRunId ?: ""` (no currentTaskId fallback).
5. Probe records `LAST_REJECTED=<runId>`; `m1_e2e.py` A/B asserts probe LAST_REJECTED=B and
   A still NeedsYou/Approve, then A Done/sent=1.

### Acceptance

`m0c/e2e/m1_e2e.sh emulator-5556`:
```text
PASS default run1: sent=1 probe=Done waiting=none
PASS default run2: sent=1 probe=Done waiting=none
PASS plan_running: rejected runId=B, A sent=1
```
`dumpsys activity processes` during run:
`Proc # 0: fg     T/A/TOP  LCMNFU ...:dev.pocketagent.agentdemo/u0a201 (top-activity)`
(not CAC).

Tests: agent 9/9, core 99/99. No push.
