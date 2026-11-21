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

## 五、报告

`loop/specs/APPUI-DEFLAKE-REPORT.md` 已写（内容与本笔记一致但更偏结构说明）。
本笔记是给暂停期间的进度快照，放行后可继续用，最终以 REPORT 为准。
