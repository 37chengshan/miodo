# AUTO-STALL · 自动模式的回落路径没有预算、没有告知、还拉了别的 App 到前台

状态：**进行中**（根因已定，先红后绿）。证据来自主控 2026-11-20 21:35 PST 在 emulator-5560 上的复现，`/tmp/pa-stall-evidence/`（只读，不入库）。

## 现象（主控原文）

发「Open Settings and tell me which Wi-Fi I am connected to」，自动模式。任务卡停在第一步「Launch the Settings app…」，计时 1:40 一步不动；聊天里没有「虚拟屏不可用、换到你的屏幕」的提示，也没有 OwnerCard；`e2e.jsonl` 在任务开头 `com.android.settings` 的 invalidation 之后约 100 秒没有任何记录；约 2 分钟后 Settings 突然被拉到主屏前台盖住喵办。

## 时间线（`e2e.jsonl`，任务在 21:35:05 左右发出）

| 时刻 | 事件 | 间隔 |
|---|---|---:|
| 21:34:34 | `svc-connected pid=27593`（进程起来，无配对键以外的准备） | |
| 21:35:06.182 | `transport-arm ok=false reason=no_adb_port`（attempt 1） | 发送后 ~1 s |
| 21:35:50.056 | `transport-arm` attempt **2** | **+43.9 s** |
| 21:35:57.021 | `transport-arm` attempt 1 of a **second** arm sequence | +7.0 s |
| 21:36:30.096 | 第一条链 attempt 3 | +33.1 s |
| 21:36:35.108 | 第二条链 attempt 2 | +5.0 s |
| 21:37:09.273 | 第一条链 attempt 3 失败 → `task-display arm ok=false` | +34.2 s |
| **21:37:09.373** | logcat：`START u0 {… cmp=com.android.settings/.Settings} … from uid 10192 (BAL_ALLOW_VISIBLE_WINDOW)` | **发送后 124 s** |

logcat 同段：`21:39:16.039 EngineSession: target-launch-decision … display=0 anyVd=false` / `launch-main-display-path` —— 回落分支是**直接在主屏 launcher**，且**在此之前没有向聊天写任何一行**（`e2e.jsonl` 里 21:35:06–21:37:09 之间只有 transport arm 与 helper/invalidation，没有 `snapshot`、也没有任何「说了一句」的记录）。

## 根因（三件事，按影响排序）

1. **arm 没有墙钟预算，单次尝试本身要 27–44 s。**
   `ArmPolicy.retrying` 只限次数（3 次）和间隔（2 s），每次 `armOnce()` 内部是：`discoverAdbPort()` = mDNS 4 s + `AdbPortScanner.discover()`（缓存探测 → 再 mDNS 6 s → `scan()` 走 32768..60999 全端口 ×2 轮 ×192 线程）+ `Pairing.credentials()`（无键时生成 RSA-2048）。证据里 5 次失败尝试的间隔是 `5 / 34.2 / 65.1 / 34.3 / 27.3 s`——`retrying` 的 2 s 退避根本不是这段耗时。3 次 × ~40 s ≈ 124 s，与 21:37:09 的 launcher 完全吻合。
2. **同一时间有两条 arm 链在跑**（证据里 attempt 编号交错：1,2 → 1,3 → 2,3，两条链各自 3 次）。一条来自 `TaskDisplay.start()` 的 `armTransport`，另一条来自 `VdPairing.attachService()/install()` 的 `armIfPaired()`。没有单飞，互相抢端口扫描的 CPU，把总耗时翻倍。
3. **回落是静默的，而且不看主人在哪。** `startTaskDisplay` 的 `FellBackToMain` 分支写着 `scope.launch { say(VirtualFellBack) }`——异步、且紧接着 `launchTargetFromForeground()` 就把 Settings 拉到主屏；设计里的「换之前会先告诉你」变成了「换完再补一句」，而那 124 s 里主人什么也没读到（任务卡第一步的计时是唯一反馈）。也没有「要主人在喵办里才能拉别人的 App」这条约束。

## 要的修法

1. 虚拟屏不可用 **≤10 s 内**决定：arm 带截止时间（每次尝试也带），任务起始的预算 8 s；`TaskDisplay` 再兜一层 `join(budget)`，任何不守预算的 arm 都不能把任务拖住。
2. 回落主屏前**先在聊天里说一句**（中英 strings），且**只有主人在喵办里（我们在前台）**才把别的 App 拉起来；不在前台就先问（`WaitingForOwner`，OwnerCard 已有 Answer/Skip），不答或答否 → 交还并说原因。
3. 单飞：并发的第二个 arm 调用按自己的预算排队，拿不到就如实返回「不可用」，不再叠加扫描。
