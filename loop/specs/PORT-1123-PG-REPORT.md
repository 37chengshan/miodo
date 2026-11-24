# PORT-1123-PG 报告：逃逸拉回 + 空白帧（侧分支）

分支 `fix/vd-frames-1123`（worktree `port-1123-phonego`）。**未合入 `ui/walk-1120`，未 push。**

## 提交

| sha | 内容 |
|---|---|
| `418abf4` | 逃逸拉回 + 空白帧（PhoneGo `6be6d1f`、`5283a24` 的意图，Kotlin 重写） |
| `0c4b81c` | 空白等待有上限；受保护屏交还主人 |
| `cf85467` | 测试：时间上限由“允许多少次读”断言 |
| `9962381` | E1–E3（窗口截图 / overlay 窗口 id / 手势开关原子化）+ 真实 listing 与真机往返测试 |

`9eb6cb0`/`f37a25b`/`b4c505b` 原在 `37chengshan/port-1123-phonego`（旧基线 `9bcaaa3`，落后 95 个提交）。这次用 cherry-pick 把三条意图搬到新基线，冲突只在 `TextScreenFallback.viewFor`（E1 已把它改成 frame 形态）：保留 frame 供给像素，并入 `lastJudgedGeneration` 记账。

## 第 0 步结论（更正）

**上一版报告这条写错了。** base `584c9a6` 里已经有任务进行中的逃逸检测：`DisplayAgentLoop:569` 的
`watchForEscape` → `EscapedApp`，`DisplayRun:113` 接线，`EngineSession` 传入 `listTasks`/`moveTask`，放弃后
`ESCAPED_TO_MAIN` → `EscapePolicy`（Auto 问 / VirtualOnly 停 / Foreground 留）。

我这次又加了一套 `VdEscapeGuard` + `recoverDisplay`，跑在既有机制**前面**：两套各有 2 次预算（最多 2+2），
前一套静默拉、到上限也不进 `EscapePolicy`。这是重复机制 + 预算翻倍，已删除：

- 删除 `agent/.../display/VdEscapeGuard.kt` 与其测试；
- 删除 `DisplayAgentLoop.recoverDisplay` 参数与调用点、`DisplayRun.guardDisplay` 透传；
- 删除 `EngineSession` 三处 `VdEscapeGuard(...)` + `guardDisplay = { escape.check() }`。

**更正（a13 复核）**：我上一版写「真正新增的部分并入既有 `EscapedApp`」也不实。`EscapedApp.kt` 对 int 分支
**零改动**——交接进行中不拉（`handedOver`）、已在本屏不算逃逸（`roots.any { displayId == ownDisplay }`）本来
就在 base 里，我一条也没加。我新增的只有**测试**（`EscapedAppTest` 三条真实 listing 形状、`EscapedAppTest` 三条
上限、`EscapePolicyTest` 一条串联、`BlankFrameLoopTest` 一条改挂 `watchForEscape`）。也就是说 a11 的 G1 处理是
「删掉第二套、保留原来那套、补测试」，不是「把优点搬过去」。

**总拉回上限只有一个数**：`EscapedApp.MAX_ATTEMPTS = 2`。

到上限后每种模式的去向（`EscapePolicy.actionFor`，各有测试 `EscapePolicyTest`）：

| 模式 | 到上限后 |
|---|---|
| Auto | `Ask`：走既有 `DegradeNotice`/`answerDegrade` 问主人；拒绝则以原因结束 |
| VirtualOnly | `Stop`：绝不碰主人屏，带原因收尾 |
| Foreground | `Stay`：本来就在主人屏上，没有“逃逸”，继续跑 |

`theCapHandsTheSameGaveUpToEveryModeAndTheModeDecides` 把「同一个 `GaveUp` → 三种去向」串成一条测试。

## 真机实测## 真机实测（emulator-5554，API 34，helper 建屏 display 12/13，已释放租约并关闭）

- `am display move-stack 147 12` → `cmd activity stack list` 显示 `RootTask id=147 ... displayId=12`；`move-stack 147 0` → `displayId=0`。
- 逃逸判定读真实 listing：`RootTask(id=147, displayId=0, pkg=com.android.settings)`，`PullBack.taskId=147`，移动后由新鲜 listing `verified=true`。
- 真实页面帧（1080×2400）：25 种色调、1000‰ 非黑 → 不空白；空虚拟屏 `screencap -d 13` 写出 **0 字节**（平台拒绝截空屏），这正是产品必须走 helper 采集、由本类判定的原因。

## 测试

四个模块全绿（`./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest`）：
`m0c-core 692 / m0c-lib 288 / agent 1290（1 skip）/ appui 469`，0 fail。

| 项 | 测试 |
|---|---|
| G1 唯一机制 | `EscapedAppTest.theRealListingIsReadByPackageNotByChildId`、`theRealEscapedListingIsPulledBackOnce`、`theCapIsOneNumberForTheRunAndGaveUpIsWhatTheLoopSees`；`EscapePolicyTest.theCapHandsTheSameGaveUpToEveryModeAndTheModeDecides`；`BlankFrameLoopTest.a pull that worked drops the screen read before it`（改挂 `watchForEscape`） |
| G2 虚拟屏先 lease、窗口图不喂活画面 | `OcrFallbackTest.aWindowPictureIsNotTheLiveStill`（整屏给、窗口图不给） |
| G3 allowed 是活集合 | `OcrFallbackTest.thePackagesToPhotographAreTheCallersLiveSet` |
| G4 origin 来自同一列表、缺失即拒绝 | `CaptureWindowTest.aCandidateWithoutBoundsCannotBePhotographed`、`theOriginIsTheCandidatesOwnBoundsNotASecondLookup` |
| G5 secure → protected、rate-limit 重试一次 | `OcrFallbackTest.aSecureWindowIsProtectedNotNoCapture`、`anOrdinaryCaptureFailureIsStillNoCapture` |
| G6 protected 按 observation | `OcrFallbackTest.aProtectedReadDoesNotPoisonTheNextObservations` |
| 真实 listing 形状 | `RealListingTest`、`RealEscapeListingTest` |

变异验证（都变红）：

| 变异 | 红在哪 |
|---|---|
| origin 缺省也算有（`hasOrigin` 恒 true，即回到 0,0 兜底） | `CaptureWindowTest.aCandidateWithoutBoundsCannotBePhotographed` |
| allowed 写死（`viewFor` 传 `emptySet()`） | `OcrFallbackTest.thePackagesToPhotographAreTheCallersLiveSet` |
| 预算翻倍（`MAX_ATTEMPTS = 4`，等价恢复 2+2） | `EscapedAppTest` 三条（`theCapIsLoggedOnce`、`theCapCountsAttemptsNotFailures`、`aRefusedPullIsStillAnAttempt`） |

## a13 复核（窗口缩放与两条路一致）

| 项 | 处理 | 测试 |
|---|---|---|
| J1 缩放用错了基数 | `FrameGeometry` 改存 `sourceWidth/sourceHeight`（窗口截图=窗口，整屏静帧=屏幕），`toScreen = origin + x*source/picture`；`CapturedFrame`/`Candidate` 带窗口 bounds 的宽高，拍后复核也比较尺寸；点必须落在图片内且结果落在窗口内 | `OcrFallbackTest.aScaledWindowPictureMapsByTheWindowsSizeNotTheDisplays`、`SightTapTest.aWindowCandidateBecomesAPointInsideItsDialog`（手算常量 540/1130）、`aHalfSizePictureIsScaledUpToTheWindow` |
| J2 两条路不一致 | OCR 与 vision 共用 `FrameGeometry.toScreen` | `OcrFallbackTest.ocrAndVisionAgreeOnTheSameWindowPicture`、`ocrAndVisionAgreeOnAHalfSizePicture`（同时断言两路相等） |
| J3 bound 不看 protected | 与 `sampleFrame` 一致，安全页返回 `SECURE_CAPTURE` 并置 protected | `aSecureWindowInTheVisionPathIsProtectedNotNoCapture` |
| J4 二次 OCR | 有包集版就只用它 | `BlankFrameLoopTest.a fallback that returns no view is not asked twice`（单包版调用 0 次） |
| J5 负坐标当“没有” | `Candidate.bounds` 改可空；-1 / -40 是合法值 | `CaptureWindowTest.aWindowPartlyOffTheTopOfTheScreenStillHasBounds` |
| J6 窗口不比对 | `frame.windowId != 0` 必须等于 view/bound 选中的窗口，否则 `WINDOW_MISMATCH` | `aWindowPictureOfAnotherWindowIsRefused` |
| J7 悬空注释 / 死代码 | 删 `DisplayRun` 那行注释；删无人调用的 `captureMainScreenPng` | 编译 |
| J8 报告不实 | 见上文更正 | — |

变异（都变红）：换回 display 缩放（J1）、OCR 只加 origin（J2）、bound 忽略 protected（J3）、恢复 `?:` 二次 OCR（J4）、删窗口比对（J6）。

## 模拟器验收（emulator-5554，API 34；不是真机）

- **唯一机制拉回并有日志**：helper 建屏 display 2，Settings 任务 150 用 `am display move-stack 150 2` 上屏、
  `move-stack 150 0` 造逃逸后，`RealEscapeRoundTripTest`（opt-in）让产品的 `EscapedApp` 读真实 listing：
  `vd-escape pkg=... attempt=1 outcome=pull task=149`、`attempt=2 outcome=pull`、`attempt=3 outcome=capped`，
  断言到 `GaveUp`。**只有这一套**，`VdEscapeGuard` 已删。
- **对话框 OCR 一次点中**：真实 1080×2400 主屏帧 + 对话框窗口 (60,800) 960×700，`OcrView.build(originX=60,
  originY=800)` 后点 (540,1130) 落在框内 —— `DialogTapOnRealFrameTest`。
- **虚拟屏 OCR：未完成**。该 AVD 上 helper 建的虚拟屏一帧都不产出（`frame` 命令回 `NOFRAME` 三次），
  `screencap -d <vd>` 写出 **0 字节**（系统不截空/非默认屏）。所以“虚拟屏 OCR 一张”在这台模拟器上无法证明，
  只有 G2 的路由与单测保证。这是环境限制，不是产品判断。

## 没做 / 未验证

- 没有跑完整 agent run（不调用真模型），所以“一次真实任务里逃逸被拉回”的端到端仍是主控确认项。
- 虚拟屏 OCR 一张：该 AVD 的虚拟屏不产帧（`NOFRAME`），`screencap -d` 0 字节，未证明。
- vivo 上的可信标志行为沿用 `VIVO-FINDINGS-1123PM.md` 的结论，本机未复跑。
- 空白帧的“短等后重截”上限由测试固定，但没有观测到一次真实的挪屏后空白窗口。
- 模拟器已 `emu.sh release 5554 workerA` 并关闭；5560 未触碰。
