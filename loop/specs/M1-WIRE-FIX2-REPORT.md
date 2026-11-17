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
