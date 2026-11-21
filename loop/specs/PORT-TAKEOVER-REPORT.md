# PORT/TAKEOVER — 卡住交给你、再接着做（W2a，非 UI 后端）

分支 `port/takeover`，worktree `/tmp/pa-take`，基线 `t10/integrate` @ `4eb3b57`。
来源：`/Users/cc/code/esp32/refs/mika`（Apache-2.0，`6408516c…`）、`/Users/cc/code/esp32/refs/phonego`（MIT，`c46fc0b`）、`/Users/cc/code/esp32/refs/poki-latest`（AGPL-3.0，`1d27f306`）。
每个搬来的文件头写了来源路径 + commit + 原许可；仓库根 `NOTICE` 新增一段（在 queue-triggers 那段之后，两段可并存）。

---

## 0. 一句话

- **循环会在原地等你了**：`ask_user` 和引擎的 `NEEDS_OWNER/HANDOFF` 不再结束运行 —— 同一个 run 里冻结、预算暂停、屏幕和已验证步骤都留着，你回答/我处理好了/我自己做完了/跳过/取消之后接着做。
- **需要人这件事被诊断出来了**：验证码、登录、支付码、输入验证码四类，按屏上文字判定（繁简各一份词表 + PhoneGo 实测词）；被验证过一次的 App 进冷却账本（7 天衰减，第 3 次算"认真"），下次直接交给你而不是再撞一遍。
- **能挪就挪**：`am display move-stack` 把任务挪到主屏给你处理，再挪回虚拟屏继续；两条命令都**先验证再相信**，挪不动就留在原地并告诉你看实时画面。
- **中断能续**：每次验证过的动作落一个检查点；没有结尾的检查点=进程死了=「中断」。说「继续」时按 Poki 的规则解析（唯一候选直接续、多个要问、指名就续），带时间限定且已过期的要你确认。
- 给 UI 的东西：一个 `StateFlow<WaitingForOwner?>` + 五个动作方法。

---

## 1. 搬了哪些文件

### 1.1 `:m0c-core`（纯 JVM，无 Android、无协程）

| 我们的文件 | 来源 | 说明 |
|---|---|---|
| `obstacle/ScreenDiagnosis.kt` | Mika `core/.../uistate/ScreenDiagnosis.kt` + PhoneGo `agent.py` 的 `CHALLENGE_RE` | `ScreenState`（normal/blank/loading/protected/capture_unavailable/needs_human）、`HumanReason`（captcha/payment/login/verification_code）、`classify` |
| `obstacle/RiskLedger.kt` | PhoneGo `phoneagent/risk.py` | 按 App 的验证冷却：记录、7 天衰减、手标记不过期、第 3 次 serious、文件存储（原子替换、坏文件留档） |
| `obstacle/HandOver.kt` | Mika `app/.../takeover/Takeover.kt` | `HandOverStage`/`HandOverProblem`/`HandOverAnswer`/`HandOverDecision`/`HandOverState`（waitKey、take、moveFailed、answer、confirmed、reminderDue） |
| `resume/Continuation.kt` | Poki `SessionStore.swift` 的 `ChatContinuation` | `InterruptedRun`/`Continuation`/`ContinuationResolver`/`TimeBound` |
| `resume/Checkpoints.kt` | Mika `RunRecovery.kt` + `TaskRecovery.kt` 的写前账本思路 | `RunCheckpoint`/`CheckpointStore`/`FileCheckpointStore`/`CheckpointLedger`（写、结束、markInterrupted、resumable） |

### 1.2 `:m0c-lib`

| 我们的文件 | 来源 | 说明 |
|---|---|---|
| `display/TaskMove.kt` | PhoneGo `devices/virtual.py`（`hand_over`/`task_on`/`pull_back`/`has_task_on`） | `am display move-stack` 与 `cmd activity stack list` 的构造、解析、`refused()`、`move()`（挪完用新列表验证） |
| `M0cService.kt`（增量） | — | `runOnTaskDisplay`/`moveTask`/`listRootTasks`，走 lease shell |

### 1.3 `:agent`

| 我们的文件 | 来源 | 说明 |
|---|---|---|
| `display/WaitForOwner.kt` | Mika `Takeover` + PhoneGo `_ask` | `OwnerAnswer`（Handled / FinishedMyself / Skipped / Said）与 `WaitForOwner` 端口 |
| `display/DisplayAgentLoop.kt`（改） | 同上 | `waitForOwner` 参数、`awaitOwner`（暂停预算）、`AskUser` 与 `NEEDS_OWNER/HANDOFF` 改为等待、`no_secure_lock` 仍交回 |
| `WaitingForOwner.kt` | Mika `Takeover` 的 stage/problem + PhoneGo `hand_over` | 给 UI 的一个值：`waitKey`/`kind`/`detail`/`actions`/`startedAt`/`problem`；`actionsFor(kind)` |
| `EngineSession.kt`（改） | — | 等待端口实现、`takeOver()`、`ownerHandled/Finished/Skipped`、`answerOwner`、`resumableRuns`、`resumeRun`、检查点写入 |
| `Texts.kt` / `FixedTexts.kt` / `ResourcesTexts.kt` / `values*/strings.xml` | — | 7 个新 key，中英各一份 |

### 1.4 未搬（及原因）

| 来源 | 为什么没搬 |
|---|---|
| Mika `Takeover` 的 15 分钟提醒计时器 | 改成 `HandOverState.reminderDue(now)` 的值语义：纯类里可测，调度留给会话/UI |
| Mika `Takeover` 的网页分支（`showWeb`/`returnWeb`） | 我们没有内置浏览器 |
| Mika `TakeoverQueue` | 单任务运行，「主屏一次只一个」由结构保证 |
| Mika `Takeover` 的 `setSound`（移交时放开声音） | W1d 拥有静音，耦合会让两者都不能单独用 |
| Mika `RunRecovery` 的 outbox/渠道送达 | 没有渠道层；留下的是「检查点 + 中断判定 + 不中途续跑」 |
| PhoneGo `pull_back` 的重试与 1.2 s 睡眠 | 结果不明的挪动不能重发（会挪错栈顶任务） |
| PhoneGo `dumpsys activity activities` 抓取 | 改用 `cmd activity stack list`，与已有 `DisplayTaskRemoval` 同源同解析口径 |
| `HandleObstacle` 工具本身 | 我们的模型工具面由 B 在改（`ModelDisplayPlanner.TOOLS`）；诊断与等待已就位，加工具是那一条线上的一行 |
| 无人在场运行的解锁策略 / PIN 输入 | 凭据敏感，`INV-MIKA-CORE` 明确不建议 |

---

## 2. 怎么接进我们的架构

### 2.1 循环原地等待

```
DisplayAgentLoop.turn()
   │
   planner.next() ──► AskUser ─────────────┐
   │                                        │
   submit() ──► NEEDS_OWNER/HANDOFF ────────┤
   │                                        ▼
   │                         awaitOwner(reason, question)
   │                                   │  PausableClock.pause()   ← 等待不占预算
   │                                   ▼
   │                    WaitForOwner.await(…)  ──► EngineSession 的 waiter
   │                                   │            │
   │                                   │       waitingForOwner.value = WaitingForOwner(...)
   │                                   │            │
   │                                   │      UI：卡片/胶囊 + 五个动作
   │                                   │            │
   │                                   └──── OwnerAnswer ◄──┘
   │                                   │
   │            Handled/Skipped ────────┤──► settle() + afterTurn()，下一回合重新读屏
   │            FinishedMyself ─────────┤──► LoopResult.Done(「你在手机上自己做完了」)
   │            超时/无端口 ────────────┘──► 老行为：Ask 或 HandedBack
```

- 预算：`awaitOwner` 把 `PausableClock` 暂停 —— 用户找验证码花 10 分钟不会耗掉运行的 90 秒。
- 取消：Stop 取消 loop job，`await` 抛出即返回；`stop()` 还会主动 `complete(null)` 唤醒等待。
- `no_secure_lock` 仍然交回（没有锁屏的人也没法在锁屏外验证自己）。

### 2.2 交给你（接管）

```
WaitingForOwner(problem=null) ──takeOver()──► M0cService.currentTaskDisplay()
                                                │ ==0（本来就是你的屏）→ true，无需挪
                                                ▼
                            listRootTasks() → 该屏最上面的 root task
                                                │
                                     moveTask(rootTaskId, 0)
                                                │
                          TaskMove.move：am display move-stack → 新列表验证
                                                │
                          ok ──► handedOverTask=id，problem=null
                          失败 ─► problem=MoveToMainFailed（留在虚拟屏，提示看实时画面）
```

回到运行前：`Handled`/`FinishedMyself` 会先 `moveBackAfterHandOver()` 把任务挪回原屏；挪不回就记 `MoveBackFailed` 并**不继续** —— 让人占着屏幕时 Agent 去点是更糟的结果。

### 2.3 冷却

```
ScreenDiagnosis.classify(facts) ── NEHS_HUMAN ──► 交给你 + RiskLedger.record(pkg)
                                                          │
                       下次任务开始 ─► shouldAvoid(pkg) ──► 直接交给你而不是再撞
                                        isSerious(pkg)（第 3 次）──► 可提供「别再自动试这个 App」
```

### 2.4 续做

```
每个验证过的动作 ──► CheckpointLedger.write(done + line)
运行结束 ─────────► finishCheckpoint(reason, answer)
新进程启动 ───────► markInterruptedRuns()（没有结尾 → interrupted）

用户说「继续」──► ContinuationResolver.resolve(text, resumableRuns())
                    │ NewTask ─────► 普通新任务
                    │ Resume ──────► resumeRun(run, confirmed)
                    │ Clarify ─────► UI 列出候选（按序号或目标名回答）
                    ▼
       timeBound && 过期 > 1h ──► 需要 confirmed=true（先问「这个是 3 点的，还做吗」）
```

`resumeRun` 起的是**新** run，文本里带上「已经做完 N 步，不要重复」；不从中间重放任何动作。

---

## 3. 给 UI 的接口

```kotlin
// AgentSession
val waitingForOwner: StateFlow<WaitingForOwner?>
fun takeOver(): Boolean          // false = 没法挪（problem 里写了原因）
fun ownerHandled()               // 我处理好了
fun ownerFinished()              // 我自己做完了
fun ownerSkipped()               // 跳过
fun answerOwner(text: String)    // 回答问题

// EngineSession（续做入口，UI 直接调）
fun resumableRuns(): List<InterruptedRun>   // 按时间倒序，带 timeBound 标记
fun resumeRun(run: InterruptedRun, confirmed: Boolean = false): Boolean
```

```kotlin
data class WaitingForOwner(
    val waitKey: Int,                  // 每个动作带上它；旧卡片的 key 不匹配 → 无操作
    val kind: Kind,                    // Captcha / Login / Payment / Question / Blocked
    val detail: String?,               // 验证码原文、支付按钮名、问题原文
    val actions: List<Action>,         // 只能渲染这些（答案/接管/处理好了/自己做完了/跳过/取消）
    val startedAtMs: Long,
    val problem: Problem?,             // MoveToMainFailed / MoveBackFailed / NoTaskDisplay
)
```

渲染建议：`kind=Question` 只给输入框 + 跳过 + 取消；`Payment` 不给「跳过」（跳过在支付页读起来像"付款"）；`problem != null` 时把 `OwnerMoveFailed` 那句显示出来并引导实时画面。

**`move-stack` 未验证**：API 37 / OEM 上可能整个不支持。`takeOver()` 因此返回 Boolean 且 `problem` 会写明失败；失败时 App 仍在虚拟屏上，实时画面照常可用 —— 这是 VD-INTEGRATION S2 要求的降级路径。

---

## 4. 验收

（见文末「验收记录」—— 四模块 `--rerun-tasks` 真实退出码）

### 4.1 新增测试

| 文件 | 数量 | 覆盖 |
|---|---|---|
| `m0c-core/.../obstacle/ObstacleTest.kt` | 24 | 四类 needs_human、动画中的验证码仍算验证码、普通设置页的"验证码"不算、黑帧+可读树继续、黑帧+无内容需要人且不编造验证码、loading/blank、风险账本记录/衰减/手标记/第 3 次 serious/时钟回拨/清除/文件往返/坏文件 |
| `m0c-core/.../obstacle/HandOverTest.kt` | 7 | waitKey 拒绝旧答案、先标 HandedOver 再挪、挪失败回 Waiting、Handled/FinishedMyself 需挪回、Skipped/Cancelled 不挪、自己屏无需挪、未确认前请求不结束、提醒不影响等待、结束释放 |
| `m0c-core/.../resume/ResumeTest.kt` | 16 | 唯一候选续、多候选要问、指名续、序号/中文序数、无候选=新任务、只认开头、时间限定过期需确认；检查点重写、新进程标中断、完成/停止不续、失败可续、保留上限、候选字段、文件往返、坏文件 |
| `m0c-lib/.../display/TaskMoveTest.kt` | 9 | 解析 root task/包、子行不串包、同屏最上层、负 id 拒绝、拒绝看文本、挪完验证、命令被接受但没挪不算成功、拒绝不重试、shell 抛异常 |
| `agent/.../display/LoopWaitsForOwnerTest.kt` | 7 | 提问在原地回答并继续、等待不占预算、无端口保留老行为、超时不挂起、自己做完了=Done 且不再点、引擎拒绝改为等待、无锁屏仍交回 |
| `appui/.../waiting/SessionWaitTest.kt` | 7 | 新会话无等待、动作表按类型、无等待时动作无副作用、无可续运行、不可续时 false、过期的限时运行要确认、7 个文案双语齐全 |

---

## 5. 取舍与已知限制

1. **`move-stack` 未在真机验证**（API 37/OEM）。设计上就是可失败的：`TaskMove.move` 用新列表验证，失败 `takeOver()` 返回 false 并写 `problem`；App 留在虚拟屏，实时画面照常。这条需要一次真机实验（找一台能无线调试的 API 34–37 机器跑 `am display move-stack`）。
2. **接管失败时不自动回退到"主屏重新 launch"**：VD-INTEGRATION 明确「不能把新页面说成原会话」，重新 launch 会丢会话状态。降级是「你看实时画面操作」。
3. **`ask_user` 的回答进 planner 的 `userText`**（`Q:/A:` 前缀），不是新的行。没有多轮历史，这是让模型看到答案的最短路径；将来循环带历史时，这里应改成历史消息。
4. **检查点不记录"动作前"**。崩在动作与记录之间时，那一步算没做：宁可重复一次已验证的动作，也不谎报做过。
5. **续做的去重是"告诉模型"而不是"闸门"**。模型仍可能重复某步 —— 由 W3a 的落地核查/证据账本解决；本单只保证不盲放。
6. **冷却不影响"用户明确要求"**：账本只用于「下一件任务的建议/提示」，不阻止用户自己发起的运行（否则用户说"再试一次"会没反应）。
7. **`EngineSession` 现在多一个文件** `files/checkpoints.json`（原子写，测试用临时目录）。
8. **同工作区不能并行 gradle**（老教训，本次又踩了一次）：并行跑出现 3 个时序失败，串行后全绿。
9. **顺手修了一个既有时序缺陷**（不属于本单功能）：`RealCallControllerTest.aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt` 在卡片出现的那一刻就读 `tts.lines.single()`，而卡片与句子是同一轮里的两步 —— 负载高时 `single()` 会拿到空列表。改动是在读之前等句子被说出（`awaitTrue`），断言本身没变（窗口在朗读期间必须关着）。基线 6 次干净跑 0 失败、本树 6 次也 0 失败，但全模块并行/负载高时会间歇失败，所以按确定性写。

---

## 6. 验收记录

```
ANDROID_HOME=~/Library/Android/sdk ./gradlew --rerun-tasks --offline \
  :m0c-core:test :m0c-lib:test :agent:testDebugUnitTest :appui:testDebugUnitTest :appui:assembleDebug
EXIT=0
BUILD SUCCESSFUL
```

| 模块 | 用例 | 失败 |
|---|---|---|
| `:m0c-core:test` | **350**（新增 obstacle 31 + resume 16 = 47） | 0 |
| `:m0c-lib:test` | **94**（新增 `TaskMoveTest` 9） | 0 |
| `:agent:testDebugUnitTest` | **611**（新增 `LoopWaitsForOwnerTest` 7） | 0 |
| `:appui:testDebugUnitTest` | **331**（新增 `SessionWaitTest` 7） | 0 |
| `:appui:assembleDebug` | — | BUILD SUCCESSFUL |

合计 **1386 个用例，0 失败**；新增 **70** 例。

---

# 追加：rebase 到 t10/integrate 745a420

原分支基于 `4eb3b57`；integrate 其后合了 W1b（ActionEffect/scroll_to）、W1d（DeviceGate）、W3、W1f、W5c。已 rebase 到 `745a420` 并自行解全部 10 个文件冲突。

## A.1 冲突解法（逐文件）

| 文件 | 解法 |
|---|---|
| `DisplayAgentLoop.kt` | 构造器保留两边（`deviceGate` 在前、`waitForOwner`/`waitTimeoutMs` 在后）；**一个暂停机制**：新增 `whileWaitingOnAPerson {}`，`checkDevice()` 与 `awaitOwner()` 都走它 |
| `DisplayRun.kt` | 两个 hook 都透传；恢复被我删掉的一段 KDoc 头部 |
| `EngineSession.kt` | `finishRun` 合并：保留 W1d 的 `helperLine` 行追加 **和** W2a 的 `finishCheckpoint` |
| `Texts.kt` / `FixedTexts.kt` / `ResourcesTexts.kt` | 两边新增 key 全保留（W1f 的 `Schedule*`、W2a 的 `Owner*`/`ResumeAlreadyDone`） |
| `values/strings.xml`、`values-en/strings.xml` | 同上；逐 key 验证中英各 1 条 |
| `NOTICE` | integrate 的 8 段 + W2a 一段，顺序保留 |
| `RealCallControllerTest.kt` | **取 integrate 版本**（B 的修法把断言放进 wait 内部，比我在外面等句子更根本）；我的改动丢弃 |

## A.2 两套等待合成一套（本次的核心改动）

W1d 的 DeviceGate 和 W2a 的等待用户都是「暂停预算的等待」，合并方式是：

```kotlin
private suspend fun <T> whileWaitingOnAPerson(block: suspend () -> T): T {
    elapsed.pause()
    return try { block() } finally { elapsed.resume() }
}

private suspend fun checkDevice(): DeviceGateAnswer {
    val gate = deviceGate ?: return DeviceGateAnswer.Ready
    return whileWaitingOnAPerson { gate.awaitUsable() }
}

private suspend fun awaitOwner(reason: HumanReason?, question: String?): OwnerAnswer? {
    val port = waitForOwner ?: return null
    return whileWaitingOnAPerson { port.await(reason, question, waitTimeoutMs) }
}
```

`PausableClock` 改为**计深度**：`pause()` 只在最外层记起点，`resume()` 只在最深层的等待结束时结算。没有这个计数，内层（锁屏）等待结束时会把外层的 `pausedAt` 清掉，外层剩下那段等待就被算进预算了 —— 这正是新测试 `thePauseSurvivesNestingSoNeitherWaitEndsTheOther` 用变异测试证明的（把 `resume()` 改回无条件清空，该用例立刻失败）。

`DeviceGate` 自带 `onWaitStart/onWaitEnd` 钩子，本仓库没有任何地方传入它们（已 grep 确认），所以生产路径上只有这一个暂停，不存在两套计时叠加。

## A.3 顺序：先等解锁，再重读，再让模型动作

两条等待路径（`AskUser` 的答案、gate 的 `NEEDS_OWNER/HANDOFF` 的答案）在恢复后都先过 `checkDevice()`：

| gate 回答 | 处理 |
|---|---|
| `Blocked` | 以 `LoopHandback.LOCKED` 结束（手机没人解锁，不能动作） |
| `Waited` | `continue`：这一轮只用来重读屏幕，不花模型调用 |
| `Ready` | `settle()` 后进入下一轮 |

也就是「先等解锁再等用户、或先等用户再等解锁」两种顺序都成立，且都不计预算；恢复后一定重读。

## A.4 新测试

`agent/.../display/LockWhileWaitingForOwnerTest.kt`（3 例）：

1. `answeringWhileThePhoneLocksCostsNoBudgetAndTheScreenIsReadAgainFirst`：提问 → 用户离开 5 分钟并在期间锁屏 → 解锁 → 回答。预算 30 s，实际墙钟 500 s 仍 `Done`；第二次规划发生在解锁之后（`plannedAgainst[1] >= 500_000`）。
2. `aPhoneThatLocksWhileTheOwnerIsAwayAndStaysLockedEndsTheRunLocked`：回答后手机一直锁着 → `LOCKED`，**零次模型调用**（gate 在模型之前）。
3. `thePauseSurvivesNestingSoNeitherWaitEndsTheOther`：`PausableClock` 嵌套语义；变异测试（去掉 depth 计数）会让它失败。

## A.5 未改的东西（按你的要求）

- `RealCallControllerTest`：取 integrate 版本，我的 `awaitTrue` 版本已丢弃。
- `ModelDisplayPlanner.TOOLS`（B 在改）：本单没有加工具。`HandleObstacle` 的判定/等待已就位，工具本身等 B 那条线。
- `ScreenDiagnosis` 的验证码识别：保持不变，只是 rebase 时与 W1b 的字词表并存。

## A.6 验收

```
ANDROID_HOME=~/Library/Android/sdk ./gradlew --rerun-tasks --offline \
  :m0c-core:test :m0c-lib:test :agent:testDebugUnitTest :appui:testDebugUnitTest :appui:assembleDebug
```
**EXIT=0 · BUILD SUCCESSFUL**

| 模块 | 用例 | 失败 |
|---|---|---|
| `:m0c-core:test` | **405** | 0 |
| `:m0c-lib:test` | **147** | 0 |
| `:agent:testDebugUnitTest` | **681**（含新增 `LockWhileWaitingForOwnerTest` 3） | 0 |
| `:appui:testDebugUnitTest` | **334** | 0 |
| `:appui:assembleDebug` | — | BUILD SUCCESSFUL |

合计 **1567 个用例，0 失败**。串行单次跑（`--rerun-tasks`），没有与其他构建重叠。
