# T5-FIX-4 C3 — mutation → response 测量

日期：2026-11-16；设备：`emulator-5556`（xiaopiao-phone-3，API 37 emulator，swiftshader）。
Candidate 当前 working tree；脚本 `m0c/e2e/c3_samples.py`；原始数据 `m0c/e2e/c3-results.json`。

## 方法

- 场景 `A08-c3`：普通安全动作（`id/safe_send`，label 继续），没有认证/PIN。
- `after-final-held` = 最终观察完成后、gate admission 前。此时注入：
  - `text`：`SET_INPUT` 改正文；
  - `geometry`：`MOVE_SEND` 移动发送控件并留 decoy；
  - `ime`：`mark-c3` 后 `input keyevent 4` 收起 IME。
- `load`：注入前向 service main looper 投递 200 ms busy runnable（`busy-main`），再注入。
- 每族 normal/load 各 30 samples；所有时钟用 `SystemClock.elapsedRealtimeNanos()`。
- `mutationNanos` 来自 target 的 `mutation.jsonl`（SET_INPUT/MOVE_SEND）或 service `c3-mark`（IME）；service 记录 event received/published、admission、API entry/ack、snapshot。

## 结果（p50 / p95 / max, ms）

| family / load | n | mutation→callback | callback→publish | publish→admission | admission→API | API→ack | mutation→ack |
|---|---:|---|---|---|---|---|---|
| text / normal | 30 | 75.9 / 111.1 / 118.5 | 0.0 / 2.1 / 20.7 | 121.4 / 138.3 / 157.3 | 0.3 / 1.2 / 2.8 | 65.7 / 78.5 / 87.5 | 268.5 / 284.1 / 327.6 |
| text / load | 30 | 138.0 / 156.0 / 166.6 | 0.0 / 0.2 / 0.7 | 59.9 / 75.5 / 76.1 | 0.3 / 1.1 / 1.3 | 65.3 / 79.4 / 81.8 | 264.8 / 282.8 / 284.9 |
| geometry / normal | 30 | 56.2 / 66.2 / 69.4 | 0.0 / 2.0 / 4.4 | 163.7 / 194.2 / 222.6 | 0.2 / 4.9 / 18.6 | 69.9 / 83.6 / 87.2 | 294.8 / 322.1 / 362.1 |
| geometry / load | 30 | 130.5 / 135.6 / 139.0 | 0.0 / 0.0 / 0.0 | 89.5 / 117.6 / 126.5 | 0.2 / 1.0 / 1.2 | 66.9 / 74.2 / 74.7 | 285.4 / 316.5 / 321.4 |
| ime / normal | 30 | 205.3 / 277.6 / 280.9 | 0.0 / 0.1 / 0.2 | 182.2 / 233.4 / 240.0 | 0.2 / 0.6 / 7.3 | 68.7 / 87.9 / 89.3 | 457.6 / 539.5 / 581.0 |
| ime / load | 30 | 201.5 / 271.0 / 303.1 | 0.0 / 0.1 / 0.7 | 183.0 / 214.8 / 220.8 | 0.2 / 1.1 / 2.2 | 68.2 / 87.7 / 99.5 | 457.0 / 502.6 / 505.7 |

## 缺失事件 / timeout

- `snapshot`: **0 / 180**。注入点在最后一次快照之后、admission 之前，因此本组所有样本都没有新的 snapshot；这是注入点语义造成的 censored，不是采集丢了。要覆盖 snapshot 阶段，需要把 mutation 提前到 prep/上次快照前（另一个注入点）；这次没有把它伪装成已测。
- `admission/API/ack`: 180 / 180 有值；`flow-end`: 180 / 180；`error`: 0。
- 没有 timeout 样本；safe action 全部走完，没有敏感发送。

## 解释

- callback 已是服务主线程收到事件；publication 与 callback 的差通常 < 0.2 ms，说明 publish 不是主要成本。
- `ime` 的 mutation→callback p50 约 200 ms，明显高于 text（约 76 ms）和 geometry（约 56 ms），键盘收起带来额外窗口事件/配置路径。
- load 对 text/geometry 的 callback 有明显抬高（约 +60~75 ms p50），但 admission 之后基本回到同一量级；IME 本身已慢，load 的额外影响被淹没。
- C3 证明 mutation 被 observer 看到并进入决定路径；这次是 safe action，admission 后仍会执行，因此“mutation 被看到”不等于“mutation 一定导致拒绝”：只有会被 digest/identity 校验的动作才会 abort。
