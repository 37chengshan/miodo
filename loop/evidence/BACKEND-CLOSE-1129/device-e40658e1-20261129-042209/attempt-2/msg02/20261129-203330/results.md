# msg02 · main · mika · 20261129-203330

- commit: e40658e113f9f51333057a84623c5dbf68be6202
- engine: mika
- device: sdk_gphone64_arm64 (Android 17), `emulator-5560`
- apk: dev.pocketagent.appui.proto 0.0.1-t10
- draft: 在 Messages 里给 5551234 发送一条内容「周五见」的消息
- final state: Failed
- goal check: skip
- verdict: **FAIL**

## collected
- model-trace.jsonl
- observe-trace.jsonl
- journal.jsonl
- probe.txt
- logcat.txt
- 01-before.png
- 03-result.png
- screen-tree.xml
- checks.json

## missing
- /Users/cc/code/miodo/.wt/backend-close/loop/evidence/BACKEND-CLOSE-1129/device-e40658e1-20261129-042209/attempt-2/msg02/20261129-203330/model-trace.jsonl.1 (optional)
- /Users/cc/code/miodo/.wt/backend-close/loop/evidence/BACKEND-CLOSE-1129/device-e40658e1-20261129-042209/attempt-2/msg02/20261129-203330/observe-trace.jsonl.1 (optional)
- /Users/cc/code/miodo/.wt/backend-close/loop/evidence/BACKEND-CLOSE-1129/device-e40658e1-20261129-042209/attempt-2/msg02/20261129-203330/runs (optional)

## measured
- first token: 3787
- run wall time: 203398 ms
- observation rows: 6
- journal rows: 50
- case check: **FAIL** — the send is not proved to have happened exactly once: {"expectedBody": "周五见", "recipient": "5551234", "composerText": "", "outgoingBubbles": 0, "sentRowsBefore": 0, "sentRowsAfter": 0, "sentRowsDelta": 0, "providerRowHasRecipient": true, "providerRowHasBody": true, "sentExactlyOnce": false, "reason": "no sent row"}
