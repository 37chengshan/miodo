# B6 · SMS through the Mika gate, and the one Lane C phone/send contract

Status: offline adapter/tests green (message tree is already `messaging:id` XML ids, so no new OCR parser). Device
runs failed/blocked before the shared wiring was available (details in §5); shared-file wiring below is for the
coordinator. This worker did not edit EngineSession/MikaRun/M0cService/DeviceBackends/TaskTools/manifests.

## 1. Production SMS evidence

`agent/src/main/java/dev/pocketagent/agent/crossapp/SmsEvidence.kt`

- Package `com.google.android.apps.messaging`.
- Recipient is the **To field** (`recipient_text_view`) or the conversation's number/contact header, not its title.
  A phone number ≥5 digits becomes route `conv:sms:<digits>`; a numberless contact name becomes
  `conv:sms:name:<folded>` and is still a contact, never a bare title.
- Message body is the composer (`compose_message_text`/`message_input`), never the To field. The composer is moved
  first because `ObservationFacts.inputElement` takes the first visible editor.
- A synthetic `sms:recipient` `TEXT` row carries the contact/number for `EngineConfig.recipientRef`; the original
  To editor stays for the model. After a send (no composer), the To editor is demoted to TEXT so it cannot be
  read as an empty message body.
- Outgoing/incoming bubble direction is from resource-id (`outgoing/sent`) or left/right alignment; an unknown
  middle bubble never proves delivery.
- `SmsEvidence.conversations()/bubbles()/recipient()` are the production adapters; no title-only route exists.

## 2. One Lane C contract

`agent/src/main/java/dev/pocketagent/agent/crossapp/PhoneApprovalContract.kt`

- `sms(...)` builds the `ActionRequest` for the real send control; the caller submits it through the existing
  `ApprovalEngine` (no second gate).
- `sendGuard()` is the production `DraftSendGuard` over `SmsEvidence` (owner auth, ledger, conversation/bubble
  evidence); `recipientRef(pkg)` is `sms:recipient` only for Messages.
- `other(channel, pkg, target, params, ...)` gives Lane C the same request shape for dial/share; phone/share are
  submitted through the same engine's normal gate.
- No permission or manifest change is needed for SMS via the Messages UI: it is UI + existing telephony
  provider state, not `SmsManager`/`SEND_SMS`.

## 3. Exact shared wiring (coordinator)

`M0cService.newEngine`:
```kotlin
recipientRef = when (stageTarget) {
    WeChatConversation.PACKAGE -> "ocr:title"
    SmsEvidence.PACKAGE -> SmsEvidence.RECIPIENT_REF
    else -> "$stageTarget:id/title"
}
```
`M0cService.observationBackendFor(displayId)` (or the backend passed to `ApprovalEngine`) must delegate `observe`:
```kotlin
ObservationBackend { taskId, epoch ->
    SmsEvidence.withEvidence(raw.observe(taskId, epoch))
}
```
The wrapper must delegate `latestContentVersion`/other members unchanged; only the observation content is enriched.
This is required because `DraftSendGuard` receives the engine's raw observation, while `GateScreenPort` already
enriches only the model's snapshot.

`EngineSession.sendConversations`:
```kotlin
if (ObservationFacts.foregroundPackage(observation) == SmsEvidence.PACKAGE) {
    SmsEvidence.conversations().of(observation)
} else if (foreground == WeChatConversation.PACKAGE) {
    WeChatConversation.read(observation)
} else inboxConversations.of(observation)
```
`EngineSession.sendBubbles`:
```kotlin
BubbleReader { element ->
    if (element.pkg == SmsEvidence.PACKAGE) SmsEvidence.bubbles().of(element)
    else BubbleReader.byEvidence { it.chatEvidence }.of(element)
}
```
The SMS stage engine must use `PhoneApprovalContract.sendGuard()` and the wrapped backend; the existing
`SendLedger.beginDispatch`/`finishSend` rule is unchanged. An owner denial therefore submits zero sends; an
Unknown link-drop remains `Unknown` and blocks a repeat.

## 4. Offline proof

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest \
  --tests 'dev.pocketagent.agent.crossapp.SmsEvidenceTest' \
  --tests 'dev.pocketagent.agent.crossapp.PhoneApprovalContractTest' \
  -Pmiodo.unseeded --offline
```
Covers number-as-recipient, title-only refusal, number/body card binding, no-composer page refusal, outgoing
bubble receipt, cleared-composer-alone Unknown, and the one contract's delegation to the real guard.

## 5. Device matrix

`loop/f7/run-case.sh msg01 main emulator-5554 --engine mika` ×3 and
`F7_APPROVE_SEND=1 loop/f7/run-case.sh msg02 main emulator-5554 --engine mika` ×3, API 37. Raw logs and manifests
are under `loop/evidence/B6/` (and each case's `loop/evidence/F7/<case>/`). A Messages ANR is recorded and retried
once after a cold start; no result is called PASS without its provider/screen checker.

Current (pre-B6-wiring) APK, run log `loop/evidence/B6/runs-20261129-083252.log`:

| case | attempts | result | actual |
|---|---:|---|---|
| msg01 | 3 | FAIL ×3, `check:msg01-draft-missing` | final state Done; no draft on the screen |
| msg02 | 3 | BLOCKED ×3 | final state Running after the harness wait; `sentRowsDelta=0`, no outgoing bubble, no send approval |

`msg02` never reached a send card (`approvals.txt`: `Approve send=false`, `probe: Running`), so its blocked result is
not a proven send failure; it is a planner/loop stall before approval. No `am_anr`/“not responding” line appeared in
the logcat, so there was no Messages ANR to retry; each attempt was already force-stopped before launch.

Post-B6 smoke (one attempt each, rebuilt APK installed at 00:53; `loop/evidence/B6/b6-smoke-085303.log`):

| case | result | actual |
|---|---|---|
| msg01 | FAIL | final state Failed; `recipientShown=true`, `composerText=""`, no saved draft |
| msg02 | BLOCKED | final state Running; two `Approve send=false` entries; no send approval, no outgoing bubble |

This smoke confirms the same pre-wiring loop behavior; it does **not** prove the new SMS adapter, because
`SmsEvidence` is only in the model snapshot (`GateScreenPort`) and not yet in the engine's observation backend,
`sendConversations`, or `sendBubbles`. The six-run matrix and the two smoke runs therefore prove the current
integration's msg01/msg02 behavior and the launch/checker path; they cannot prove the new SMS adapter end to end
until the coordinator applies the wiring above. Do not report them as B6 PASS otherwise.
