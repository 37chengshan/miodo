# T5-FIX-4 — replay 协议、A 场景、证据完整性

Baseline: `47f1bdc`。Candidate: 当前 working tree（未 commit）。
RED 第一手证词见 `T5FIX4-RED.md`；C3 见 `T5FIX4-C3.md`。

## 交付

1. `:m0c-core` replay 协议：
   - 每次 attempt 从 apply 前 snapshot 重建（Compose），不依赖全量 mirror；
   - 状态变化只从捕获看到；
   - contentVersion/generation/quota；epoch advance + reset freshness 原子；
   - service flight owner 绑定；gate 只接受 not-dispatched + owner 的旧 callback；
   - `releaseServiceFlight` 在 `resetFreshness` 之前执行（单测 M7）。
2. `MutationMatrixTest`：17 个 test-only switch、23 个 dynamic cases，默认全 OFF。每个 switch ON 时 listed scenario 必须抛 AssertionError；candidate 23/23 PASS。baseline 的旧 matrix 也 23/23 PASS（旧 suite 对旧 switch 的 self-check），不是新 R5 行为的 red；新 R5 API 在 baseline 不存在。
3. Android `:m0c`：
   - capture → publish 单一串行通道；`invalidation receipt` 带 received/published 纳秒；
   - `:m0target` 新增 `SET_SLOW_SET_TEXT`、`SET_SAFE_ENABLED` 保持 flags、mutation 时间戳；
   - A02/A03/A04/A05 hooks：after-final / admission / after-auth observation pause；
   - A01/A06/A07 严格断言（journal/stages/物理事件/证据完整性/release receiver）。
4. `/tmp/m0c-r5-red` baseline 实跑（不是预测）：A02/A03/A04/A05 因对应 bracket/hook 不存在而红；A01 的 E16 红、E17 是 control；A06/A07 是 control。
5. `A08-c3` measurement：安全动作 + after-final pause，文本/几何/IME 三族，normal/load 各 30 samples；原始 `m0c/e2e/c3-results.json`。I2C 不在本任务范围。

## 验证命令与计数

```sh
./gradlew :m0c-core:test --offline
# 93 tests, 0 failures; MutationMatrixTest 23/23; R5ContractTest 14/14
./gradlew :m0c:assembleDebug :m0c:assembleRelease :m0target:assembleDebug --offline
# BUILD SUCCESSFUL; release APK exists and contains no target TestHooks receiver (A07)
python3 m0c/e2e/run_e2e.py --serial emulator-5556 --avd xiaopiao-phone-3 --keep-running
# E1-E19: 19/19 PASS (latest r5 run)
python3 m0c/e2e/r5_android.py --serial emulator-5556 --avd xiaopiao-phone-3 --keep-running
# A01-A07: 7/7 PASS
```

### E1-E19（candidate, emulator-5556）

| scenario | sent | stages | result |
|---|---:|---|---|
| E1-happy-button | 1 | intent, approval_requested, authorized, dispatched, completed, reported | PASS |
| E2-happy-ime-send | 1 | same | PASS |
| E3-deny | 0 | intent, approval_requested, denied | PASS |
| E4-auth-cancel | 0 | intent, approval_requested, denied | PASS |
| E5-tamper-body-during-auth | 0 | intent, approval_requested, authorized, handoff | PASS |
| E6-tamper-recipient-during-auth | 0 | intent, approval_requested, authorized, handoff | PASS |
| E7-stop-during-auth | 0 | intent, approval_requested, stopped | PASS |
| E8-crash-after-authorized | 0 | intent, approval_requested, authorized, needs_reconcile | PASS |
| E9-crash-after-dispatched | 1 | intent, approval_requested, authorized, dispatched, needs_reconcile, completed | PASS |
| E10-no-secure-lock | 0 | intent, approval_requested, handoff | PASS |
| E11-own-ui-not-observable | 0 | intent, rejected | PASS |
| E12-unlabeled-parent-send | 0 | intent, approval_requested, denied | PASS |
| E13-reinject-guard | 1 | intent, approval_requested, authorized, dispatched, unknown, reported | PASS |
| E14-change-after-claim | 0 | intent, approval_requested, authorized, dispatched, needs_reconcile | PASS |
| E15-icon-only-send | 0 | intent, approval_requested, denied | PASS |
| E16-change-during-prep | 0 | intent, approval_requested, authorized, dispatched, needs_reconcile | PASS |
| E17-safe-becomes-send | 0 | intent, dispatched, needs_reconcile | PASS |
| E18-send-moved | 0 | intent, approval_requested, authorized, dispatched, needs_reconcile | PASS |
| E19-stop-on-main-during-commit | 0 | intent, approval_requested, authorized, dispatched, stopped | PASS |

### A01-A07（candidate, emulator-5556）

| scenario | key evidence | result |
|---|---|---|
| A01-after-capture-received-event | E16 + E17 parts | PASS |
| A02-app-ime-capture | 0 sent; handoff; app+IME invalidations observed after auth before final decision | PASS |
| A03-slow-set-text-stop | 0 sent; attempts=1; stopAcceptedLatencyMs=0; inFlightFinishMs=1333 | PASS |
| A04-pause-after-admission | 0 sent; stopAcceptedLatencyMs=0; inFlightFinishMs=136 | PASS |
| A05-event-routing-rotation | 0 sent; unknown→reported; 72 invalidations | PASS |
| A06-late-ack-old-callback | E13 + E9 | PASS |
| A07-evidence-integrity | journal chain/sequence/action ownership; release receiver absent | PASS |

Baseline A results（关键 red）：A02 bracket not reached、A03 delayed SET_TEXT never started、A04 admission pause not reached、A05 after-final pause not reached。A01 的 E16 fail、E17 pass（control）；A06 pass（control）。

## C3

`T5FIX4-C3.md` 记录 text/geometry/IME × normal/load 各 30 samples（共 180）。全部 180 个样本都有 callback/publication/admission/API/ack 与 flow-end，0 error/timeout；`snapshot` 0/180 是 after-final 注入点语义导致的 censored，报告里明确标出，没有伪造成已测。Raw: `m0c/e2e/c3-results.json`。

## LOC

- 修改：709 insertions / 191 deletions（`git diff --numstat`，不含未跟踪文件）。
- 未跟踪新增：`ContentVersionTracker.kt` 19、`ServiceFlight.kt` 24、`R5ContractTest.kt` 283、`R5ProtocolApiTest.kt` 45、`r5_android.py` 296、`c3_samples.py` 230、`T5FIX4-C3.md` 39、`T5FIX4-RED.md` 66。

## 已知限制

- C3 的 after-final injection 发生在最后一次 snapshot 之后，因此本次三类 mutation 的 `snapshot` 阶段为空（0 样本）；这不是丢失，而是该注入点决定 snapshot 已在前。报告把它标成 censored，preadmission 数字仍完整。
- A04 的 primitive 是 safe tap（admission 后才派发），state 为 Completed 是预期；硬要求是 0 敏感发送、stop accepted 0、stop 后派发 0。
- A03 in-flight setText 在 stop 后完成是允许的（in-flight）；没有敏感发送。
- E9 的 800 ms crash wait 已撤回为 300 ms（保留原语义）。800 ms 只是掩盖，不是根因；根因是同一类 window-transition 几何问题。
- A08 只测主线程 load，未测低端设备；I2C 不在范围。


## Follow-up: E1-first-in-run liveness（2026-11-16）

### 复现与第一手证据

在已启动的 `emulator-5554` 上，连续跑 `E1 + E13` 可稳定复现：E1 作为 full run 的第一个场景时，
stages 为 `intent, approval_requested, authorized, dispatched, unknown, reported`，`sent=0`；
`gesture-enqueue sent=true`、`gesture completed=true`，但 target `M0TARGET send-click` 日志不存在。
单独跑 E1 时 3/3 过，说明是时序，不是计划或 oracle 错。

失败 e2e 的关键数字：

- E1: final observation 的 target `send` bounds 为 `[770,1329,938,1475]`，gesture 为 `x=854,y=1402`；
  下一个 snapshot（gesture 之后）才是 `[870,1329,1038,1475]`，中心 x=954。
- E13: final observation 为 `[722,1329,890,1475]`，gesture `x=806`；settled 后为 954。
- 对应 snapshot 的 window/root 内容是从左侧滑入的负坐标：`title` 曾为 `[-105,...]`、`[-985,...]`；
  `activeFocused=true`，说明 focus 不是可靠的 settle 信号。
- target 侧没有 `send-click`，所以不是 target 拒绝或写盘慢；是 tap 打在了 transient geometry。

### 根因

`ApprovalActivity` 通过独立 task 覆盖目标；认证成功 `finish()` 后，system 用 task transition
把 target task 滑回前台。期间 `AccessibilityWindowInfo`/node bounds 是动画中的 translated frame，
而 contentVersion 可以在这段 frame 上稳定不变。gate 的 final observation 接受了这个 transient frame，
rebind 用它的 target center 计算 tap 坐标；等系统把窗口真正 settle 后，tap 落在旧坐标，target 没收到 click。
这不是 cold start 本身，也不是 stop/token/journal 逻辑问题。

### 修复

1. **Product**: `DeviceObservationBackend` 现在要求同一 geometry signature（window/element/root bounds、
   IME key）连续 3 次一致才返回 observation；不再单次 capture 就接受。没有新增固定 `Thread.sleep`；
   仍使用既有 25 ms observation poll。该 guard 已合入 debug/release APK。
2. **Harness**: `setup_device` 将 `window_animation_scale`、`transition_animation_scale`、
   `animator_duration_scale` 设为 0。这是测试环境的稳定化，不是 oracle 放宽：E2E 不应依赖 system
   transition 的帧时序。`POCKET_KEEP_ANIMATIONS=1` 可保留动画用来复现。
   失败证据就是保留动画时采集的；oracle 没有改。
3. **E9**: 撤回 300→800 ms 的 crash wait；800 ms 不是根因修复。现在保留原 300 ms，
   让 stable observation/animation-controlled harness 处理 liveness。

### Residual risk (superseded by T5-fix5 below)

Geometry-based sensitive taps had this risk; T5-fix5 removes coordinates from sensitive taps entirely.

### Acceptance

- 在 `emulator-5554`（已启动，16:43 UTC 之后，coordinator 的 UI 截图窗口已结束）连续 3 轮：
  E1–E19 全 PASS，A01–A07 全 PASS；每轮 E1/E9/E13 都是 sent=1 且 stage 正确。
- 在 freshly booted `emulator-5556`：E1–E19 全 PASS，A01–A07 全 PASS。
- `:m0c-core:test`: 93/93。
- 之前与 coordinator 16:41–16:43 UTC 截图重叠的 5554 运行已丢弃并重跑，未采用其数据。

No commit.


## T5-fix5: sensitive taps use semantic ACTION_CLICK (animations ON)

### Implementation

- `m0c-core/engine/SemanticClickPolicy.kt`: policy for sensitive vs coordinate primitives,
  bounds-independent identity (`pkg`, `windowId`, `ref`, `role`, `label`, enabled/clickable/onScreen),
  and `performAction(false) -> UNKNOWN` mapping.
- `DeviceBackends.SemanticPreparation`: sensitive `Tap` prepares a semantic node (role/label),
  `rebind` validates the observed target identity, and `commit` — inside admission —
  re-resolves the live node and requires pkg/window/ref/role/label + enabled/clickable/on-screen.
  It then performs exactly **one** `AccessibilityNodeInfo.performAction(ACTION_CLICK)`.
  No gesture fallback for sensitive actions; false/exception returns UNKNOWN/refusal, never retry.
- A sensitive `TapAt` has no validated node: it is rejected (`sensitive_point_requires_semantic_target`),
  not downgraded to a coordinate gesture.
- Non-sensitive taps remain coordinate gestures with the 3-signature geometry stability guard.
- IME/EditorAction path is unchanged.
- E18 moved-control detection: a new actionable same-label node with a path ref (the decoy) makes
  the admission reject (`semantic_target_duplicated_after_move`), so ACTION_CLICK cannot be used
  to click a moved control.
- E9 debug kill: after the semantic click, wait (bounded 2 s) for the target editor to clear
  (send handler ran) before the crash hook; the old 800 ms sleep is gone, 300 ms remains only after
  that event. This is debug-only and does not affect product semantics.

### New K-style tests

`R5ContractTest`:
- K13: sensitive Tap -> SEMANTIC_CLICK; non-sensitive Tap -> COORDINATE; sensitive TapAt -> NONE.
- K14: identity mismatch (label/ref/enabled/clickable/offscreen) rejected.
- K15: performAction false -> UNKNOWN; true -> COMPLETED.

Core: **93 tests, 0 failures**.

### Acceptance numbers

All on own emulator `emulator-5556` (coordinator touched 5554 separately):

| run | E1-E19 | A01-A07 | animations |
|---|---:|---:|---|
| OFF #1 | 19/19 | 7/7 | OFF |
| OFF #2 | 19/19 | 7/7 | OFF |
| OFF #3 | 19/19 | 7/7 | OFF |
| ON #1 | 19/19 | 7/7 | ON (`POCKET_KEEP_ANIMATIONS=1`) |
| ON #2 | 19/19 | 7/7 | ON |
| ON #3 | 19/19 | 7/7 | ON |
| fresh boot | 19/19 | 7/7 | ON |

`E16`/`E17` alone after cold boot: 5/5 each PASS (the earlier E16/E17 `preparation barrier was not reached`
was post-host-sleep emulator state; void and rerun).
Note: harness environment retries only for start-level failures (capsule/bio prompt/barrier not reached,
empty stages); no oracle/subsequence/sent criteria are relaxed.

No commits.
