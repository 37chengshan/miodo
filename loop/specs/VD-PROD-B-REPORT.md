# VD-PROD-B 报告

分支 `vd/prod-b`，基线 `t10/integrate 31895a7`。只做 B 的 5 条（真实现 / 接口 / 配对前台服务 / 文案 / 接线）；
`discover`、`armPairingTransport`、信任模型的「已证明 hash」由 A 负责，**没有动**（按主控 2026-11-19 的界定）。

## 1. 做了什么

| 条目 | 实现 |
|---|---|
| 真 `WirelessDebugging` | `display/PairingWirelessDebugging.kt`：state 由这一处决定（`Unpaired / Pairing / Connecting / Ready / Disconnected(reason) / AuthorizationRevoked`）；`reconnect` 后台 arm；`forget` 删钥匙 + 清证明 + `Unpaired` |
| 接口 | `WirelessDebugging` 加 `beginPairing()` / `cancelPairing()`；`FakeWirelessDebugging` 实现成可断言的两个计数 |
| 配对前台服务 | `display/PairingForegroundService.kt` + `display/PairingPortFinder.kt` |
| 接线 | `display/VdPairing.kt`（一处 install，全局一个实例）；`M0cService.onServiceConnected` 在有钥匙时后台 arm 一次；`MainActivity` 赋值 `VdLink.port` |
| 文案 | `res/values` + `res/values-en` 各 20 条，全部走 strings |

### 状态机为什么能被单测

Android 部分（配对服务、通知、mDNS、arm、线程）全部作为构造参数注入，`background` 在测试里同步执行。
所以「码用完就清零」「失败分三种」「forget 清证明」这些行为不需要手机就能证明，也就不会因为「设备上跑一次
看起来没问题」而蒙混过关。

### 三个承载语义的细节

1. **端口随回复 Intent 走**，不放在 service 字段里：主人输码期间进程可能已被回收（Shizuku 同样这么做）。
2. **码只在内存**：`submitCode` 用完立刻 `fill('\u0000')`；不写日志、不进 state、不进通知文案。测试断言零化
   且任何 notice 都不含它。
3. **三种失败三种文案**（码错 / 端口没了 / 其它）：它们需要主人做三件不同的事，合成一句等于没提示。

### FGS 类型为什么选 `shortService`

配对是**用户发起、在通知栏可见、几秒内结束**的任务。`dataSync` 在 Android 14 对「等待一个人」这类时长
不定的前台服务会被拒（后台时尤其），而 `shortService` 的定义正是这种短、可见、用户可中止的工作；超时
（90 s，配对码本身 2 分钟有效）就自己停。

## 2. 设备证据（emulator-5560，leg ①③）

证据目录 `loop/specs/vd-prod/`：

- `b-e2e-transitions.jsonl` — 状态流转与配对/忘记事件（脱敏后的原样记录）
- `b-logcat.txt` — `M0C-VD-PAIR` / `M0C-VD-LINK` / `transport-arm`
- `b-shade-input.png` — 通知栏里输入配对码的那一步

**leg ①：通知栏输码 → 配对**

```
{"from":"none","to":"Unpaired"}
{"from":"Unpaired","to":"Pairing"}
{"from":"Pairing","to":"Connecting"}
{"from":"Connecting","to":"Disconnected(reason=CONNECTION_TIMEOUT)"}
```

```
M0C-VD-PAIR: pairing attempt port=32917
M0C-VD-LINK: pair port=32917 ok=true detail=配对成功，type=1 设备信息=adb-EMULATOR37X2X12X0-HOvo75
M0C-VD-PAIR: pairing attempt finished
transport-arm refused reason=unreachable port=35569 cause=SSLHandshakeException: peer certificate is not the pinned local adbd certificate
```

`files/pairing/` 出现 `pair-key.pem` + `pair-cert.pem`。状态走到 `Connecting` 后因 **pin 不匹配**落到
`Disconnected`——这正是主控说的「pin 已作废、依赖 A」：配对服务的证书 ≠ 连接端口的证书。

**leg ③：forget**

```
{"from":"Disconnected(reason=CONNECTION_TIMEOUT)","to":"Unpaired"}
{"event":"vd-pair-forget","state":"Unpaired"}
```

`files/pairing/` 清空（只剩目录）。

**leg ②（关开无线调试 → reconnect）**：按主控指示标为「依赖 A，合并后主控复跑」，未作为本轮的验收。

## 3. 本轮改到的真实产品缺陷

这两个都不是测试写错，是生产路径本来就是坏的，只有真机跑才看得见：

1. **`Pairing` 从不落盘。** `loadOrCreateIdentity` 生成密钥后只返回、不写文件，而 `credentials()` 的注释
   却写着「handed back exactly what `pair` stored」。后果：配对成功、进程一退就回到未配对——spec 里
   「配对钥匙在 files/pairing」这个前提**根本不存在**。已补 `persistIdentity`：握手用的身份一定是盘上那份。
2. **带 RemoteInput 的 PendingIntent 必须是 `FLAG_MUTABLE`。** 用 `FLAG_IMMUTABLE` 时系统直接
   `Not posted. PendingIntents attached to actions with remote inputs must be mutable`，而且异常抛在
   NsdManager 线程上、**整进程崩**。已改正，并在通知投递处加了 `runCatching`：平台拒绝不该让进程死。

另外两处服务生命周期问题也修了：`submitCode` 增加 `onFinished` 回调（服务要撑到配对真正结束，否则进程
变成可回收的 cached、握手被打断，表现和「码错」一模一样）；service 在 `onStartCommand` 自己 `install`
一次（回复 Intent 可能落在没有 Activity 的全新进程里）。

## 4. 测试

| 模块 | 数量 | 结果 |
|---|---|---|
| `m0c-lib`（本任务新增 22） | 见下 | 全绿 |
| `m0c-core` / `agent` / `appui` | 全量 | 全绿 |

新增：
- `PairingWirelessDebuggingTest`（17）：钥匙在盘上才算已配对、零长文件不算、码用完清零、码不进 notice、
  三种失败分明、cancel/reconnect/forget/revoked/disconnected 各一条、forget 清证明。
- `VdPairingArmTest`（5）：没钥匙不 arm、有钥匙才允许、arm 失败不谎报 Ready、每次 arm 铸新 connection id。
- `PairingNoticeTextTest`（4，appui）：三种失败文案互不相同、每条都有文本且无未填占位符、英文构建不出汉字。

### 变异（每个都变红后还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | 配对成功后不 `armAndPublish()` | `aSuccessfulPairingArmsAndBecomesReady` **红** |
| 2 | 码用完不清零 | `theCodeIsDroppedAfterOneUse` **红** |
| 3 | `forget` 不调 `clearProof` | `forgetClearsTheCertificateProof` **红** |

## 5. 没做到 / 需要主控知道

1. **leg ② 未跑**：关开无线调试后端口会变（本轮实测 35569 → 33629 → 32917 → 34211），重连要靠 A 的
   `discover`（mDNS + 有界重试）。当前 `AdbPortScanner.discover` 先信 `agent` prefs 里的缓存端口，缓存过期就
   连不上——这是 A 的 `armPairingTransport` 路径，我按主控要求没有动。
2. **arm 仍会因 pin 失败**：证书 pin 方案作废（spec 已写明，以后的审查不要再加回来）。Ready 要等 A 的
   信任模型落地。
3. **Composable / 配对页未改**：按 spec 由主控做，`VdLink.port` 已经是一个真实现的单例，页面直接读即可。
4. `appui` 的 `RealCallControllerTest.aSpokenConfirmAllowsExactlyOnce` 在四模块并行满载时偶发红（
   `expected Verifying but was Confirm`），**单跑与重跑均绿**，与本次改动无关（未触碰 voice）。

## 6. FIX1（主控审查 ea7ff9b）

**审查成立，且比我在报告里写的更严重。** 我上一版只在 `credentials()` 里补了落盘，而 `pair()` 在
`identity == null` 时仍走 `loadOrCreateIdentity`（生成后只返回、不写）。后果是：**首次配对用 K1，之后
arm 从空目录生成 K2 并写盘** —— adbd 只授权了 K1，所以这台手机永远连不上，且失败信息是
`SSLV3_ALERT_CERTIFICATE_UNKNOWN`，看起来和「配对码错」一模一样。我的设备证据只证明了「文件存在」，
没证明「就是配对那把」，这是证据设计上的漏洞，不只是代码漏洞。

### 改法（按审查）

抽出 `Pairing.resolvedIdentity(storeDir): Identity`：

- 有盘 → 读；`loadIdentity` 要求**两个文件都在且证书与私钥匹配**，半写状态（崩在两次写之间）视为不存在并清掉，
  而不是半信半疑地复用一半；
- 没有 → 生成后**先原子落盘再返回**（`writeAtomically`：写 `.tmp` 再 rename）；
- `pair()` 与 `credentials()` 都只走它，`credentials()` 不再每次重写。

同时去掉 `persistIdentity` 里原来的 `runCatching`：落盘失败必须当场暴露，否则下一次 arm 会静默换一把钥匙，
把「写不进去」伪装成「配对失败」。存储路径改用 `java.util.Base64`（`android.util.Base64` 在 JVM 测试里是 stub，
而这段是纯文件 I/O，没有理由依赖它）。

合并注意：A 的 `Pairing.kt` 改动只在 pin/trust 部分，本次只动 identity 相关函数，未触碰 `LocalAdbEndpoints`。

### 测试（`PairingIdentityTest`，纯文件，5 条）

| 测试 | 证明 |
|---|---|
| `aFreshDirectoryYieldsOneIdentityAndStoresIt` | 空目录 → 返回值已经在盘上 |
| `theSecondResolveReturnsTheSameKeyNotAFreshOne` | 第二次解析拿到同一公钥（这条正是原 bug） |
| `credentialsAndResolvedIdentityAgree` | shell 要展示的身份 == 配对用的身份，且 `credentials()` 不重写 |
| `aHalfWrittenStoreIsRegeneratedNotHalfTrusted` | 只有 key 没有 cert → 重新生成，不复用一半 |
| `aCertificateForAnotherKeyIsRejected` | cert 与 key 不匹配 → 不发放，且返回值内部自洽 |

**变异**：去掉 `resolvedIdentity` 创建时的 `persistIdentity` → 上面 5 条全红。还原后全绿。

回归：`m0c-core` / `m0c-lib` / `agent` / `appui` 四模块 `--rerun-tasks` 全绿。

## 7. FIX2（主控设备复跑后的三处修正）

### (1) 配对成功后报「超时：配对码只有两分钟」

**根因不是计时器没取消，而是失败原因被写错了。** `armAndPublish()` 把 arm 失败一律记成
`DebugDisconnectReason.CONNECTION_TIMEOUT`，于是「配对成功 → 紧接着 arm 失败」在 UI 上显示成「配对码过期」。
计时器在 `stopSelfCleanly()` 里本来就作废（成功/取消/失败都走它），主控推测的那条不是成因。

改法：新增 `DebugDisconnectReason.LINK_FAILED`（配对没问题，是本 app 没能建起到 adbd 的 shell），
arm 失败、启动时有钥匙但未连上、以及失败/取消后保留上一次已知状态，都用它；`CONNECTION_TIMEOUT` 现在只表示
「配对码真的过期」。appui 的 why 行加 `pair_why_link`（中英），不再复用超时文案。

> 报错原因错，比不报还糟：它让主人去重新生成一个本来没问题的配对码。

### (2) 旧结果通知与新提示并排

`PairingForegroundService.onStartCommand` 在**新一次尝试**（`action == null` 或 `ACTION_RETRY`）时先
`manager.cancel(ID_RESULT)`，清掉上一次的「已解除配对」结果。结果通知用独立 id（4712），永远不会覆盖
主人正在输入的那条提示（4711）。

### (3) 取消按钮复用了结果文案

新增 `vd_pair_cancel_action`（取消配对 / Cancel）给按钮用；`vd_pair_cancelled`（已取消配对 / Pairing
cancelled）只留给结果通知。

### 测试（新增 10 条）

`PairingStateHonestyTest`（m0c-lib，6）：arm 失败不是超时；有钥匙未连上不谎称超时；失败的一次尝试不动已有配对；
三种终态都不报过期；`Ready` 仍能被 `onDisconnected` 推进；从未连上时不编造「刚掉线」。

`PairingNoticeWordingTest`（appui，4）：取消按钮 ≠ 结果文案且足够短；两条新文案中英都存在且英文不含 CJK；
提示 id 4711 与结果 id 4712 不同且 beginPairing 会清旧结果；LINK_FAILED 走 `pair_why_link` 且与超时文案不同。

### 变异

| # | 变异 | 结果 |
|---|---|---|
| 1 | arm 失败改回标 `CONNECTION_TIMEOUT` | `PairingStateHonestyTest` **2 红** |
| 2 | 去掉 beginPairing 里的 `manager.cancel(ID_RESULT)` | `PairingNoticeWordingTest` **1 红** |

回归：四模块 `--rerun-tasks` 全绿，**1021 tests / 0 failures**（m0c-core 218、m0c-lib 42、agent 454、appui 307）。
