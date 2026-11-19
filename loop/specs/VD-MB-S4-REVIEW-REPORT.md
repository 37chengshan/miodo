# VD-MB-S4 审查修复报告（W1）

工作区 `/tmp/pa-s4`，分支 `audit/vd-s4`，基线 `fc76d1c`。**未 push**。

## 0. 验收

| 命令（cwd `/tmp/pa-s4`） | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :m0c-core:test :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**：m0c-core **185** / agent **352** / appui **296**，0 失败 |
| 变异 | **2/2 红**（§2、§3） |
| 模拟器 | **未做**，原因见 §5（租约阻塞，已 escalation 给主控） |

## 1. Commit

| commit | 内容 |
|---|---|
| `5aa9891` | 审查 1–3：脚本场景按包名放行、每次 send 各自解析模式、建行取计划标题 |
| `abb73b9` | 审查 2 的加固：`activeRunMode` 可读（否则那条泄漏测试抓不到自己的回归） |

## 2. 【必须 1】任意 App 被套上 Inbox 脚本

**已修，并且发现第二个更隐蔽的 bug。**

`AgentLogic.mayRunScriptedScenario(pkg)`：只有 `dev.pocketagent.m0target` 能跑 scripted `M1-send`。**拒绝点放在规划成功之后、播报与建行之前**：

```
result.onSuccess { p ->
    blocked? → 拒绝
    !supportsPackage → 拒绝
    !mayRunScriptedScenario → 拒绝   ← 新增
    …「我要打开 X，把这条消息发给 Y」 + Running 行…
    startEngine()
```

**顺带发现的问题**：我最初把这道闸放在 `startEngine()` 里，测试立刻抓到——那样用户会先看到「我要打开 设置，把这条消息发给…」和一张 **Running** 的任务卡，然后才被拒绝。也就是说，**拒绝的位置是可见行为的一部分**，不只是内部检查。现在拒绝发生在承诺之前。

另有两处防御：
- `launchTargetFromForeground()` 里再判一次（`return`），任何忘记上游检查的调用者也不能把外来 App 拉到前台；
- `engine()` 收成单一接缝（构造参数 `engineProbe`），所以「有没有碰引擎」可被测试观察，而不再散落 `M0cService.instance`。

**测试**（`appui/.../think/NoScriptForOtherAppsTest`，Robolectric 真 `EngineSession`）：
- `com.android.settings` 的计划 → 出现「不能操作 设置」+「什么都没打开」，**没有**「我要打开…」、**没有** Running 行；
- 对照组 `dev.pocketagent.m0target` → 仍然走老路（出现发送播报，然后才是引擎不可达）。

**变异**：把 `mayRunScriptedScenario` 改回 `pkg.isNotBlank()` → `aPlanForSettingsIsRefusedWithoutOpeningItOrStartingAScript` **红**。

## 3. 【必须 2】frozenMode 泄漏到下一次普通发送

**已修**：`send(text)` 现在就是 `send(text, RunOptions())`，**每次任务开始各自解析**一次 `options.resolveMode(preferredRunMode())`。

同时把 `frozenMode` 改成可读的 `activeRunMode`（`private set`）。这不是为了测试好看：S5 要在任务卡上**说明**这次跑在哪——选了模式却悄悄不用，比没有这个设置更糟。

**测试**（`appui/.../think/RunModeLeakTest`）：
- 长按选 Foreground 发一次 → `activeRunMode == Foreground`；再普通发一次 → 回到存储偏好；
- 三次发送三次解析（`reads.size == 3`），且普通发送后 `activeRunMode == 存储值`。

**这里的第一次变异是绿的，值得记下来**：只断言"偏好被读了几次"的话，一个「普通 send 复用上一次模式」的变异照样通过。补上对 `activeRunMode` 的断言后，同一个变异 **两条测试全红**。测试弱点是真实存在的，我把它补掉而不是当作变异噪声。

**变异**：`send(text) = send(text, RunOptions(activeRunMode))` → `aPlainSendAfterALongPressedOneGoesBackToTheStoredPreference` + `everySendResolvesItsOwnMode` **红**。

## 4. 【小 3】由 Planned 新建的行标题为空

**已修**：优先用当前计划（`plan.title` / `plan.app` / `plan.pkg`），没有计划时用第一个步骤的文字和包名，绝不空着。

**测试**：`StepEventRowsTest.aStepCreatedRowCarriesTheAppsNameNotAnEmptyTitle`。

## 5. 模拟器：**卡在租约，没有跑**

- `sh loop/tools/emu.sh who` → `5560: main 21:11`；`lease 5560 s4` → `BUSY 5560: main 21:11`。
- 同时 `adb devices` 是**空**的：没有任何模拟器在跑，所以这是**陈旧租约**。
- 按规则「先 lease 再 up」，且我不抢别人的租约 → 已 `escalation`（`msg_9e5df8fbd2b1`）请求主控二选一：主控执行 `release 5560 main`，或授权我清陈旧租约。

**更正我上轮的判断**：`loop/tools/emu.sh` **确实存在**（`git ls-files loop/tools/emu.sh` 有它）。我上轮在 `/Users/cc/code/pocket-agent`（另一份 checkout）里 `find`，而不是在 `/tmp/pa-s4`，所以误报了「不存在」。这是我的错误，主控指正得对。

租约一解开，就按 `RunMode.Foreground` 跑「打开设置看看连的是哪个 Wi-Fi」，证据落在 `loop/specs/vd-spike/`。

## 6. 仍未解决

1. **模拟器 Foreground 联调**（§5），只差租约。
2. 循环尚未由 `EngineSession` 驱动（需 S3 的生产 `DisplayObservationBackend` / `DisplayActionSubmitter`）——上一轮已报告，本轮未变；`NoScriptForOtherAppsTest` 正是这段未接线的护栏。
3. `runModePreference = { RunModePref.get(ctx) }` 的宿主接线由主控在 appui 做，`EngineSession` 侧已留好构造参数。
