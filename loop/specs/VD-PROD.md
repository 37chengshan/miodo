# VD-PROD（主控 2026-11-19 16:50 PST）

目标：真机上**不用电脑**也能走虚拟屏。现在生产路径里没有虚拟屏：配对页没接、pin 设计错、没人建屏。tt 定：配对跟 Shizuku 一样。

## 已证事实（5560，主控，31895a7 之后）
- SPAKE2 配对本身好的：debug `pair` 命令 4/4 `pair ok=true`。
- **pin 方案作废**：配对服务的证书 ≠ adbd 连接端口的证书（peer 6ff21bb5216a / pinned 57dad01c43a7）；关开无线调试后连接证书又变（83d5803662a1）。所以 pin adbd 叶证书永远连不上。**以后的审查不要再把 pin 加回来**。
- pin 只在内存：重装/重启后 `no paired adbd certificate is pinned`。
- arm 在主线程 → NetworkOnMainThreadException（31895a7 已把 debug 命令挪到线程，生产调用也必须离开主线程）。
- 关开无线调试后连接端口会变（32887→34241）；配对后紧接着 arm 出现过一次 no_adb_port。
- 我们自己的无障碍服务能读到配对弹窗（pairing_code / ip_addr），但**不用这个**，按 Shizuku 做。
- 参考：/Users/cc/code/esp32/refs/shizuku（Apache-2.0，b844bc4）：manager/src/main/java/moe/shizuku/manager/adb/{AdbPairingService.kt,AdbMdns.kt,AdbPairingTutorialActivity.kt,AdbKey.kt}。借鉴写法自己写，若照搬代码段则文件头注明出处 + NOTICE 加一行。

## 信任模型（替代 pin）
- 只连 127.0.0.1。
- 每次 TLS 握手记录对端叶证书 sha256。若等于「已证明」的 hash → 通过。否则在**这条连接上**做 shell 证明：执行 `am broadcast -a dev.pocketagent.SHELL_PROOF -n <我们包>/<ShellProofReceiver> --es n <nonce>`，ShellProofReceiver（main manifest，exported，android:permission="android.permission.DUMP"）收到与当前一次性 nonce（≤5s 有效，用一次即作废）相等才算证明；证明后把 hash 记为已证明（内存即可，不落盘）。证明失败 → 关连接、拒绝。
- 理由：第三方 App 拿不到 DUMP，伪造的监听者发不出这个广播；TCP 中转到真 adbd 无害（TLS 终止在 adbd）。
- Pairing.pair 不再 pin、也不因读不到对端证书失败；LocalAdbEndpoints.requireVerifiedEndpoint 只查 loopback，「无锚」= 去证明，不是抛异常。

## VD-PROD-A（worker A，分支 vd/prod-a，工作区 /tmp/pa-prod-a，从 t10/integrate 31895a7）
1. 上面的信任模型 + 测试（假 transport：hash 相同直接过；不同 → 证明；证明超时/nonce 错 → 拒绝；nonce 只能用一次）。变异：跳过证明 → 红。
2. armPairingTransport：只能在后台线程调用（主线程调用直接返回 false 并记录）；端口发现先 mDNS `_adb-tls-connect._tcp`（照 Shizuku AdbMdns：host 必须是本机网卡地址，且 127.0.0.1 上该端口确实有人监听），再回落现有扫描；有界重试（如 3 次 × 2s）。成功判据：`exec("id")` 含 `uid=2000(shell)`。
3. PairingShellTransport.pushFile：不要把整个 dex 当一个 echo 参数（会超命令行上限）。照 AdbShellTransport 的 here-doc 或分块追加，写完 `wc -c` 核对。
4. **生产建屏**：任务开始时（EngineSession.startEngine 的 loop 线程里，launch 之前）：transport 已 arm（没 arm 就在这里试一次）→ 用 LeaseVirtualDisplayDevice(transport, helper jar 来自 assets/pa-helper.jar) create → service.registerVirtualDisplay(displayId, leaseId, transport) → 之后的 launch / 观察都在这块屏 → 任务结束（done/ask/handback/stop/异常）在 finally 里 close + unregisterVirtualDisplay。RunMode：Auto 没有 transport/建屏失败 → 主屏跑并在任务卡说一句（文案 key 中英）；VirtualOnly → 失败交回；Foreground → 不建屏。DisplaySpec 用主屏的宽高 dpi。
5. debug 命令 `vd-selftest`：走第 4 条同一段代码（不是另写一份）建屏 → am start 设置到该屏 → 读一次观察 → 释放，记录每步结果。
6. 验收（模拟器 5560，**先问主控**拿模拟器；全程不许用 transport-arm-host / HostAdbInjection）：
   a) 配对用 debug `pair` 命令（B 做完前先这样）；之后 arm → id 是 shell；关开无线调试后 arm 仍成功；force-stop 重启 App 后 arm 仍成功（配对钥匙在 files/pairing）。
   b) vd-selftest 通过，设置的 mDisplayId ≠ 0。
   c) 用 ReplayDisplayPlanner 跑「打开设置 → Network」：建屏由第 4 条完成，任务结束后 dumpsys display 里该虚拟屏消失、helper 进程不在。
   证据放 loop/specs/vd-prod/，报告 loop/specs/VD-PROD-A-REPORT.md。

## VD-PROD-B（worker B，分支 vd/prod-b，工作区 /tmp/pa-prod-b，从 t10/integrate 31895a7）
1. 真 WirelessDebugging 实现（m0c-lib/display，例如 PairingWirelessDebugging）：state 真实反映 Unpaired/Pairing/Connecting/Ready/Disconnected/AuthorizationRevoked；reconnect = 后台线程 arm；forget = 删 files/pairing + 清已证明 hash + Unpaired。
2. 接口加 `fun beginPairing()` / `fun cancelPairing()`（Fake 里实现成可测的假动作）。beginPairing 启动配对前台服务（照 Shizuku AdbPairingService）：mDNS `_adb-tls-pairing._tcp` 找端口 → 通知「找到配对服务，输入配对码」带 RemoteInput（端口放进 PendingIntent，进程被杀也不丢）→ 收到码后台线程 Pairing.pair(127.0.0.1, port, code) → 成功：通知「配对成功」+ 立刻 arm；失败：分「码错 / 连不上端口 / 其它」三种通知文案 + 重试按钮。码只在内存，用完清零，不打日志。FGS 类型按 API 34 规则选（Shizuku 用 manifest 类型；我们选一个合法的并写理由）。通知渠道 IMPORTANCE_HIGH、无声。
3. App 启动 / 无障碍服务连上时：若已配对（files/pairing 有钥匙）在后台线程 arm 一次；设置 `VdLink.port` = 真实现（appui 里赋值一次，不要每页 new）。
4. 文案全部走 strings（中英），NoHardCodedCopyTest 绿。**不做** Composable / appui/ui/* 改动：配对页、准备卡由主控改。
5. 验收（模拟器，等 A 用完 5560 再问主控）：系统「使用配对码配对」弹窗开着 → 下拉通知栏 → 在通知里输入码 → 配对成功通知 → 状态 Ready；关开无线调试 → Disconnected → reconnect → Ready；forget → Unpaired 且 files/pairing 为空。截图 + logcat（码打码）放 loop/specs/vd-prod/，报告 VD-PROD-B-REPORT.md。

## 共同规则
- 每组改动单独 commit，结尾 Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>。
- 构建：ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew --offline；不要读/复制 local.properties；不读 exam/；不 push。
- 四模块 --rerun-tasks 全绿再交；模拟器用完 release + 不要留空跑。
- 不要真模型、不要找 key。
