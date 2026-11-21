# APPUI-DEFLAKE — 笔记（暂停 gradle 期间整理）

分支 `test/appui-deflake`，worktree `/tmp/pa-deflake`，基线 `56275c5`。
**树已冻结**：`appui/src/test/.../ChainFix1Test.kt` md5 = `4131bb7ea9238209bd99ae492af956ba`。
**产品代码零改动**（`git diff --stat -- appui/src/main voice/src/main ...` 为空）。

> 下面每一条都标了「已验证 / 未验证」。已验证 = 至少一次单类 `:appui:testDebugUnitTest --tests <class>` 通过；
> 未验证 = 改完还没跑过（本轮被 429 打断，且 gradle 被要求暂停）。

---

## 一、为什么是整体处理

三种形状在 48 个测试文件里分布很散，逐个追"这次是哪个类报错"会漏掉没报过错的（本轮就漏过一次，见 §三.3）。
所以按形状普查：**A** 固定 settle/sleep 后读结果、**B** `awaitUi` 返回后再读 `state.value`、
**C** 跨线程共享的非线程安全集合。普查用 grep 做，改完再跑压力。

---

## 二、逐文件：红的原因 → 改法 → 验证状态

### 1. `voice/RealCallControllerTest.kt`（最大的一块，已验证）

**红的原因**
- `FakeTts` 用一个 helper 线程 `Thread.sleep(60)` 自动结束播放，于是"提示音还在播"是跟机器赛跑；
  且 `lines`/`playbacks` 是 `ArrayList`，被那个线程写、测试线程读。
- 多个用例在 `awaitUi` 返回**之后**再读 `state.value`（形状 B）——那是"更晚的一刻"的快照，
  controller 可能已经走过去；`aWaitingApproval…` 与 `aSpokenConfirmAllowsExactlyOnce` 就是这么间歇失败的
  （后者在全量第二次失败时面板停在 `Confirm windowOpen=false`）。
- 多个用例靠 `Thread.sleep(120/150/200)` 证明"没有发生第二次"。

**改法**
1. `FakeSession`：`sent` → `CopyOnWriteArrayList`；`allows/denies/stops/closes` → `AtomicInteger`（读仍是 `Int`，调用点不变）。
2. `FakeTts` 重写：**没有线程、没有 sleep**。`speak` 里 `start()` 之后，若 `!holdPlaybacks` 就 `finish()`，
   即"说完就算听完"。`holdPlaybacks = true` 只给那一个要观察中间态的用例，
   中间态因此成为 fake 的**不变量**而不是时间窗口。新增 `awaitSpoken(count)`、`finishStarted()`、`finishAll()`。
3. 新增 `awaitConfirmWindowOpen(controller, tts)`：等卡片+等到有一句被说出 → `finishStarted()` → 等窗口打开。
   所有原来 `session.waiting(...); awaitUi { windowOpen }` 的地方改为调它。
4. 形状 B 的用例把断言搬进谓词内部（`aWaitingApproval…` 本来就是这个写法，保留并改写为用 hold）；
   其余"证明没发生第二次"的，改成**先推进一个后续可观察事件（终结状态），再断言计数**。
5. `theMicrophoneIsClosedWhileVerifying…`：先制造一个必须被处理的事件（新行被说出），再比较 `driver.reads`。
6. `aNewAssistantLineIsSpokenOnce` / `aRestoredConversationIsNeverReadAloud`：改成"追加一条新行、等它被说出，
   然后断言列表正好是它（或正好是那两条）"，用正向事件证明重发被处理过。

**验证**：单类连续 3 次 `--rerun-tasks` 全绿（早期版本）；之后又改过（见 §三），
**需要重跑确认** —— 这是本轮最重要的未验证项。

### 2. `voice/ChainFix1Test.kt`（已验证，且暴露了本轮唯一一个"漏网"的真竞态）

**红的原因**
- `FakeSession.allows/denies` 是 `var Int` + `++`：由 controller 的协程写、测试线程轮询读。
  **既非原子，也无可见性保证** —— `aTapOnTheStillPendingRequestSends` 冻结树后仍然出现过
  "面板已 allow，测试读到 0"。
- `FakeTts` 同样有 20 ms `Thread.sleep` 线程 + `ArrayList`。
- `aPlaybackMadeAfterEnd…` 用 `while (!endDuringSpeak) { if (tts.speaking) …; sleep(1) }` 轮询一个标志。
- `aNeedsYouUpdateDuringVerification…` 用 `sleep(80)` 证明"麦克风没重开"。

**改法**
1. 计数器 → `AtomicInteger`（读写点不变）。
2. `FakeTts`：列表 `CopyOnWriteArrayList`；`speak` 里 `start()` 后同步 `finish()`（`autoFinish=false` 的用例自己 `finishAll()`）；
   新增 `entered` latch（`speak()` 内部 `countDown()`）与 `finishAll()`。
   **注意**：`VoiceConversation.awaitTerminal` 第一行就是 `state.value.takeIf { it.terminal() }`，
   所以"返回前已 Done"是合法的，不需要线程跳转 —— 这点我一度改错过（用了 `CompletableFuture.runAsync`），已回退。
3. 轮询等待 `speaking` → `tts.entered.await(5s)`。
4. `sleep(80)` 那条：改成**收集 `StateFlow`**（不是轮询采样）记录转移序列，
   发一个终结状态，然后断言"序列里没有 `Listening`"。
   轮询采样会漏掉只存在一次发射的状态，而这正是该用例要找的东西。

**验证**：单类 `--rerun-tasks` 绿（同步 finish 版本）。**但注意 §三：这批改动的稳定性还没有 10 次证据。**

### 3. `gate/HistoryGateTest.kt`（已验证）

**红的原因**：`performClick()` 之后 `settle(1_200)` 再读 `SessionHolder.session!!.rows` —— 形状 A。
另有一处 `runCatching { compose.waitUntil(5_000) { … } }` 会**吞掉超时**，失败退化成再读一次旧值。

**改法**
- 新增 `awaitRows(count)`：轮询**虚帧时钟**（`gate.settle(50)`）直到行数到位，超时抛错。
  虚帧时钟是确定性的，"1 200 ms"换成"等到行数出现"是本单最干净的形状 A 修法。
- 删除那处 `runCatching`，改成有界轮询 + 之后的断言。

**验证**：单类绿。

### 4. `gate/DeleteRaceGateTest.kt`（已验证）

**红的原因**：`Memory.saved` 是 `ArrayList`，抽屉从 `Dispatchers.IO` 写、测试线程读（形状 C）；
`openDrawerWithOneChat` 用 `settle(600)` 当作"抽屉开好了"。

**改法**：`CopyOnWriteArrayList`；`settle(600)` → `awaitNode(hasText(title))`（等这条对话出现）。

**验证**：单类绿。

### 5. `gate/VoiceGateTest.kt`（已验证）

**红的原因**：`eventually` 用 `repeat(40) { …; sleep(50) }`，本意是"等 `Dispatchers.IO` 的写落盘"，
但写法像是固定重试次数 + 固定步长。

**改法**：改成有界轮询（5 s 上限 + `settle(16)` 推虚帧），循环后仍 `read()` 一次，使失败的报错说出实际值。

**验证**：单类绿。

### 6. `gate/VoiceBarFixGateTest.kt`（已验证，但留一个"缺省"型断言）

**红的原因**：`awaitChanges(c, 350)` / `awaitChanges(c, 120)` 是"在 N 毫秒内状态不得变化"。
缺省（没有发生）**必须有段时间**才能表达，这类断言不可能变成纯事件。

**改法**：把时长按脚本**自己的 phase 长度**取（`phaseMs = 100` → 等 1 000 ms = 10 个 phase；
muted 脚本连第一个 `delay` 都到不了），并在 mute 那条紧跟一个**正向**断言（unmute 后必须前进）。

**没做的一件事（记录在案）**：最干净的证明是脚本的**步数**可读（`FakeCallController.steps`），
但那是 `appui/src/main` 的产品代码，加测试可观察性违反本单约束。我试过、验证了、然后**回退了**
（`git checkout appui/src/main/java/dev/pocketagent/appui/ui/CallController.kt`）。
如果主控同意改产品代码，这一条可以变成本质确定。

**验证**：单类绿。

### 7. `think/EngineThoughtTest.kt`（已验证）

**红的原因**：`sleep(150)` 之后 `idle()`，再断言"被丢弃的发布没有改行"。

**改法**：新增 `drainMainLooper(withinMs)`：在 `shadow.isIdle` 为假时 `idleFor(10ms)`，最后 `idle()`。
被丢弃的发布走主 looper（Robolectric 下就是本线程），排空队列才是"让排队的活跑完"。
另外两处 `Thread.sleep(20)` 是 `awaitRows` 里的**轮询间隔**，属于正确形状，未动。

**验证**：单类绿。

### 8. `queue/SessionQueueTest.kt`（已验证）

**红的原因**：两处 `await { !busy }` 之后 `sleep(50)` + `pump()`，再断言"被取消的那条始终没跑"——
这是形状 A 的负向版本，50 ms 是赌队列已经决定完。

**改法**：改成**再驱动一件任务并等它**，使 planner 可证明仍在被驱动，然后断言被取消的文本从未出现。

**验证**：单类绿。

### 9. 只改集合的四处（形状 C，已验证/低风险）

| 文件 | 符号 | 改成 |
|---|---|---|
| `i18n/AgentLocaleGateTest.kt` | `val said = ArrayList` | `CopyOnWriteArrayList` |
| `think/EngineStreamStopTest.kt` | `LinkedHashMap` | `ConcurrentHashMap` |
| `think/NoScriptForOtherAppsTest.kt` | `mutableListOf` | `CopyOnWriteArrayList` |
| `think/RunModeLeakTest.kt`（两处） | `mutableListOf` | `CopyOnWriteArrayList` |
| `voice/VoiceCallSignalsTest.kt`（三处） | `ArrayList` | `Collections.synchronizedList`（该文件既有写法） |

**验证**：`:appui` 全量绿过一次（那一次里全部 13 个改动文件都在）。单类未逐一跑。

---

## 三、本轮踩的坑（都影响过验收数字，必须记住）

### 1. 压力验证期间**绝不能**编辑树
我三次在 10 次循环跑的同时改文件，后果：
- `compileDebugUnitTestKotlin` 失败（编辑中间态编译不过）；
- `NoSuchFileException: appui/build/test-results/.../in-progress-results-generic.bin`
  —— gradle 因为源文件变了而重编译，把正在写的中间结果删了；
- 我自己起的单类验证与循环**同时**跑，两边互相污染 `build/`（m0c-lib 甚至报
  `Unresolved reference 'contracts'`，那是 build 目录被打断的假错）。

**结论**：`for i in $(seq 1 10)` 这种循环一旦启动，除它之外不跑任何 gradle、不改任何文件。

### 2. 后台 job 的 shell 不容易杀干净
`pkill gradle` 只杀当次 JVM，父 shell 的 `for` 会立刻再起一个。要杀得杀**循环的父进程**
（`ps -o ppid=` 找到那个 `omp` 会话下的 shell），否则看起来"杀不完"。

### 3. 一个**没有报过错**的类里藏着真竞态
`ChainFix1Test` 不在主控给的失败清单里（清单是 DeleteRace/History/EngineThought/RealCallController），
但它的 `FakeSession.allows` 是同一类 bug，冻结树后第 9 次跑就撞上了。
**这就是为什么值得按形状普查而不是按报错清单逐个修。**

### 4. 我一度改错 `FakeTts` 的完成时机
先尝试 `CompletableFuture.runAsync { finish() }`（线程跳转），造成 `awaitTerminal` 有时订阅不到、
`windowOpen` 永远打不开。正确的是**同步** `start()` 后 `finish()`：
`awaitTerminal` 明确支持"已经终态"的句柄（第一行就是那个分支）。已回退并加注释。

---

## 四、当前状态（等主控放行 gradle）

- 13 个测试文件已改，**0 个产品文件**。
- 每个类都至少单独绿过一次；`:appui` 全量绿过 1 次（含全部 13 个文件）。
- **缺的**：树冻结状态下连续 10 次 `--rerun-tasks` 全绿，以及四模块 1 次绿。
  前几轮的 10 次循环都被我自己的编辑/探针污染，数字不可用（第 9–10 次在树冻结时是绿的）。
- 放行后的第一件事：不动任何文件，直接跑
  `for i in $(seq 1 10); do ./gradlew :appui:testDebugUnitTest --offline --rerun-tasks; done`，
  然后四模块 1 次。若 `ChainFix1Test` 仍有波动，下一步是把 `aTapOnTheStillPendingRequestSends`
  的等待从"轮询计数"改成"等面板进入 `Verifying`（可观察）+ 计数"，即形状 B 的正面写法。

## 四点五、冻结树 10 次结果与第 9 次的真红（已修）

合并 `t10/integrate` `5342f8a` 后（`b04695c`，**0 冲突**，我的 13 个文件原封不动、md5 不变），
冻结树（`appui/src/test` 指纹 `79691b91`，10 次跑完指纹不变）串行 10 次：

```
run1 EXIT=0   run2 EXIT=0   run3 EXIT=0   run4 EXIT=0   run5 EXIT=0
run6 EXIT=0   run7 EXIT=0   run8 EXIT=0   run9 EXIT=1   run10 EXIT=0
```

**9/10。**第 9 次是真红，不是污染（指纹没变、无并发 gradle）：

```
RealCallControllerTest > aSpokenConfirmAllowsExactlyOnce FAILED
    java.lang.AssertionError at RealCallControllerTest.kt:476

345 tests completed, 1 failed
```

### 原因：我把断言放进了谓语

`RealCallController.kt` 的 `answer()`：

```kotlin
verifying = true
_state.value = CallUi.Verifying   // 259
session.allow()                   // 260
```

我原写法是 `awaitUi { if (it == CallUi.Verifying) { assertEquals(1, session.allows); true } else false }`。
`awaitUi` 每轮重新读 `state.value` 再调谓语，所以 `Verifying` 一发布谓语就进；而 `session.allow()`
是**下一行**——断言正好卡在这一条指令的缝里。这是本单自己要消灭的形状：断言的对象（计数）和等待的对象
（面板状态）不是同一个事件。

### 改法

两个条件，按 controller 真实产生的顺序：

```kotlin
awaitUi(controller, description = "unlock up") { it == CallUi.Verifying }
awaitCondition("the session was told to allow") { session.allows == 1 }
assertEquals(1, session.allows)
```

新增 `awaitCondition`（不挂面板状态的等待），并在 `awaitUi` 的 KDoc 里写明「可以忽略参数等别的东西，
但**不许放断言**」。

> 记录一个我自己的错误判断：我一度以为 `awaitUi` 的 `(CallUi) -> Boolean` 签名会让 7 个
> `session.*` / `tts.*` 谓语变成常量（一次求值）。复查 `awaitUi` 是**每轮重调谓语**的，那些调用点
> 都在正常轮询，签名不需要改，我把已经改坏的签名回退了。真正错的只有这一处「谓语里断言」。

**验证**：`RealCallControllerTest` 单类 `--rerun-tasks` 绿。随后重跑 10 次（见 §四.六）。

## 四点六、第二轮与第三轮：一个真实的「5 秒判决」问题

第二轮（树指纹 `ade61550`）冻结串行 10 次只有 6/10：

```
run1 0  run2 0  run3 1  run4 1  run5 0  run6 1  run7 1  run8 0  run9 1  run10 0
```

失败分布：`ChainFix1Test.aTapOnTheStillPendingRequestSends`（3 次）、
`ChainFix1Test.aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone`（2 次）、
`RealCallControllerTest.aSpokenConfirmAllowsExactlyOnce`、`DeleteRaceGateTest.theItemItselfStillDeletes`。

### 三个原因，都不是「再多等一会儿」

**1. 我的等待助手把超时吞了（`DeleteRaceGateTest`）。**
`awaitNode` 超时后**静默返回**，下一行 `onFirst()` 于是在空节点列表上抛
`ArrayIndexOutOfBoundsException`。报告里看起来像助手自己崩了，实际是「抽屉里那个条目一直没出现」。
改成超时抛错，并把当时屏幕上有多少个可点控件写进消息。

**2. 存储 fake 有 `clear()` + `addAll()` 的窗口（同一个文件的 AIOOBE 之外的另一半）。**
`Memory.save` 先清空再填入，测试线程正好在两步之间 `load()` 就读到空历史 ——
而空历史对 `awaitStorageSize(0)` 和「删除成功」**无法区分**。改成一次性替换不可变快照。

**3. 5 秒预算在 load 9–12 的机器上是在测机器（主因）。**
这三个测试**没有一个在等一段时长**，它们都在等一个异步状态机到达某个状态。
5 秒只是对吞吐量的猜测；猜输时产生的失败与代码无关。同一子集在机器安静时连过两次。
所有等待助手预算改为 **20 秒**：通过的跑照样一满足条件就返回，20 秒只是判决上限，不是计时模型。
明确**不是**「允许等超时」——唯一以超时为被测对象的 `aStaleWindowIdCannotAnswerTheNextWindow`
自己传 300 ms。

### 一个试过又回退的改法（记录教训）

我一度把两个测试套件的 confirm 窗口从 3 秒提到 60 秒，想消除「窗口过期」竞态。结果**三个测试变红**：
`aDenyButtonAlsoDeniesExactlyOnce`、`theMicrophoneIsClosedWhileVerifyingAndReopensAfterwards`、
`aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone` —— 它们依赖那个窗口**关闭**。
已 `git checkout` 回退。错的是预算，不是窗口。

### 一个必须记住的过程错误

这一轮我**又**在 10 次循环跑着的时候改了 `DeleteRaceGateTest.kt`（`bg_74`），
于是那次循环的数据作废、我只能杀掉重来。`bg_76` 同样因为我要改测试而中止。
教训重复一次：**循环一旦启动，一个字节都不能改**；要改就先杀循环、改完、再从头跑。

## 四点七、第三轮 8/10，以及真正的根因：等的是投影，用的却是机制

第三轮（树指纹 `a76aa8d9`，20 秒预算）冻结串行 10 次 **8/10**：

```
run1 1  run2 0  run3 0  run4 1  run5 0  run6 0  run7 0  run8 0  run9 0  run10 0
```

两次失败的形态**完全一致**，XML 里写得很清楚（这次每轮都存了 XML）：

```
run1  aSpokenConfirmAllowsExactlyOnce
      panel stayed Confirm(requestId=5, windowOpen=false) (unlock up)   time=20.076
run4  aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone
      panel stayed Confirm(requestId=901, windowOpen=false)            time=20.078
```

`time` 正好是 20 秒——**不是慢，是永久卡住**。这个区别很关键：前一轮我把预算从 5 秒提到 20 秒，
如果这次又是"刚好差一点"，说明预算还不够；但正好卡满 20 秒说明状态机根本没往前走，
再多预算也没用。**是 20 秒的整数值救了我，让我没有继续加时间。**

### 根因：两套时钟，我一直在等错的那套

| | 机制 | 投影 |
|---|---|---|
| 谁 | `VoiceConversation.openWindowId` | `CallUi.Confirm.windowOpen` |
| 归属 | `onConfirmHeard` 按它归属短语 | 由 `publish()` 从对话状态推导 |
| 时钟 | **墙钟**（`awaitConfirm` 里 `clock()` 对 3 秒 deadline） | 由 collector 稍后绘制 |
| 谁需要它 | `answer()` 的「卡片还在等」检查 | 断言/显示 |

测试一直等**投影**（`windowOpen=true`），然后去用**机制**（`allow()` / `onConfirmHeard`）。
collector 画投影要晚一拍，而对话的窗口是墙钟的 3 秒——等投影成立时，机制可能**刚好过期**。
过期之后：

- `onConfirmHeard` 里 `windowId != openWindowId` → 返回 null，短语被丢弃；
- `answer()` 里 `stillPending?.requestId != target.requestId` 或 `gate.consume` 失败 → **early return**。

两条路都让面板停在 `Confirm(windowOpen=false)`，且**再也不动**。

### 改法

`awaitConfirmWindowOpen` 先等**对话的窗口**（并显式接收 `conversation`），再等面板显示出它。
`ChainFix1Test` 那条在 `controller.allow()` 前同样先 `awaitConversation { AwaitingConfirm }`。
两者在窗口根本没开、或面板没跟上时仍然失败——没有放松任何断言。

> 这就是 §二里「形状 B」的终极版本：我原来的写法是「等面板，然后读/用别的东西」，
> 而正确写法是「等你要用的那个东西」。之前修的那些都是同一类，只是这一处多了一层中间层，
> 于是更难看出来。

## 四点八、最终验收：10/10 + 四模块

树指纹 `727e8c2f`，**一次连续、无编辑、无并发 gradle** 的串行 10 次：

```
run1 0  run2 0  run3 0  run4 0  run5 0
run6 0  run7 0  run8 0  run9 0  run10 0
```

跑前指纹 `727e8c2f`，跑完 `727e8c2f`（**未改一个字节**）。每轮都存了完整 XML。

随后四模块串行（各自 `--rerun-tasks`）：

| 模块 | exit | 用例数 |
|---|---|---|
| `:m0c-core:test` | 0 | 586 |
| `:m0c-lib:testDebugUnitTest` | 0 | 154 |
| `:agent:testDebugUnitTest` | 0 | 730 |
| `:appui:testDebugUnitTest` | 0 | 345 |

**合计 1815 个用例，全部 exit=0。**

### 四轮循环的总账（同一棵树上的演进）

| 轮次 | 结果 | 那次暴露的东西 |
|---|---|---|
| 1（`79691b91`，5 秒预算） | 9/10 | 断言写进了谓语里（`Verifying` 与 `allow()` 之间的一条指令） |
| 2（`ade61550`） | 6/10 | `awaitNode` 吞超时；`Memory` 的 `clear()+addAll()` 窗口；5 秒预算在 load 12 上测的是机器 |
| 3（`a76aa8d9`，20 秒预算） | 8/10 | 等投影、用机制（两套时钟）；`time=20.07x` 证明是**死锁**不是慢 |
| 4（`727e8c2f`） | **10/10** | — |

**这个演进本身是结论**：每一轮都不是「再多等一会儿」能解决的，而是修掉了一个具体形状。
如果我在第 3 轮把 20 秒改成 60 秒，跑出来大概也是 10/10 —— 但那会掩盖一个真实的永久卡住，
并且在下一次负载更高时以更难看的方式回来。
**`time` 是整数 20.07x 这一点是决定性证据**：慢会落在 20 秒以内任何位置，死锁只会卡满。

## 五、报告

`loop/specs/APPUI-DEFLAKE-REPORT.md` 已写（内容与本笔记一致但更偏结构说明）。
本笔记是给暂停期间的进度快照，放行后可继续用，最终以 REPORT 为准。

---

# 第六轮（`test/appui-deflake3` @ `t10/integrate` 9b255c4）

主控批准改产品代码。基线换成最新 `t10/integrate`（`9b255c4`，含我第一轮的 deflake + A/B 的改动）。

## 产品缺陷（已修，`1f6a905`）

**症状**：真机打电话时说「确认」，消息发出去了，卡片不消失。

**机制**：`publish()` 在顶部读 `verifying` 锁存、在底部写面板，中间没有同步；
`answer()` 先 `publish(ConvState.Thinking)` 再立 `verifying = true`。
于是 collector 的一次 `publish()` 可以读到「没在验证」，从当时的状态派生出一张卡片，
被 `answer()` 写 `Verifying` 越过，最后写它那份陈旧面板 —— 而此刻锁存已经立起，
之后**每一次** `publish()` 都在顶部 return，面板再也不会被纠正。

**修法**（按主控指定的加锁方案）：
- `publishLock` 同时保护「读锁存的决定」和「写面板」；
- 在锁内**先**立 `verifying`，**再** `publish(ConvState.Thinking)`，不变量写进注释：
  `verifying` 一旦为真，之后不会有任何 publish 覆盖 `Verifying`；
- 两个释放点（任务终结、approval 离开会话）也取同一把锁 —— 锁存与它守护的面板一起变，或不一起变。

**审计同类形状**：`DENIED` / `TIMEOUT` 分支**不需要**锁——它们不立锁存，不存在
「先决定、后写」的配对。唯一的锁存是 `verifying`。

## 测试：先红后绿（确定性）

`anUnlockIsNeverOverwrittenByAPublishThatDecidedEarlier`：
用一个可门闩的 `StateFlow` 把一次 collector `publish()` 停在它已经读走输入之后，
让 unlock 完整跑完，再放行那次 publish。

- **修复前红**：`panel stayed Confirm(requestId=67, windowOpen=false)` —— 与 staging 那条失败的**形态和消息一字不差**。
- **修复后绿**。

另外用真实的压力场景交叉验证（同一场景在修复前复现过 4/60）：
**修复后 60/60 全过**。

## 过程中我走过的弯路（值得记）

我为了写确定性测试试了 5 种门闩位置，其中 4 次「修复前后都绿」——
说明那些探针**没有落在缝隙里**，是空测试。判据很简单：**修复前必须红**。
不看这条，我会把几个漂亮的空测试当成证据交上去。最后用「按次数/按体积」都不行，
靠**轨迹日志**（每次 publish 打印 `verifying` 与派生状态）才看到门闩被 `maybeAsk` 消耗掉了。

## 第六轮补：`ChainFix1Test` 的另一半（同一个病，另一处）

修完产品锁存后，负载下 10 次仍有 1 次红：还是
`aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone`。
**决定性的一步是读堆栈行号**：

```
at ChainFix1Test.awaitState(ChainFix1Test.kt:256)
at aNeedsYouUpdateDuringVerification... (ChainFix1Test.kt:561)
```

561 行是 `awaitState { it is CallUi.Confirm && it.windowOpen }` —— **在任何点击之前**。
所以卡的不是我上一处修的收尾，而是**等一个三秒墙钟窗口的投影**：
负载下窗口开了又过期，等到的条件已经不存在，20 秒预算就花在一个已经过去的状态上。

沿用 `RealCallControllerTest` 的修法：`conversation()` 默认传冻结时钟，
唯一以过期为被测对象的 `aStaleWindowIdCannotAnswerTheNextWindow` 显式要 `wallClock`。

**对照实验（这是关键）**：同样的 8 次循环 + 4 个 spin 进程，
**修复前 4/8 失败，修复后 8/8 通过**。不是靠加预算，是让测试驱动时钟。

## 流程违规记录（必须记住）

我在做「负载下 10 次」时用了 `spin.py 9`（9 个自旋进程）**没有用 heavy.sh**，
与别人的全量测试叠加，负载 30+，导致 5554/5556/5560 三台模拟器先后掉线，
5560 被 Rescue Party 重启。主控随后定了新规则：

- 四模块全量 `--rerun-tasks`、以及任何压测/负载脚本，**一律**包在
  `bash /Users/cc/code/pocket-agent-int/loop/tools/heavy.sh <名字> <命令...>` 里；
- 单个测试类/单模块增量不用拿锁；
- `spin.py` 必须有时间上限，跑完就停，不留后台。

我改了 `/tmp/spin.py`（自带 deadline + `daemon=True` + finally 里 terminate），
并把「spin + 10 次」一起放进同一个 heavy.sh 调用里。

## 最终验收（`test/appui-deflake3`，基线 `t10/integrate` 9b255c4）

树指纹 `5e4b447c`，`heavy.sh` 保护下、4 个自旋进程制造真实负载（load 稳定 14–17）：

```
run1..run10 EXIT=0      TREE=5e4b447c (跑前跑后一致)
```

四模块串行（同一把锁内）：`:m0c-core:test` 0（586）/ `:m0c-lib:testDebugUnitTest` 0（157）
/ `:agent:testDebugUnitTest` 0（849）/ `:appui:testDebugUnitTest` 0（353）—— **合计 1945 用例全过**。

产品改动：**只有 `appui/src/main/.../voice/RealCallController.kt`（+37/−8）**，两处：
1. 锁存 `verifying` 与 `publish()` 的读/写同锁，且先立锁存再发布（主控批准的方案）；
2. `ask()` 在拿到 round 槽位后补一次 `publish()`，去掉「卡片显示依赖状态流恰好再发射一次」这一依赖。

## 这一轮最费时的教训：先看行号，再改代码

同一个测试我改了**四轮**才收敛。每次的失败消息都是
`panel stayed Confirm(windowOpen=false)`，看起来一模一样，但**行号不同就代表不同的原因**：

| 行 | 真正在等什么 | 是不是这个测试该管的 |
|---|---|---|
| 561 | 面板投影 `windowOpen`（点击之前） | 不是 — 中间断言，删掉 |
| 574 | 同上，`allow()` 之前 | 不是 — 换成等 `AwaitingConfirm` |
| 577 | `awaitConversation { AwaitingConfirm }`，但它已经过去 | 是 — 顺序错，先等机制 |
| 585 | 又一个投影中间断言 | 不是 — 删掉 |

**行号是我唯一可靠的指针**。只看「同一句消息」会以为自己在修同一个 bug，
实际上每次都在修不同的东西；这也是我为什么连续几轮以为「修好了」却又红。

第二个教训：**中间断言会制造与测试目的无关的失败**。这条测试要证明的是
「NeedsYou 更新不会重开麦克风」，而它中途等了两次 `windowOpen` 投影——
那两个等待既不是它的论据，也不是被测行为，却能让它红。删掉之后，剩下的断言
（状态序列里没有 `Listening`）才是它真正要证明的东西。
