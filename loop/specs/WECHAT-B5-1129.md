# B5 no-tree WeChat matrix (offline)

Base: `37chengshan/vivo-int` @ `21405fa9` (includes B4 `01d6aac5cf`). B5 is a matrix of production seams, not a
second loop: `OcrObservation` → `WeChatConversation` → `DraftSendGuard`/`SendEvidence` → `CrossAppSendStage`/
`PendingSendRecovery`.

## What changed

- `OcrObservation` joins **all** bottom-area draft lines into one `ocrInput` (a long draft wraps), keeps every OCR
  line as a `TEXT` row with pixel bounds, and tags the left/right message rows with `chatEvidence`
  (`in:`/`out:`) from their alignment. A bubble spanning the middle stays Unknown.
- `WeChatConversation.read()` no longer requires the input box for a post-send read; `sendable()` requires it
  before a card. A page with two title rows is `Ambiguous` even when both copy the same words.
- `SendEvidence.classifyPostSend` accepts a missing OCR input after a send as an **empty box**, but still requires
  a new outgoing bubble: an empty box alone is `Unknown`, never `Delivered`.
- `WeChatNoTreeMatrixTest` is the no-tree fixture: title, inbound/outbound bubbles, wrapped draft, send label.

## Matrix and the four false shortcuts

| Case | Seam | What it proves |
|---|---|---|
| cleared box, no new outgoing bubble | `SendEvidence.classifyPostSend` | empty input is not a receipt → `Unknown` |
| new outgoing bubble + cleared box | same | delivery needs both halves → `Delivered` |
| duplicate same-text bubbles | same | delivery is not a replay count; one send is not two |
| long wrapped draft | `OcrObservation` + `WeChatConversation` | lines join into the approved body; still sendable |
| two title rows, same words | `WeChatConversation` + `DraftSendGuard` | title-only ambiguity → `AmbiguousConversation`, no card |
| title-only SMS-shaped page | `DraftSendGuard` + `ConversationReader.ByRef` | a title alone is not an identity; no card |
| OCR title ref bound / changed | `DraftSendGuard.onApprovalSnapshot/check` | card binds `ocr:title`; another title is `WrongConversation` |
| coordinate point on 发送 | `SendEvidence.isSendClass` + `SensitivityRules` | a coordinate tap is classed as the send word, not waved through |
| cross-app draft | `CrossAppSendStage.decide` with OCR reader | planned recipient must equal the OCR title |
| durable reservation across a fresh ledger | `PendingSendRecovery` | B4's reservation still blocks |

The keyboard-change test moves the lower OCR rows and re-reads the same joined body; it is a geometry check, not
a device IME test.

## Commands (green)

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest \
  --tests 'dev.pocketagent.agent.wechat.*' \
  --tests 'dev.pocketagent.agent.mika.OcrObservationTest' \
  --tests 'dev.pocketagent.agent.crossapp.WeChatConversationTest' \
  --tests 'dev.pocketagent.agent.crossapp.PendingSendRecoveryTest' \
  -Pmiodo.unseeded --offline
```

## Wiring / untested

`EngineSession.sendBubbles` already reads `chatEvidence`; the OCR adapter supplies `in:`/`out:` there, so no
shared-file edit is needed for bubble direction. `GateScreenPort.enrich`/`MikaRun` must keep passing the OCR
observation (already merged B1-B3).

Real vivo: long draft wrapping, right/left alignment, phone keyboard resizing, and the exact outgoing-bubble
direction on WeChat 8.0.80 are unverified. SMS: there is no production SMS send action in this repo; the SMS
shaped fixture proves only that title-only evidence is refused. A real API-37 SMSREAD01/SMSSEND01 run is BLOCKED
until the coordinator supplies an SMS action port/target; do not mark it passed.
