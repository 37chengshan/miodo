# VD-1124-DISPLAY 报告（会话 A，worktree port-1123-phonego）

分支 `fix/vd-frames-1123`，基线 `ui/walk-1120`（`3bab1d8`），合并提交 `1d0c9d3`。未 push。

## 参考对照（动手前读过）

| 参考 | file:line | 用了什么 |
|---|---|---|
| Mika (Apache-2.0) | `app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt:1846-1898` | `displayFlags(sdk, trusted)`、`retryWithoutTrust` 的判据（SecurityException）、13/14 的门槛 |
| Mika | `ShellService.kt:95-130` | trusted 建屏 → SecurityException 才重试；`setFullscreenWindowingMode`、`setImePolicy`、`DisplayAwake.needed` |
| Mika | `ShellService.kt:247-283` | `startActivityAsUser` + `ActivityOptions.setLaunchDisplayId`，失败才退 `am start --display` |
| Mika | `ShellService.kt:667-672` | `inUseOnMainScreen`（用户在主屏用着就不拉起） |
| Mika | `cap/phone/a11y/ScreenAccessibility.kt:169-212` | `takeScreenshot` 取主屏画面、SECURE_WINDOW 错误码、间隔重试 |
| PhoneGo (MIT) | `phoneagent/core/agent.py:1251-1273`、commit `6be6d1f` | 逃逸拉回；**按尝试次数**计上限；成功被下一次按键抵消也算一次 |
| PhoneGo | commit `5af9477` | `dumpsys activity activities` 会把 task 列在待过的每个屏下 → 用 stack list 的 displayId |
| PhoneGo | `phoneagent/core/agent.py:701,1005` | 拉回发生在判定页面之前（我们做成每次读屏前） |

## 1 判别实验

主控已在 vivo 上跑完（`VIVO-FINDINGS-1123PM.md`），按指示不再自跑探针。结论按真机为准：

- 可信标志：可建、空屏不镜像、主屏焦点保留、淘宝冷启动留在虚拟屏。
- 不可信（Mika fallback）：空屏无帧、淘宝冷启动落到主屏、画面黑 → **不作为产品回退**。
- 启动方式不是关键变量：可信 + `am` 也留得住。
- 旧 Public-only 标志：空屏镜像主屏（套娃根因），且 app 已在屏上后帧数不再增长。

我在 5556 上的复验尝试记录：`emu.sh up 5556 xiaopiao-phone-3` 两次；第一次 adb 不可见（进程存活但未注册），杀掉重来；第二次 `sys.boot_completed` 始终为空、`cmd activity` 返回 "Can't find service: activity"、logcat 停在相机服务注册，机器 load average 34.8。判为环境起不来，已 `emu.sh release 5556` 并只关了自己启动的那台。**因此 §2/§3 的真机/模拟器行为未验证**，只有单测与编译通过。

## 2 按结论改产品代码

- `m0c-lib/src/main/java/com/pocketagent/helper/DisplayFlags.java`（新增，纯 JVM，进 helper dex）
  - 可信集合 = PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|DESTROY_CONTENT_ON_REMOVAL + 13+ TOUCH_FEEDBACK_DISABLED + trusted: TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED + 14+ trusted: OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED。
  - 常量按名字从 `DisplayManager` 取；缺失的名字记入 `missing` 并退回文档位移。
  - `isTrustRefusal(t)`：只有 SecurityException 算"信任被拒"。
- `m0c-lib/src/main/helper/com/pocketagent/helper/Main.java`
  - 用可信集合建屏；`SecurityException` → `ERROR trusted-display-refused …` 并 exit 5，**不降级**到不可信屏。
  - `setFullscreenWindowingMode` + IME `LOCAL→HIDE`，两者都走 `ServiceManager("window") + IWindowManager.Stub.asInterface`（Android 17 上 `WindowManagerGlobal.getWindowManagerService()` 抛 ApplicationSharedMemory not initialized）。
  - OK 行带实际 flags；`NOTE display-flags …` 说明信任与缺失项。
- `m0c-lib/src/main/helper/com/pocketagent/helper/Launch.java`（新增）：`startActivityAsUser` + `setLaunchDisplayId`，打印一行 `LAUNCH result=<n>` / `LAUNCH unavailable` / `LAUNCH error=…`。
- `m0c-lib/.../display/LeaseLaunch.kt`：`atmsCommand`；`Refusal.IN_USE_ON_MAIN`。
- `m0c-lib/.../display/MainScreenUse.kt`（新增）：用户是否正看着该 app —— 读**主屏的 focused window**（`LaunchVerify.frontOnDisplay`），不依赖 task list 顺序。
- `m0c-lib/.../M0cService.kt`
  - `launchOnTaskDisplay`：先判 `in_use_on_main`，再 atms（push `/data/local/tmp/pa-launch.jar`，按 `stat` 大小判断是否要重推），**atms 接受不等于成功**：600ms 后用 `LaunchVerify.frontOnDisplay` 证明落在目标屏，否则退 `am start --display`。
  - `captureTaskFrame(main)` → `captureScreenPng`；虚拟屏静态帧失败时依序：helper still → helper `recapture` → **accessibility screenshot of that display**。
- `m0c-lib/src/main/res/xml/accessibility_service_config.xml`：加 `canTakeScreenshot="true"`（F4）。

## 3 逃逸拉回

- `agent/.../display/EscapedApp.kt`（新增，纯 JVM）：按 stack list 的 `RootTask displayId` 判定；只动本 run 的包；`handedOver` 不拉；本屏已有该包 root 视为正常；**上限按尝试次数**（2 次），成功也不重置；超限返回 `GaveUp`。
- `DisplayAgentLoop`：`watchForEscape` 每次读屏前调用；`PullBack` 丢弃手上观察（那是 app 已离开的屏）；`GaveUp` → `HandedBack(ESCAPED_TO_MAIN, detail="vd-escape")`。
- `DisplayRun`/`EngineSession` 接线（`service.listRootTasks()` + `service.moveTask(id, displayId)`，与 handover 同一套 `am display move-stack` + 新 listing 核实）。
- 文案：`TextKey.ReasonEscapedToMain`，中英各一条，`reasonArgs` 带 app 名。
- 空虚拟屏：沿用既有 NO_VIEW 兜底（有原因、有界），本次把逃逸这条的沉默补上并在日志里点名包名。

## 4 截图兜底

- 静态截图失败 → helper 的 `recapture`（内存中的上一张）→ `AccessibilityService.takeScreenshot(displayId)`。
- 敏感页 / FLAG_SECURE / blocklist：字节仍走既有 `FrameSample` 判定，没有新旁路。
- **不是**视频帧：MediaCodec 硬件解码只渲染到 Surface，流本身是 H.264，没有可交给 OCR 的软件位图；把编码单元当画面是假数据，所以改用同一块屏的第二条真实采集通道。

## 配对（F10/F14，单独提交）

- `armPairingTransport`：已装 shell **先探活**（`id`），失败则 `clearShellTransport` 并重新 arm。
- `Pairing.Result` 带 `failure: Throwable?`；`classify` 按类型（AEADBadTagException→WRONG_CODE，Connect/SocketTimeout→NO_PORT），字符串兜底补中文。
- `PairingNotice.Connected` 新增：SPAKE2 成功只说 `Paired`，arm+探活成功才说 `Connected`；failed arm 永不说 Connected。
- `onDisconnected`：Ready/Connecting → Disconnected(reason)；从未连上不编造掉线；配对中保留自己的结论。已有调用方（transport 清除）。

## 测试结果（真实退出码）

```
./gradlew :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest --rerun-tasks
BUILD SUCCESSFUL (1m 8s)
tests 1371  fail 0
```

新增/改写的测试：

| 测试 | 覆盖 |
|---|---|
| `DisplayFlagsTest`（7） | 可信集合逐位；不可信只差信任位；13/14 门槛；平台缺名字；只有 SecurityException 算信任拒绝 |
| `MainScreenUseTest`（7） | 主屏 focused window = 目标包 → IN_USE；别的 app/无焦点/读不到 → FREE；分屏作用域 |
| `EscapedAppTest`（12） | 正常、拉回、handover 不拉、别的 app 不动、**上限按尝试**、拒绝也计数、capped 只记一次、本屏有 task 不拉、主屏 run、读不到不算逃逸 |
| `PairingTruthTest`（12） | 类型分类、包装 cause、NO_PORT、双语字符串兜底、公开路径同判、错码未配对→Unpaired、错码已配对不 Ready、Paired→Connected 顺序、arm 失败不 Connected、forget 不 Ready、掉线与从未连上 |
| `VdDiagnosticsTest` / `FrameCopyTest`（前序） | 诊断写入、帧行 stride |

## 没做 / 未验证

- **§2/§3 的真机或模拟器行为未验证**：5556 在本机 load 34 环境下 system_server 起不来（证据见上），5554 属主控。可信标志、atms 落点、逃逸拉回、accessibility 截图全部只有单测与编译保证。
- **§1 探针未自跑**：主控已给结论并明确"不用再做判别实验"，按结论实现；`loop/tools/vd-probe/` 的脚本与 dex 源留作下次可复跑（未提交）。
- `canTakeScreenshot` 在无障碍已授权设备上是否需要重新授权后才生效，未验证（配置变更通常要重连服务）。
- `TaskMove.taskFor` 的顺序假设未动：它只按 id 移动已被点名的 task，不参与"谁在最上面"的判断。
- 未改 `appui/ui`、未改 `DeviceBackends.kt`（归会话 C）、未调用真模型、未读写 key、未 push。

## 接线（给主控）

- §2 的 `in_use_on_main` 目前只 `return false` 且记 `launch-refused reason=in_use_on_main`；结构化的"你正在用"原因需要会话 B 的 `DegradeCause` 契约落地后由 `launchOnTaskDisplay` 的调用方转成 notice。接口建议：新增 `fun launchRefusal(): String?` 或让 `launchOnTaskDisplay` 返回 sealed 结果。
- `TextKey.ReasonEscapedToMain` 已可被界面直接使用；`LoopHandback.ESCAPED_TO_MAIN` 与 `NO_VIEW` 一样带 app 名参数。

---

## 复核轮（f8ff96f 之后，7f36b0d 基线）

合并 `ui/walk-1120`（`7f36b0d`，含会话 B 的 ScreenContract/DegradeCause）为 `20ed26d`。冲突点：仅 `FixedTexts`/`ScreenContract`
与我的 `ReasonEscapedToMain` 相邻，无实质冲突；`EngineSession` 的 `failDispatch`/`refuseRun`/`screenStatus` 保持 B 的写法，
我只在循环结果处理后加了一段 `result = when { ESCAPED_TO_MAIN -> resolveEscape(...) }` 与一个新方法 `resolveEscape`，
另在 `readinessFor` 里加了一个 `when` 分支。

| # | 复核意见 | 处理 | commit |
|---|---|---|---|
| 0 | appui 语言门失败（FixedTexts 与 values-en 不一致） | `ReasonEscapedToMain` 改用 app 名参数 | `9d402b3` |
| 1 | 拉回成功后用旧画面（严重） | 新增 `Verdict.Moved`；循环丢弃旧观察并跳过本轮读；失败移动也跳过读 | `9d402b3` |
| 2 | helper 按字节数判版本 | 路径带 SHA-256（`pa-launch-<hash>.jar`） | `1e358a3` |
| 3 | atms 只等 600 ms 就判 | 250 ms × 8 s 轮询 `LaunchVerify`；落主屏 → 拒绝且不重启；未确认 → 不重启 | `1e358a3` |
| 4 | 错码假成功：密钥先落盘 | `pair-unproven` + `pair-ok.txt`；`hasPairingKey` 需握手证据；端到端 6 条 | `a844a63` |
| 5 | forget 后 transport 必须清 | 生产链路传 `clearProof` → `clearShellTransport`；测试 | `a844a63` |
| 6 | GaveUp 走 askDegrade；in_use 结构化 | `EscapePolicy`（Auto 问 / VirtualOnly 停 / Foreground 留）；`DegradeCause.IN_USE_ON_MAIN` | `2e89566958` |
| 7 | 旧路径与晚到回调 | 删除无用分支；`captureScreenPng` 按尝试 id 发布结论 | `1e358a3` |

### 四个模块

```
: m0c-core:test            668 tests 0 fail
: m0c-lib:testDebugUnitTest 250 tests 0 fail
: agent:testDebugUnitTest  1163 tests 0 fail
: appui:testDebugUnitTest   453 tests 0 fail
```

### 变异验证（都会变红）

| 变异 | 红在哪 |
|---|---|
| `Verdict.Moved` 改回不丢观察 | `EscapeReadTest.aVerifiedPullBackIsNotTheScreenTheRunKeeps` |
| 失败移动仍然读屏 | `EscapeReadTest.aFailedMoveIsNotReadAsAWorkingScreen` |
| `hasPairingKey` 改回“有 key 即已配对” | `PairingTruthTest.aFreshInstallWithAWrongCodeIsNotPaired`、`anIdentityMintedByAnAttemptNeverCountsAsPaired` |

### 仍未做

- 设备/5556 验证（主控统一排）。
- `resume_on_main` 的续跑语义：目前是“说明发生了什么”，不假装任务已完成；真正的续跑需要在主屏上重建 loop，未实机验证前不做。
- `IN_USE_ON_MAIN` 与 `resume_on_main` 的文案、卡片：主控补。

---

## 批次 3（基线 f9d9b1b）

### 1. A3 剩下的一半：OCR 兜底认多包

`TextScreenFallback.viewFor` 新增 `Set<String>` 重载；`viewFrom` 选窗口时先取“本 run 允许的包里的最后一个 APPLICATION 窗口”，
找不到才退回旧行为。`DisplayAgentLoop` 新增 `ocrFallbackForPackages`，每次读屏时用 `allowedPackages.current()` 现取现传
（该集合会在证据下增长，接线时取一次就永远是旧包）。`DisplayRun` 同时传两种形态，旧调用保持兼容。

### 2. 主屏（display 0）没有画面

- 路由：`M0cService.captureTaskFrame(0)` → `captureScreenPng(0)` → `AccessibilityService.takeScreenshot(0)`。
  `MainScreenCapture`（纯函数 + 4 条测试）固定了“0 走无障碍截图、leased 走 helper（still → recapture → 无障碍截图）”的顺序。
- 悬浮球不进截图：`OverlayHost.hideForScreenshot()` / `restoreAfterScreenshot()`，`BallApprovalUi` 转发；截图前隐藏、
  `finally` 立即还原，另挂 10 s 兜底还原；审批卡（Review）在屏时不截，返回 `ball_review_visible`。
- 敏感页 / FLAG_SECURE / 黑名单：字节仍走既有 `FrameSample` 判定，无新旁路。

### 3. `letGestureThrough` 审查（三个真问题，已修）

| 问题 | 证据 | 修法 |
|---|---|---|
| 双次手势重叠：第二次到达时 `removeCallbacksAndMessages(LET_THROUGH)` 抹掉第一次的超时，随后第一次 `putBack` 在第二次手势期间还原气泡 | 旧代码 1265-1269 | `GesturePassThrough` 引用计数 + 代际令牌；只有计数归零的 release 才还原，超时清零并推进代际 |
| `putBack` 漏路径：`enqueueGesture` 的 `awaitResult` 未被调用（异常/取消）就永远不还原 | DeviceBackends 916-951 | 超时无条件还原；迟到的 release 因代际不符而 no-op |
| `lets()` 可被伪造：只比窗口标题 + 矩形，任何无障碍服务都能加同名同尺寸 overlay 把自己排除出 hit test | OverlayHost 191-198 | 追加 `window.root.packageName == context.packageName` |

`GesturePassThroughTest`（7 条）覆盖：单次、重叠、超时兜底、迟到 release、超时后又起新手势、5 层重叠。

### 4. 5556 真虚拟屏验收：**未完成**

- `emu.sh up 5556 xiaopiao-phone-3` 起机后 system_server **反复崩溃**：zygote 在 `JNI_CreateJavaVM` →
  `art::GetDefaultBootImageLocation` 处 SIGABRT（crash buffer 每 5 s 一次，20:14:47–20:15:22 共 8 次），
  `service check activity/package` 均 not found，`install` 报 `Can't find service: package`。
  这是 AVD 镜像/ART 启动镜像的问题，不是本分支代码；该 AVD 已不可用，我 release 了租约并只关了自己起的那台。
- 5560 归主控（`emu.sh who` 显示 `5560: main`），按要求未触碰。
- 因此四项目均**未验证**：自动模式 3 次「打开设置看 Android 版本」、目标 app 逃主屏 1 次、虚拟屏打开后主屏是否跳前台、
  实时画面是否为目标 app 而非镜像。**没有用单测代替**。
