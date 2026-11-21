# P0：主屏回落路径读不到任何元素

分支 `fix/main-display-observe`，基线 `t10/integrate 9b255c4`。2026-11-21。

## 结论先说

**两个缺陷，都在「主屏后端没跟上虚拟屏后端已经修过的那一课」。** 第一个是窗口**选取**用了平台
的 active 标志，第二个（更早、更致命）是**只有一条窗口来源**，而那条来源在特定状态下返回空列表。

设备腿**没有跑成**——我那台 5556 用了主控的 AVD（我的错，已按主控的对应关系改用 `xiaopiao-phone-3`），
而 phone-3 在这台机器上 `pm` 一直起不来（`bootanim stopped`、273 个进程、`pm list packages` 返回 0，
连续 4 分钟）。所以下面区分「已验证」与「未验证」。

## 1. 根因（代码层，已验证）

### 1.1 窗口来源只有一条，而它会返回空

`M0cService.windowsForDisplay(0)` 原来只有一行：

```kotlin
if (displayId == MAIN_DISPLAY_ID) return runCatching { windows }.getOrNull().orEmpty()
```

`AccessibilityService.windows` 是「服务正在交互的那个显示的窗口」。它在**看起来和「没有屏幕」一模
一样**的状态下返回空列表：服务刚重连时平台还没有推送；服务正附着在另一个显示时也拿不到主屏的。

这正是设备上的现象：`windows` 空 → `captured` 空 → `active = null` → `elements = 0` → 每次读等满
8 秒 → 「我没法读设置的屏幕」。而同一时刻 `uiautomator dump` 能看到全部节点，`canRetrieve=true`、
`flags=83`（含 `flagRetrieveInteractiveWindows`）—— 服务本身是好的。

### 1.2 窗口选取只看 active 标志

`DeviceObservationBackend.observe` 原来是：

```kotlin
val active = captured.lastOrNull { it.active }
```

虚拟屏后端**早就修过这一条**（`DisplayObservationBackendImpl` 的 FIX3 注释写着：*on a virtual display
nothing marks the task's window active*），改成了「有内容的最上层窗口」。主屏后端没有跟着改，于是两个
后端对同一件事给出不同答案——而其中一个是错的。

## 2. 修了什么

### 2.1 三条窗口来源，顺序是值不是注释

```
windows            （直接列表）
  → windowsOnAllDisplays[displayId]   （平台推送，能扛过一次重连）
  → rootInActiveWindow 反查窗口信息    （只在主屏，最后一道）
  → 空
```

顺序抽成 `m0c-core/engine/WindowSources.kt` 的一个纯函数 `pick(direct, perDisplay, activeRootMatched)`，
四个测试锁住。理由：这次的 bug 就是「只有第一个来源」，而那个来源在关键状态下返回空——顺序必须是
**可测的规则**，不能是散在 Android 类里的 if 阶梯。

### 2.2 一个选取规则，两个后端共用

`m0c-core/engine/ActiveWindowChoice.kt`：**最上层有内容的窗口；active 只在有内容时用来 tie-break。**

- 全部为空时返回最上层那个（那是「正在加载」的屏，不是「没有屏幕」——返回 null 会让两者无法区分）。
- 六个测试：没有人标 active、最上层有内容胜出、active 有内容时胜出、active 但空不能胜、无窗口、全空。

主屏与虚拟屏两个后端现在都调它，不再各写一份。

### 2.3 诊断信息（按主控要求）

一行里带上：`source=`（哪个来源答的）、`windows=`（每个窗口的包/元素数/是否 active）、`chosen=`、
`note=`（跳过了什么）、`flags=`（服务自己的无障碍 flags）、`connected=Ns`（距服务连上多久）。

`connected=Ns` 是这次加的，理由是它决定读日志的人往哪看：**「空列表」和「200 毫秒前刚重连所以空列表」
是两个完全不同的问题**，而这一晚正是这两者的混淆让人多查了一个小时。

### 2.4 两个小文案

- `TextKey.MuteFailed` 原来传包名（`com.android.settings`），改成应用名——plan 自己的包用 plan 的
  `app`，其他包查 launcher label，最后才退回包名。
- 任务在主人自己的屏幕上跑时不发这条：主人正看着那个 App，「它可能还会响」是他自己就能听见的事，
  而静音的意义本来就是「任务在看不见的地方跑」。

## 3. 已验证 / 未验证

**已验证（JVM 层）**

- `ActiveWindowChoiceTest` 6 个、`WindowSourceTest` 4 个，全绿。
- 四模块串行 `--rerun-tasks`（见交付时的 exit code）。
- 代码层：两个后端共用同一规则（不再是两份实现）。

**未验证（设备层，这是本次的缺口）**

- **没有拿到**「主屏路径下 `elements>0` 的那一行日志」。我拿到的是**修复前的**：
  `main-capture windows= chosen=null/null note=ok` —— 这条本身是有价值的证据：它把根因从「active 为
  null」推进到「窗口列表整个是空的」，也就是 §1.1。但修复后的那一行没有。
- 因此 §2.1 与 §2.2 是否真的解决了设备上的问题，**只有单元测试的保证，没有设备证据**。
- 设备不可用的原因不是代码：5556 先用了错误的 AVD（主控的 phone-4，两台 qemu 写同一块 userdata，
  已知会损坏镜像），改用 phone-3 后 `pm` 服务在 4 分钟内没有起来。

## 3b. 第二轮（主控 5560 实测后）：元素在 admission 层又丢了一次

主控的日志（我的 f524150 合入后）：

```
main-capture source=windows windows=com.android.settings/71:58* chosen=com.android.settings/71 note=ok flags=83
observation  inc=ebb76dc0 gen=4 active=null blocked=false windows=com.android.settings elements=0
planning-view refused=no_elements_for_window kind=NOTHING_ACTIONABLE window=com.android.settings/71
              elements=0 inWindow=0 visible=0 roles={}
```

捕获已经对了（58 个元素、选中正确的窗口、source=windows），但 observation 里 `active=null elements=0`。

### 根因（比捕获那一层更老）

`DeviceObservationBackend.observe` 的承认条件是：

```kotlin
if (stable && active != null && (!waitForTarget || active.pkg == targetPkg))
```

而 `targetPkg` 是 `M0cService.targetPackage` —— **bundled inbox 的包**，一个「这个 App 只能驱动一个 App」时代的
概念。loop 现在能驱动任意已装 App，所以在主屏上这条规则把**每一个不是 inbox 的可读屏幕**都拒绝了：元素被
丢掉，`observation(..., null, ...)` 组装出空 observation，planning 层如实地说 `no_elements_for_window`。

能力增长时这条守卫没有跟着改：它原本是「等到目标 App 出现」，现在它实际上是「除了 inbox 之外的屏幕都不算
屏幕」。

### 修法：内容决定，包名只能排序不能丢弃

抽出 `ObservationAdmission.judge(windowPkg, targetPkg, hasElements, waitForTarget)`：

| 情况 | 结论 |
|---|---|
| 有元素 + 是目标 App | `ADMITTED` |
| 有元素 + 是别的 App | `ADMITTED_OTHER_APP`（**照样交付**） |
| 无元素 + 还在等 | `WAIT`（页面在画，再读一次） |
| 无元素 + 没在等 / 没窗口 | `NONE` |

六个测试锁住，其中一条就是这条规则本身：*a screen with content is never dropped just because it is not the
target*。

「别的 App 也交付」是有意的：主屏回落的场景下，主人自己的屏幕上是**什么就看见什么**；一个拒绝看面前这
块屏的 loop 既报告不了发生了什么，也做不了任何事。真正越权的检查在下游（`DispatchGate` 的包与目标校验），
观察层不该兼任它。

### 顺带：日志噪音

`main-capture` 原来**每次轮询**都打一行。轮询是 25 ms 一次（等页面稳定），所以一轮十几次重复行 —— 对延迟
是对的，对日志是错的。现在只在**内容变化时**打；`main-wait` 同理。主控问的「是不是预期」：25 ms 轮询是
预期的（`ObservationStability` 需要 3 次相同样本，25 ms 才能在一百毫秒内确认稳定），噪音不是。

## 3c. 第三轮（5560 设备上）：`flags=-1 source=none` 不是元素丢了，是服务没有配置

主控在 f870a31 上看到：

```
main-capture source=none windows= chosen=null/null flags=-1 connected=75815ms
```

`connected=75815ms` 而 `flags=-1`，三源全空。我在 5560 上复现并定位：

### 根因：`serviceInfo` 在 `onServiceConnected` 时可以是 null，而代码把 null 永久留下

`AccessibilityService.getServiceInfo()` 是平台在连接时交给服务的**配置快照**；在某些时序下（重连、
进程刚起、系统还在起无障碍）它为 null，而**没有它 `windows` 就是空**（三个来源都是ziao）。

代码里那行是关键：

```kotlin
serviceInfo = serviceInfo?.apply { eventTypes = eventTypes or … }
```

`?.apply` 在 null 接收者上返回 null —— 于是这一行**把 null 赋回给 `serviceInfo`**，从此这个进程的
`serviceFlags()` 永远是 -1，`windows` 永远是空。一次「配置还没到」的瞬间，变成一个**永久死掉的实例**。

### 顺带确认的两件事

- **不是我的 7628a6a 造成的**。用 `f870a31` 与我的构建各跑一遍，服务正常时都是
  `flags=83 … elements=58`；不正常时两者都 `flags=-1`。差别只在服务那一次连接有没有拿到配置。
- **`am force-stop` 会把无障碍服务从启用列表删掉**（主控提醒过 `-S`，`force-stop` 一样）。我自己踩了：
  重启后 `enabled_accessibility_services=null`、`accessibility_enabled=0`，任务报「引擎没有响应」——
  这条也是主控在 5560 上看到的现象的一个可能来源，和 `serviceInfo` 是**两个独立的坑**。

### 修法

`ServiceReadiness`（6 测试）把「没连上」和「连上了但配置还没到」分开：

| 情况 | 结论 |
|---|---|
| 没连上 | `UNREADABLE` —— 主人的事（去开无障碍），一句话说清 |
| 连上了、配置还没到 | `WAITING_FOR_CONFIG` —— **等，不要报「读不了屏」** |
| 连上了、配置在 | `READY` |

并且：

1. **不再用 `?.apply` 覆盖**：`serviceInfo?.apply { … }` 改成只在非 null 时改，另记 `configSeen`。
2. **主动重取配置**：每次观察时若处于 `WAITING_FOR_CONFIG`，从 `AccessibilityManager` 的
   `getEnabledAccessibilityServiceList` 里取回自己的 `AccessibilityServiceInfo` 再赋值 —— 不等主人
   关开一次无障碍。
3. **`flags=-1` 的语义写清**：`-1` 是「没有配置可问」，`0` 是「平台说没有 flags」。这两个在日志里读起来
   完全不同，而这次的第一反应是「服务配错了」而不是「配置不在」。

### 设备验证（5560，我的构建）

| 场景 | 结果 |
|---|---|
| 正常连接 | `svc-connected … flags=83` → `observation active=com.android.settings elements=58` |
| `root kill` 后重连 | 新进程 `flags=83`、`elements=58`（不再出现 `flags=-1` 的永久死实例） |

## 4. 下一步（拿到设备后）

1. `emu.sh up 5556 xiaopiao-phone-3`（先 lease），装包，开无障碍。
2. `--es replayApp com.android.settings --es replayPlanner "tap:Network;done:ok"`，**不要**开虚拟屏。
3. 期待：`main-capture source=windowsOnAllDisplays|rootInActiveWindow windows=com.android.settings/..:N`
   且 `observation ... elements=N` 里 `N>0`。
4. 如果 `source=none`，说明三条来源都是空，那时要看 `connected=` —— 如果是几百毫秒，就是重连时序，
   需要在服务连上后**主动**触发一次窗口刷新而不是等平台推送。
