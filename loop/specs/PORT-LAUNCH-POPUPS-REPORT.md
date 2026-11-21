# PORT-LAUNCH-POPUPS 报告（W1c）

分支 `port/launch-popups`，基线 `t10/integrate 7501297`。

## 1. 启动鲁棒（PhoneGo virtual.py:572-746，MIT）

`m0c-lib/.../display/LaunchVerify.kt`：把 PhoneGo 那个带回退、带 sleep 的 `launch()` 拆成**纯决策**。
规则是上游的，循环和等待交给调用方。

| 判据 | 行为 |
|---|---|
| 目标包在前台 | `Visible` —— 启动成功 |
| 前台是弹窗宿主 | `Dismiss` —— 关掉再看，不算成功也不算失败 |
| 别的包占着前台 | `Unwind` —— 按返回把它退掉（singleTask 的启动活动会让重发落到同一个 task，什么都不动） |
| 读不到 | `Unreadable` —— **不是启动失败** |

`Unreadable` 那条是上游踩过坑写下的注释：「我读不到屏幕」不是「启动失败」。把它当失败，会拒掉所有
dump 恰好失败的应用。所以连续 3 次读不到 → `DisplayLaunch.Uncertain`，而不是 `Refused`。

弹窗宿主集合：上游的两个 permissioncontroller 与 miui，加上国内真正会挡的两个 ——
`com.android.intentresolver`（「选择要使用的应用」）与 `com.vivo.permissionmanager`（关联启动框）。

`LaunchChooser.kt`（Mika LaunchChooser，Apache-2.0）：认「打开哪一个」的分身框。判定是上游的窄规则 ——
窗口属于别的包，且**可点**选项里提到了 App 名。权限框的正文也提 App 名，按钮不提，这就是差别。
不可分辨时（两行同名）返回 null 而不猜：猜错会落进一个没有主人数 据的分身，看起来像「App 正常但空的」。

接线：`LeaseVirtualDisplayDevice.launch` 在 `am start` 成功后做核对，按 `LaunchVerify` 的计划退弹窗/退占用者。

## 2. 按名找 App（Poki，AGPL-3.0，只搬逻辑与数据，Swift→Kotlin 重写）

`agent/.../knowledge/KnownApps.kt`：**只取中文名**（含繁体作为别名），**iOS bundle id 全部丢弃**，
每个包名换成 Android 的。知识库已覆盖的 36 个 App 不重复搬，只补它没有的 11 个
（饿了么、高德地图、百度地图、滴滴、铁路12306、携程、网易云音乐、钉钉、企业微信、腾讯视频、爱奇艺）。

`AppNameResolver.kt`：解析顺序 —— 手机自己的标签 → KnownApps → 知识库别名。三种失败分开：
`NoSuchApp` / `Ambiguous(candidates)` / `NotInstalled(pkg)`。它们要主人做三件不同的事。

两条规则值得单独说：

- **别名不覆盖手机自己的标签。** 主人的手机管那叫什么，那个词就指什么。
- **子串只朝一个方向。** 标签可以比说的话长（「微信（工作）」答「微信」），但更长的短语**不能**匹配更短的
  标签 —— 否则「企业微信」会被答成「微信」，任务就跑进了主人没说的那个 App。

接线：`EngineSession` 在规划后、启动前，用主人原句或计划里的 app 名再解析一次；解析成功就**覆盖**模型
猜的 pkg，解析不到就保持原样（一个已经能用的包名不该被一张不认识它的表弄坏）。

## 3. 弹窗自动关（Poki Repair.swift / Routines.swift:1200-1280）

`m0c-lib/.../display/PopupDismiss.kt`。每条规则都是限制：

| 规则 | 为什么 |
|---|---|
| 静止 0.7 s | 还在动的页面，控件马上要移开；点移动目标 = 按下滑过来的东西 |
| 每步 ≤2、每次任务 ≤5 | 一直冒弹窗的页面是个循环，五次够发现 |
| 词表是**全部**词汇 | 没有「看起来像关闭」的启发式；误报的代价是没人选过的动作 |
| 整个标签必须**正好**是那个词 | 「跳过登录」含「跳过」，但它是跳过登录这一步，会跳过任务需要的东西 |
| 屏上有两个可关按钮 → 不点 | 两个「取消」是答案不明的问题，抛硬币比停下更糟 |
| 命中敏感词 → **拒绝并上报** | 「取消订单」含「取消」。关掉它会毁掉主人付过钱的东西 |

最后一条我第一版写成了**不可达代码**：敏感检查放在「整个标签正好是关闭词」的过滤之后，而「取消订单」
永远过不了那道过滤。改成先检查敏感词、并要求它同时含关闭词，拒绝分支才真的会触发 —— 测试
`aSensitiveActionIsRefusedEvenNextToAnInnocentSkip` 钉住它。

点击走的是调用方的 gate（本组件只产出候选，不点）。

## 4. 测试（新增 30）

| 文件 | 条数 | 覆盖 |
|---|---|---|
| `LaunchVerifyTest` | 11 | 前台可见 / 四种弹窗宿主 / 别的包要退 / 非包名不盲退 / 读不到≠失败 / 计划是两次尝试 |
| | | 焦点行解析（`Window{}` 与 `ActivityRecord{}` 两种形状、`null` 行）/ 分身框识别 / 权限框不算分身框 / 同名不猜 |
| `PopupDismissTest` | 11 | 跳过会关 / 未静止不动 / 两个取消不点 / 两个上限 / 敏感词拒绝（单独与混在正常弹窗里） |
| | | 前缀式标签不关 / 不可点不关 / 英文词表 / 词表外一律不关 |
| `AppNameResolverTest` | 10 | 手机标签优先 / 空格大小写 / 最长标签胜 / 长短语不匹配短标签 / 同名判模糊并列候选 |
| | | 别名表（中英）/ 未安装与未知分开 / 知识库别名 / 名字表内无冲突 |

## 5. 修复的既有测试（不是删测试）

启动核对让三个既有测试变红，因为它们伪造的 shell 对 `dumpsys window` 返回空 —— 在新逻辑下那是
「读不到」，于是启动被判 Uncertain。修的是**假 shell**：让它们回答「刚启动的那个包在前台」。
这是新行为要求测试环境更真实，不是把断言放宽。

`KnownApps.kt` 加进 `NoHardCodedCopyTest` 豁免表并写明理由：那是**App 的名字**，翻译它就不再匹配主人
输入的字，而那正是它的全部功能。

## 6. 没做 / 待验

- **设备未验**（A 在用 5560）：前台核对的 `dumpsys window` 解析按两种已知输出形状写了单测，但真机上
  vivo 的焦点行是否还有第三种形状，需要主控跑一次。
- **弹窗关闭未接进循环**：本任务产出的是决策与上限，接进 `EngineSession` 的观察循环需要改发送入口，
  而 spec 明确说 C 在改那里。给主控接。
- **不碰 `DisplayObservationBackendImpl`**，未改任何 Compose 页面。

## 7. 验收

四模块 `--rerun-tasks`，真实退出码 **EXIT=0**：**1191 tests / 0 failures**
（m0c-core 218、m0c-lib 81、agent 579、appui 313）。本轮新增 30 条。

约束核对：未改任何 Compose 页面/布局；未改 `DisplayObservationBackendImpl`；`EngineSession` 只在规划
产出处加了一段（未碰发送入口，C 在那里改）；未调用真实模型；未使用 5560。
文案：新增的中文串都是 **App 名字**（数据），已在 `NoHardCodedCopyTest` 里逐项注明理由。

## 8. FIX1（主控审查：前台核对读到 display 0，Back 打到用户屏）

**两个都是真 bug，而且叠加起来会在用户主屏上按返回。** 我原来用
`dumpsys window displays | grep -m1 -E 'mCurrentFocus|mFocusedApp'` —— 那是整份 dump 的**第一条**，
也就是 display 0，用户的屏。用户屏上通常是喵办自己，于是判成「别的包在前台」→ Unwind；而 Back 用的是
`input keyevent 4`，没带 `-d`，落到焦点屏，也就是用户屏。**每次启动都可能在用户屏上按一次返回。**

### 改法

1. **按 display 分段解析**：`LaunchVerify.frontOnDisplay(dump, displayId)` 找到
   `Display #<id>` / `Display: mDisplayId=<id>` 那一段，只读段内。**找不到该 display 段返回 null**，
   绝不回落到别的 display —— 回落会拿错误的屏回答问题，那正是这个 bug 的成因。
2. **所有按键带 `-d <displayId>`**：`backOn(displayId)` 发 `input -d N keyevent 4`。
3. **冷启动要等**：`MAX_LOOKS = 10` × `LOOKS_INTERVAL = 250 ms` ≈ 2.5 s（实测 Settings 2.7 s 才出窗口）。
   读到「还没有」不再立刻按 Back。
4. **Unwind 加限制**：`mayUnwind(pkg)` 只允许普通 App；喵办自己的 UI（`dev.pocketagent.` 前缀）、
   systemui、keyguard、生物识别页都拒绝，改为 `Uncertain`。按在我们自己的面板或系统认证页上，是在
   用户屏上做动作。

### 测试（新增 6）

- `theFrontIsReadFromItsOwnDisplayOnly`：display 0 是 `dev.pocketagent.appui.proto`、display 33 是
  `com.android.settings` → 判 33 为 `com.android.settings`，判 0 为我们自己。
- `aDisplayWithNoSectionIsUnreadableNotAnotherDisplay`：没有 33 段 → null，不回落。
- `theWindowDumpShapeAlsoWorks`：`Display: mDisplayId=33` 那种形状也认。
- `unwindingIsRefusedForOurOwnUiAndForSystemAuth`：普通 App 可退；我们自己的 UI / systemui / keyguard 不行。
- `displayZeroShowingOurOwnAppDoesNotCauseABackPress`（主控要求的场景）→ 判 `Visible`，且
  **一条 keyevent 都不发**。
- `everyKeyPressIsScopedToTheVirtualDisplay`：弹窗宿主在本屏 → 确实按了 Back，且**每条** keyevent 命令
  都含 `-d 4`。

### 一处没做到，说清楚

主控要求「能拿到无障碍窗口就优先用它」。**这一轮没有做到**：这一层手里只有 shell，没有
`AccessibilityService`；要从这里读 `windowsOnAllDisplays` 就要依赖 A 正在改的那个后端。我用的是
`dumpsys activity activities` 的按 display 分段 —— 它自己就带 display 归属，且范围锁死在本屏，不会答错屏。
切换成无障碍窗口是更好的数据源，**改动点就在 `readFront` 这一个方法**，等 A 的后端定下来再接。
我把文档里那句「优先用无障碍窗口」改成了事实描述，不留一句说假话的注释。

### 回归

四模块 `--rerun-tasks`：**EXIT=0**，**1197 tests / 0 failures**
（m0c-core 218、m0c-lib 85、agent 581、appui 313）。本轮 FIX1 新增 6 条。
