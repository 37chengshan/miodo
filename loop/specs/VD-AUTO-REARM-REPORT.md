# VD-AUTO-REARM 报告

分支 `vd/auto-rearm`，基线 `t10/integrate 4b1ea7d`。

## 问题

配对页 `pair_why_link` 的文案承诺「打开无线调试后会自动连上」，但**没有任何触发器**：只有
`svc-connected` 和任务开建屏时才 arm。承诺没有机制，是句假话。

## 实现

### 状态机（`PairingWirelessDebugging`，全注入，JVM 可测）

- `startAutoRearm()` / `stopAutoRearm()`：注册/注销环境观察者，幂等。随 `VdPairing` 生命周期走，不泄漏。
- `canAutoRearm()`：唯一判据 —— **有钥匙** 且 状态为 `Disconnected` / `AuthorizationRevoked`。
- 触发（调试开关 0→1、Wi-Fi `onAvailable`）→ `armWithRetry(3, 2s)`：第一次立即，其后每 2 s 一次，
  一变成 `Ready` 或钥匙消失就停。
- `adb_wifi_enabled` 变 0 → `Disconnected(DEBUGGING_DISABLED)`（不是 `LINK_FAILED`）：主人是故意关的，
  文案要跟原因一致。未配对时不动状态。
- **单飞**：`armAndPublish` 用 `AtomicBoolean` 保证同一时刻只有一次 arm。两个触发器常在 1 秒内同时到，
  并发 arm 会建两个 shell，输的那个还会把 display 注册到赢家名下。
- arm 永远在 `background` 上，主线程不碰。

### Android 侧（`AndroidPairingEnvironment`）

只负责「环境变了」，不做决定：

- `Settings.Global "adb_wifi_enabled"` 的 `ContentObserver`，注册在主 looper（不能在被 shell 构建阻塞的线程上回调）；
- `NetworkCallback` 只要 `TRANSPORT_WIFI`：蜂窝网络起来并不会让 loopback 的 adbd 可达，为它唤醒 arm 等于
  每次换基站都重试一遍；
- 两者打包成一个 `AutoCloseable`，调用方无法只注销其中一个。

## 测试（`PairingAutoRearmTest`，9 条）

注册幂等 + 释放只关一次；开关 0→1 触发一次 arm 并到 `Ready`；**抖动/并发触发只 arm 一次**（真起两条线程）；
无钥匙不 arm；已 `Ready` 不重连；变 0 报 `DEBUGGING_DISABLED`；未配对时变 0 不动；成功即停重试；
失败不谎称在线。另加 `theDecisionItselfRequiresAKeyAndADownLink` 直接钉判据本身。

### 变异

| # | 变异 | 结果 |
|---|---|---|
| 1 | 去掉单飞（`compareAndSet` 改成 `set(true)`） | `aBurstOfTriggersStillArmsOnce` **红** |
| 2 | 去掉「有钥匙」判据 | `theDecisionItselfRequiresAKeyAndADownLink` **红** |
| 3 | 变 0 报 `LINK_FAILED` | `turningWirelessDebuggingOffSaysExactlyThat` **红** |

变异 2 第一次**没红**，值得记录：原来的 `onEnvironmentMayHaveReturned` 里「有钥匙」和「状态为 down」是两条
独立的 early return，而未配对时状态本来就是 `Unpaired`，第二条已经挡掉了 —— 钥匙判断永远不可能被单独观测到。
也就是说它是段**不可证明正确**的冗余代码。改成单一的 `canAutoRearm()` 判据、并补「连接过后钥匙被删、状态仍
像 down」这个用例后，变异才真的变红。测试弱只是表象，实现里有一层永远不会生效的判断才是根因。

## 回归

四模块 `--rerun-tasks` 全绿：**1106 tests / 0 failures**（m0c-core 218、m0c-lib 59、agent 519、appui 310）。

## 未做

设备腿按主控要求不做（此 AVD 会把 `adb_wifi_enabled` 立刻复位为 0），由主控在 vivo 上验。
