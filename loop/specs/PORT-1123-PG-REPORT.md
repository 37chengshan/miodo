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

## 第 0 步结论（先调查再写）

**有检测，但只在读屏前，且只在移植后。** 原产品没有任务进行中的“目标包跑到 display 0”检测；`EngineSession` 只有交接路径的 `currentTaskDisplay()`/`visibleOnMainScreen()`，用在**建立** run 之前，不是每步。

现在的检测与处理（`agent/.../DisplayRun.kt:134` → `EscapedApp`）：
- 每次读屏前调 `watchForEscape`，判定依据是 `cmd activity stack list` 的 `RootTask displayId`（`5af9477` 的结论：`dumpsys activity activities` 会把 task 列在它待过的每个屏下，不可用）。
- 本屏已有该包 root → `Fine`；否则主屏有该包 root → `PullBack`；`TaskMove.move` 挪回并用新鲜 listing 核实。
- **按尝试次数**计上限 2（`EscapedApp.maxAttempts`），成功也不重置；超限 `GaveUp` → 走既有 handback（`ESCAPED_TO_MAIN`），不新造 UI。
- 交接中（`handedOver != null`）不拉回；只动本 run 的包，主人自己的 app 永不触碰。
- 日志一行：`vd-escape pkg=... attempt=n outcome=pull|moved|refused|unverified|capped task=...`（`EscapedApp.kt:108-127`）。
- 拉回成功 `Verdict.Moved` 会让循环丢弃手上的观察并重读，避免用 app 已离开那屏的画面去规划（§1 复核的严重项）。

**空白帧**（`BlankFrame.kt:26-44`，`TextScreenFallback.blankFor:91`）：采样 40×60 网格，`r+g+b>24` 记为非黑，<1%（10‰）判空白；空白不计入停滞（`StallWatch.kt:44`）、不计为“页面没变化”（`RunObserver.kt:53-60`，记 `step action=blank`）、不交给规划器；短等后重截。受保护屏与空白分开报告（`BLANK_OUTCOME` vs `Protected`）。

## 真机实测（emulator-5554，API 34，helper 建屏 display 12/13，已释放租约并关闭）

- `am display move-stack 147 12` → `cmd activity stack list` 显示 `RootTask id=147 ... displayId=12`；`move-stack 147 0` → `displayId=0`。
- 逃逸判定读真实 listing：`RootTask(id=147, displayId=0, pkg=com.android.settings)`，`PullBack.taskId=147`，移动后由新鲜 listing `verified=true`。
- 真实页面帧（1080×2400）：25 种色调、1000‰ 非黑 → 不空白；空虚拟屏 `screencap -d 13` 写出 **0 字节**（平台拒绝截空屏），这正是产品必须走 helper 采集、由本类判定的原因。

## 测试

四个模块全绿（`./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest`）：
`m0c-core 692 / m0c-lib 286 / agent 1285（1 skip）/ appui 469`，0 fail。

新增关键测试：`RealListingTest`、`RealEscapeListingTest`（真实 listing，含 home root 子任务号不同、`unknown` 任务）、`RealEscapeRoundTripTest`（opt-in，`-Dpa.real.adb=<serial> -Dpa.real.display=<id>`，默认 skip 保持无设备也能跑）、`BlankFrameRealFrameTest`、`CaptureWindowTest`、`GesturePassThroughGateTest`。

## 没做 / 未验证

- 没有跑完整 agent run（不调用真模型），所以“一次真实任务里逃逸被拉回”的端到端仍是主控真机确认项。
- vivo 上的可信标志行为沿用 `VIVO-FINDINGS-1123PM.md` 的结论，本机未复跑。
- 空白帧的“短等后重截”上限由 `f37a25b` 的测试固定，但没有在真机上观测到一次真实的挪屏后空白窗口。
