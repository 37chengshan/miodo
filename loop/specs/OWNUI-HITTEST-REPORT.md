# OWNUI-HITTEST 报告 — 注入前逐点 hit-test

> FIX1（三处）已落实，见文末。

工作目录 `/tmp/pa-hit`（branch `audit/ownui-hittest`，基于 `t10/integrate` `7c7815a`，已含 SEC-PWD）。只动 `m0c-core`、`m0c-lib`，未碰 UI，未开模拟器。

## 问题（已修复）

`DispatchGate` 只检查目标元素与它的窗口类型。点击按**坐标**注入，所以在观察与派发之间，我们自己的浮层、审批卡片、系统窗口或别的 app 窗口盖住这个点时，这一下会落到别的东西上。

## 做法

| 层 | 文件 | 内容 |
|---|---|---|
| 纯逻辑 | `m0c-core/engine/HitTest.kt`（新） | `OcclusionWindow`（windowId/pkg/layer/type/bounds/isTargetActivity）→ `HitTestResult`（Clear / Occluded(reason, windowType, pkg, layer) / OffScreen）。取**覆盖该点的最高 layer**，只有它等于目标 windowId 才放行 |
| 设备 | `m0c-lib/M0cService.captureOcclusionWindows()` | 枚举**全部**窗口（不只 application：系统对话框、通知栏、IME、我们自己的 overlay 都要算），带 layer/bounds/窗口类型；只有 bundled inbox 标 `isTargetActivity=true` |
| 注入 | `m0c-lib/DeviceBackends.enqueueGesture()` | 手势真正发出**之前**跑 hit test；拒绝则不调 `dispatchGestureAt`，记 `occluded` 事件（只记窗口类型与包名，不记标题或文字） |
| 记录 | `ApprovalEngine` | 被拒的 tap 在 journal 里带 `reason=occluded_by_window` 与 `occluder=<Type>/<pkg>` |

`EngineConfig.targetActivity` 的语义未变：inbox 允许被点，其余自有窗口一律算遮挡（`isTargetActivity` 只在 `activity == inboxComponent()` 且 affinity 通过时为 true）。

`ime-key` 手势被排除：它是通过 IME 自己的窗口找键，存的 windowId 是编辑器的，按坐标判会误伤；它不是对屏幕内容的坐标猜测。

## 验收

`./gradlew :m0c-core:test`（134 个，含 26 条 scenario oracle）、`:m0c-lib:compileDebugKotlin`、`:appui:assembleDebug` 全部成功。

### 新增测试（10 个）

| 文件 | 覆盖 |
|---|---|
| `HitTestTest`（9） | 目标在最上层→放行；**我们的 overlay 盖住→拒绝**；系统窗口（通知栏）→拒绝；别的窗口重叠但不盖点→放行；点在屏幕外→拒绝；windows 为空→拒绝；inbox 作为目标不算遮挡；列表乱序仍取最高层；半开区间（相邻窗口不共享边界点） |
| `OccludedTapTest`（1） | 端到端：被遮挡的 tap **不注入**、不报 COMPLETED/DISPATCHED、journal 记下 `occluded_by_window` + `occluder=AccessibilityOverlay/dev.pocketagent` |

### 变异表（4 条，各变红后还原）

| 变异 | 变红的测试 |
|---|---|
| M1「最上层」改成「任意一层」 | `ourOwnOverlayCoveringThePointIsRefused`、`aSystemWindowCoveringThePointIsRefused`、`aWindowListedOutOfOrderStillPicksTheTopOne` |
| M2 空窗口列表当成放行 | `anEmptyWindowListIsRefused` |
| M3 边界改成闭区间 | `boundsAreHalfOpenSoAdjacentWindowsDoNotBothClaimAPoint` |
| M4 引擎丢掉 occluder 明细 | `anOccludedTapIsNotInjectedAndTheJournalNamesTheOccluder` |

### 顺带修掉的真问题

写端到端测试时发现：**批准路径**上设备层自己拒绝（无 gate refusal）时，引擎原本走 `handoff(actionId, "enqueue_rejected")`，把设备给出的真实原因（`occluded_by_window`）和遮挡窗口丢掉了。现在保留 `reason` 与 `occluder`。

同时确认并删除了一段**不可达代码**：`dispatch()` 的 `dispatched = decided.status != NOT_DISPATCHED`，所以 approve 路径 `when` 里的 `ActionStatus.NOT_DISPATCHED` 分支永远走不到（前面已 `if (!outcome.dispatched) return`）。M4 第一版就死在这里——改了不可达分支自然不红。现在该分支只保留穷尽性。

## 未做（按 spec）

- Pinky 的 `accessibilityDataSensitive` 浮层标记：会影响 e2e harness 与 Android 15+ 注入，留待单独评估。
- 真机/模拟器验证：hit test 的实际遮挡行为（尤其 IME 与系统弹窗的 layer）需要设备；JVM 侧只证明决策逻辑与"拒绝→不注入→留痕"的链路。

## FIX1：三处

### 1【fail-open】拿不到 root 的窗口曾经被直接跳过

`window.root ?: continue` 与 `packageName ?: continue` 会把**安全窗口、锁屏/keyguard、部分系统窗口和 overlay** 整个丢掉——而它们恰恰是最该算遮挡的。跳过之后 `HitTest` 看不到它们，点击直接穿过去。

改法：
- 映射抽成纯函数 `OcclusionWindow.fromPlatform(windowId, platformType, layer, bounds: Bounds?, rootPkg: String?)`，Android 常量在纯函数里重复一份，使它离开设备也能测。
- `rootPkg == null` **不丢窗口**：`pkg` 记 `UNKNOWN_PKG = "?"`。它仍占着自己的矩形，因此仍然遮挡。
- 只有**几何拿不到**（`getBoundsInScreen` 失败或 rect 为空）才映射为 null，而 `OcclusionWindow.capture()` 遇到任何一个 null 就返回**空列表**；`HitTest.test` 对空列表判 `OFF_SCREEN`——即整个 capture fail-closed，而不是"看不见就当没遮挡"。
- `typeOf()` 把未知常量一律映射为 `SYSTEM`，绝不让未知值读成目标自己的 APPLICATION 窗口。

| 测试 | 断言 |
|---|---|
| `aWindowWithAnUnreadableOwnerStillOccludes` | `rootPkg=null`、更高 layer、覆盖点击点 → `Occluded(SYSTEM, "?")` |
| `aWindowWithNoGeometryMakesTheWholeCaptureFailClosed` | 任一窗口无几何 → `capture()` 为空列表 → `HitTest.test` 判 `OFF_SCREEN` |
| `thePlatformTypeMappingKeepsUnknownsOnTheSafeSide` | 1/2/3/4 映射正确，未知 99 → `SYSTEM` |

### 2 删掉 `OcclusionWindow.isTargetActivity`

它被计算出来却从未参与判定（`HitTest` 只比 `windowId`），而它的计算会给**每次点击**多跑一遍 `resolveOwnWindowActivity` + `inboxAffinityOk`。已删除；`HitTestTest` 里那条用例改为验证「目标自己的窗口不算遮挡」，并显式说明判定只靠 windowId、包名不参与。

`resolveOwnWindowActivity` 本身保留：它是观测路径原有逻辑，不是这次新增的调用。

### 3 `recycle()`：不需要

`minSdk = 34`；`AccessibilityNodeInfo.recycle()` 自 API 33 起已是 no-op。已在 `captureOcclusionWindows` 的注释里写明，避免以后有人照着老代码补一个无用调用。

### 变异（2 条，各变红后还原）

| 变异 | 变红的测试 |
|---|---|
| M5 包名未知就丢窗口（恢复旧 fail-open） | `aWindowWithAnUnreadableOwnerStillOccludes` |
| M6 无几何的窗口只是跳过、不让整个 capture 失败 | `aWindowWithNoGeometryMakesTheWholeCaptureFailClosed` |

总计：`HitTestTest` 12 个（原 9 + 新 3），`:m0c-core` 137 个测试全绿。
