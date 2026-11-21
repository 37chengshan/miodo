# APPUI-DEFLAKE — appui 测试去抖

分支 `test/appui-deflake`，worktree `/tmp/pa-deflake`，基线 `56275c5`。
目标：把全量跑里反复出现的跨线程竞态一次处理掉，而不是逐个打地鼠。**没有产品代码改动**（见 §5 的检查结论）。

---

## 0. 三种形状与总账

| 形状 | 处理方式 | 处数 |
|---|---|---|
| A. 固定 `settle`/`sleep` 之后读结果 | 改成「等可观察事件」：等到断言所关心的那个值/状态出现 | 9 |
| B. `awaitUi` 返回后再读 `state.value` | 断言搬进等待的谓词内部 | 4 |
| C. 跨线程共享的非线程安全集合 | `CopyOnWriteArrayList` / `synchronizedList` / `ConcurrentHashMap` / `AtomicInteger` | 11 |

另有 1 处**产品级别的可测性问题**被绕开而非修改（`FakeCallController` 的 step 计数，见 §4）。

---

## A. 固定 settle/sleep 之后读结果

| 文件 | 原来 | 现在 | 为什么现在不是赌 |
|---|---|---|---|
| `HistoryGateTest.aSavedConversationIsInTheNextLaunchAndReopens` | 点开对话后 `settle(1_200)` 再读 `rows` | `awaitRows(2)`：轮询虚帧时钟直到行数到位 | 断言的是行数本身，等到它出现；没出现仍然失败 |
| `HistoryGateTest.deletingAConversationRemovesItFromTheNextLaunch` | `runCatching { compose.waitUntil(5000) {...} }` | 有界轮询 + 之后的断言 | 原来的 `runCatching` 会**吞掉超时**，失败变成再读一次旧值；现在超时就是失败 |
| `DeleteRaceGateTest.openDrawerWithOneChat` | `settle(600)` | `awaitNode(hasText(title))` | 等的是"抽屉里出现这条对话"，不是"过了 600 ms" |
| `DeleteRaceGateTest.Memory` | `ArrayList` | `CopyOnWriteArrayList` | 抽屉从 `Dispatchers.IO` 写、测试线程读（形状 C） |
| `VoiceGateTest.eventually` | `repeat(40) { ...; sleep(50); settle(16) }` | 有界轮询 + 只在需要推进虚帧时 `settle(16)` | 等的是存储里的值；`settle(16)` 降为"推进虚帧"的辅助 |
| `VoiceBarFixGateTest.mutePausesTheScriptAndUnmuteResumesIt` | `awaitChanges(c, 350)`（3.5 个 phase） | `awaitChanges(c, 1_000)`（10 个 phase）+ 紧随其后的正向断言 | 缺省是一种"没有发生"的断言，必须有段时间；但按脚本自身的 phase 长度取，muted 脚本连 `delay` 都到不了 |
| `VoiceBarFixGateTest.aFinishedTurnIsNotDismissedByItsOwnResult` | `awaitChanges(c, 120)` | `awaitChanges(c, 300)` | `Finished` 是脚本的最后一个状态，结构上不会有后续；等待作为负向对照，按 phase 取 |
| `EngineThoughtTest.aCallbackAlreadyInFlightWhenStopRunsNeverReachesTheRow` | `sleep(150)` 再 `idle()` | `drainMainLooper(withinMs = 200)` | 被丢弃的发布走主 looper（本线程拥有）；排空队列才是"让排队的活跑完"，而不是"等机器 150 ms" |
| `ChainFix1Test.endingWhileTheSourceIsOpeningClosesItImmediately` | `sleep(20)` 之后 `end()` | `openingEntered.await(5s)` | 原来赌"打开线程已经跑起来了"；`start()` 里 `countDown` 是那个事件本身 |
| `ChainFix1Test.aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone` | `sleep(80)` 后断言"麦克风没开" | 面板监视线程记录状态序列，再发终结状态，断言序列里没有 `Listening` | "没发生"必须通过一个后续事件证明已被处理；现在记录的是真实的状态转移 |
| `ChainFix1Test.aPlaybackMadeAfterEndIsStoppedImmediately` | `while (!endDuringSpeak) { if (tts.speaking) ...; sleep(1) }` | `tts.entered.await(5s)`（`speak()` 内部 `countDown`） | 等的是"引擎进了 speak"，不是"轮询恰好看到它" |

## B. `awaitUi` 返回后再读 `state.value`

| 文件 | 原来 | 现在 |
|---|---|---|
| `RealCallControllerTest.aSpokenConfirmAllowsExactlyOnce` | 第二次短语 + 按钮后 `sleep(150)` 再断言 `allows == 1` | 发一个终结状态并 `awaitUi { it is CallUi.Finished }`，之后断言 |
| `RealCallControllerTest.aButtonAndAPhraseInTheSameTurnSendOnce` | `sleep(200)` | `awaitUi { it is CallUi.Verifying }` 之后断言 |
| `RealCallControllerTest.aButtonPressEndsTheWindowSoALatePhraseDoesNothing` | `sleep(150)` | 同上（终结状态后断言） |
| `RealCallControllerTest.aDenyButtonAlsoDeniesExactlyOnce` | `sleep(150)` | 断言被拆成两半：点击**同步**决定（这是 `answer()` 的契约，异步会在这里失败），第二次点击后再推进一个后续事件（终结状态）并重读 —— 证明第二次点击始终无效，而不是"机器够慢看起来无效" |
| `RealCallControllerTest.aRestoredConversationIsNeverReadAloud` | `sleep(150)` + `lines.isEmpty()` | 追加一条新行、等它被说出，然后断言**只有它**被说出 |
| `RealCallControllerTest.aNewAssistantLineIsSpokenOnce` | 重复状态后 `sleep(120)` 断言只有 1 句 | 重复状态后追加一条**新**行，等 2 句，断言列表正好是这两句 |
| `RealCallControllerTest.theMicrophoneIsClosedWhileVerifyingAndReopensAfterwards` | `sleep(150)` 比较 `driver.reads` | 先制造一个必须被处理的事件（新行被说出），再比较 `reads` |
| `RealCallControllerTest.aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt` | 依赖 60 ms 的自动完成 | 见 §2（`holdPlaybacks`） |

## C. 跨线程共享的非线程安全集合

| 文件 | 符号 | 改成 |
|---|---|---|
| `RealCallControllerTest.FakeSession.sent` | `ArrayList<String>` | `CopyOnWriteArrayList` |
| `RealCallControllerTest.FakeSession.allows/denies/stops/closes` | `var Int` + `++` | `AtomicInteger`（读仍是 `Int`，调用点不变） |
| `RealCallControllerTest.FakeTts.lines/playbacks` | `ArrayList` | `CopyOnWriteArrayList` |
| `ChainFix1Test.FakeTts.lines/playbacks` | `ArrayList` | `CopyOnWriteArrayList` |
| `DeleteRaceGateTest.Memory.saved` | `ArrayList` | `CopyOnWriteArrayList` |
| `NoScriptForOtherAppsTest.Engine.commands` | `mutableListOf` | `CopyOnWriteArrayList` |
| `RunModeLeakTest.reads`（两处） | `mutableListOf` | `CopyOnWriteArrayList` |
| `EngineStreamStopTest.values` | `LinkedHashMap` | `ConcurrentHashMap` |
| `VoiceCallSignalsTest.received`（三处） | `ArrayList` | `Collections.synchronizedList`（该文件既有的写法） |
| `AgentLocaleGateTest.said` | `ArrayList` | `CopyOnWriteArrayList` |
| `ChainFix1Test.FakeSession.allows/denies` | `var Int` + `++` | `AtomicInteger`（读仍是 `Int`） |
| `SessionQueueTest` 两处 `sleep(50)` 后断言 | 固定等待 | 再驱动一件任务并等它，然后断言被取消的那条始终没跑 |

---

## 2. `RealCallControllerTest` 整个类：去掉对 60 ms 的依赖

原来：

```kotlin
if (autoFinishMs > 0) {
    Thread({ Thread.sleep(autoFinishMs); playback.finish() }, "fake-tts").apply { isDaemon = true }.start()
}
```

这有两处问题：一个辅助线程**睡 60 ms**，"提示音还在播"取决于机器多快；`lines`/`playbacks` 又被那个线程写、测试线程读。

现在：

```kotlin
private class FakeTts(private val holdPlaybacks: Boolean = false) : TtsEngine {
    override fun speak(text: String, voice: String?): Playback {
        lines.add(text)
        val playback = FakePlayback().also { playbacks.add(it) }
        playback.start()
        if (!holdPlaybacks) playback.finish()   // 说完就算听完，除非测试要观察中间
        return playback
    }
    fun finishAll() = playbacks.forEach { it.finish() }
    fun finishStarted() = playbacks.toList().forEach { it.finish() }
}
```

- **没有线程、没有 sleep**：播放在 `speak` 里同步结束。
- **`holdPlaybacks = true`** 是唯一的例外，只给 `aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt` 用 —— 那个用例正是要观察"提示音还在播"的中间态，现在它由测试显式 `finishAll()` 结束，中间态成为 fake 的**不变量**而不是时间窗口。
- 新增 `awaitConfirmWindowOpen(controller, tts)`：等卡片 + 等到有一句被说出 → `finishStarted()` → 等窗口打开。三个可观察量，零 sleep。

这个模型解释了为什么 `aSpokenConfirmAllowsExactlyOnce` 之前会"全量第二次失败：panel stayed Confirm windowOpen=false"：它等 `awaitWindow(conversation)` 之后 `awaitUi { windowOpen }`，而窗口只有在提示音播完之后才开 —— 60 ms 的自动完成如果在断言采样前就结束，或者负载下迟迟不结束，两边都可能输。现在窗口的打开由测试自己驱动。

---

## 4. 一处**没有**改产品代码、但值得记录的发现

`VoiceBarFixGateTest.mutePausesTheScriptAndUnmuteResumesIt` 想证明"mute 冻住了脚本"。最干净的证明是脚本的**步数**可读（`FakeCallController.steps`），但那是 `appui/src/main` 里的产品代码，加测试可观察性违反本单约束。我试过、验证了、然后**回退了**（见 git 历史里的 revert）。

留在测试侧的做法是：把等待长度按脚本自己的 phase 取（1 000 ms = 10 个 phase，而 muted 脚本连第一个 `delay` 都到不了），并且紧跟一个**正向**断言（unmute 后必须前进）。这比原来的 350 ms 强，但仍然是"缺省"类型断言 —— 如果将来允许改产品代码，`FakeCallController` 暴露一个 `steps: StateFlow<Int>` 会让这条变成本质确定。

## 5. 产品代码：没有改动

`git diff --stat appui/src/main voice/src/main m0c-lib/src/main m0c-core/src/main agent/src/main` → 空。

审的过程中检查过两处**可能**是产品 bug 的地方，结论都是"不是"：

1. `FakeCallController` 的脚本在 mute 时用 `while (_muted.value) { resumeAt = step; delay(50) }` —— 这是有意的暂停语义（smoke comment 也这么写），不是缺陷。
2. `RealCallController.publish` 在 `verifying` 期间直接 return，所以面板停在 `Confirm` 而不是 `Listening`/`Finished` —— 这是"解锁期间卡片留在后面"的设计，deny 之后面板仍显示 `Confirm`（agent 状态还有 `waiting`）。我的一个测试起初假设 deny 后面板会离开 `Confirm`，那是我对契约的误解；测试已改成断言计数本身。

## 6. 新增/修改的辅助函数

| 文件 | 新增 | 用途 |
|---|---|---|
| `RealCallControllerTest` | `FakeTts.awaitSpoken(count)`、`FakeTts.finishStarted()`、`awaitConfirmWindowOpen()` | 用可观察量代替 sleep |
| `ChainFix1Test` | `FakeTts.entered`、`FakeTts.finishAll()` | 等"进了 speak"这个事件 |
| `EngineThoughtTest` | `drainMainLooper(withinMs)` | 排空主 looper，代替 `sleep(150)` |
| `HistoryGateTest` | `awaitRows(count)` | 等行数出现 |
| `DeleteRaceGateTest` | （沿用 `awaitNode`/`awaitStorageSize`） | 打开抽屉改为等标题出现 |

## 7. 迭代过程中的两次"失败"

这两条记在这里，因为它们都是**过程错误**而不是测试缺陷，而它们一度让验收数字看起来更差：

1. **在 10 次循环跑的同时编辑测试文件。** 第 4–6 次失败是 `compileDebugUnitTestKotlin` 失败（编辑中间态编译不过），第 6 次另有一次 `NoSuchFileException: in-progress-results-generic.bin` —— gradle 在跑测试的同时因为源文件变了而重编译，把正在写的中间结果删了。教训：压力验证期间树必须冻结。
2. **冻结后的第 9 次跑出了一个真失败**：`ChainFix1Test.aTapOnTheStillPendingRequestSends`，面板已经 allow 了，测试却读到 `allows == 0`。原因就是本单要处理的第一类形状漏在了 `ChainFix1Test.FakeSession` 里：`var allows` 由 controller 的协程 `++`、由测试线程轮询读，既非原子也无可见性保证。改成 `AtomicInteger` 后连续通过。**这是本单最实在的一个证据**：说明"逐文件审"比"看哪个类报错"重要，这个类此前没在全量里报过。

## 8. 验收

合并 `t10/integrate` `5342f8a`（**0 冲突**，13 个文件原封不动）后，冻结树串行跑 10 次
`:appui:testDebugUnitTest --offline --rerun-tasks`。

**第一轮 9/10**，第 9 次是真红（树指纹 `79691b91` 跑前跑后一致，无并发 gradle）：

```
RealCallControllerTest > aSpokenConfirmAllowsExactlyOnce FAILED
    java.lang.AssertionError at RealCallControllerTest.kt:476
345 tests completed, 1 failed
```

原因是我自己新写的断言把两件事混了：`RealCallController.answer()` 先 `_state.value = CallUi.Verifying`
再 `session.allow()`，而我把 `assertEquals(1, session.allows)` 放进了等 `Verifying` 的谓语里 ——
谓语可以在那**一条指令的缝**里进入。这正是本单要消灭的形状（等待的对象 ≠ 断言的对象）。
改法：先等 `Verifying`，再 `awaitCondition { session.allows == 1 }`，再断言。

同一个发现里还纠正了我的一个错误判断：`awaitUi` 是**每轮重调**谓语的，所以那 7 个
`session.*` / `tts.*` 谓语本来就在正常轮询，签名不需要改（我一度改坏又回退了）。
只有"谓语里放断言"这一处是真的错。

## 9. 最终验收

四轮冻结循环，同一棵树上的演进（详细记账见 `APPUI-DEFLAKE-NOTES.md` §四点五–四点八）：

| 轮次 | 结果 | 那次暴露的东西 |
|---|---|---|
| 1（5 秒预算） | 9/10 | 断言写进了等待谓语里 |
| 2 | 6/10 | `awaitNode` 吞超时；`Memory` 的 `clear()+addAll()` 窗口；5 秒预算在 load 12 上测的是机器 |
| 3（20 秒预算） | 8/10 | 等投影（面板 `windowOpen`）、用机制（对话 `openWindowId`），两套时钟 |
| 4 | **10/10** | — |

最终：树指纹 `727e8c2f` 跑前跑后一致，10 次 `:appui:testDebugUnitTest --offline --rerun-tasks` 全 exit=0；
四模块串行 `:m0c-core:test` / `:m0c-lib:testDebugUnitTest` / `:agent:testDebugUnitTest` / `:appui:testDebugUnitTest`
全部 exit=0，合计 **1815 个用例**（586 / 154 / 730 / 345）。

### 最重要的一条：`time=20.076`

第 3 轮那两次失败在 XML 里是 `time=20.076` 和 `time=20.078` —— 正好卡满 20 秒预算。
慢会落在预算以内任何位置，**死锁只会卡满**。这个整数让我没有继续加预算，而是去找「为什么它再也不动了」：
面板的 `windowOpen=true` 是 `publish()` 从对话状态推导出的**投影**，而 `onConfirmHeard` / `answer()`
用的是对话自己的 `openWindowId`，后者是**墙钟** 3 秒。等投影成立再去用机制，可能正好落在过期之后：
短语被丢弃、`answer()` 在「卡片还在等」的检查处 early return，面板永久停在 `Confirm(windowOpen=false)`。
改成先等机制、再等投影。

如果当时把 20 秒改成 60 秒，大概也能跑出 10/10 —— 但那是用一个更大的赌注掩盖一个真实的永久卡住，
下一次负载更高时会以更难看的方式回来。
