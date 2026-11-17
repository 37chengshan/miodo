# M1-wire report — :agent session + real engine bridge

Branch `m1/wire` from `1f8919a`. No push.

## API

- `agent/src/main/java/dev/pocketagent/agent/AgentTypes.kt` — `Row`, `Step`, `TaskState`,
  `Waiting`, `Mood`, `AgentUiState`, `AgentPlan`, `Planner`.
- `AgentSession.kt:6` — `state: StateFlow<AgentUiState>` plus `rows/mood/thinking/waiting/busy/started`
  and `send/say/answer/stop/allow/deny/reset/close`.
- `FakeAgentSession.kt:9` — preview/test fake, same visible flow.
- `EngineSession.kt:26` — real implementation. `send()` plans on IO (`:68`), starts M0-C over
  `dev.pocketagent.m0c.CMD`, maps `AGENT_EVENT` (`:110`), `allow/deny` only forward commands
  (`:172`), and `stop` cancels planner + forwards stop.
- `LlmPlanner.kt` — OpenAI-compatible planner via the T4 `OkHttpChatClient`; key/base/model come
  from app-private `pocket_agent_llm` prefs (`LlmConfig.fromPrefs`) and are never logged.
  `FixedPlanner` is the deterministic test planner.

## M0-C bridge

- `ScriptedPlan.kt:27-29` accepts a planned body (`plannedBody ?: T5B-$nonce`).
- `M0cService.kt:749-757` accepts `body` and `agentPackage`; `:808-809` starts the task and
  passes the body.
- `M0cService.kt:1032` sends `dev.pocketagent.m0c.AGENT_EVENT` to the requesting package.
- `CapsuleApprovalUi` emits `agent-approval` with recipient/body; `ScriptedPlan` emits
  `agent-step` and `agent-flow`. Approval remains M0-C's `ApprovalActivity` + biometrics;
  the agent only mirrors waiting.

## Tests

- `:agent:testDebugUnitTest` — `FakeAgentSessionTest` 2/2:
  send → approval → Done; deny → Stopped + reset.
- `:m0c-core:test --offline` — **99/99**, 0 failures.
- E2E on `emulator-5556` + `m0target` (debug, PIN 1234), current run:
  - capsule: yes; biometric prompt: yes; flow: yes
  - target sent exactly:
    `{"to":"测试收件人","body":"给测试收件人发消息","ts":1794913237178}`
  - probe UI after completion:
    `STATE=Done`, `WAITING=none`, `ROWS=4`, all four steps Done.
  - E2E planner: `FixedPlanner` (no network call); LLM path is implemented but not exercised
    because no key is present. Real LLM calls this round: 0/5.

## Limits / follow-up

- M0-C command surface (`CommandReceiver`) is debug-only; the real app release needs a
  signature-protected command/event channel before production. This is documented, not hidden.
- `:agentdemo` is a small debug probe app used only to drive the full chain; main UI will
  consume `AgentSession` directly.
- No push/commit? See below.
