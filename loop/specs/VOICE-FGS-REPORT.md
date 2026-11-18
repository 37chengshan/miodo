# VOICE-FGS 报告：麦克风前台服务 + MicOwner

分支 `audit/voice-fgs`（从 `audit/voice-real` `7dadf13` 拉，**未 push**），工作区 `/tmp/pa-t`。

## 0. 验收结果

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :voice:testDebugUnitTest --offline` | **239 测试 0 失败** |
| `… :appui:testDebugUnitTest --offline` | **137 测试 0 失败**（新增 30） |
| `… --rerun-tasks`（两模块） | **BUILD SUCCESSFUL** |
| `… :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异测试 | **5 个全红**（要求 ≥4），§5 |
| 模拟器 L3 | 部分完成，§6 |
| 真机 / 真实网络 | 0 |

## 1. 新增文件

| 文件 | 内容 | LOC |
|---|---|---|
| `appui/.../voice/MicOwner.kt` | 麦克风所有权（单例 + 枚举 owner + 幂等 release） | 88 |
| `appui/.../voice/MicPolicy.kt` | 停采规则表（纯函数 `MicEvent` → `MicDecision`） | 121 |
| `appui/.../voice/VoiceCallService.kt` | 前台服务、通知、`CallPermissions` 接缝、`Listener` | 340 |
| `appui/src/test/.../voice/VoiceCallServiceTest.kt` | 18 个服务测试 + 7 个 MicOwner 测试 + 5 个 MicPolicy 测试 | 470 |

**改动的既有文件**：`appui/src/main/AndroidManifest.xml`（11 行：3 个权限 + service 声明）。
没有碰 W2 正在改的 `Chat.kt` / `Composer.kt` / `MainActivity.kt` / `VoiceCall.kt` / `CallController.kt`。

## 2. 任务要求 → 实现

| 要求 | 实现 | 测试 |
|---|---|---|
| `VoiceCallService`，`foregroundServiceType="microphone"` | manifest 声明；APK 内核实为 `foregroundServiceType=0x80`（= microphone）、`exported=false` | §6 静态核实 |
| 服务就绪后才开始收音 | `startForeground` 成功 → `onReady()`；顺序是先前台后麦克风，失败则 `stopEverything` | `theServiceBecomesForegroundBeforeItTakesTheMicrophone` |
| 无权限/被占用不起 | `start()` 三查：`MicOwner.availableTo` → `CallPermissions.hasMicrophone` → `startForegroundService` | `withoutMicrophonePermissionTheServiceRefusesToStart`、`theRecorderBarHoldingTheMicrophoneBlocksTheCall` |
| 后台继续收音 | `MicEvent.AppLeft` → `Listen`（不暂停） | `leavingTheAppDoesNotStopCapture`、`theBackgroundIsWhereTheCallBelongsTo` |
| 通知常驻 + 「结束语音」 | `CallNotifications`：`setOngoing(true)`、`addAction`、`PendingIntent.getService(endIntent)` | `theNotificationIsPersistentAndItsActionEndsTheCall`、`theEndActionEndsTheRunningService` |
| 点通知回面板 | `PendingIntent.getActivity(MainActivity, SINGLE_TOP|CLEAR_TOP)` | 同上 |
| 认证/锁屏暂停 | `MicEvent.Verifying`/`ScreenLocked` → `Pause` | `theSystemUnlockPausesCaptureAndFinishingItResumes`、`aLockedScreenPausesAndDoesNotEndTheCall` |
| 来电结束 | `MicEvent.PhoneCall` → `End` | `aPhoneCallEndsCapture`、`aPhoneCallAndARevokedPermissionEndTheCall` |
| 路由变化先暂停再恢复 | `RouteChanged` → `Pause` + `Handler.postDelayed(ROUTE_SETTLE_MS)` 自动恢复 | `aRouteChangePausesAndTheNewRouteResumes`、`aRoutePauseSurvivesAScreenUnlock` |
| 权限撤销结束 | `PermissionRevoked` → `End` | `aRevokedPermissionEndsCapture` |
| `end()` 幂等 | `phase == Ended` 早返回；`onDestroy` 与 `stopEverything` 不重复发 `onStopped` | `theConversationEndingStopsEverythingIdempotently` |
| **MicOwner 互斥** | 单 holder、不抢占、只有 holder 能 release | `MicOwnerTest` 7 条 |
| Manifest 三权限 | `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_MICROPHONE`、`POST_NOTIFICATIONS`（原已有）+ `RECORD_AUDIO` | §6 设备 `dumpsys` 核实 granted=true |
| 通知权限缺失仍能工作 | `start()` **不**检查 POST_NOTIFICATIONS；只检查麦克风 | `aStartWithNoNotificationPermissionStillWorks` |

## 3. 三个设计决定

**`MicOwner` 用枚举而不是字符串。** 两个组件抢麦克风时，字符串 key 的一个拼写错误就是"两个都拿到了"。枚举让这个错误无法表达；`acquire` 返回 bool 而不是抢占，是因为抢录音条会切断用户正在看的录音，抢通话会切断用户正在说的话。

**`MicPolicy` 是纯函数表。** "锁屏时该不该停"是个决策，不是设备行为——把它做成 `MicEvent → MicDecision` 的查表，才能在 JVM 上验证，而不是靠手动锁屏试。

**暂停按「导致它的事件」为键。** `pauses` 是 `Set<Class<*>>`：解锁只清除 `Verifying`/`ScreenLocked`，不会顺带解除路由变化造成的暂停。否则路由切换后的头几帧会用旧路由的 AEC 状态去判断回声。

## 4. 两次真实发现

**`CallPermissions` 接缝是必需的，不是为测试开的后门。** Robolectric 的授权表是进程级、不可逆的（`grantPermissions` 只有单向，没有 `revokePermissions`），所以"通话中权限被撤销"这条**无法**通过翻转 shadow 构造。于是把"问一次系统权限"做成一个方法的接口，默认实现是真的 `checkSelfPermission`。这也是真实设计：服务需要在不持有 Activity 的情况下问这个问题。

**`setPermission` 折腾了多轮才对。** Robolectric 4.18 里 `checkSelfPermission` 读的是 `ShadowInstrumentation` 的授权表，而不是 `PackageManager` shadow 的 `grantRuntimePermission`（后者对本问题无效，是 no-op）。我把这条写进了测试注释，避免下一个人再走一遍。

## 5. 变异表（5 个，全部变红）

| # | 变异（真实缺陷） | 变红的测试 |
|---|---|---|
| M1 | 启动时不检查麦克风权限 | `withoutMicrophonePermissionTheServiceRefusesToStart` |
| M2 | 通话抢占录音条的麦克风 | `theRecorderBarHoldingTheMicrophoneBlocksTheCall` |
| M3 | 系统认证期间不暂停 | `theSystemUnlockPausesCaptureAndFinishingItResumes`、`theUnlockScreensPauseRatherThanEnd` |
| M4 | 来电只暂停不结束 | `aPhoneCallEndsCapture`、`aPhoneCallAndARevokedPermissionEndTheCall` |
| M5 | 服务结束时不放回麦克风 | `stoppingReleasesTheMicrophoneForTheRecorderBar`、`theEndActionEndsTheRunningService`、`aRevokedPermissionEndsCapture` |

## 6. 模拟器 L3（5558，arm64，`-no-audio`）

**已核实（设备实测）**：

| 项 | 证据 |
|---|---|
| 三个权限进了 APK 且已授予 | `dumpsys package`：`RECORD_AUDIO: granted=true`、`FOREGROUND_SERVICE_MICROPHONE: granted=true`、`POST_NOTIFICATIONS: granted=true` |
| service 声明正确 | APK manifest：`name=.voice.VoiceCallService`、`exported=false`、`foregroundServiceType=0x80`（microphone） |
| app 正常安装启动 | `topResumedActivity=dev.pocketagent.appui.proto/.MainActivity` |

**未核实（需要 app 内触发）**：起服务、切 App 后通知仍在、点「结束语音」停止。

原因：服务是 `exported=false`（正确且必须），`adb shell am start-foreground-service` 被拒绝（`Requires permission not exported from uid`）；`run-as` 下 `am` 仍以 shell 身份运行。唯一的真实入口是 app 内的按钮，而面板尚未接线（W2 在做），`MainActivity` 里也没有语音入口。

**已就这一点询问主控**：加一行 debug-gated intent extra（与现有 `voiceWav` 钩子同构）到 `MainActivity.kt` 即可完成 L3，但那会碰 W2 正在改的文件。等答复；未获同意前不动。

模拟器 5558 已 `release` 并 `emu kill`。

## 7. 给 W2 的接口

```kotlin
// 录音条入口：
if (!MicOwner.shared.acquire(MicOwner.Owner.Bar)) { /* 通话中，拒绝并提示 */ }
try { recorder.start() } finally { MicOwner.shared.release(MicOwner.Owner.Bar) }

// 通话入口（用户点了「语音对话」）：
VoiceCallService.listener = object : VoiceCallService.Listener {
    override fun onReady() { controller.start() }        // 前台成功后才开始收音
    override fun onPause(reason: String) { /* 面板显示"已暂停：$reason" */ }
    override fun onResume() { /* 继续 */ }
    override fun onEndRequested() { controller.end() }   // 通知里的「结束语音」
}
if (!VoiceCallService.start(context)) { /* 无权限或被占用，提示用户 */ }

// 把手机状态转发给它（面板/Activity 里）：
service.onEvent(MicEvent.Verifying)        // 进入系统认证
service.onEvent(MicEvent.ScreenUnlocked)   // 认证完成 / 解锁
service.onEvent(MicEvent.PhoneCall)        // AudioManager 模式变化
service.onEvent(MicEvent.RouteChanged(route))
service.onEvent(MicEvent.PermissionRevoked)
```

`MicOwner` 的位置是 `appui/voice/MicOwner.kt`，按 spec 指定。若 W2 已另有实现，以他们的为准，我这边可删。

## 8. 刻意没做 / 偏离

- **没加 `MainActivity` 的 debug 钩子**：那是 W2 的文件，已 ask。
- **没监听真实的 `AudioManager`/`ACTION_SCREEN_OFF`/`AudioDeviceCallback`**：本任务的范围是"规则 + 服务 + 所有权"，把系统回调绑到服务上属于接线，且无法在无设备的环境里验证。`MicPolicy` 已经把每条规则写好，接线只需把三个系统回调转成 `onEvent`。
- **`CallNotifications` 不是 Service 的内部类**：通知的文案和 PendingIntent 要能单独核对，且 locale 规则应有一处。
- **通知权限不阻止启动**：spec 明确要求；Android 13+ 拒了通知只是没有横幅，服务照跑。

## 9. 未验证

- L3 的三项（等 ask 答复）。
- 真实来电/锁屏/路由切换的系统回调时序（P0 真机）。
- 认证期间麦克风真的关闭的声学效果（P0）。

---

## §WIRE — 系统回调接进服务

分支 `audit/voice-fgs`（`0d2bf95` 之上），工作区 `/tmp/pa-t`。
只改自己的文件：`VoiceCallService.kt`、新增 `SystemSignals.kt`、新增 `VoiceCallSignalsTest.kt` / `VoiceCallStubs.kt`。
W2 的 `Chat.kt` / `Composer.kt` / `MainActivity.kt` / `VoiceCall.kt` / `CallController.kt` 一行未碰。

### W.0 验收

| 命令 | 结果 |
|---|---|
| `./gradlew :voice:testDebugUnitTest --offline` | **251 测试 0 失败** |
| `… :appui:testDebugUnitTest --offline` | **146 测试 0 失败**（新增 10） |
| `… :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异 | **3 个实打实变红**（M1/M2/M3，达要求 ≥3）；M5/M6 存活且理由见 §W.3 |
| 危险权限 | **0 个新增** |
| 真机 / 真实网络 | 0 |

### W.1 四个回调 → 实现

| # | 回调 | 实现 | 测试 |
|---|---|---|---|
| 1 | 来电/通话 | `AudioManager.mode` 轮询（500 ms，`Handler`）：`MODE_IN_CALL` / `MODE_IN_COMMUNICATION` → `MicEvent.PhoneCall`；退回 `MODE_NORMAL` → `ScreenUnlocked` 解开暂停。**不用 `TelephonyCallback`**：它需要 `READ_PHONE_STATE`，为一个"该不该收音"的判断向用户要危险权限不值得 | `anIncomingCallEndsTheVoiceCall` |
| 2 | 锁屏/解锁 | `ACTION_SCREEN_OFF` / `ACTION_USER_PRESENT` 动态注册，`Context.RECEIVER_NOT_EXPORTED`（导出会让任意 App 暂停通话） | `theScreenLockingPausesAndUnlockingResumes`、`theAdapterTurnsAScreenBroadcastIntoThePolicyEvent` |
| 3 | 路由变化 | `AudioDeviceCallback` 增删 → `RouteChanged(Route.Headset/Speaker)`；有线/USB/蓝牙耳机都算 `Headset` | `aHeadsetArrivingPausesAndTheNewRouteResumes` |
| 4 | 权限撤销 | 每次 `resumeIfPossible()` 前重新问一次 `CallPermissions`，没了 → `PermissionRevoked` 结束 | `aPermissionRevokedWhileRunningEndsTheCallOnTheNextResume`、`aStillGrantedPermissionResumesNormally` |

**注册/注销成对**：`signals.register()` 在麦克风真正归属之后（不是 `onCreate`，也不是 `startForeground` 之后立刻）——否则一个来电会停掉一个从未启动的服务。`unregister()` 在 `stopEverything()` 与 `onDestroy()` 两处，都幂等。

### W.2 `SystemSignals` 接缝

```kotlin
interface SystemSignals {
    fun register(listener: (MicEvent) -> Unit)
    fun unregister()          // 幂等；返回后不再有任何回调
    val registered: Boolean
}
```

服务只依赖接口，测试用 `FakeSignals` 推事件；生产实现 `AndroidSystemSignals` 是薄适配层。理由：这一层每件事都是 JVM 测试**无法诚实产生**的（真来电、真锁屏、真插耳机），能测的是服务的反应。

接缝也顺带解决了一个真实竞态：Android 可能在 teardown 开始后仍把已排队的广播投递进来。`emit()` 在锁内读 listener，null 就丢——但**真正的第一道防线是 `unregisterReceiver`**，这条检验是第二道。

### W.3 变异表

| # | 变异 | 结果 | 说明 |
|---|---|---|---|
| M1 | 在麦克风归属之前注册 signals | **红**：`signalsAreRegisteredOnlyOnceTheMicrophoneIsOurs…`、`anIncomingCallEndsTheVoiceCall`、`aHeadsetArriving…`、`endingByPolicyUnregistersToo` | |
| M2 | teardown 不 `unregister()` | **红**：同三条 + `aCallbackAfterTeardownIsIgnored` | |
| M3 | resume 前不重查权限 | **红**：`aPermissionRevokedWhileRunningEndsTheCallOnTheNextResume` | |
| M5 | mode watcher 不检查 `registered`，永远重投 | **存活**，设计如此 | 见下 |
| M6 | `routeOf()` 总返回 null | **存活** | 见下 |

**M5 存活是对的**：watcher 即使继续 post，`emit()` 在 `unregister()` 后也找不到 listener，所以没有可观测差异。`SystemSignals` 的契约是"unregister 后不再有回调"，两处都守住它——这是**冗余防御**，不是缺陷。真要让它变红，只能断言"Handler 上少了多少条待执行任务"，那是在测实现细节，不是行为。保留双重防御并在此记录。

**M6 存活是我测试的缺口**：`routeOf()` 只有真实 `AudioDeviceCallback` 才会调用，Robolectric 无法伪造设备插拔；`aHeadsetArrivingPausesAndTheNewRouteResumes` 走的是 seam 而非真实回调。补一条直接测适配层的测试会需要反射调用私有方法，属于测实现。**我如实记录：`AndroidSystemSignals.routeOf()` 的类型映射没有自动化覆盖，P0 真机插耳机时验。**

### W.4 接线时修掉的一个真 bug

权限复查加进 `resumeIfPossible()` 后，**既有的 6 条服务测试全红**——它们用真的 `CallPermissions.System`，而 Robolectric 默认拒绝一切权限。这不是测试脆弱，而是揭示了一个真实约束：**测试必须显式安装权限桩**，否则它测的就不是这个服务的逻辑。新增 `VoiceCallStubs` 一处提供两个 seam，所有测试从它取。

### W.5 刻意没做

- **没有 `TelephonyCallback`**：spec 说"有 READ_PHONE_STATE 才用；没有就只靠 AudioManager"，本 App 没有该权限，也不为这个判断去要。`AudioManager.mode` + 路由回调已覆盖真电话与 VoIP。
- **没有监听 `AUDIOFOCUS_LOSS`**：需要 `AudioFocusRequest` 与一个我们并未申请的焦点。`mode` 已覆盖同一情形，多申请一个焦点只会多一条要维护的生命周期。
- **没碰 W2 的文件**：接线点仍等面板。

### W.6 未验证

- 真实来电、真锁屏、真插耳机的时序（P0 真机）。
- `MODE_POLL_MS = 500` 是否够快（用户可感知的暂停延迟）。
- `routeOf()` 的设备类型映射（见 §W.3 M6）。

### W.7 P0 风险：mode 轮询会把"我们自己设的"通话当来电（主控 2026-11-18 记录）

**现状**：本任务里没有任何代码调用 `AudioManager.setMode()`，`mode` 只被读取。所以轮询目前只可能看到**别的 App** 设的 `MODE_IN_CALL` / `MODE_IN_COMMUNICATION`，判成来电是对的。

**风险**：P0 为了回声消除（AEC）很可能要把自己设成 `MODE_IN_COMMUNICATION`——那正是 `VOICE-CHAT.md §3` 推荐的通话路由。一旦这么做，`AndroidSystemSignals` 的 500 ms 轮询会在启动后第一轮就看到 `MODE_IN_COMMUNICATION`，立刻发出 `MicEvent.PhoneCall`，`MicPolicy` 把**自己的通话**结束掉。表现是"一开语音对话就自己挂断"，且日志里看起来像真的来了电话。

**P0 动手前必须二选一：**

1. **记住自己设的值**（推荐）：`AndroidSystemSignals` 增加一个 `claimedMode` 字段；`setMode` 走这个适配层时记下来，轮询只在 `mode != claimedMode` 时才判来电。代价是"设 mode"必须也经过这一层，否则记录不到。
2. **换判据**：不用 `mode` 判来电，改用 `TelephonyManager` 的通话状态（需要 `READ_PHONE_STATE`）或音频焦点丢失。代价是前者要危险权限，后者要本 App 申请并持有焦点——两者都已在 §W.5 被否决过一次，只有确实需要 AEC 时才值得重新评估。

**为什么现在不改**：没有 `setMode` 的代码，加 `claimedMode` 就是死字段；而且选 1 还是 2 取决于 P0 是否真的要 AEC，那是 tt 在场时的实测结论。**这条必须在 P0 第一次设 mode 的同一个 commit 里解决**，否则演示会以"自己挂断自己"的形式失败。
