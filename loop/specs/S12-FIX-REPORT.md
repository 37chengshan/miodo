# S12-FIX 报告：配对 trust、connect 超时、helper 存活

分支 `vd/s12-fix`（基于 `audit/vd-s3` `e977ffa`），worktree `/tmp/w-s12fix`。
模拟器 `emulator-5556`（`pa-t5a-clean`，API 34）；5554 是 A 的、5560 是 S4 的，未动。

## 1. 配对握手的 trust（真 bug，已修）

**问题**：`Pairing.pair()` 装的是 `LocalAdbEndpoints.trustManager`（要求已 pin 的 leaf），
但首次配对时 `pinnedLeafSha256` 为 null → 握手必被拒。配对根本走不通。

**修法**（按主控决定）：配对的 TLS 层用新的 `pairingTrustManager`，不做证书 pin —— 服务器身份
由 SPAKE2 + `exportKeyingMaterial` 绑定（配对码错/中间人会在 SPAKE2 阶段失败，早于任何凭证外发）。
配对成功后 `LocalAdbEndpoints.pin(peerLeaf)`，之后的 connect/shell 仍强制 pin。
空链仍拒绝、客户端证书仍拒绝。配对失败路径不 pin。

| 测试 | 断言 |
|---|---|
| `thePairingHandshakeAcceptsACertificateThatIsNotPinnedYet` | 首次握手可过，且**不因此留下 pin** |
| `thePairingHandshakeStillRefusesAnEmptyChain` | 无证书的对端拒绝 |
| `pairingNeverAcceptsAClientCertificate` | 不做双向信任 |
| `afterPairingPinsTheLeafLaterConnectionsRequireIt` | pin 之后换证书 → shell 连接被拒 |
| `aFailedPairingLeavesNoPin` | 配对码错不留下信任 |

变异：把 `pairingTrustManager` 改回复用 pinned-only → **2 个红**。

## 2. connect 超时（已修）

`soTimeout` 只在连上之后生效，所以第二次配对可以无限卡在 `connect()`。
- `Pairing.pair()`：新增 `connectTimeoutMs`（默认 5000），并对非 loopback 主机直接拒绝。
- `AdbShell.shell()` / `openShell()`：connect 上限 `min(timeoutMs, 5000)`，与命令超时分离。
- `AdbPortScanner` 本来就有 connect 超时。

顺带实现 `PairingShellTransport.pushFile`：它原来直接
`throw UnsupportedOperationException`，意味着**产品路径上 helper 永远起不来**。现在按
base64 写入并回读字节数校验。

## 3. helper 存活（真 bug，已修 + 设备证据）

**根因**：`onHelperExited()` 存在但**没有任何 watcher 调用它**；同时 `AdbShellSession.isAlive()`
恒返回 `true`。结果：helper 进程死了，lease 仍以为自己有效，而平台已把 task 迁回 d0。

**修法**：
- `LeaseVirtualDisplayDevice.watchHelper()`：每个 lease 一个守护线程，250ms 轮询
  `session.isAlive()`，一旦为假 → `onHelperExited()` → lease 永久失效。
- `AdbShellSession`：`isAlive()` 改为 `!closed && !ended`，`ended` 在读流出错/EOF 时置位。
- lease 有效性本身仍由 S3 的 `binding_changed → fail-closed` 兜底。

**设备证据**（`loop/specs/vd-s12fix/lifetime-evidence.txt`）：
```
CREATE:  OK display=2 size=1080x2400
INBOX:   am start --display 2 -n .../InboxActivity → Starting
t=1s   helperAlive=True  mDisplayId=2  inbox t297 在 d2
t=30s  helperAlive=True  mDisplayId=2  inbox t297 仍在 d2
t=60s  helperAlive=True  mDisplayId=2  inbox t297 仍在 d2
STOP:  RELEASED     之后 mDisplayId=0
```

**结论**：helper 在 lease 有效期间能一直活着（≥60s），inbox 稳定留在 d2；
「task 走回 d0」是 helper 死掉的结果，不是平台策略。helper 的 stdin 一关就退出，所以传输层
必须持有一条长驻 shell 流（这正是 VD-MB-S12 报告里 FIFO 那条记录的延伸）。

| 测试 | 断言 |
|---|---|
| `aHelperExitKillsTheLeaseWithoutAnyoneAsking` | 流断 → lease 失效，后续 launch 被拒 |
| `aLiveHelperKeepsTheLeaseUsable` | 活着的 helper 不会误杀 lease |

变异：watcher 忽略 `isAlive()` → **1 个红**。

## 测试与构建

`ANDROID_HOME=~/Library/Android/sdk ./gradlew :agent:testDebugUnitTest --offline`

| 套件 | 数量 | 结果 |
|---|---:|---|
| `PairingTrustTest` | 5 | PASS |
| `LeaseHelperLifetimeTest` | 2 | PASS |
| **新增合计** | **7** | **0 fail** |

模拟器：`adb root` 后 `setprop persist.adb.tls_server.enable 1` 成功，`service.adb.tls.port=34089`。

## 未做 / 未验

- **真机配对未验**：模拟器上 TLS 服务是用 root 打开的；真机 API 37 的配对流程（要 tt 在场）没测。
- **配对码错的端到端反例**：单测覆盖了「握手不 pin」，但没有在设备上真的用错码跑一次 SPAKE2
  失败路径（需要真机无线调试）。
- **60fps 解码侧**仍不在本分支（与 VD-MB-S12 报告一致）。
