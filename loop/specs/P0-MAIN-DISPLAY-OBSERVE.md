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

## 4. 下一步（拿到设备后）

1. `emu.sh up 5556 xiaopiao-phone-3`（先 lease），装包，开无障碍。
2. `--es replayApp com.android.settings --es replayPlanner "tap:Network;done:ok"`，**不要**开虚拟屏。
3. 期待：`main-capture source=windowsOnAllDisplays|rootInActiveWindow windows=com.android.settings/..:N`
   且 `observation ... elements=N` 里 `N>0`。
4. 如果 `source=none`，说明三条来源都是空，那时要看 `connected=` —— 如果是几百毫秒，就是重连时序，
   需要在服务连上后**主动**触发一次窗口刷新而不是等平台推送。
