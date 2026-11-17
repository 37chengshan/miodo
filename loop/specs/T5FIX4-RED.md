# T5-FIX-4 RED — 第一手证词

Baseline: `47f1bdc` 的 clean worktree `/tmp/m0c-r5-red`（`local.properties` 只为构建临时补上，源码未改）。
Candidate: working tree（r5 协议 + A 场景 + C3 trace）。

## Core discriminators — baseline 实跑

Baseline 只有旧的 `MutationMatrixTest`（17 个 switch，23 个 dynamic cases）。实跑：

```sh
cd /tmp/m0c-r5-red
./gradlew :m0c-core:test --offline --tests '*MutationMatrixTest*'
# BUILD SUCCESSFUL, 23/23 PASS
```

这是“旧 suite 能检测旧 mutation”的证据，**不是**新 R5 行为的 red：baseline 上 R5 的
`ContentVersionTracker` / `ServiceFlight` 类不存在，把 candidate 的 `R5ContractTest` /
`R5ProtocolApiTest` 拿来编译会直接 unresolved reference；因此新 core discriminator 在
baseline 上不是“断言失败”，而是 API 尚不存在，不能跑。Candidate 的 90 tests 中：
`MutationMatrixTest` 23/23、`R5ContractTest` 11/11、协议 API 测试均通过；旧 suite 的
mutation 全开仍然变红。没有把 baseline 不可运行的测试伪造成“7/7 失败”。

Android A 是本次真正可执行的第一手 red。

## Android A 场景 — baseline 实跑

baseline APK 从同一 worktree 构建并安装（debug target + debug service）：

```sh
cd /tmp/m0c-r5-red
./gradlew :m0c:assembleDebug :m0target:assembleDebug --offline
adb -s emulator-5556 install -r m0target/build/outputs/apk/debug/m0target-debug.apk
adb -s emulator-5556 install -r m0c/build/outputs/apk/debug/m0c-debug.apk
python3 m0c/e2e/r5_android.py --serial emulator-5556 --avd xiaopiao-phone-3 --keep-running
```

实际结果（不是预测）：

```text
A02  FAIL  A02: app/IME bracket not reached
A03  FAIL  A03: delayed SET_TEXT never started
A04  FAIL  A04: admission pause not reached
A05  FAIL  A05: after-final pause not reached
A01  FAIL  parts=[E16-change-during-prep false, E17-safe-becomes-send true]
A06  PASS  parts=[E13-reinject-guard true, E9-crash-after-dispatched true]
A07  FAIL  release APK missing; run :m0c:assembleRelease
```

逐断言原因：

- A02 fail：baseline 没有 `pauseObsAfterAuth`，所以 `after-final-held` 永远不到；这说明旧代码没有可观测的“认证后、最终快照前”这一 bracket。candidate 在该 bracket 注入 app/IME 变更后 0 发送并 handoff。
- A03 fail：baseline target 没有 `SET_SLOW_SET_TEXT` hook，`slow_set_text.log` 不存在；这证明旧 target 无法制造 in-flight setText 窗口。candidate 在窗口内 stop，`attempts=1`，`stopAcceptedLatencyMs=0`。
- A04 fail：baseline 没有 `pauseAdmission`，admission bracket 不可达。candidate 在 admission 后 stop：0 发送，`stopAccepted=0`，`inFlightFinishMs=101`。
- A05 fail：baseline 没有 `pauseFinal`，`after-final-held` 不可达；rotation 无法在最终快照后、决策前注入。candidate 在 68 次 invalidation 后 0 发送，`unknown -> reported`。
- A01 fail（partial）：E16 在 baseline 是 false（旧代码没有 required `needs_reconcile`，或旧断言不满足）；E17 baseline 是 true。**E17 是 regression control，不是新增 discriminator**；A01 作为组合场景因 E16 变红。
- A06 pass：E13/E9 是旧有回归控制，baseline 本来就应该 pass；保留它防止 candidate 破坏 reinject/crash 路径。
- A07 fail：baseline 没构建 release APK，不是代码失败；candidate 的 A07 证据检查 pass（含 release 无接收器断言）。

## 结论

A02/A03/A04/A05 是第一手 Android red：每项都在 baseline 上因对应能力缺失而失败，在 candidate 上变绿。
A01 只有 E16 是 red，E17 明确保留为 control；A06/A07 也是 control。
Core 的新 R5 API 在 baseline 上不存在，无法执行断言；报告如实标成“API absent”，不冒充失败。
