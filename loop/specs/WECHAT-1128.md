# WeChat on the vivo: the tree route is closed, the picture route is not

Date: 2026-11-28. Device: V2405A, Android 17, WeChat 8.0.80. Branch: `37chengshan/wechat-ocr-1128`
(base `a64817fe`, the frame lane's inline `frameb64` + `captureBestStillPng` merge).

## The fact, not the guess

WeChat exposes **no accessibility tree at all** on this phone, on the main display or the virtual display:

- our `observe` debug command: `main-capture source=windows windows=com.tencent.mm/674:0* note=ok … observation windows=com.tencent.mm elements=0`;
- `adb uiautomator dump` returns one empty node;
- the service is bound with `flags=83` (`canRetrieveWindowContent`, interactive windows, important views), so
  this is not "our accessibility service is off";
- WeChat has no 无障碍模式 switch on 8.0.80 (tt searched; only 关怀模式, which does not expose the tree).

Mika's own guide says the same: the list and chat pages are self-drawn; on some phones the tree is unusable and
the fallback is **screenshot + OCR + visual coordinates**. The earlier hypothesis "enable WeChat's own accessibility
mode" is false for this version/phone; do not put that sentence on the card.

Conclusion: no XML flag or window API difference can produce nodes here. The fix is the picture path, not another
tree query.

## What was implemented

- **OCR observation (Mika path).** When a Mika run's tree is empty for the foreground app, `OcrObservation` takes
  the current frame from the existing `ScreenObservationMedia` seam (the inline-first `LeaseVirtualDisplayDevice.captureBestStillPng` frame on this
  branch), OCRs it with ML Kit, and builds an `Observation`:
  - one `Element` per recognized line, in **display pixels** (the same space as `TapAt` and the gesture injector);
  - refs are `ocr:*`, the top line is `ocr:title`, the bottom-area line that is not a control is the input;
  - `channel = "ocr"`, `ocrInput` carries the editable bottom line;
  - no second capture path was added.
- **Mika host guard.** An empty tree is now the OCR fallback's input on that run, not an immediate `EmptyTree`.
  If OCR also has no text, the port ends with `WeChatTree` (`微信画面读不到`) and no model turn is spent.
- **Gate.** A tap on an OCR row is submitted as `TapAt` at the row's pixel centre, so `point_not_addressable`
  cannot be the answer. The sensitivity rules see the same OCR words: tapping 「发送」/Send asks for the owner's
  card exactly like a tree send button. Fingerprint approval and the write-ahead ledger are unchanged.
- **Typing.** `ActionParams.SetTextAt` carries a point and the words. The input backend taps that point, puts the
  text on the clipboard, sends PASTE, and the port reads the frame back; `text_not_landed` is returned unless the
  OCR input line shows the written text.
- **Conversation proof.** `WeChatConversation` reads the OCR title and the OCR input: the title must equal the
  named recipient, the draft must be the approved body, and the title ref is bound on the card and re-read at
  dispatch. An unreadable/empty OCR page refuses with `send_wechat_unreadable`; there is no send path without the
  proof. The card still requires the owner's fingerprint.
- **Copy.** `agent_reason_we_chat_tree` and `agent_send_refused_we_chat_unreadable` say the picture is
  unreadable, not that an accessibility mode is off. Mika's WeChat `APP.md` was already in
  `agent/src/main/assets/knowledge/apps/wechat`; no duplicate was added.

## What only the vivo can prove

1. The frame the OCR reads is the WeChat page, not the floating-window chrome or a stale frame (check
   `mika-ocr display=… elements=… title=… input=…`).
2. The title and draft OCR boxes land on the right pixels; a tap on 发送 opens the owner card (not a generic
   `point_not_addressable`), and the card's recipient/body match the chat.
3. The clipboard PASTE lands in WeChat's editor on Android 17 after a coordinate focus tap; `mika-ocr-type
   landed=true` is the read-back proof.
4. The message appears once; after the approval the ledger refuses a retry. A successful send is still
   `Unknown` for delivery unless WeChat gives outgoing-bubble evidence; the app must not claim "delivered"
   without it.
5. Reading/summarising a group chat: scroll and OCR line quality on a real account; no tree means every line
   comes from the picture.

## Logcat lines to grep

```sh
adb logcat -c
adb logcat | grep -E 'M0C.*(mika-ocr|ocr-fallback|vd-observe|frame-inline|mika-guard|mika-end|physical-event|agent-approval|text_not_landed)|MiodoSelfCheck'
```

Expected per attempt:
- `frame-inline` / `vd-observe` — the frame source answered (or named `helper_noframe`, `no_task_device`);
- `ocr-fallback … outcome=…` — the existing fallback's own capture/OCR result;
- `mika-ocr display=… elements=N title=… input=…` — the OCR observation handed to the model;
- `mika-ocr-type display=… landed=true/false characters=N` — the point write's read-back;
- `physical-event … kind=ocr_paste` and `agent-approval … to=… body=…` — the gate saw a send and asked the owner;
- `mika-guard ending=…` / `mika-end … rule=…` — a specific ending, never a silent spin.

## Verification run

`ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest -Pmiodo.unseeded --offline`
(see the worker report; JVM tests cover the OCR shape, pixel bounds, title/draft proof, send sensitivity, point
writes, empty-OCR refusal and the unchanged tree guards).
