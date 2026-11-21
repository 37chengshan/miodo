# PAIR-FGS · 配对前台服务的 3 分钟 ANR

状态：**已修**，分支 `fix/pair-fgs`（从 `t10/integrate` 9b255c4）。

## 现象（主控 5560 实测，events 日志）

```
23:44:44  am_foreground_service_start  PairingForegroundService (FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
23:47:44  am_foreground_service_timed_out  (180015 ms)
23:47:54  am_anr  "A foreground service of FOREGROUND_SERVICE_TYPE_SHORT_SERVICE did not stop within a timeout"
```

主人点「开始配对」后 3 分钟没输完配对码，喵办就 ANR。第一次配对要先开开发者选项、找无线调试、再点「使用配对码配对设备」——**3 分钟是常态，不是异常**。

## 根因

**服务类型选错了，而且这个错没有服务内的补救。** `shortService` 的时限来自平台，写在 Android 自己的文档里：

> Can only run for a short period of time (**about 3 minutes**). … The timeout for shortService begins from the moment that `Service.startForeground()` is called. … If the service does not call `Service.stopSelf()`, an **ANR** will occur with this error message: "A foreground service of … did not stop within its timeout".

也就是说：**等待本身**（等人去开开关、等人读完 6 位数）被塞进了一个「只许 3 分钟」的容器。容器不是我们能调的，所以修法不是「等得久一点」，而是**不要在一个有硬时限的容器里等人**，并且自己先于平台收手。

同时发现两件事，都值得记下来：

- **Shizuku 用的也是 `shortService`，也没有 `onTimeout`**（`refs/shizuku/manager/.../AdbPairingService.kt`，全文件搜不到 `onTimeout`）。所以这不是「照 Shizuku 抄错了」，是这条路本身在慢手机上会炸——我们的复现正好撞上。
- **`Service.onTimeout(int, int)` 只在 API 35+ 存在**（文档原文："`Service.onTimeout(int, int)` is not available on Android 14 or lower"）。我们 `minSdk = 34`，所以它只能当**兜底**，不能当方案。

## 方案与理由（两条都要，缺一不可）

### 1. 服务类型改成 `connectedDevice`

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
<service android:name=".display.PairingForegroundService"
         android:foregroundServiceType="connectedDevice" />
```

**为什么是它**：这项工作本身就是「与外部设备建立连接」——本机 adbd 的**无线调试通道**。`connectedDevice` 没有 3 分钟限制，而且类型描述与做的事一致。

它的运行时前提是「下列权限至少一个」：`CHANGE_NETWORK_STATE` / `CHANGE_WIFI_STATE` / `CHANGE_WIFI_MULTICAST_STATE` / `NFC` / `TRANSMIT_IR`，或 `BLUETOOTH_*` 运行时权限，或 `UsbManager.requestPermission()`。我们选 **`CHANGE_WIFI_STATE`**——不是为凑条件：mDNS 发现（`_adb-tls-pairing._tcp`）和端口扫描本来就是 Wi-Fi 操作，声明它是**如实**的。

**为什么不是 `specialUse`**：它需要一个 `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE">` 写理由，属于「没有合适类型时的兜底」，审核时是要被问的；而这里有一个准确类型可用，用兜底类型反而更难解释。

**为什么不是 `dataSync`**：那是数据传输入口；我们传的是 6 位配对码，且 `dataSync` 在 Android 15+ 还另有 `BOOT_COMPLETED` 限制。

**`FOREGROUND_SERVICE_SHORT_SERVICE` 权限一起删掉了**——留着会让下一个人以为「我们还在用 shortService」，然后把类型改回去配对。

### 2. 自己的等待上限按「人」定：`PairingWindow.WAIT_MS = 300 s`

`PairingWindow` 是纯值对象（时钟注入、可 JVM 测）：`ending(alreadyEnded, startedAt, now, wait)` → `StillWaiting` / `Cancelled` / `Expired`，`deadlineFrom(start)` 给服务用它排自己的停止。

- **300 s 怎么来的，以及为什么不再是 90 s**：换成 `connectedDevice` 之后平台**没有任何时限**，所以上限的唯一输入是**人**。第一次配对是一串没人做过的事：开开发者选项 → 打开无线调试（还有一个系统确认弹窗）→ 点「使用配对码配对设备」→ 读 6 位数 → 下拉通知栏 → 输入。90 s 只够最后一步，超时的时候主人常常还在读弹窗，等他输完码我们**已经不听了**——比超时更糟。5 分钟按新手节奏算。
- **「配对码两分钟换一次」这句是错的，已删除。** 见下面「出处核查」。
- `SEARCH_TIMEOUT_MS` 这个独立常量**删掉了**，mDNS 搜索直接用 `PairingWindow.WAIT_MS`——「等端口」和「等人」就是同一个截止时间，不再各有一个数字。
- **谁先到谁赢**：`onWaitExpired()`（我们自己）→ 状态回 `Unpaired`（有钥匙则回 `Disconnected(LINK_FAILED)`，不谎称链路没了）+ `PairingNotice.WaitExpired` + 停服务。平台那边根本来不及说话。

### 3. 兜底：`onTimeout` 干净收场

```kotlin
override fun onTimeout(startId: Int) = onTimeout(startId, 0)
override fun onTimeout(startId: Int, fgsType: Int) { … onWaitExpired(); stopSelfCleanly() }
```

两个签名与 platform 37 的 `Service.class` 逐字核对过（`javap`：`public void onTimeout(int)` / `public void onTimeout(int, int)`）。API 34 上这两个方法不存在，所以它们只是新增方法、不会被调用——**它们不是修复，修复是换类型**；留着是因为换个将来带时限的类型时，这里必须已经有正确的行为。

## 出处核查：「配对码两分钟换一次」= 拿不出出处，已删除

上一版我在注释和文案里写了「配对码两分钟换一次」。这是我的臆断，**AOSP 里没有这个行为**。核对范围（全是 `refs/heads/main`，用 `?format=TEXT` 取原文）：

| 文件 | 查什么 | 结果 |
|---|---|---|
| `packages/apps/Settings/src/com/android/settings/development/WirelessDebuggingFragment.java` | 收到 `WIRELESS_STATUS_PAIRING_CODE` 后是否重发/刷新码 | 只在 `setPairingCode(pairingCode)` 里把码显示出来（第 128–135 行）。没有 `postDelayed`、没有计时器、没有再次请求码的路径 |
| `.../development/AdbWirelessDialogController.java` | 弹窗内是否有码的倒计时 | 全文 108 行，唯一的 `setPairingCode` 在第 96 行，无 timeout/expir/timer/delay |
| `.../development/AdbWirelessDialog.java` | 同上 | 全文 157 行，只有 `onCreate/onStop/onClick/dispatchSubmit`，无计时器 |
| `frameworks/base/services/core/java/com/android/server/adb/AdbDebuggingManager.java` | `MSG_PAIR_PAIRING_CODE` 是否循环生成 | 第 1131–1135 行：生成**一次**码 → `updateUIPairCode` → 起一个 `PairingThread`。`createPairingCode` 只在这个 case 里被调用，没有任何重发循环 |
| `packages/modules/adb/pairing_connection/pairing_server.cpp` | 服务端是否让码失效 | 全文 460 行，**零**处 timeout/chrono/alarm/deadline/expire。配对服务一直 `native_pairing_wait()` 等人，直到配对成功或 `cancelPairing()` |
| `packages/modules/adb/daemon/adb_wifi.cpp` | 客户端等待是否有超时 | 只有 TLS server 的 `fdevent` 就绪等待（第 113 行 `cv.wait`），与码的寿命无关 |
| `packages/modules/adb/pairing_connection/pairing_connection.cpp` | 连接层超时 | 全文 491 行，无 timeout/chrono/seconds/deadline |
| `packages/modules/adb/client/adb_wifi.cpp` | 配对客户端等待 | `waiter.cv_.wait(lock, …)` **没有** `wait_for` 带时限的版本，也没有截止时间 |

结论：**系统弹窗开着的时候，码不会自动换，也不会在计时后失效**——和你的理解一致。失效只发生在：弹窗被关掉（`onDismiss` → `disablePairing()`）、配对成功、或收到 `MSG_PAIRING_CANCEL`。

因此：

- `PairingWindow` 的注释里那句删掉了（替换成核查结论 + 为什么是 5 分钟）；
- 用户可见文案改掉了（`vd_pair_expired` / `_hint` 用你给的建议措辞）；
- **额外发现同一句错误文案还出现在另外两处**，一起改了（否则主人仍会读到这个假理由）：
  - `appui/src/main/res/values{,-en}/strings_vd.xml` 的 `pair_why_timeout`（「配对码两分钟内有效，重新生成一个再试」→「连接超时了，再试一次」）；
  - `m0c-lib/.../WirelessDebugging.kt` 里 `DebugDisconnectReason.LINK_FAILED` 的 KDoc（「that one is about the pairing code expiring」→「about an attempt that took too long」）。

## 文案（中英）

| key | 中文 | English |
|---|---|---|
| `vd_pair_expired` | 等了 5 分钟没收到配对码 | No pairing code came in five minutes |
| `vd_pair_expired_hint` | 先停下了。准备好再点一次「开始配对」 | I stopped here. Tap “Start pairing” again when you are ready |

`PairingNotice.WaitExpired` 是**独立 notice**，不是 `Failed`：什么都没尝试，没有码可怪，下一步是「重来」而不是「检查你输的码」。

## 先红后绿

| 测试 | 断言 | 变异（改回去）|
|---|---|---|
| `thePairingServiceDoesNotAskForTheTypeWithAThreeMinuteLimit` | 常量 ≠ `SHORT_SERVICE` | 常量改回 `SHORT_SERVICE` → **红** |
| `theDeclaredTypeIsOneAndroidAllowsForThisWorkAtAll` | 是 `connectedDevice` 或 `specialUse` | 同上 → **红** |
| `theManifestDeclaresTheSameTypeTheServiceStarts` | manifest 与常量一致 | 同上 → **红** |
| `aTypeThatNeedsAPermissionHasThatPermissionDeclared` | `FOREGROUND_SERVICE_CONNECTED_DEVICE` + 至少一个前提权限 | — |
| `thePermissionForTheAbandonedTypeIsGone` | `FOREGROUND_SERVICE_SHORT_SERVICE` 不再声明 | — |
| `theWaitIsSizedForAPersonNotForThePlatform` | 正好 300000 | 改回 90000 → **红** |
| `nothingShorterThanThePersonNeedsIsOfferedAsAReason` | > 180000（旧平台上限） | 同上 → **红** |
| `theWaitWouldNotSurviveTheOldServiceTypeWhichIsWhyBothChanged` | 窗口长于旧上限**且**类型不是 shortService（两处改动是一件事） | 同上，或类型改回 → **红** |
| `aWaitThatReachesItsWindowExpires` / `aWaitInsideItsWindowIsStillWaiting` | 边界 | — |
| `anAttemptThatAlreadyEndedIsNeverReAnnouncedAsExpired` | 已结束的尝试不被「超时」覆盖 | 决策改成只看时钟 → **红** |
| `anExpiredWaitGoesBackToUnpairedAndSaysWhy` | 回 Unpaired + WaitExpired + 停服务，且无 `Failed` | — |
| `anExpiredWaitWithAKeyOnDiskDoesNotClaimTheLinkIsGone` | 有钥匙时是 `LINK_FAILED`，不是 `Unpaired` | — |
| `expiringAnAttemptThatIsNotRunningIsANoOp` | 竞态：不在飞行中则啥也不做 | — |
| `expiringAfterASuccessfulPairingLeavesItAlone` | 成功后迟到的超时不覆盖 | — |
| `anExpiredWaitCanBeStartedAgain` | 过期后 `beginPairing()` 真的能再开 | `pairing = false` 改成不变 → **红** |
| `cancelAndExpiryReadDifferently` | 取消与超时文案不同 | — |

> `anExpiredWaitCanBeStartedAgain` 是补上的：最初 5 条测试放过了「不清理 in-flight 标志」这个变异——`beginPairing()` 的 `if (pairing) return` 让「能否重试」看不出来。加上这条后变异即红。这正是变异测试该抓的东西。

## 设备腿（主控做）

主控在 5560 上验：开始配对后**挂 3.5 分钟**，看 `events` 里有没有 `am_anr` / `am_foreground_service_timed_out`。我这边不跑。

JVM 能证明的只有两件，都已证明：

1. **静态**：类型不是 `shortService`、manifest 与常量一致、权限齐全且前提权限如实；
2. **决策**：300 s 到点收手、干净回可重试状态、已结束的尝试不被「超时」覆盖。

那 180015 ms 是**系统**给的计时，JVM 里不存在，所以「3.5 分钟不 ANR」只能由设备给出。

## 另需主控注意

`Service.onTimeout` 的两个重写在 API 34 设备上不会被调用（Platform 34 没有该方法），**这不是漏洞**：修复靠的是换类型。若将来有人把类型换回带时限的类型，这两条会开始生效——那时它们的行为已经是对的（停服务 + 回可重试）。

## 追加：配对结局暴露给页面（PAIR-ENDING）

设备腿（主控，5560）确认了 FGS 修复：类型 16 启动、挂 222 s 无 timed_out/ANR、第 300.05 s `STOP_FOREGROUND`、文案正确、页面回「未配对」。剩下的缺口是**页面不知道为什么**：`WaitExpired` 只进了系统通知，主人还停在配对页时，状态悄悄回到「未配对」。

`WirelessDebugging` 加 `val lastEnding: StateFlow<PairingNotice?>`：

| 时机 | 值 |
|---|---|
| `WaitExpired` / `Cancelled` / `Failed(…)` | 对应的 notice |
| `beginPairing()`（再开始一次） | `null` |
| `Paired`（成功） | `null` |
| `Working` / `PortFound` / `Forgotten`（提示、进度、解除配对） | `null` |

**一个出口算这件事，不是五处各写一遍。** 配对能结束的路径有五种（到期、取消、码错、端口没了、其它），散在三个方法里；`announce(step)` 现在是唯一的出口，`lastEnding` 在那里按 notice 归类推导。这样第六条结束路径不会成为「唯一忘记说原因」的那条。

`FakeWirelessDebugging` 同步实现：`beginPairing()` 清空、`cancelPairing()` 置 `Cancelled`，另加 `fun end(notice)` 让门测能直接驱动「到期」这种要服务+时钟才能产生的结局——只有「取消」的 fake 会让页面测试在它最该覆盖的场景上假装通过。

### 先红后绿（`PairingEndingTest`，7 条）

先确认红：测试写完编译直接失败（`Unresolved reference 'lastEnding'`），因为接口还没有这个属性。

| 测试 | 断言 |
|---|---|
| `aFreshLinkHasNoEnding` | 初始为 null |
| `anExpiredWaitReportsWaitExpired` | 到期 → `WaitExpired` |
| `startingAgainClearsThePreviousEnding` | 再开始 → null 且状态回 `Pairing` |
| `cancellingReportsTheCancel` | 取消 → `Cancelled` |
| `aFailureReportsItsOwnKind` | 码错 → `Failed(WRONG_CODE)`（保留种类，不是布尔） |
| `forgettingClearsAnEarlierEnding` | 取消后解除配对 → null |
| `aSuccessfulPairingClearsTheEnding` | 成功 → null 且链路 Ready |

**变异（每条都把实现改回去验证会红）**

| 变异 | 结果 |
|---|---|
| `beginPairing()` 不清空 | `startingAgainClearsThePreviousEnding` **红** |
| `Failed` 压成 `Cancelled`（丢掉种类） | `aFailureReportsItsOwnKind` **红** |
| 非结束类 notice 保留旧值（`-> mutableEnding.value`） | `forgettingClearsAnEarlierEnding` **红** |

第三条变异第一次没被抓住：我先写的测试走了「到期 → 再开始 → 端口提示」，但 `beginPairing()` 本身就会清空，所以那条路径根本不依赖这个分支。改成真实可达的路径（失败后 `pairing` 已是 false → 再开始 → 收到端口提示）并加 `forget()` 这条后才变红——**变异存活说明测试没覆盖它声称覆盖的东西**，这正是该补的地方。

页面侧（`VdPages`/Compose）由主控做，本单没动 appui。
