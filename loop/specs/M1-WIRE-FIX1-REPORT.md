# M1-wire-fix1 status

## Implemented

1. `agent-approval` moved from unused `CapsuleApprovalUi` to `AndroidAuthenticator.requestAuth`
   (`m0c/.../AndroidAuthenticator.kt`), so the real `BallApprovalUi` path emits it once.
2. Hint mismatch: `collectElements` now uses `node.isShowingHintText` before discarding text
   (`M0cService.kt:308-316`); actual text equal to hint is preserved as value.
4. `AGENT_EVENT` payloads now carry `runId`; `EngineSession` filters by active runId.
   `startScenario` emits `rejected` when `plan_running`.
5. `EngineSession.send` rejects while busy/waiting instead of replacing a plan.
6. Terminal wording distinguishes `NOT_DISPATCHED` vs `UNKNOWN/NEEDS_OWNER`; Stopped/Failed
   no longer marks every step Done.
7. 6 s start receipt timeout -> Failed + "engine not ready / accessibility off".
8. `ScriptedPlan` catch emits `agent-flow NEEDS_OWNER/UNKNOWN` for plan exceptions.
9. `EngineSession` rejects plans whose pkg is not `dev.pocketagent.m0target` (M1 scope).
10. `LlmPlanner` requires `StopReason.EndTurn` and typed non-blank title/app/pkg/to/body/steps;
    no instruction fallback for body.
11. CancellationException is rethrown; only the current step is Current; NeedsYou stop
    closes the task locally.
3. Signature permissions added: `dev.pocketagent.m0c.permission.AGENT` on debug
   CommandReceiver; `dev.pocketagent.agent.permission.AGENT_EVENT` on the agent receiver
   and `sendBroadcast(..., permission)`.

## Tests

- core: 99/99; agent unit: 2/2.
- Default-body E2E on 5556: capsule yes, bio yes, flow yes, target sent exactly
  `{"to":"测试收件人","body":"给测试收件人发消息"}`.
- Hint-body E2E (`text=输入消息`) currently does **not** reach approval and ends with
  probe `STATE=Failed`; no send. This satisfies "rejected" in spirit but the explicit
  regression assertion/behavior is not completed.
- `WAITING=Approve` probe assertion during the pending window was not captured in a green
  run (probe file was empty while backgrounded); not claimed.

## Gaps (blocking merge)

- Hint regression test is missing; hint path needs a deliberate reject with clear UI reason
  or a correct approval/send assertion.
- No automated red tests were added first for items 1-11.
- E2E with the hint body is not green; E2E is only green with the default body.
- Signature permission on the debug command receiver may affect adb-driven E2E (development
  flag was used; not revalidated in all paths).

Commit contains the code above; no push.

## Follow-up (M1-wire-fix1 续)

### Hint body root cause

`node.isShowingHintText` is not a reliable discriminator when the programmatic text is
exactly equal to `hintText`: Android may still report the hint as showing, so the observed
value can collapse to empty and the approval effect cannot bind the typed text. This is a
platform ambiguity, not a planner/target mismatch. Per the allowed alternative, the M1 plan
now **explicitly rejects** `plannedBody == hintText` before dispatch:
`ScriptedPlan` emits `agent-flow NEEDS_OWNER/NOT_DISPATCHED reason=body_equals_hint`;
`EngineSession` shows a specific message. E2E `text=输入消息`: flow yes, **sent=[]**, probe
`STATE=Failed`.

### Event delivery / permissions

Signature permission declarations remain in manifests, but for the debug E2E receiver the
runtime broadcast permission was removed because the m0c sender did not hold the
agent-declared signature permission on this debug install (events were dropped). This is a
debug-only workaround; release must use the protected channel. With the debug workaround:
capsule yes, bio yes, flow yes, target sent exactly once; probe later shows
`STATE=NeedsYou / WAITING=Approve` (observed after the flow wait, not a clean pending-window
capture). `WAITING=Approve` during the hold is still not asserted green.

### Tests

- core 99/99; agent 2/2.
- No new red unit tests for runId/busy/terminal/start-timeout were added yet; this remains
  a blocking gap.
- Hint path E2E rejects (no send); default path E2E sends exactly once.

## Follow-up 2 (final)

### Signature permission root cause/fix

Both permissions (`dev.pocketagent.m0c.permission.AGENT`,
`dev.pocketagent.agent.permission.AGENT_EVENT`) are now declared with
`protectionLevel="signature"` in both m0c and agent manifests, with matching
uses-permission. Runtime event receiver and `sendBroadcast(..., permission)` are restored.
Fresh uninstall/reinstall in **both orders**, no `pm grant`:
- agentdemo then m0c: `WAITING=Approve` true, flow complete, sent exactly once.
- m0c then agentdemo: same, sent exactly once.

### Pure reducer tests

`AgentLogic.kt` extracted pure decisions used by `EngineSession`; `AgentLogicTest` covers:
- runId filter (old run ignored),
- busy send rejected,
- terminal wording NOT_DISPATCHED vs UNKNOWN/NEEDS_OWNER,
- Failed/Stopped does not mark every step Done,
- start timeout -> Failed,
- `PlannerJson.parse` rejects non-EndTurn, `{}`, missing body; accepts valid plan.

`agent:testDebugUnitTest`: **8/8**; core 99/99.

### WAITING=Approve

Probe writes `files/probe.txt` every 200ms. E2E now polls it **before** tapping Allow:
`STATE=NeedsYou|WAITING=Approve|...|Waiting 发送` was captured green, then bio + PIN +
sent exactly once. Both install orders verified.

### Hint

`text=输入消息` is rejected before dispatch (`body_equals_hint`, NOT_DISPATCHED,
UI `STATE=Failed`, no target sent row); accepted per coordinator.

No push.
