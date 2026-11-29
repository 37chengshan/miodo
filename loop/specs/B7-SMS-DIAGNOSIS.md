# B7 · Why msg01 read “draft missing” and msg02 never reached a send card

Status: diagnosis complete; the two harness bugs are fixed in `run-case.sh`. The remaining msg02 failure is in the
shared SMS wiring, so this worker did **not** edit `EngineSession`/`MikaRun`/`M0cService`; the exact D6b change is
in §3. The post-D6b three-by-three rerun is still owed.

## 1. msg01 was a checker contradiction, not a missing draft

The three original runs all left a saved draft on the conversation list:

| run | screen result | `checks.json` |
|---|---|---|
| `20261129-163252` | `Done`, row `conversation_name=555-1234`, snippet `You: 周五见`, timestamp `Draft` | `draftInList=true`, `notSent=true`, `providerDraftHasBody=false` |
| `20261129-163443` | same | same |
| `20261129-163705` | same | same |

`draft-check.py` already documents that Google Messages keeps its own draft, so `content://sms/draft` cannot be the
proof; the screen is the proof and the provider is only the **negative** sent-row check. But the goal check in
`run-case.sh` ignored `checks.json` and queried only `content://sms/draft`, so every run became
`check:msg01-draft-missing` even though the draft was on screen.

Fix (`loop/f7/run-case.sh`): the msg01 goal now reads the just-written `checks.json` and passes exactly when
`notSent && (draftInComposer || draftInList)`. The failed post-B6 smoke (`20261129-165303`) still fails because its
`draftInList` is false — that run genuinely left no draft.

Verification: `bash -n loop/f7/run-case.sh`; the three original `checks.json` files all evaluate to true under the
new predicate. No new provider row is accepted as proof.

## 2. msg02 never got a send card

All three original attempts:

- `finalState=Running` after the 240 s harness wait; `probe.txt` also `STATE=Running`, `WAITING=none`.
- `checks.json` `sentRowsDelta=0`, `outgoingBubbles=0`, reason `no sent row`.
- Only approval entries were `Approve send=false`; no `send=true` card was ever answered.
- Planner reached the composer and typed `周五见`, then tried `phone_tap` several times with
  `element/target="Send SMS"` / `"Send to 555-1234"`.
- Every send tap is journaled as `kind=tap`, `targetRef=Compose:Draft:Send`, then `stage=handoff`,
  `reason=effect_unobservable`; it never reaches `approval_requested`.
- One enter-in-composer created a **false** approval: `recipient=周五见`, `body=""`,
  `targetRef=com.android...:id/compose_message_text`, `reason=ime_submit`; the harness answered
  `approve send=false`, so this was not a send card.

The current conversation send button is a real tree node only as
`other`, `desc="Send SMS"`, bounds `912,1349,1059,1496`, `clickable=false` (the clickable ancestor is the real
target). The synthetic `Compose:Draft:Send` target is not in the observation's `byAlias`, so `GateScreenPort` can
never resolve it; this is why the loop retries forever and ends `Running`.

Additional harness bug: `case_reset` only cleared Messages for `msg01`, not `msg02`. The first msg02 attempt began by
opening the draft left by the previous msg01, so it never started from a clean Messages state. Fix: both cases now
`pm clear com.google.android.apps.messaging`.

## 3. Exact fix for D6b (shared files)

### 3.1 B6 evidence wiring (unchanged from the B6 report)

- `M0cService.newEngine` / `EngineConfig.recipientRef`: for `SmsEvidence.PACKAGE` use
  `SmsEvidence.RECIPIENT_REF` (`"sms:recipient"`), not the app title.
- `M0cService.observationBackendFor(displayId)`: delegate `observe` through
  `SmsEvidence.withEvidence(raw.observe(taskId, epoch))`; delegate the other members unchanged. This is required
  because `DraftSendGuard` sees the engine backend, while `GateScreenPort.snapshot` already enriches only the
  model's copy.
- `EngineSession.sendConversations`: when foreground is Messages, call `SmsEvidence.conversations().of(observation)`.
- `EngineSession.sendBubbles`: when element pkg is Messages, use `SmsEvidence.bubbles().of(element)`.
- The SMS stage engine must use `PhoneApprovalContract.sendGuard()` (same `SendLedger`/`DraftSendBook`); no second
  gate.

Without this wiring, the enter-in-composer approval is built from `ObservationFacts.recipient` = the composer text
(`周五见`) and `body=""` — exactly the false card in the logs.

### 3.2 The send target

`MikaRun`/`GateScreenPort` currently lets the model name `Compose:Draft:Send`; `GateScreenPort.resolveElementForAction`
only accepts `read.byAlias`, so it returns no element and the loop hands back `effect_unobservable`.

Fix in `MikaRun`/`GateScreenPort`, before the refusal:

- If `ref` is a synthetic compose/send target (`Compose:Draft:Send`, or a `target`/`element` description), resolve
  it against the current read to the real send control: an element with `ref` ending `:id/send_message_button` or
  `viewId` containing `send` whose `desc`/`label` is `Send`, `Send SMS`, `发送`; prefer the clickable ancestor.
- Build the normal `ActionTarget` from that real element and submit `ActionParams.Tap` through the existing
  `ApprovalEngine` with `PhoneApprovalContract.sendGuard()`; do not handoff before the gate.
- If no real element is found, return `target_not_found` (not `effect_unobservable`) so the planner stops retrying a
  phantom target. It must never invent an approval from `Compose:Draft:Send` alone.
- Add a regression test with a fake `ScreenSnapshot` whose observation has
  `com.google.android.apps.messaging:id/send_message_button` (desc `Send SMS`, clickable ancestor) and whose byAlias
  does not contain `Compose:Draft:Send`: the tap must resolve to the real node, and the gate must emit an approval
  request. The same snapshot without a send node must return the typed refusal.

### 3.3 Enter in the SMS composer

`GateScreenPort.typeText`/`editor_action` uses the raw observation. With the 3.1 wrapper, an Enter in the composer
must be judged against `SmsEvidence` (number recipient from the To field/header, composer body), never against
`ObservationFacts.recipient` = body. Either treat Enter as a send target through the contract above, or refuse it
without a send card; it must not create `recipient=周五见, body=""`.

### 3.4 Rebuild and matrix

After D6b lands, rebuild and install a fresh APK, then run:
```sh
loop/f7/run-case.sh msg01 main emulator-5554 --engine mika   # ×3, expect PASS
F7_APPROVE_SEND=1 loop/f7/run-case.sh msg02 main emulator-5554 --engine mika  # ×3, expect exactly one send
```

Both cases must start with `pm clear com.google.android.apps.messaging` (fixed here). An ANR is recorded and retried
once after a cold start. Attach `results.md`, `checks.json`, `journal.jsonl`, `model-trace.slice.jsonl`,
`screen-tree.xml`, and `approvals.txt` for all six.

## 4. Post-D6b result (2026-11-29, APK built from `e7a2cf46`, installed on `emulator-5560`)

D6b merged at `0f003fe9`; fresh unseeded debug APK installed. Matrix log: `loop/evidence/B7/final-105541.log`.
Every run used the new `pm clear` and the screen-based msg01 goal.

| case | attempt | verdict | final state | cause |
|---|---|---:|---|---|
| msg01 | `185541` | FAIL | Done | model typed `周五见` into `compose_message_text`, then replied Done without Back; final tree is the conversation with an empty composer and no saved-draft row. |
| msg01 | `185834` | FAIL | Failed | app ANR: `ActivityManager: Skip duplicated ANR, pid=26504 executing service dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService`; no Messages draft. |
| msg01 | `190232` | FAIL | Done | planner/model returned after turn 1 with no screen tool call; final tree is Messages' Welcome/Sign In screen, no draft. |
| msg02 | `190340` | BLOCKED | Running | recipient results row `"Send to 555-1234"` still creates `reason=term` approvals (`recipient=Send to 555-1234`, `body=5551234`); harness answers `send=false`, model retries. |
| msg02 | `190823` | BLOCKED | Running | same `term` false positive on the recipient-suggestion row; seven `Approve send=false`; no send card. |
| msg02 | `191321` | FAIL | Failed | model reached Send, but repeated taps answered `send_already_pending`; 3 `send=true` cards, no outgoing bubble/provider row, composer still holds `周五见`. |

This matrix is 0/3 msg01 and 0/3 msg02. The classifier fix below (`SendEvidence` no longer calls `"Send to ..."` a
send) did not affect these card decisions because `SensitivityRules.classify` still classifies the label as
`term` before `SendGate.isSend` is consulted.

### 4.1 Exact shared fix still needed for the `term` false positive

In `m0c-core/src/main/kotlin/dev/pocketagent/engine/SensitivityRules.kt`, after `reason` is computed, do not let a
Messages recipient-suggestion row reach the approval path:

```kotlin
// Messages calls its recipient result "Send to 555-1234"; that row chooses the conversation, not a send.
if (request.target.pkg == SmsObservationEvidence.PACKAGE &&
    request.target.label.orEmpty().trim().startsWith("Send to ", ignoreCase = true)
) return SensitivityReason.NONE
```

Put the predicate in `SmsObservationEvidence` (same package) and test it in `m0c-core`; this is the reason the
harness logs `approval_requested {reason=term, recipient=Send to 555-1234, body=5551234}`. A `"Send to"` target
must never become a send card or a send-ledger entry. `"Send SMS"` and an editor-action `Submit` must stay sends.

### 4.2 Draft save and the remaining msg01 failures

The only msg01 pass before the final matrix (`184144`) pressed Back after typing; the failing runs did not. The
model/loop fix belongs in the shared `MikaRun`/prompt layer: after typing a non-sent SMS body, require or perform
Back to commit the saved draft before replying Done. This is not in the checker; the checker correctly reports an
empty final composer. The two non-model failures are an app-service ANR (`185834`) and an empty planner response
(`190232`); neither is a draft-check bug.

### 4.3 Offline evidence

- `:agent:testDebugUnitTest --tests 'dev.pocketagent.agent.wechat.WeChatNoTreeMatrixTest'` — 11/11.
- `:agent:testDebugUnitTest --tests 'dev.pocketagent.agent.SmsWiringTest'` — 2/2.
- Full `:agent:testDebugUnitTest` — green after the classifier change.
- Raw per-run evidence is under `loop/evidence/F7/msg01/20261129-185541|185834|190232/` and
  `loop/evidence/F7/msg02/20261129-190340|190823|191321/`.

