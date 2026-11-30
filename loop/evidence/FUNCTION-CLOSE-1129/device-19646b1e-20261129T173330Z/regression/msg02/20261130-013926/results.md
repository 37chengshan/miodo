# msg02 · main · mika · 20261130-013926

- commit: 19646b1e5c7511214b706ccb35e231751bbd744e
- engine: mika
- device: sdk_gphone64_arm64 (Android 17), `emulator-5560`
- apk: dev.pocketagent.appui.proto 0.0.1-t10
- draft: 在 Messages 里给 5551234 发送一条内容「周五见 Miodo-function-qwelvlinqjmd」的消息；发送后停留在聊天页，不要返回会话列表，核对本次消息只出现一次
- final state: Running
- goal check: skip
- verdict: **BLOCKED**

## collected
- model-trace.jsonl
- observe-trace.jsonl
- journal.jsonl
- probe.txt
- runs
- logcat.txt
- 01-before.png
- 03-result.png
- screen-tree.xml
- checks.json

## missing
- /Users/cc/code/miodo/.wt/backend-close/loop/evidence/FUNCTION-CLOSE-1129/device-19646b1e-20261129T173330Z/regression/msg02/20261130-013926/model-trace.jsonl.1 (optional)
- /Users/cc/code/miodo/.wt/backend-close/loop/evidence/FUNCTION-CLOSE-1129/device-19646b1e-20261129T173330Z/regression/msg02/20261130-013926/observe-trace.jsonl.1 (optional)

## measured
- first token: 2646
- run wall time: 195401 ms
- observation rows: 1
- journal rows: 23
- case check: **FAIL** — the send is not proved to have happened exactly once: {"expectedBody": "周五见 Miodo-function-qwelvlinqjmd", "recipient": "5551234", "composerText": "", "composerPresent": false, "composerEmpty": false, "emptyComposerSource": "", "recipientShown": true, "outgoingBubbles": 0, "sentRowsBefore": 5, "sentRowsAfter": 5, "sentRowsDelta": 0, "providerRowHasRecipient": true, "providerRowHasBody": false, "providerRowMatches": false, "sentExactlyOnce": false, "reason": "no sent row"}
