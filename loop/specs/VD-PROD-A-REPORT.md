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


## 9. 孤儿 helper（主控后续，两条都做）

背景：helper 现在 stdin EOF 只等待（那是「helper 什么都没说」的修法），于是 App 被杀时永远等不到
`stop`，VD 和 helper 会孤儿化。

**防线 1 — helper 自己发现主人不在了**（`Main.java`）
- 所有协议输出收口到 `emit()`：一次 `println` + `flush` + `System.out.checkError()`，写失败即
  `outputBroken = true`，因为「写不出去」就是连接没了。
- 每 1 秒写一行 `HB <displayId>`；心跳写失败 → `releaseOwnedDisplay()` + `Runtime.halt(3)`。没有命令
  在飞的时候也能发现断开，这正是原来发现不了的场景。
- `ownedDisplay` 单点持有，`stop`/心跳/异常三条路径都走同一个 release。
- 协议侧：`HB <id>` 解析为 `Reply.Heartbeat`，`readReply` 跳过它 —— 否则一次 `frame` 或 `stop`
  会被心跳应答（后者会让 teardown 白等一个超时）。畸形 `HB` 是 `Failed`，不是 `Unexpected`。

**防线 2 — 新任务自己清场**（`OrphanReaper` + `TaskDisplay.reap`）
- arm 成功之后、`create` 之前执行（更早没有 shell，更晚已经在抢同一个槽位）。
- 只杀 `app_process / com.pocketagent.helper.Main`；只认我们自己 `pa-lease-` 前缀的 display。
- 清理失败只记日志，绝不让它成为任务起不来的原因。
- 计数用 `grep -c 'app_process / [c]om...'`：设备上 `ps | grep -c` 会数到 grep 和 sh 自己，
  干净的环境报 `remaining=2`（实机踩到并修掉）。

**设备验证**（`loop/specs/vd-prod/orphan-reap.txt`）

| 防线 | 场景 | 结果 |
|---|---|---|
| 1 | selftest 建屏后 `am force-stop` | t=1s helper=2 virtual=3 → **t=2s virtual=0** → **t=3s helper=0**，5s 内达标 |
| 2 | 手工埋一个孤儿（helpers=2 virtual=3）后跑一次任务 | `helper-reap killed=true remaining=0`，随后 `create ok=true display=23` |

**新增测试**：`HelperOrphanTest`（11 条，含心跳解析、只杀自己人、清理顺序、清理失败不致任务失败、
心跳不会被当成命令应答）。变异 4 条全 caught：心跳当应答、清理挪到 create 之后、`pkill` 匹配放宽到
`helper`、清理失败直接抛。计数那次是实机发现后补的测试（`theCountItselfDoesNotMatchTheCountingProcess`）。

**四模块**：agent 504 / appui 306 / m0c-core 218 / m0c-lib 43，全绿（`--rerun-tasks`）。

## 10. 虚拟屏的 task 不得落到主屏（主控发现的回归）

现象：release 之后 Settings 的 task 被系统迁移到 display 0，直接盖住用户前台
（topResumedActivity=com.android.settings/.SubSettings on Display #0）。

**两道防线，各自独立可证**

1. **建屏时带 `DESTROY_CONTENT_ON_REMOVAL`**（helper，`1 << 8`，隐藏 flag，shell 身份可用）。
   设备实测 `flags=65793 = 0x10101`（PUBLIC | STEAL_TOP_FOCUS_DISABLED | DESTROY_CONTENT_ON_REMOVAL）。
   这是**唯一**能覆盖「App 被杀、没人能执行清理」的防线，所以它必须存在，不能只靠第 2 条。
2. **release 之前先移除该屏的 task**（`DisplayTaskRemoval`，经已证明的 shell 跑
   `cmd activity stack list` → `cmd activity stack remove <id>`）。顺序是硬要求：display 一旦
   unregister/close，平台已经决定了 task 去哪，再 remove 就是打向一个不存在的屏。

**guard**：`removeAllOn(0)` 直接返回 `refused_main_display`，一行命令都不跑——清理逻辑里
绝不能存在「删掉用户正在看的东西」这条路径。解析只认 `RootTask id=` 行（子 `taskId=` 行重复父 id，
当成独立 task 会多删一次）。

**设备验证**（`loop/specs/vd-prod/destroy-content.txt`，API 35，adbd 一直是 shell，未 root）

| 路径 | 结果 |
|---|---|
| 正常结束（replay `tap:Network` → done） | `display-tasks-release display=6 removed=1 tasks=[51]` → `released` → d0 top = **Miodo**，focus = Miodo，Settings 窗口 `isVisible=false`，virtual=0 helper=0 |
| 心跳断（display 活着时 `am force-stop`） | kill 时 virtual=3 helper=2 → t=2s virtual=0 → t=3s helper=0；全程 d0 top = 用户原来的 **Chrome**，Settings 从未出现 |

**过程中新增测试 / 修的自己的 bug**
- 新增 `DisplayTaskRemovalTest`（13 条）：解析、主屏拒绝、`Error:` 不算删除、列表读失败要报告、
  release 顺序、幂等、Foreground 不清理。
- 设备上抓到我自己引入的回归：把 flag 日志写成裸 stdout 行后，`readReply` 把它当成回复 →
  `create` 判 HELPER_UNSUPPORTED。改为 `NOTE ...` + 协议里 `Reply.Note`，reader 跳过
  （`HelperOrphanTest.aStartupNoteIsNotMistakenForAReply`、`HelperProtocolTest.aStartupNoteIsItsOwnKindOfLine`）。
- 变异：release 顺序倒置 / 去掉主屏 guard / `Error:` 当成功 → 全 caught；「把子 task 行当 root」
  这条被 `RootTask id=` 前缀与数字校验双重拦住，补了行为级用例
  （`aLineThatIsNotARootTaskNeverBecomesOne`）。

**四模块**：agent 519 / appui 306 / m0c-core 218 / m0c-lib 43，全绿（`--rerun-tasks`）。

## 11. 模型失败不再说成「手机不执行」（主控发现的回归）

现象：真模型路径里 provider 返回 401，Session 报「I stopped: the phone would not carry out the
step」——把模型错误说成手机执行失败，用户无从下手。

**根因**：`planner.next()` 抛出的异常没有被 loop 捕获，一路冒到 `EngineSession` 的 `runCatching`，
那里把所有未知异常归成 `LoopHandback.ENGINE`。

**一张表**：`ModelFailure.of(Throwable)`

| 原因 | 判定 | 文案要点 | 有页面 |
|---|---|---|---|
| `KEY` | 401 / 403 | 「模型服务拒绝了这个密钥，去『模型与密钥』检查」 | ✅ |
| `CREDIT` | 402 | 「模型账户余额不足」 | ✅ |
| `RATE` | 429 | 「正在限流，稍后再试」 | — |
| `SERVER` | 5xx | 「模型服务那边出错」 | — |
| `UNREACHABLE` | Timeout / TLS / IOException / Truncated | 「连不上模型服务」 | — |
| `REPLY` | Malformed / Empty | 「回了一句我看不懂的内容」 | — |
| （非模型失败） | 其余 | 仍是 `ENGINE`「手机不肯执行」——对真正的执行/手势失败这是正确的话 | — |

- `Cancelled` **不是**模型失败（被当成 owner 的停止）。
- `AgentLogic.plannerFailureKind` 改为读同一张表：规划期与 loop 期对 401/402/429/5xx 的判断不会分叉。
- 任务卡第一行显示原因（此前固定是「Settings，没完成」）；原因与动作随 `Row.Task` 持久化，
  恢复历史后仍在。
- 动作复用已有导航：`LocalFix` → `fix(Need.Model)` → `SettingsScreen(startAtModel = true)`，
  与设置页/欢迎页用的是同一条路，没有新造页面。

**测试**：`ModelFailureTest` 12 条（每类一条 + 422 之外的边界、取消不算、非模型失败仍走 ENGINE、
规划期与 loop 期一致、中英都有、只有两类带动作）；`ChatHistoryTest` 新增往返一条。
**变异 5 条全 caught**：401 归回执行失败、402 归成 KEY、5xx 归成 RATE、取消归成 UNREACHABLE、
给无页面的原因加动作。

**四模块**：agent 532 / appui 310 / m0c-core 218 / m0c-lib 59，全绿（`--rerun-tasks`，未用 `| tail`）。
注：`appui: RealCallControllerTest.aSpokenConfirmAllowsExactlyOnce` 在全量跑里偶发一次失败，
单独连跑三次全绿，且本分支 diff 未触及 voice 任何文件——是既有的时序 flake，与本改动无关。
