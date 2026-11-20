# W1d 设备保活 — 报告（port/keepalive）

分支 `port/keepalive`，工作区 `/tmp/pa-keepalive`，基线 **`4eb3b57`**（`t10/integrate`，含 C 的 port/queue-triggers）。**未 push**。

一句话：唤醒锁**复用** C 已合入的 `agent/.../KeepAwake.kt`（没有再搬第二份），新增锁屏暂停等解锁、无障碍自愈（默认只提示、用户同意才动手）、任务期间静音加持久账本，并把三者接到**所有**任务上（不只定时任务）。

---

## 0. 验收

| 命令（cwd `/tmp/pa-keepalive`） | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL，`EXIT=0`**；**m0c-core 303 / m0c-lib 138 / agent 608 / appui 324，0 失败 0 跳过** |
| 本轮新增单测 | `m0c-lib` 53（`AccessibilityTest` 17、`AudioTest` 19、`DeviceStateTest` 12、`OneWakeLockTest` 3、`CareSettingsTest` 2）；`agent` 4（`DeviceGateLoopTest`） |

变异实验（§6）证明关键测试会红，不是摆设。

## 1. 复用而非重造（协调方 2026-11-20 指示）

C 的 `4eb3b57` 已合入 Mika 的 `KeepAwake.kt`（屏幕锁 + 30 秒宽限 + `SharedWakeLock` 租约），并已由 `EngineSession.init` 按任务状态驱动。所以本单：

- **删掉了**我原先在 `m0c-lib/.../care/WakeLock.kt` 里另写的一份 `KeepAlive`/`ScreenWakeLock`/`CombinedWakeLock`，以及配套的 `KeepAliveTest`；
- `care/WakeLock.kt` 只剩 **`CpuWakeLock`**（PhoneGo 的部分唤醒锁，30 分钟上限），因为 C 那份只持有屏幕锁；
- `RunCare` 的构造参数因此是 `cpu: CpuWakeLock`，**没有屏幕锁**；
- 加了一条源码级守护测试 `OneWakeLockTest`，防止下一个人再搬第三份：
  - 除 `agent/.../KeepAwake.kt` 外，任何 `SCREEN_DIM_WAKE_LOCK` / `SCREEN_BRIGHT_WAKE_LOCK` 出现即失败；
  - `DeviceCare.kt` 里出现 `ScreenWakeLock` 即失败（`RunCare` 不许持第二把屏幕锁）。

**接了「所有任务」**：屏幕锁本来就在 `EngineSession.init` 的 `state.collect` 里跟着 `Row.Task.state` 走（每个任务都有，不只定时任务）；本单补的是 `CpuWakeLock`（每次 `runCare.begin()` 拿、`close()` 放）和「等解锁」这两个缺口。

## 2. 锁屏暂停等解锁（`care/DeviceState.kt` + `care/DeviceGate.kt`）

来源：Mika `DeviceStateWatcher.kt`（`LockState`/`LockState.Reading`）与 `TaskGate.kt` 的 `locked.value` 分支。规则原样保留，每条都有 ROM 上的理由：

| 规则 | 为什么 |
|---|---|
| 判定用 `isDeviceLocked`，**不用** `isKeyguardLocked` | HyperOS 解锁后 `keyguardLocked` 仍报 true；用它会让任务永远停在「等你解锁」（Mika #590） |
| 熄屏（`!isInteractive`）也算锁着 | 熄屏后系统丢弃注入的触摸，动作会变成 `UNCERTAIN`，而 `UNCERTAIN` 不许重试 |
| 广播只当「该重读一次」的信号，状态本身每次问平台 | 不靠广播顺序推断 |
| **只要上次读到「锁着」就每 500 ms 重读** | 部分 ROM 漏发 `SCREEN_ON`/`USER_PRESENT`；只等广播会永远错过解锁（Mika #638） |
| 轮询在解锁后自己停 | 解锁后的手机不付出任何代价 |

`DeviceGate.awaitUsable()` 三态返回，因为「解锁后可用」和「一直可用」不是一回事：

- `true`：现在可用（未锁时只做一次平台读，不挂起）；
- `true`（期间等过）：可用，但**屏幕上这次读到的内容跨了解锁**，调用方必须重读；
- `false`：仍锁着（单次等待超过 10 分钟上限，或本次运行已用掉 2 次等待）→ 任务交还，绝不空转。

**等解锁不占预算**：`DisplayAgentLoop` 里新增 `checkDevice()`，把 `gate.awaitUsable()` 挂在 `PausableClock.pause()/resume()` 之间。这与审批闸门用的是同一条规则、同一个机制。

交接点：`EngineSession` 把 `RunCare.gate` 包成 `DeviceGateHook` 传给 `DisplayRun` → `DisplayAgentLoop`；`Blocked` 时先在聊天里说 `ReasonLocked`，再由循环返回新的 `LoopHandback.LOCKED`（新枚举值 + 新文案中英各一份，不是复用 `ENGINE`——没人拒绝、手机也没坏，只是没解锁）。

## 3. 无障碍被关的自愈（`care/Accessibility.kt`）

来源：Mika `AccessibilityRepair.kt`、`RecoveryPermissions.kt`（`AccessibilityList`/`PermissionCommands`/`restartAccessibility`）、`RecoveryPolicy.kt` 的退避形状。重写在我们的 `ShellTransport` 上（uid 2000 的配对 shell，**不引入 binder**）。

保留的规则：

| 规则 | 为什么 |
|---|---|
| 只动**我们自己的**组件，列表里其他服务逐字保留 | 那是别人的设置页 |
| `pkg/.Svc` 与 `pkg/pkg.Svc` 视为同一组件 | 平台和我们可能各写一种写法，否则会加出重复项 |
| 列表里没有（被强停/被清理）→ 直接加；有却没绑定 → 先去掉再加回 | 平台只在列表变化时才重新绑定 |
| 去掉之后**一定**加回（即使调用被取消）；加回失败则写回原列表 | 宁可回到「有却没绑定」，也不能让我们的服务从列表里消失 |
| 加回前**重新读**列表 | 期间用户在设置里开的别的服务不会被我们的旧列表覆盖 |
| 空列表用 `settings delete` + 总开关 0 | 空字符串在部分 ROM 上读回是「已启用」，会留下一个不存在的服务在跑 |
| 命令带 `; echo __pa_exit=$?` 并读退出码 | `pm`/`settings` 失败只在输出里说一句；`PairingShellTransport` 把 `--\nexit=` 整段剥掉了，只看输出会把失败当成功 |

**默认不静默重开**（这是本单与 Mika 的关键差异，也是 tt 的定调）：

- `AccessibilityConsentPrefs.consent` 默认 `AskFirst`（偏好键 `"a11y_auto_repair"`，默认 `false`）；
- `AccessibilityRepairPolicy.mayRepair(...)` 要求**同时**满足：用户同意 + 检测到丢失 + 有 shell + 用户已解锁 + 未超过 2 次；默认路径下第一条就不满足，**一个字节都不写**；
- `DeviceCare.noticeAndMaybeRepair()` 是唯一入口，返回 `AccessibilityNotice`：`None` / `AskToRepair(loss)` / `Repaired` / `RepairFailed(loss)` / `NoChannel`；
- 区分两种丢失：`Removed`（被从列表拿掉，强停/管家清理）与 `Unbound`（列在表里但没连上），文案分开——处理动作一样，但用户看到的原因不同。

**检测在服务死掉时也要能发生**（否则这条路永远不触发）：
- `DeviceCare.installForApp(context)`：服务没连上时也有实例（`EngineSession.care` 的回退路径就是它）；
- `accessibilityFromPlatform()`：直接读 `Settings.Secure`，不需要服务活着；
- `M0cService.onDestroy` 时发布「未连接」，`onServiceConnected` 时发布「已连接」。

接入点在 `EngineSession.finishRun()`：只有当运行以 `NO_VIEW` 结束（真的读不到屏幕）时，才问 `DeviceCare.noticeAndMaybeRepair()` 并追加一句。**没有放在 `send()` 开头**——先试过，`Row.Assistant` 在 IO 线程上抢在运行的行前面写，`EngineThoughtTest` / `EngineStreamStopTest` 四个用例立刻红；那不只是测试在抱怨，而是「开场提示可能落到另一个任务的对话里」。放在运行结束的确定路径上，句子和它描述的那次运行绑在一起，也不会为空转的任务说话。`careLine()` 由**循环线程**解析（`LoopDispatcher.single`），结果作为参数交给 `finishRun`：`finishRun` 跑在 Main 上，而这条检查要读系统设置、同意后还要等宽限期 + shell 往返，在 Main 上就是 ANR。句子在 Main 上只被拼进行里，不做事。

## 4. 任务期间静音 + 持久账本（`care/Audio.kt`）

来源：Mika `AudioMuteLedger.kt`（`AudioMuteLedger`/`AppAudioKey`）、`AppMuter.kt`、`TaskRecovery.kt` 的 `AudioMute`。每条保留的规则都是上游踩过的坑：

| 规则 | 为什么 |
|---|---|
| 先记原模式，再改；读不到模式就**不静音** | 没有可安全恢复的值，宁可不做 |
| 用 `deny` 而不是 `ignore` | `ignore` 只把声音压掉，App 仍在播、仍占音频焦点，会抢走用户正在听的声音（Mika #483/#228） |
| 记录**落盘**（`files/audio-mute-ledger.txt`，临时文件 + rename） | 静音的那个进程可能正是被杀的进程；半行文件也不能破坏旧表 |
| 记录的 `default` 恢复成 `allow` | 显式 `default` 在音频系统里等于「永远没声」；平台默认本来就是 `allow`，写回 `allow` 后 `appops get` 读回「未设置」 |
| 只恢复记录里的包 | 别人设的值不是我该「恢复」成我的值 |
| 写失败不留记录 | App 其实没被静音，留着记录会在将来覆盖别人期间设的值 |
| 键格式不合法就不拼命令 | 账本文件是磁盘数据，坏行不能变成 shell 命令 |

不静音的两种情况（Mika 同款）：
- **我们自己的包**（语音通话）；
- **用户此刻在主屏上开着的 App** —— `PLAY_AUDIO` 按包设置，静了用户手上的那份也没声。判断用 `M0cService.visibleOnMainScreen(pkg)`（复用已有的遮挡窗口捕获，按 `MAIN_DISPLAY_ID`）。静不了就在聊天里说 `MuteFailed`（「这个 App 可能还会出声」）。

会话接线（`EngineSession` 的 run body）：
1. `runCare.muteBeforeOpen(p.pkg)` —— 启动**之前**就静上，开头几秒也不会响；
2. 启动成功后 `runCare.muted(p.pkg)` —— 真正落下；
3. `finally` 里 `NonCancellable { runCare.close() }` —— 完成、失败、提问、停止、抛异常，**每条**路都把声音还回去；`close()` 幂等。

进程被杀的那条路：`M0cService.setShellTransport(transport)`（连接建立时）开一条线程跑 `DeviceCare.recoverMutedApps()`，还回去并记录还剩什么。启动时（`onServiceConnected`）也会做一次。

## 5. 给 UI 主控的接口（我不碰 Compose）

| 需要什么 | 从哪拿 |
|---|---|
| 「等你解锁」状态 | `RunCare.gate.status: StateFlow<GateStatus>`（`Ready` / `WaitingUnlock`）+ `waits`、`waitedMs` |
| 任务结束后仍锁着的原因 | `LoopHandback.LOCKED` → `TextKey.ReasonLocked` |
| 无障碍是否丢失、问不问、修没修 | `DeviceCare.accessibility: StateFlow<AccessibilityObservation>`、`lastRepair: StateFlow<RepairOutcome?>`、`noticeAndMaybeRepair()` 的 `AccessibilityNotice` |
| 无障碍自愈开关 | `AccessibilityConsentPrefs.consent`（`RepairConsent`）与 `asked`；偏好键 `"a11y_auto_repair"`、`"a11y_repair_asked"`，文件 `"app"` |
| 静音开关 | `CareSettings(context).muteEnabled`（`DeviceCare.muteEnabled` 是同一份）；偏好键 `"mute_task_app"`，默认 **true** |
| 屏幕常亮开关 | `CareSettings(context).keepAwakeEnabled`；偏好键 `"keep_awake"`，默认 true；屏幕锁**逐次**现读（`EngineSession.keepAwake` 的端口），关掉立刻生效 |
| 还有哪些 App 可能没声 | `DeviceCare.recoverMutedApps()` 的返回值 / `MuteRecovery.pending()` |

文案：`m0c-lib` 新增 `care_*` 共 15 条（中英各一份），`agent` 新增 `agent_reason_locked`、`agent_mute_failed`、`agent_accessibility_*` 共 6 条（中英各一份）。没有硬编码句子：`NoHardCodedCopyTest` 与 `AgentLocaleGateTest` 都通过。

## 6. 测试与变异

新增（`m0c-lib`，纯 JVM，无模拟器）：

| 测试类 | 钉住什么 |
|---|---|
`DeviceStateTest` | 四种读数（滑动解锁不算锁、ROM 解锁后误报、熄屏、真锁）；`recovered()` 只对等过的运行成立；未锁时**一次**平台读、不挂起；解锁后自动恢复；等待上限拒绝而不是空转；每次等待只开关一次预算括号；平台读抛异常时回退到 flow 的旧值而不是崩 |
`AccessibilityTest` | `null`/空串读成空列表；两种写法相等；别的服务逐字保留；空列表用 delete；短/全类名；`quote`；退出码只认标记；两种丢失分开；**未同意时一个字节都不写**（默认路径）；无 shell / 未解锁 / 次数用完 / 服务正常都不修；退避与间隔递增；列在表里没绑定→去掉再加回且用 gap 内重读的列表；只加不减；失败报命令名；加回失败写回原列表；无通道不是手机的错；抛异常不外泄 |
`AudioTest` | 账本跨进程存活；`pkg@user` 独立；清空删文件；坏行不丢好行；`default`→`allow`；恢复失败保留记录下次再试；只动记录里的包；先记后改；读不到模式不静音；写失败不留记录；用户主屏上的不静音；运行中关开关生效；启动被拒还原；`releaseAll` 全还原；用户手动取消静音本次不再静；**被杀进程的静音由下次启动还原**；通道不可达时账本不丢；坏键不拼命令；`appops get` 输出解析 |
`DeviceGateLoopTest`（agent） | 一直锁着 → `LOCKED` 且**零**提交；等解锁不占预算（等 120 秒仍在 90 秒预算内完成）且解锁后重读屏幕；没有设备层时行为与以前完全一致；第一次读取前就问闸门（不浪费模型调用） |
`OneWakeLockTest` | 屏幕锁只有一份（见 §1） |

变异（各改一处、跑一次、立刻还原）：

| 变异 | 结果 |
|---|---|
| 去掉「等解锁」的 `PausableClock.pause()/resume()` 括号（预算不再暂停） | `DeviceGateLoopTest.theWaitIsNotChargedToTheRunAndTheScreenIsReadAgainAfterIt` **红** |

另外两次「测试先红」不是变异，是它们抓到了我的错，都改了实现而不是改测试：

1. **开场提示抢行**：第一版把无障碍提示放在 `send()` 开头、跑在 `Dispatchers.IO`，`Row.Assistant` 会抢在运行自己的行前面写。`EngineThoughtTest.aCancelledPlannerIsNotAFailure` / `aCallbackAlreadyInFlightWhenStopRunsNeverReachesTheRow`、`EngineStreamStopTest.stopClosesTheStreamNotOnlyTheRow` / `aRejectedEventNeverPutsTheProvidersReasoningIntoTheRowOrHistory` 四个红。改成只在 `NO_VIEW` 结束时说，且由循环线程解析（见 §3 末）。
2. **在 Main 上等 shell**：`finishRun` 在 Main 上跑，`careLine()` 会读系统设置、同意后还要等宽限期 + shell 往返。改成循环线程解析、`finishRun` 只拼句子（见 §3 末）。

已知与本单无关的时序 flake（单独跑均通过，改动前后都存在，报告里点名以免误判）：
`RealCallControllerTest.aSpokenConfirmAllowsExactlyOnce`、`DeleteRaceGateTest.theItemItselfStillDeletes`、`VoiceBarFixGateTest` 的 abandon、`ChatsTest` 的删除确认（AUDIT-H / THINK-FIX1 报告里都记过同一批）。

## 7. 四模块真实退出码

```
> Task :appui:testDebugUnitTest
BUILD SUCCESSFUL in 1m 37s
96 actionable tasks: 96 executed
EXIT=0
```

| 模块 | 用例 | 失败 | 跳过 | 本单新增 |
|---|---|---|---|---|
| `:m0c-core` | 303 | 0 | 0 | 0（未改动） |
| `:m0c-lib` | 138 | 0 | 0 | 53（`AccessibilityTest` 17、`AudioTest` 19、`DeviceStateTest` 12、`OneWakeLockTest` 3、`CareSettingsTest` 2） |
| `:agent` | 608 | 0 | 0 | 4（`DeviceGateLoopTest`） |
| `:appui` | 324 | 0 | 0 | 0（未改动，两个文案门禁检查新 key） |

`| tail` 没出现过：命令直接打印真实退出码（`EXIT=${PIPESTATUS[0]}` 取自 gradle 进程本身，不是管道末端）。

## 8. 待真机验证（我没碰模拟器 5560）

| 项 | 怎么验 | 已知风险 |
|---|---|---|
| `isDeviceLocked` 在 vivo/OriginOS 上的行为 | 跑任务时按电源键 → 任务应显示「等你解锁」且**不**继续点；解锁后自动续跑 | `[INFERENCE]` 没在 vivo 上量过；HyperOS 的坑已按 Mika 的记录规避 |
| 漏发 `USER_PRESENT` 的 ROM 上轮询是否真的救回来 | 同上，但在熄屏/解锁后观察是否重读 | 500 ms 轮询在极端省电策略下可能被限流 |
| `appops set ... PLAY_AUDIO deny` 是否真的不出声且不抢焦点 | 拿一个有通知音的 App（如设置）跑任务 | Mika 说 `deny` 的修法未真机验证；`ignore` 反而会抢焦点 |
| 账本在进程被杀后的还原 | 任务进行到已静音 → 强停 App → 重新打开 | 需要 shell 通道在重开后能连上 |
| 无障碍自愈（用户同意后）在 vivo 上是否被 i管家标记 | 打开开关 → 手动关掉无障碍 → 触发 | 这正是默认关的原因；真机结论会决定默认值是否要改 |
| 部分唤醒锁是否真的改善 HyperOS 冻结 | 长任务（>30 min）观察是否被冻 | 30 分钟上限后只剩屏幕锁与前台服务 |

## 9. 与不变量的关系（没退步）

- 逐动作过 `DispatchGate`/`ApprovalEngine`：没碰；闸门只在**动作之前**多问一次「手机可用吗」。
- 敏感点击只用 `ACTION_CLICK`、ref 带观察戳、`UNCERTAIN` 不重试：没碰。等解锁反而**减少**了「点到黑屏导致 `UNCERTAIN`」。
- 模型不能自选 App：没碰（静音只作用于任务已选定的包）。
- 文案走资源中英两份：是（§5）。
- 不调用真实模型、不碰 Compose、不碰模拟器 5560：是。
- `DisplayAgentLoop`/`ModelPrompts`/`EngineSession` 的**排队**部分：`EngineSession` 我只在 run body 的 `try/finally` 和 `send()` 开头加接线，没有改 C 的队列/触发器逻辑；`DisplayAgentLoop` 只加了一个可空参数与一次 `when`。
