# M12B · 测试去抖 + 显示顺序

工作区 `/tmp/pa-m12b`，分支 `wa/m12b-deflake`，基线 `e38dbd8`。没有 push，没有切分支。
本单只改测试（和一条源码顺序测试）：两条负载下偶发红的语音测试、`EngineDisplayOrderTest.userRowIsPublishedBeforeKnowledgeIo`。
没有改生产语义（原因见 §1）。

## 0. 结论

1. `ChainFix1Test.aPhraseCapturedInTheWindowStillCountsWhileRecognizing` 的偶发是**测试替身自己的竞态**：
   `FakeTts.speak` 把 playback 放进共享列表**在 `start()` 之前**。测试等到列表后立刻 `finish()`，如果这一
   `finish` 落在 add 与 start 之间，`start()` 会把 `Done` 覆盖回 `Playing`，`awaitTerminal` 永远等不到终态，
   对话停在 `Speaking(line=要发送吗)`。修法：先 `start()` 再发布到列表（两个测试类的 FakeTts 都改），
   让「看得见」=「已经在放」。
2. `RealCallControllerTest.aNewApprovalAfterADecisionCanBeDecidedAgain` 的偶发是**等错了可观察量**：
   `awaitConfirmWindowOpen` 最后等的是面板投影 `CallUi.Confirm(windowOpen=true)`，而投影由 collector 绘制；
   对话的确认窗口只有 3 s 墙钟预算。负载高时 collector 可能在窗口过期后才被调度，窗口已关、面板永远停在
   `Confirm(windowOpen=false)`——而下一步真正依赖的机制（`conversation.confirmWindow()`）早就开过。
   修法：等到卡片自己的 prompt 被说出、其 playback 已 start → finish → `conversation.confirmWindow() != 0`；
   不再在通用 helper 里等投影。投影本身由专门的测试 `aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt` 断言。
   另外 `FakeTts` 同样改成 start 后再发布，避免 `finishStarted` 落在 start 之前。
3. `EngineDisplayOrderTest.userRowIsPublishedBeforeKnowledgeIo` 按该测试类一贯的源码顺序法新增：`sendInternal`
   里「用户行发布」必须先于第一条 `withContext(Dispatchers.IO)`（知识/记忆读取）。当前代码成立，未改生产。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `appui/.../voice/ChainFix1Test.kt` | `FakeTts.speak`：`ManualPlayback` 先 `start()`，再 `playbacks.add`；注释说明这个不变量。测试自身的等待/流程未变。 |
| `appui/.../voice/RealCallControllerTest.kt` | `FakeTts.speak` 同样 start 后发布；`awaitConfirmWindowOpen` 改为等机制：`awaitCard` → 卡片 prompt 出现在 `lines` → `awaitStartedPlaybacks` → `finishStarted` → `awaitWindow(conversation)`；删除 helper 里的面板投影等待。新增 `awaitCard` / `awaitStartedPlaybacks` 两个有界等待辅助。 |
| `agent/.../EngineDisplayOrderTest.kt` | 新增 `userRowIsPublishedBeforeKnowledgeIo`（源码位置断言）。 |

**没碰**任何生产代码（`RealCallController.kt`、`VoiceConversation.kt`、`EngineSession.kt` 均未改），也没有碰 Compose UI。

## 2. 两条失败的可观察量（为什么以前会错过）

- **ChainFix1**：测试等 `awaitPlayback`（共享列表里出现 playback）→ `finish()`。共享列表就是「可观察量」，
  但它发布得太早于 `start()`：`finish` 可以先落，`start` 后到，把终态吞掉。修完以后「列表非空」等价于
  「已开始播放」，`finish` 不会再被覆盖；测试等的仍是事件（playback 进入终态 → `AwaitingConfirm`），不是睡眠。
- **RealCall**：测试等 `Confirm(windowOpen=true)`。`windowOpen` 是 `publish()` 投影，而机制是 `openWindowId`
  + 3 s 墙钟窗口。负载下 collector 可以被推迟到窗口之后，投影就永远错过；改成等 `confirmWindow() != 0`
  （机制）与 prompt 的 playback 已 start（事件），按钮决策不依赖投影。
  生产语义没有变；如果要让投影在极端负载下也不迟，那是 UI collector 的调度问题，不属于本单（也不宜为测试改）。

## 3. 验证

### 3.1 定向（单跑）

| 命令 | 结果 |
|---|---|
| `:appui:testDebugUnitTest --offline --tests ChainFix1Test --tests RealCallControllerTest` | EXIT=0（11 + 22 例） |
| `:agent:testDebugUnitTest --offline --tests EngineDisplayOrderTest` | EXIT=0（8 例，含新 1 例） |

### 3.2 负载下 10 次（`heavy.sh` 锁内）

脚本 `/tmp/m12b-deflake/run.sh`：负载 = `/tmp/spin.py 30 4`（4 个自旋进程，30 分钟上限），每个用例
`--rerun-tasks` 连跑 10 次（串行，`heavy.sh M12B` 锁内）。

第一版脚本用「同一个 worktree 再跑一遍 agent 测试」做并行负载，结果两次 `:agent:compileDebugKotlin FAILED`——
同一个项目的两个 Gradle 构建抢同一份编译输出，是**测具自己的冲突**，与测试无关；之后改成纯 CPU 负载。
（跨 worker 的 heavy 锁只保证一个 heavy 任务，不保证同一 worktree 内的多个 gradle。）

结果（`/tmp/m12b-deflake/summary.txt`，负载均值约 13–17）：

| 用例 | 次数 | 结果 |
|---|---|---|
| `ChainFix1Test.aPhraseCapturedInTheWindowStillCountsWhileRecognizing` | 10 | **10/10 EXIT=0** |
| `RealCallControllerTest.aNewApprovalAfterADecisionCanBeDecidedAgain` | 10 | **10/10 EXIT=0** |
| `DEFLAKE_FAILS` | — | **0** |


### 3.3 变异

| 变异 | 结果 |
|---|---|
| 把 `sendInternal` 的用户行发布挪到 `withContext(Dispatchers.IO)` 之后（其余不动） | `EngineDisplayOrderTest.userRowIsPublishedBeforeKnowledgeIo` FAILED，EXIT=1 |
| 改回 | `EngineDisplayOrderTest` EXIT=0（8 例） |

### 3.4 四模块全量（`heavy.sh` 锁内，`--offline --rerun-tasks`）

同一棵冻结树（代码文件 shasum 汇总 `578ca98b`，跑前跑后一致；报告文件除外）：

| 模块 | 退出码 | 用例数 | failures |
|---|---|---|---|
| `:m0c-core:test` | 0 | 620 | 0 |
| `:m0c-lib:testDebugUnitTest` | 0 | 197 | 0 |
| `:agent:testDebugUnitTest` | 0 | 921 | 0 |
| `:appui:testDebugUnitTest` | 0 | 418 | 0 |
| **合计** | 0 | **2156** | **0** |

## 4. UI 该接什么

无。全部是测试与既有源码顺序断言；没有新增资源或状态字段。

## 5. 没做完 / 不确定

- 两条测试的偶发是测试替身/等待方式造成的；**没有发现需要修的生产竞态**。若主控认为 3 s 确认窗口内
  collector 来不及画投影是产品问题（用户看到卡片开着但 `windowOpen` 仍 false），那是 UI 调度问题，需要另外的
  UI 项，本单按 spec 不改生产语义。
- `awaitStartedPlaybacks` 假设每次 `speak` 恰好一条 line + 一个 playback（FakeTts 的实现）；若未来 FakeTts
  改了（例如只播不出 playback），这个辅助需要同步更新。
- 负载脚本里的并行 agent 套件跑 3 遍；若机器上别的 worker 也占重锁，等待时间可能很长，属正常 heavy.sh 行为。

## 6. 证据

- 压测日志：`/tmp/m12b-deflake/{chainfix,realcall}-{1..10}.log`、`summary.txt`、`load-*.log`、`load-results.txt`
- 全量日志：`/tmp/m12b-heavy/*.log`
- 测试 XML：`appui/build/test-results/testDebugUnitTest/`、`agent/build/test-results/testDebugUnitTest/`
