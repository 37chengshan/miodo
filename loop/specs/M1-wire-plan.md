# M1 wire plan

## Module
`:agent` (Android library): UI-facing session contract, types, fake, and EngineSession.

## AgentSession
`StateFlow<AgentUiState>` with `rows: List<Row>`, `mood`, `thinking`, `waiting`, `busy`, `started`.
Types: `Row.User/Assistant/Task`, `Step`, `StepState`, `TaskState`, `Waiting.Approve/Handoff`, `Mood`.
Methods: `send`, `say`, `answer`, `stop`, `allow`, `deny`, `reset`, `close`.

## Engine mapping
- `send(text)` -> planner returns `Plan(pkg, recipient, body, title, steps)`.
- Broadcast `dev.pocketagent.m0c.CMD` `cmd=start scenario=M1-send nonce body recipient`.
- M0cService broadcasts `dev.pocketagent.m0c.AGENT_EVENT` JSON:
  - `scenario-start` -> Task Running, step 0 Current
  - `agent-step` focus/setText -> steps Done/Current
  - `ui-capsule` -> Waiting.Approve(app,to,body), Task NeedsYou
  - `auth-result` -> Waiting null
  - `flow-end` -> state: COMPLETED Done, STOPPED Stopped, HANDOFF/NEEDS_OWNER NeedsYou, else Failed
- `allow`/`deny` broadcast existing `allow`/`deny` commands (ApprovalActivity remains authority).
- `stop` broadcasts `stop`.
- No app-side token/auth; only mirrors waiting.

## Threading
- LLM/planner on `Dispatchers.IO`; broadcast receiver updates `MutableStateFlow` on main.
- Stop cancels planner; engine stop remains authoritative.

## Failure/permission
- no LLM config -> `PlannerUnavailable` Assistant message, mood Tripped, no task.
- accessibility service missing / m0c not bound -> Task Failed with message.
- Approval timeout/denial -> Waiting cleared, task Stopped/Failed from flow-end.
