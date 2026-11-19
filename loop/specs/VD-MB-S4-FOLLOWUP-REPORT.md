# VD-MB-S4 审查跟进报告（W1）

工作区 `/tmp/pa-s4`，分支 `audit/vd-s4`。**未 push**。

## 0. 验收

| 项 | 结果 |
|---|---|
| `./gradlew :m0c-core:test :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**：m0c-core 185 / agent **357** / appui **296**，0 失败 |
| 变异 | **1/1 红**（回归本身就是变异，见 §1） |
| 模拟器 | **两条腿都跑了**，证据在 `loop/specs/vd-s4/`；模拟器已 kill、租约已 release |

## 1. 回归修复（必须先修的）

**你说得对**：`launchTargetFromForeground` 的 belt 检查收到的是 `resolvePackage` **之后**的 `p`。单 APK 下 inbox 已被解析成 `context.packageName`，于是 `mayRunScriptedScenario(p.pkg)` 为 false → 直接 return → **M0 Inbox 永远不被拉起**。

**做法：让谓词对「解析前/后」都成立**，而不是赌哪个调用点是对的（二选一里的前者，理由是它同时修好两处，且不需要记住「这里传的是原始包名」这种隐形约定）：

```kotlin
fun mayRunScriptedScenario(pkg, ownPackage, bundledInbox) =
    pkg == "dev.pocketagent.m0target" || (bundledInbox && pkg == ownPackage)
```

`EngineSession` 侧两个闸共用 `mayRunScripted(pkg)`，所以 belt 检查不可能和它背后的检查给出不同答案。

**另外**：把「要不要拉起、拉起哪个」抽成纯函数 `AgentLogic.scriptedLaunchComponent(...)`。原因很实在——Robolectric 下 `engine()` 为 null，`startEngine` 在 launch 之前就 return 了，所以**用真 Activity 观测不到 launch**（我第一版测试就是这么写的，`launches=0`）。纯函数让这个问题不需要引擎、不需要设备就能回答。

**测试**：`ScriptedScenarioResolutionTest`（5 条）——解析前的包名、解析后的本包名都放行；外来 App 两阶段都拒绝；未内置 inbox 时本包就是普通 App；`theResolvedInboxStillHasALaunchTarget`。

**变异**：把 `bundledInbox && pkg == ownPackage` 改成 `false`（= 你报告的当前写法）→ `theResolvedInboxStillHasALaunchTarget` **红**。

## 2. 模拟器 Foreground 腿（emulator-5560，API 34）

### 场景 ①「打开设置看看连的是哪个 Wi-Fi」→ 应被拒绝

用 `--es planPkg com.android.settings --es planApp 设置` 让固定规划器指向设置。

| 断言 | 证据 |
|---|---|
| 被拒绝且说明原因 | UI 文本：**“I cannot drive 设置 yet. Nothing was opened.”**（`scenario1-settings-refused.png`） |
| **没有拉起任何 App** | `dumpsys activity activities` 里 `topResumedActivity` 仍是我们的 `MainActivity`；全表 grep 无 `com.android.settings`；`ActivityTaskManager` 日志无 settings 启动 |
| **没有 Running 行** | `probe.txt`：`STATE=none`（没有 task 行可言） |

### 场景 ② M0 Inbox 发送一次真任务 → 审批一次只发一次

| 断言 | 证据 |
|---|---|
| 主路径真的跑起来 | `probe.txt`：`STATE=NeedsYou / WAITING=Approve`，步骤 `Done Open M0 Inbox` / `Done Type the message` / `Done Wait for approval` / `Waiting Send` |
| 审批卡真的出现 | `scenario2-awaiting-approval.png`：收件人「测试收件人」+ 正文 + 发送 |
| **审批恰好一次** | journal：`approval_requested` 计数 **1**；`dispatched` 只有 `focus` 与 `set-text` 两条，**send 从未 dispatch** |
| 只发一次 | send 阶段事件只有 `intent` → `approval_requested`（`term`），没有第二次 `intent`、没有 `dispatched` |
| 结尾交回主人 | `WAITING=Handoff`（`scenario2-awaiting-owner.png`）——引擎在等主人解锁，不是自动放行 |

证据文件：`loop/specs/vd-s4/`（4 张 PNG + `scenario2-probe.txt` + `scenario2-journal.jsonl`）。

## 3. 为跑通模拟器加的 debug 钩子

`--es planPkg` / `--es planApp`（仅 debug 构建，`fixedPlanner` 才生效）：让固定规划器命名任意 App。没有它就无法在设备上证明「外来计划被拒绝」——固定规划器只会产出 Inbox。已随证据一起提交（`9bedf89`）。

## 4. 环境上踩到的坑（对后续 S3 有用）

1. **`adb shell am start --es draft "带 空格 的句子"` 会被拆开**——必须把整条 `am start` 用单引号包给 `shell`，否则 draft 只剩第一个词。我前几次 probe 为空就是这个原因。
2. **`singleTask` + 已在前台时 `am start` 不会重跑 `onCreate`**，`autoSend` 不会触发；必须 `force-stop` 再 start。
3. **`force-stop` 会解绑无障碍**（服务现在活在我们自己的进程里），所以顺序必须是 force-stop → 重设 `enabled_accessibility_services` → start。
4. **机器上还装着旧的独立 `dev.pocketagent.m0c` APK**，它抢走了无障碍绑定（`M0cService.instance` 在另一个进程里），单 APK 的 `engine()` 因此为 null、报「engine is not responding」。卸载它之后一切正常。这也解释了为什么「M0 Inbox, didn't finish」。
5. `probe.txt` 是 `autoSend` 写的机器可读状态，比截图更适合当断言证据。

## 5. 未解决 / 说明

1. **发送动作本身没有在设备上完成**：引擎在等主人解锁（`WAITING=Handoff`），这是设计行为（I1：敏感动作必须审批 + 解锁）。所以本轮的结论是「审批前恰好一次、send 未 dispatch」，而不是「消息真的发出去了」。要看到 `dispatched` 需要主人在真机/模拟器上完成解锁。
2. 循环仍未由 `EngineSession` 驱动（等 S3 的生产 backend/submitter），上一轮已报告，本轮未变。
3. 模拟器已 `emu kill`，租约 `release 5560 s4` 已执行，`adb devices` 为空，S3 可以直接用。
