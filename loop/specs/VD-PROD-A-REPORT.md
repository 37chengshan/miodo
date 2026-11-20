# VD-PROD-A 报告

分支 `vd/prod-a`，工作区 `/tmp/pa-prod-a`，基线 `31895a7`。

## 1. 信任模型（替代 pin）

`0600b78` + 审读修订。pin 整体删除：配对证书 ≠ 连接端口证书，且关开无线调试后两者都变
（主控已证：peer `6ff21bb5…` / pinned `57dad01c…` / 重开后又变 `83d58036…`），所以钉死任何
一张叶证书都永远连不上。

现在两步：

1. **地址**：`LocalAdbEndpoints.requireVerifiedEndpoint` 只查 loopback，非 loopback 在发任何字节前拒绝。
   「无锚」不再抛异常——它只是「还没证明」。
2. **shell 证明**：握手记录对端叶证书 sha256（`PeerCertificate.leafOf(ssl.session)`，无状态）。
   等于本进程已证明的 hash → 直接过；否则在**这条连接**上（`localId=2` 独立通道）执行
   `am broadcast -a dev.pocketagent.SHELL_PROOF -n <包>/dev.pocketagent.m0c.ShellProofReceiver --es n <nonce>`。
   `ShellProofReceiver` 在 main manifest，exported + `android:permission="android.permission.DUMP"`，
   收到与当前一次性 nonce 相等才算证明（≤5s 有效、用一次即作废、码不落日志、不落盘），
   证明后把 hash 记内存（`LocalAdbEndpoints.markProven`）。

理由同 spec：第三方 App 拿不到 DUMP，伪监听者发不出这个广播；TCP 中转到真 adbd 无害，TLS 终止在 adbd。

`Pairing.pair` 不再 pin，也不因读不到对端证书失败——配对身份由 SPAKE2 + 导出密钥材料绑定，
证书对它不承载任何信息。

## 2. armPairingTransport

| 规则 | 实现 | 测试 |
|---|---|---|
| 主线程调用直接 false 并记录 | `ArmPolicy.isMainThread(myLooper, mainLooper)` → `reason=main_thread` | `ArmPolicyTest.theMainThreadIsRecognisedByItsLooperNotByItsName` |
| 端口：先 mDNS 再扫描 | `MdnsAdbFinder.findLivePort`：host 必须是本机网卡地址（或 loopback）**且** 127.0.0.1:port 真有人监听，再过 STLS 探测；失败回落 `AdbPortScanner.discover` | 设备腿 |
| 有界重试 3×2s | `ArmPolicy.retrying(ATTEMPTS=3, BACKOFF_MS=2000)` | `aFailureIsRetriedUpToThreeTimesAndThenGivenUpOn`、`theFirstSuccessEndsTheRetries`、`anAttemptThatThrowsIsAFailedAttemptNotACrash` |
| 成功判据 `id` 含 `uid=2000(shell)` | `ArmPolicy.isShellIdentity`；arm 只在这一条上置 `shellTransport` | `onlyUid2000IsAShell` |

顺带修：`vd-register` 调试命令原来在 Main 上直接 arm（正是 spec 记的某次 ANR），现在在自己的线程里。

## 3. pushFile 分块

`ChunkedPush.write`：先截断一次，再按 3 KiB（base64 后 4 KiB）分块 append，最后 `wc -c` 核对，
不符即抛错。两个 transport（`PairingShellTransport` 与 `AdbShellTransport`）共用它。
改动前是「整个 dex 一个 echo 参数」，超过命令行上限 → 半个 dex → helper 以看起来像平台问题的方式失败。

## 4. 生产建屏

`TaskDisplay` 是唯一的建屏实现，`M0cService.taskDisplay(mode)` 是唯一构造点：

- `Foreground`：不建屏（连 arm 都不试），返回 `OnMain`。
- `Auto`：建屏失败/Auto 无 transport → `FellBackToMain`，任务在主屏跑，任务卡说一句
  （`agent_virtual_fell_back`，中英都有）。
- `VirtualOnly`：失败 → `HandedBack`，任务不跑（`agent_virtual_unavailable`）。
- 顺序：transport（没 arm 就在这里试一次）→ `create` → `register`（失败则 close 并算建屏失败）
  → 之后 launch/观察都在该 display。
- 释放：`EngineSession` 的 `finally` 里调 `releaseDisplayRegardlessOfCancellation`
  （`withContext(NonCancellable)`），覆盖 done/ask/handback/stop/异常；release 本身幂等
  （`AtomicBoolean`），只 unregister + close 一次。
- `DisplaySpec` 取主屏宽高 dpi。

「没有 display 时怎么办」是一个函数：`TaskDisplayStart.unavailable(mode, reason)`，
session 与 device 层都调它，所以 Auto/VirtualOnly 的差别不可能两处不一致。

## 5. vd-selftest

`M0cService.vdSelfTest` 用 `taskDisplay(VirtualOnly)`——**同一个对象**，不是另写一份——然后
`launchOnTaskDisplay` → 读该 display 的窗口 → `am start --Settings`，逐步记 ok，最后 release。
每步单独落 `e2e.jsonl`（`vd-selftest` 事件 + `step/ok/detail`），失败能指到具体一步。

## 6. 测试

| 套件 | 数量 | 结果 |
|---|---:|---|
| `ShellProofTest` | 13 | 全绿 |
| `TaskDisplayTest` | 11 | 全绿 |
| `ChunkedPushTest` | 5 | 全绿 |
| `ArmPolicyTest` | 6 | 全绿 |
| `LocalAdbEndpointsTest` | 5 | 全绿 |
| `EngineDisplayOrderTest` | 5 | 全绿 |
| `DisplayReleaseOnStopTest` | 5 | 全绿 |

`PairingTrustTest`（钉证书）与旧的 pin 断言已删除：它们固定的是一个被证伪的设计。

## 7. 变异

每个变异都在 `AgentTests` 上跑过并确认变红（脚本 `/tmp/mutate-a.sh`）：

| 变异 | 结果 |
|---|---|
| 跳过证明（`verify` 直接 return） | 红 |
| nonce 可重复用（`issued[nonce]` 而非 remove） | 红 |
| nonce 永不过期 | 红 |
| `await` 接受任意 receipt | 红 |
| Foreground 也建屏 | 红 |
| Auto 也 HandedBack | 红 |
| release 不幂等 | 红 |
| register 失败被忽略 | 红 |
| arm 接受任意 uid | 红 |
| arm 无限重试 | 红 |
| arm 接受主线程 | 红 |
| push 不分块 | 红 |
| push 不核对大小 | 红 |
| push 不先截断 | 红 |
| release 不在 finally | 红 |
| VirtualOnly 静默回落 | 红 |
| `unavailable()` 永远回落 | 红 |
| launch 早于建屏 | 红 |
| finally 去掉 `NonCancellable` | 红 |
| proof 恢复可空 | 编译失败（比测试更强） |

## 8. 设备验收（emulator-5560，API 34 userdebug）

证据：`loop/specs/vd-prod/`。

**零、设备腿发现并修掉的三个真 bug（都不在 plan 里，是跑起来才暴露的）**

这三个都不是猜测，是设备上一条一条测出来的，且每个都配了会红的回归测试
（`m0c-lib: ShellStreamLineTest`，变异三条全 caught）：

1. **证明命令和历史命令抢同一条连接**：证明走独立通道 id=2，但和后面真正的命令共用同一个
   TLS 流，两段 `runService` 交错读帧，`id` 读回来的是广播的 `Broadcast completed: result=0`
   → 判成 `not_shell`。改：证明在**自己的连接**上跑（`rawShell`），结果按叶证书摘要绑定。
2. **stdin EOF 被当成停机令**：adbd 关掉子进程 stdin 后 helper 立刻退出，看起来像「没起来」。
   改：helper 对 stdin EOF 只等待，只有 `stop` 或 stdout 断开才结束。
3. **长连接读流的三个缺陷**：`soTimeout=0` 让 `readLine(250)` 永不超时（读卡死）；EOF 丢弃
   缓冲里的半行（`helper-reply=null` 的元凶）；逐字节读会丢行尾（`hi-from-stream` 读成 `h`）。
   改：每次读设 500ms 局部超时、0 视为「暂无数据」、按块读并在 EOF 返回残留行。

**a) pair → arm**

| 检查 | 结果 |
|---|---|
| `transport-arm` 首轮（证明修好前） | `ok=false reason=not_shell` — 上面 bug 1 |
| `transport-arm`（修好后，扫描） | **`ok=true port=39499`** |
| `transport-arm`（修好后，mDNS） | **`ok=true port=39499`**，`adb-port source=mdns` |
| 判据 | `id` 返回 `uid=2000(shell)`；adbd 侧 `Handshake succeeded` + `adbd_tls_verify_cert: auth not required` |

配对本身（系统「使用配对码配对设备」弹窗）**在这台 AVD 上不可用**：该 userdebug 镜像的
Developer options 被产品裁剪，没有 Wireless debugging 入口，配对端口因此从未开启；我用
`am start` / 组件名 / 设置搜索三种方式都确认了入口不存在。所以 a 的「重新 pair」一段没跑，
但 arm 的**信任链**（无 pin、证明通过才建立 shell）在设备上完整验证了。这一点需要主控裁决：
要么换一台带开发者选项的镜像，要么用 B 分支的 `VdPairing.beginPairing`（它的配对服务是
我们自己的 FGS，不依赖系统弹窗）。

**b) vd-selftest**（`loop/specs/vd-prod/vd-selftest.txt`）

```
create ok=true display=12 lease=lease-task-dis-1795147237647-1
launch ok=true com.android.settings/.Settings
observe ok=true display=12 appWindows=1 resumed=com.android.settings
am-start-settings ok=true
release ok=true anyVirtualDisplay=false
```
`display=12 ≠ 0`，且建屏由第 4 条同一段代码完成（`TaskDisplay`）。

**c) ReplayDisplayPlanner 任务**（`loop/specs/vd-prod/task-display-lifecycle.txt`）

```
task-display ok display=13 lease=lease-task-dis-1795147349721-1
EngineSession: target-launch-decision service=true display=13 anyVd=true pkg=com.android.settings
task-display released display=13
之后：type VIRTUAL count=0，helper procs=0，display 13 present=0
```

**d) 期间点停止**（主控要求）

```
display up (poll 2): virtual=3
task-display released display=17
之后：virtual after stop=0，helper after stop=0
```

