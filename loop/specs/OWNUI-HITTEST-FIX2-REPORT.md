# OWNUI-HITTEST FIX2 报告 — 真机 e2e 里「自己挡自己」

分支 `audit/hittest-fix2`（worktree `/tmp/pa-hit`，rebase 到 `t10/integrate` `f59427b`）。只动 `m0c-core`、`m0c-lib`，未碰 UI，未开模拟器。

## 现象（来自 e2e 记录）

18 个用例里每个 `focus` 步骤都是 `NOT_DISPATCHED / occluded_by_window`，遮挡者是：

```json
{"event":"occluded","kind":"tap","windowType":"APPLICATION",
 "pkg":"dev.pocketagent.appui.proto","layer":"0"}
```

即 Inbox **自己的**窗口；目标是 `ref=dev.pocketagent.appui.proto:id/input`（`logcat-E1-happy-button.txt:466`）。用例仍然绿，只因为 focus 失败后有后续步骤兜底。

## 根因

`ScriptedPlan.request()` 给每个目标写 `windowId = 0`（`ScriptedPlan.kt:228`）。这个 0 在契约里就是「未指定」：

- `M0cService.resolveNode` 用 `target.windowId > 0 &&` 判断，所以 0 表示「哪个窗口匹配都行」——观测与节点解析都正常；
- 但 `HitTest.test` 用 `top.windowId == targetWindowId` 做**身份**比较，`0` 永远不等于真实窗口 id。

于是：该点最上层是 Inbox → 目标 id 是 0 → 不相等 → 判 `occluded_by_window`，被自己挡住。

`windowId = 0` 一共 4 处使用（`M0cService.kt:635,1213`、`ScriptedPlan.kt:83,228`），是既定契约而非某处笔误，所以**修在消费端**：hit-test 遇到 0 时按节点解析真实窗口，而不是逐个改调用方。

## 修法：按窗口身份匹配，不是按包名

`HitTest.test()` 新增 `resolvedTargetWindowId: Int?`：

```kotlin
val expected = if (targetWindowId > 0) targetWindowId else resolvedTargetWindowId
    ?: return Occluded(...)          // 解析不出来 → 仍然拒绝
if (top.windowId == expected) return Clear
```

设备侧（`DeviceBackends`）在 `windowId <= 0` 时用 `service.resolveNode(target)?.windowId` 解析：

```kotlin
val resolved = if (prep.request.target.windowId > 0) null
               else runCatching { service.resolveNode(prep.request.target)?.windowId }
                        .getOrNull()?.takeIf { it > 0 }
```

三条边界，测试各一：

| 情形 | 结果 |
|---|---|
| 目标 windowId 缺失，解析到元素自己的窗口 | **放行**（修的就是这条） |
| 目标 windowId 缺失，但我们自己的 overlay 盖住该点 | **拒绝**——同包不放行，仍是窗口身份匹配 |
| 解析不出真实窗口 | **拒绝**（fail-closed，不猜"大概是 inbox"） |
| 目标 windowId 明确给出 | 仍然严格比较，不被元素窗口覆盖 |

journal/recorder 里额外记 `occluderWindowId` 与 `resolvedTargetWindowId`（`0` 表示没解析出来），下次同类问题不必再靠猜。

## 验收

`./gradlew :m0c-core:test`（含既有 162 个 + 新增 4 个）、`:m0c-lib:compileDebugKotlin` 全绿。

### 先红后绿

`ZeroWindowIdTapTest` 是照着 e2e 的实际形状写的（`windowId=0`、点在 Inbox 内、Inbox 在最上层）。**先跑在原代码上是红的**，改完 `HitTest` 后转绿。

### 变异表（2 条，各变红后还原）

| 变异 | 变红的测试 |
|---|---|
| M1 忽略 `resolvedTargetWindowId`（即保留原 bug） | `aZeroWindowIdResolvesToTheElementsWindowAndIsNotOccluded` |
| M2 把「解析目标窗口」退化成「用最上层窗口」（同包即放行的近似错误） | `aZeroWindowIdStillRefusesWhenAnOverlayOfTheSamePackageCoversThePoint`、`aZeroWindowIdWithNothingResolvableIsRefused` |

M2 这条特意做出来，是因为「同包就放行」是最容易写的错修法，它会同时放过我们自己的 overlay。

## 未做

- 真机复验：e2e 由 A 跑。预期 focus 步骤从 `NOT_DISPATCHED/occluded_by_window` 变成实际点击成功；若仍有遮挡，recorder 里的 `occluderWindowId`/`resolvedTargetWindowId` 会直接指出是哪一层。
- 没有去改 `ScriptedPlan` 等调用方的 `windowId = 0`：那是契约里的「未指定」，消费端解析才是正确位置。
