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

### 2. 自己的等待上限先于平台收手：`PairingWindow.WAIT_MS = 90 s`

`PairingWindow` 是纯值对象（时钟注入、可 JVM 测）：`ending(alreadyEnded, startedAt, now, wait)` → `StillWaiting` / `Cancelled` / `Expired`，`deadlineFrom(start)` 给服务用它排自己的停止。

- **90 s 怎么来的**：平台旧上限 180 s 的**一半**，留下足够时间做 SPAKE2 握手（那段不能被掐）；同时不超过配对码**两分钟**的寿命（弹窗两分钟换一次码，等更久会让正确的码报「码错」）。它也和 service 里原有的 `SEARCH_TIMEOUT_MS = 90 s` 对齐——「等端口」和「等人」在同一个时刻结束，不是一个比另一个活得久。
- **谁先到谁赢**：`onWaitExpired()`（我们自己）→ 状态回 `Unpaired`（有钥匙则回 `Disconnected(LINK_FAILED)`，不谎称链路没了）+ `PairingNotice.WaitExpired` + 停服务。平台那边根本来不及说话。

### 3. 兜底：`onTimeout` 干净收场

```kotlin
override fun onTimeout(startId: Int) = onTimeout(startId, 0)
override fun onTimeout(startId: Int, fgsType: Int) { … onWaitExpired(); stopSelfCleanly() }
```

两个签名与 platform 37 的 `Service.class` 逐字核对过（`javap`：`public void onTimeout(int)` / `public void onTimeout(int, int)`）。API 34 上这两个方法不存在，所以它们只是新增方法、不会被调用——**它们不是修复，修复是换类型**；留着是因为换个将来带时限的类型时，这里必须已经有正确的行为。

## 文案（中英）

| key | 中文 | English |
|---|---|---|
| `vd_pair_expired` | 这次配对等太久了 | That pairing waited too long |
| `vd_pair_expired_hint` | 配对码两分钟就换一次，所以先停下来了。准备好再点一次「开始配对」就行 | The code changes every two minutes, so I stopped here. Tap “Start pairing” again when you are ready |

`PairingNotice.WaitExpired` 是**独立 notice**，不是 `Failed`：什么都没尝试，没有码可怪，下一步是「重来」而不是「检查你输的码」。

## 先红后绿

| 测试 | 断言 | 变异（改回去）|
|---|---|---|
| `thePairingServiceDoesNotAskForTheTypeWithAThreeMinuteLimit` | 常量 ≠ `SHORT_SERVICE` | 常量改回 `SHORT_SERVICE` → **红** |
| `theDeclaredTypeIsOneAndroidAllowsForThisWorkAtAll` | 是 `connectedDevice` 或 `specialUse` | 同上 → **红** |
| `theManifestDeclaresTheSameTypeTheServiceStarts` | manifest 与常量一致 | 同上 → **红** |
| `aTypeThatNeedsAPermissionHasThatPermissionDeclared` | `FOREGROUND_SERVICE_CONNECTED_DEVICE` + 至少一个前提权限 | — |
| `thePermissionForTheAbandonedTypeIsGone` | `FOREGROUND_SERVICE_SHORT_SERVICE` 不再声明 | — |
| `theWaitIsUnderThePlatformsLimitWithRoomForTheHandshake` | 90000 ≤ 120000 < 180000 | — |
| `ourWaitEndsWellBeforeTheOldThreeMinuteLimitEverCould` | 用设备时间线（0 → 180015 ms）复算：我们早已 Expired | — |
| `aWaitThatReachesItsWindowExpires` / `aWaitInsideItsWindowIsStillWaiting` | 边界 | — |
| `anAttemptThatAlreadyEndedIsNeverReAnnouncedAsExpired` | 已结束的尝试不被「超时」覆盖 | 决策改成只看时钟 → **红** |
| `anExpiredWaitGoesBackToUnpairedAndSaysWhy` | 回 Unpaired + WaitExpired + 停服务，且无 `Failed` | — |
| `anExpiredWaitWithAKeyOnDiskDoesNotClaimTheLinkIsGone` | 有钥匙时是 `LINK_FAILED`，不是 `Unpaired` | — |
| `expiringAnAttemptThatIsNotRunningIsANoOp` | 竞态：不在飞行中则啥也不做 | — |
| `expiringAfterASuccessfulPairingLeavesItAlone` | 成功后迟到的超时不覆盖 | — |
| `anExpiredWaitCanBeStartedAgain` | 过期后 `beginPairing()` 真的能再开 | `pairing = false` 改成不变 → **红** |
| `cancelAndExpiryReadDifferently` | 取消与超时文案不同 | — |

> `anExpiredWaitCanBeStartedAgain` 是补上的：最初 5 条测试放过了「不清理 in-flight 标志」这个变异——`beginPairing()` 的 `if (pairing) return` 让「能否重试」看不出来。加上这条后变异即红。这正是变异测试该抓的东西。

## 设备腿（未做，原因写明）

**没有跑模拟器。** 这一条的验收要求的是「3 分钟不操作也不 ANR」，用 Robolectric 或一台冷启模拟器都不能证明平台的 3 分钟行为：那 180015 ms 是**系统**给的，JVM 里不存在。能证明的两件事已经证明：

1. **静态**：类型不再是 `shortService`、manifest 与常量一致、权限齐全且前提权限如实（JVM 测试）；
2. **决策**：等待在 90 s 收手、干净回可重试状态（JVM 测试 + 变异）。

**要真正确认，需要一台设备上让配对等待跨过 3 分钟**，然后看 `events` 里不再出现 `am_foreground_service_timed_out`。这条我留给主控在 5560 上做（需要 3 分钟挂机 + 一次配对流程）。

## 另需主控注意

`Service.onTimeout` 的两个重写在 API 34 设备上不会被调用（Platform 34 没有该方法），**这不是漏洞**：修复靠的是换类型。若将来有人把类型换回带时限的类型，这两条会开始生效——那时它们的行为已经是对的（停服务 + 回可重试）。
