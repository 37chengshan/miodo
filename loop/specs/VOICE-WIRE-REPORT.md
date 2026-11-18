# VOICE-WIRE 报告 — CallSession（不含 Compose 的调用生命周期）

工作目录 `/tmp/pa-t`，分支 `audit/voice-tts`。按主控 2026-11-18 更正后的范围：**不动任何 Composable**（`Chat.kt` / `Composer.kt` / `VoiceCall.kt` / `VoiceBar.kt` / `CallController.kt` 全部 `git checkout` 还原），把整条调用链收进一个不含 Compose 的类，由界面调用。

## 交付

| 文件 | 作用 |
|---|---|
| `appui/.../voice/CallSession.kt`（新） | 调用生命周期：租约 → 权限 → 服务 → onReady 后建 controller；四种结束走同一条幂等 `end()`。对外只有 `start()` / `end()` / `controller` / `state`。 |
| `appui/.../voice/RealCallFactory.kt`（新） | 唯一构造 `RealCallController` 的地方；没有引擎时返回 null。 |
| `appui/.../voice/VoiceCallService.kt` | 服务侧护栏：`ACTION_END`、`onStopped`、`onBlocked` 回调进 `CallSession`。 |
| `appui/.../voice/RealCallController.kt` | `start()` 显式开麦；`muted` 从 `CallController` 接口上移出（面板契约是 W2 的，不归我改）。 |
| `appui/src/test/.../CallSessionTest.kt`（新，11 个） | Robolectric，全部 JVM。 |

`Chat.kt` 里要加的就这几行（面板侧，主控接）：

```kotlin
val call = remember { CallSession(context.applicationContext, scope, session) }
if (call.controller.collectAsState().value != null) { VoiceCallPanel(call.state.collectAsState().value, …) }
// 入口：call.start()      结束/ON_STOP/dispose：call.end()
```

`CallSession.end()` 幂等，`Chat` 的 `ON_STOP` 和 `dispose` 都调它没有副作用；四种结束（红键、返回、通知「结束语音」、策略/服务停止）已经全部落在同一个 `end()` 里，界面不用各自处理。

## 顺序（这就是全部契约）

```
start()   租约(同步) ─▶ 权限 ─▶ VoiceCallService.start ─▶ [onReady] 建 controller ─▶ controller.start()
             └ 任一环节拒绝：释放租约并返回 Refusal，第二次点无害

end()     controller.end ─▶ 服务 end ─▶ 释放租约 ─▶ 清监听/状态
             └ 幂等：第二次返回 false，不重复结束 controller
```

租约在 `start()` 里**同步**拿：录音条刚占着麦克风时，拒绝的是这次调用，而不是等 service 起来才发现。

## 验收

- `:appui:testDebugUnitTest` 全绿（含 `CallSessionTest` 11 个、`VoiceCallServiceTest`、`VoiceCallSignalsTest`）。
- `:appui:assembleDebug` BUILD SUCCESSFUL。
- 无模拟器、无真实网络调用（Robolectric 只在 JVM 跑）。

### 变异表（每条都实测变红，跑完还原）

| 变异 | 变红的测试 |
|---|---|
| M1 先查权限再拿租约 | `aBusyMicrophoneIsRefusedBeforeThePermissionIsAsked` |
| M2 `end()` 不释放租约 | `leavingTheAppIsTheSameExit`、`theRedButtonEndsTheControllerTheServiceAndTheLease` |
| M3 去掉 `AlreadyRunning` 守卫 | `aSecondTapDoesNotTakeASecondLease` |
| M4 去掉 `end()` 幂等守卫 | `endingTwiceIsHarmlessAndReportsFalse`、`theServicesEndRequestAndItsStopBothLandOnTheSameExit` |

## 5fae8ed 合并冲突

按主控要求保留该 merge 的解法（UI 与生命周期来自 voice-ui2-fix1，控制逻辑与服务来自本支）。本次改动只在其上新增 `CallSession`，未回退任何一侧。

## 真机/模拟器上已核过的部分（省电令之前，5558）

- 入口 → 租约 → 权限 → service → `onReady` → `RealCallController`，面板出现「Listening / Tell me what you need」。
- `dumpsys activity services`：`isForeground=true types=00000080`（麦克风），通知 1 个 action。
- HOME 后 service 与通知都存活；返回后点入口能第二次开（租约确实释放）。
- 红键：面板关闭、通知归零、`ServiceRecord` 归零。
- 通知里的 `[0] "End voice" -> startService` 确实接到本服务；`exported=false` 使 adb 不能代点（正确），该路径由 `onEndRequested` 单测覆盖。

## 未做 / 待主控

- L3 界面接入（主控）。
- 真机双讲与 AEC（要 tt 在场）。
