# W5e 自检接到真设备层 — 报告（port/selfcheck-device）

分支 `port/selfcheck-device`，工作区 `/tmp/pa-selfcheck`，基线 **`56275c5`**（`t10/integrate`）。**未 push**。

一句话：`m0c-core` 里 `SelfCheckPort` 的**设备实现**补上了——用已有的虚拟屏、输入、观察层；**每个动作都走 `ApprovalEngine.submit`**（同一道闸门）；`release()` 在每条出口都调用。另给 UI 一个 `StateFlow` 包装与 `DiagnosticsReport` 的事实收集。

---

## 0. 验收

| 命令（cwd `/tmp/pa-selfcheck`） | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL，`EXIT=0`**；**m0c-core 488 / m0c-lib 147 / agent 704 / appui 340，0 失败** |
| 新增单测 | 16（`SelfCheckElementsTest` 11、`LongPressContractTest` 5） |

## 1. 实现了什么

`m0c-lib/.../selfcheck/DeviceSelfCheckPort.kt` —— `SelfCheckPort` 的设备实现：

| 端口方法 | 实现要点 |
|---|---|
| `ensureDisplay()` | `service.taskDisplay(DisplayMode.VirtualOnly)`。**必须 VirtualOnly**：Auto 会退回主屏，自检就会在主人手机上点按，而「主屏没变」会变成被自检自己搞失败。幂等（重复调用不会留两块屏） |
| `openTarget()` | 经 lease shell（`launchOnTaskDisplay`）把**本 APK 自带的收件箱**开到那块屏；然后**等窗口真的到**（`am start` 返回 true 只代表 shell 收下了命令），最多 15 秒 |
| `readTree()` | 与模型看到的同一种形状（`role: label`），且只取**这块 displayId** 上的元素 |
| `tap` / `longPress` | 元素中心，经闸门提交 |
| `typeIntoTarget` | 新观察里找可编辑框，`ActionParams.SetText` |
| `readBackField` | **从新观察读**，不读动作解析时的旧节点——旧节点的文字正是「看着像打了其实没打」这个检查要抓的东西 |
| `hasFocus` | 前台窗口是这块屏 + 窗口里有匹配的 `EDIT_TEXT` 且可见。用真正的焦点证据，不是「读回非 null」（空的可读框点前点后一样） |
| `scroll` / `back` | 都经闸门；`Back` 不带节点，所以把这块屏的 displayId 填进 target——否则按键会发到主人屏幕上 |
| `screenshotText()` | `Ocr.of(context)`，**本仓库当前没有端上 OCR**，返回 null → runner 记为 `skipped`，不是 fail |
| `mainScreenTop()` | `M0cService.ownerScreenTop()`（新增）：`rootInActiveWindow` 的 `pkg/class`，读不到时退回 display 0 顶层应用窗口 |
| `release()` | **原子一次性**（`AtomicBoolean`）；结束 engine + 释放 lease；runner 的 `finally` 与调用方两条路都会调，重复调用免费 |

## 2. 每个动作都过闸门（不变量，不是风格）

端口**从不直接注入触摸或按键**，全部走 `ApprovalEngine.submit(request)`。因此：

- 自检证明的是**真实输入通路**（闸门、hit test、遮挡判定、display 绑定），不是第二条没人测过的；
- 一个闸门会拒绝某步的构建，自检也不可能靠另一条路通过。

`submit` 的返回只要不是 `COMPLETED` 就抛错，并把引擎自己的原因写进失败原因：`NEEDS_OWNER`（闸门要人——自检绝不能弹审批卡）、`HANDOFF`（观察被拒）、`UNKNOWN`（可能已执行，不许糊过去）。

## 3. 加了一个原语：`ActionParams.LongPress`

长按在整个动作契约里**本来不存在**（`Tap/TapAt/SetText/EditorAction/Scroll/Back`）。加它时守住了三条：

| 规则 | 怎么做的 |
|---|---|
| 走**同一条**坐标路径 | 与 tap 相同的 hit test、遮挡拒绝、displayId；`kind="long_press"` 只决定**按压时长**（60 ms → 900 ms），不产生新路径 |
| 敏感目标**直接拒绝** | `prepare` 里 `sensitive -> failed("sensitive_long_press_refused")`。本仓库规则是敏感动作只用恰好一个语义 `ACTION_CLICK`，按住不放是第二个没被验证过的原语 |
| 无观察时是 `UNKNOWN` 而不是 `NONE` | 这正是「新原语落进 `else -> NONE`」这个漏洞的形状；`SensitivityRules` 让长按与同一元素上的 tap **同判**（行菜单可能给「删除」，只会更可疑） |

时长是个真问题：`holdMs` 是 `dispatchGestureAt` 的参数，因为平台的长按超时约 500 ms——用 60 ms 去「长按」会报告一次它没做到的按压。

## 4. 给 UI 的接口

```kotlin
val session = SelfCheckSession(context)      // 或注入 newPort
session.start()          // 立刻返回；同一时间只跑一次（两块虚拟屏会互相抢）
session.state            // StateFlow<SelfCheckState>：phase / results / elapsedMs / passed / failed / skipped
session.report           // StateFlow<String?>：跑完渲染的报告文本（走 SelfCheckReport.render）
session.unavailable      // StateFlow<String?>：这次跑不了的原因（服务没起等）
session.busy             // 按钮别按两次
session.cancel()         // 两项之间停
```

`SelfCheckState` 本身是不可变快照（core 已定义），`onProgress` 每完成一项推一次。

### 诊断事实

`DiagnosticsFacts.gather(context, service, recentErrors)` → `Diagnostics.Facts`，**只收集不探测**（每个探测都需要服务/shell/权限，而自己探测的收集器没法测——而这份东西恰恰最不能泄漏）。已有 `Diagnostics.report(facts, language)` 负责渲染与**最终字符串整体脱敏**。

| 事实 | 来源 |
|---|---|
| App 版本 / 型号 / ROM / ABI / 屏幕 | `PackageManager`、`Build`、`DisplayMetrics` |
| 无障碍「开着」与「连着」 | **分开两个字段**：列在表里但没连上，是 ROM 杀后台；不在表里，是管家清掉了 |
| 通知是否允许 | `NotificationManager.areNotificationsEnabled` |
| 配对状态 / 有无钥匙 | `VdPairing.current()` |
| 能否建屏 | `service.hasAnyVirtualDisplay()`（当前状态，不吹历史） |
| 最近运行摘要 | `RunRecord.sessions/load` + `Diagnostics.summarise`（token 未知就显示未知，不显示偏低的数） |

## 5. 测试（16 条新）

| 用例 | 钉住什么 |
|---|---|
| 端口规则（`m0c-core`，11） | 标签精确/包含匹配；**打了字之后输入框标签变成文字，仍要能找到**（第二次打字检查靠这条）；空白标签不匹配任何元素；无名时按角色找可编辑框；命名查找只给可点击元素；**别的 displayId 上的同名元素永远找不到**（否则会点到主人屏幕上）；不可见元素找不到；打字落地的判定与 agent 同一规则（尾随空格算成功、少一个字母算失败、大小写不同算失败）；**读回 null 是失败不是空成功**；滚动靠树不同来判断；同一棵树比自己不算动 |
| 长按契约（`m0c-core`，5） | 有自己的 `ActionKind`，不是 TAP/TAP_XY；**无观察时是 UNKNOWN**；与同一元素上的 tap 同判；解析出同一元素；**长按「立即购买」仍然需要审批** |

端口本身（持 service/display/engine）不可在 JVM 构造，所以**规则**被抽到 `SelfCheckElements`（`m0c-core`，纯函数），端口只剩调用与错误文案。

## 6. 四模块真实退出码

```
> Task :appui:testDebugUnitTest
BUILD SUCCESSFUL in 1m 52s
96 actionable tasks: 96 executed
EXIT=0
```

命令取 `EXIT=${PIPESTATUS[0]}`（gradle 进程本身），不用管道末端。

| 模块 | 用例 | 失败 | 本单新增 |
|---|---|---|---|
| `:m0c-core` | 488 | 0 | 16 |
| `:m0c-lib` | 147 | 0 | 0（新代码无单测，见 §7） |
| `:agent` | 704 | 0 | 0 |
| `:appui` | 340 | 0 | 0 |

## 7. 已知限制（写清，不藏）

1. **端口本身没有单测**：它持有 `M0cService`、虚拟屏和引擎，JVM 构造不出来。所以我把**所有判断**抽到 `SelfCheckElements` 并测了；端口里剩下的是调用、等待和错误文案。真正的验证是**在设备上跑一次自检**——这是留给你的那一半。
2. **OCR 目前恒为 null**：`Ocr.of()` 返回 null，`screenshot text` 会如实 `skipped`。端上 OCR（W0）没并进来；接上是 `Ocr.of()` 里一行。
3. **`RunRecord` 没有生产写入者**：今天 `runs/` 目录会是空的，报告会说「没有运行记录」，不会显示 0 条像「跑过但没记录」。要真出运行摘要，需要 W3a 把 `RunRecord` 接到会话上（不在本单）。
4. **主屏核对读的是 `pkg/class`**：足够发现「被切走了」，但同一 Activity 内的界面变化看不出来。这是刻意的：读主人的完整控件树比读一个包名糟得多。
5. **`hasFocus` 用的是「前台窗口里有匹配的可编辑框」**：本仓库的 `Element` 不带 `focused` 标志（那是 `AccessibilityNodeInfo` 的属性，观察层没有暴露）。对自检要问的问题（点的是不是那个框）足够，但它不是平台的原始焦点位。
6. **长按只对非敏感目标开放**：敏感目标直接拒绝。如果将来要长按敏感元素，需要先给它一个被验证过的语义原语，而不是打开这条。
7. **真机/模拟器验证没做**：按约束不碰 5560。待验项在 §8。

## 8. 待真机验证

| 项 | 怎么验 |
|---|---|
| 虚拟屏能否建（VirtualOnly 不退回主屏） | 配对后跑一次自检，`virtual display` 应为 passed；未配对应是 failed 且 `open target` 等项 skipped 并写明等谁 |
| 自检期间**主屏真的没动** | 跑的时候看手机屏幕；`main screen` 应 passed |
| 长按 900 ms 是否真的触发长按 | 在任意列表项上长按应有菜单；若平台超时更长，调 `M0cService.LONG_PRESS_MS` |
| 中文打字是否落在框里 | `type (cjk)` 在 vivo 输入法下最容易失败的地方 |
| `hasFocus` 是否与真焦点一致 | 点输入框后看 `tap` 项；若误判，把 `Element` 加上 focused 会更准 |
| 截图/OCR | 当前恒 skipped，接 OCR 后再验 |

## 9. 与不变量的关系

- **逐动作过 DispatchGate/ApprovalEngine**：是，且这是本单的核心约束（§2）。
- **敏感点击只用语义 ACTION_CLICK**：没退步——长按对敏感目标是**拒绝**，不是绕过。
- **ref 带观察戳、UNCERTAIN 不重试**：没碰；自检把 `UNKNOWN` 当失败报出来。
- **不碰 `DisplayAgentLoop`、观察层、5560**：是。
- 文案：本单新增面向用户的字符串只有报告里的中文参数（`PORT-SELFCHECK-REPORT` 的 runner 已有），`SelfCheckElements` 与端口里的字符串都是错误原因（`reason` 字段），不是界面文案——`NoHardCodedCopyTest` 只扫 `:agent`，本单不碰 `:agent`。
