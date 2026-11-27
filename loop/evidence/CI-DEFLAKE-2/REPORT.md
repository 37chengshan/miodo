# CI-DEFLAKE-2 — 三个 CI 红测的根因与修复

分支 `fix/ci-deflake-2`（从 `fix/ci-deflake` = `5a96b128` 切出）。PR #1 的 CI run `45977535499` 在 2 核
`ubuntu-latest` 上失败三项。三项都是**测试自身依赖时序或非确定数据**，其中一项暴露了一个**真实产品缺陷**
（队列镜像协程被一次 NPE 杀死）。没有放宽超时、没有加重试。

CI 原始证据（本次从 GitHub 取回，存在 `ci/`）：

- `ci/job.log` — run 45977535499 的 job 日志（`gh api .../jobs/140432927087/logs`）
- `ci/test-reports/` — 失败时上传的 JUnit XML（`test-reports` artifact）

---

## 1. `ModelDownloaderTest > anArchiveIsVerifiedAndExtractedFlat`

**CI 报错。** `ModelDownloadException: 下载不完整：806/810 字节`（`ModelDownloader.kt:168`），声明 810、实收 806。

**根因（测试数据非确定）。** `tarBz2()` 建 tar 条目时没设 `modTime`，commons-compress 默认填"当前时间"
（秒级）。同一份内容相隔一秒构建，tar 头部 mtime 不同 → bzip2 输出**长度也不同**。测试里 `archive(base())`
用一次 `tarBz2()` 的结果声明 `RemoteFile.bytes`，而 `server.enqueue` 用的是**另一次** `tarBz2()` 的字节，两者
不保证相等。

**证据。**
- `probes/archive-sizes.log` — 同进程连建 40 次，命中两种长度：`distinct sizes=[810, 812]`。
- `probes/tar-diff.log` — 相隔 1.1 s 的两次构建：`identical=false`，首个差异在偏移 146（tar 头的 mtime 字段，
  `0206 22` vs `0206 23`）；把 mtime 固定后 `identical=true`。

**修复。** `VoiceTestSupport.tarBz2()` 给每个条目写固定 `modTime`（`1_700_000_000_000L`，可覆盖）。测试数据
从此每次构建都是同一串字节。

**回归测试。** `ModelDownloaderTest.theArchiveFixtureIsTheSameBytesEveryTimeItIsBuilt`：相隔 1.1 s 建两次，
`assertArrayEquals`。这与下载器代码无关，钉的是"fixture 必须确定性"这个前提。

**变异。** `mutations/mut2-tar-mtime.log` — 去掉 `modTime` 后该测试 FAIL。

---

## 2 & 3. `PlanAppPinningTest` 的两个队列用例

**CI 报错。**
- `aBusySessionQueuesThePlanWithItsApp` — `NoSuchElementException: List is empty`（`PlanAppPinningTest.kt:146`，
  `queued.value.single()`）。
- `aQueuedPlanIsVisibleAsSoonAsTheScheduledRunIsTaken` — `AssertionError: the queue must be current when
  startScheduled returns: [] expected:<1> but was:<0>`（`PlanAppPinningTest.kt:130`）。

即：`startScheduledFor` 返回了 `true`，但队列是空的。

**根因 A（测试的竞态，CI 上两个用例都因此失败）。** 两个用例都靠 `session.send("打开设置…")` 让会话"忙"，
再让计划进来入队。但 planner **立刻返回**，而这个 Robolectric 会话没有引擎，首次运行会**快速失败**——
在 2 核 CI 上，这次运行常在下一行代码执行前就结束，`state.value.busy` 变回 false，
`startScheduled` 走**空闲分支直接开跑**而不是入队，队列因此为空。`true` 是"这个 run 会被执行"的答案，
不是"它进了队列"的答案。本地 8 核很少撞上，所以上一轮 20/20 绿而 CI 红。

**证据。** `probes/busy-race.log` — 探针在同一会话里 `send()` 后把 looper 抽干：

```
PROBE busyRightAfterSend=true q=0
PROBE busyAfterSettling=false q=0 rows=[User, Thought, Task]
PROBE took=true qRightAfter=[]
```

`took=true` 但 `qRightAfter=[]`：走的是 `beginScheduled` 分支。CI 的 XML 里 `queued` 断言消息同样是 `[]`。

**修复。** 测试改用 `FirstPlanBlocks` planner（`CountDownLatch` 闸门，只有测试放行才返回）并先
`sendAndHold(...)` 等到 planner 真的进入首次调用，再把计划交给 host —— "忙"变成测试持有的确定事实。
断言本身不变（仍然**不 settle、不 sleep**地读 `queued`），因为要钉的契约就是"`startScheduled` 返回时队列已
可见"。两个用例都在 `finally` 里 `release()` 闸门。

**目录里同时存在的真实产品缺陷 B。** CI 的 JUnit XML `system-err` 里，**四个用例各自**都有一条：

```
NullPointerException: Cannot invoke "MutableStateFlow.setValue(Object)" because "<local11>" is null
  at EngineSession.publishQueued(EngineSession.kt:674)
  at EngineSession$queuedFlow$2$1$1.emit(EngineSession.kt:668)
  at EngineSession.<init>(EngineSession.kt:667)
```

`queuedFlow` 的镜像 collector 上一轮被写成 `MutableStateFlow(...).also { scope.launch { ... } }`。构造在 Main
线程时 `Dispatchers.Main.immediate` 会把 `launch` 就地执行，此时字段尚未赋值 —— `publishQueued` 透过 null
写值，NPE 杀死该协程。

**修复 B（删掉 collector，而不是挪个位置）。** 先按"挪到 `init`"试过，但写下来的回归测试在修复后仍是红的，
原因值得记：这个 collector 的源是**本实例自己的** `FollowUpQueue.changes`，而本实例的每次队列变更都已经同步
`publishQueued`。它能带来的只有"同一份快照的第二次、更晚的写入"。另一个实例往同一个 store 文件写入，不会
经过本实例的 `changes`，collector 根本收不到。所以它是死代码 —— 死的协程唯一的产出是那条 NPE 栈。

**回归测试 B。** `QueueConversationScopeTest.buildingASessionDoesNotThrowOnItsOwnQueue`：构造会话期间挂
`Thread.setDefaultUncaughtExceptionHandler` 收 throwable，抽 looper，断言列表为空。协程的异常不会让 JUnit
判红（它交给线程的 handler），所以测试必须自己盯 —— 这正是旧缺陷能躺在 CI 日志里不被计数的方式。

**变异 B。** `mutations/mut1-npe.log` — 把旧的 `also { scope.launch { … } }` 放回去，该测试 FAIL
（`QueueConversationScopeTest.kt:203`）。

---

## 复现条件

CI：2 vCPU、Gradle 默认并行、`--max-workers=2`、多个模块任务同批跑。本机 8 核，用 8 个忙循环压满 CPU 后
按 `--max-workers=2 -Dorg.gradle.workers.max=2` 跑。上一轮结论（"本地加负载 20/20 就说明稳了"）不成立：
本地从没真正复现出 A，而 CI 的 XML 一读就能看到 B。

**教训写进流程：** 先读 CI 的 JUnit XML 与 `system-err`，再谈复现。CI 的失败消息里有上一轮没看的 NPE 栈。

## 结果

见 `final/`（三个模块全套）与 `loop/`（三个测试类各 30 次、按 CI 条件）。

## 变异与修复后运行的对应

| 变异 | 撤销的东西 | 变红的用例 | 日志 |
| --- | --- | --- | --- |
| mut1 | `queuedFlow` 的 `also { scope.launch { … } }` 放回初始化器 | `QueueConversationScopeTest.buildingASessionDoesNotThrowOnItsOwnQueue` | `mutations/mut1-npe.log` |
| mut2 | `tarBz2` 去掉固定 `modTime` | `ModelDownloaderTest.theArchiveFixtureIsTheSameBytesEveryTimeItIsBuilt` | `mutations/mut2-tar-mtime.log` |
| mut3 | `FirstPlanBlocks` 一开始就放行（修复前的竞态形态） | `PlanAppPinningTest.aQueuedPlanIsVisibleAsSoonAsTheScheduledRunIsTaken` | `mutations/mut3-unheld-session.log` |

修复后（未撤销）同一批用例：`mutations/mut0-fixed-run.log`、`mut3-fixed-planapp.log`、`mut3-fixed-voice.log` 全绿。
