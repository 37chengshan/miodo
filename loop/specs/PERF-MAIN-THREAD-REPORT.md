# PERF / 主线程 IO：喵办冷启动与 send() 路径

分支 `perf/main-thread`，worktree `/tmp/pa-perf`，基线 `t10/integrate` f9b1a27（rebase 后 HEAD 即 f9b1a27）。
测量机：emulator-5554（AVD xiaopiao-phone-2，API 34，1080×2400，60 Hz，`-gpu host`）；debug 与 release 两套包都测。
**宿主负载会污染数字**（期间别的 worker 把 load 拉到 84），所以有对照的数字一律交错 A/B 取中位；受污染的 batch 单独标注。

## 0. 结论（一句话版）

1. **send() 路径**：`AppKnowledge` 首次加载（65 个 asset，216–243 ms）与 memory 读写（2–9 ms，或 30–118 ms 的「记住…」写入）
   原来全部跑在 **UI 线程**上；现在移到 `Dispatchers.IO`（memory 写入单线程 lane），**UI 线程上的 send 从 244 ms（中位）降到 5 ms（中位）**，行为不变。
2. **冷启动**：`MemoryRuntime` 的内存文件读取（1 条记忆时 **13–53 ms**，keystore 解密）从构造时（主线程）挪到首次使用（IO）；
   有记忆的冷启动因此少一段主线程 IO。
3. **「Skipped 198 frames」不是 IO**。本机测得：release 安静时 578–611 ms 总启动、**一条 Skipped 都没有**；
   debug 1.1–1.4 s、43–60 帧。simpleperf 采样里主线程大头是 ART 解释器 / 方法校验 / 类链接与首次组合（Compose），
   不是文件 IO。我们挪走的是 IO 那一段（可测的 13–53 ms），不会把这 198 帧变没。
4. **另外修掉 ChatsTest:139 的偶发**：`Chats` 的 `current` id 原来在读取存档**之前**生成，新进程落在「存档那一毫秒」时
   id 撞上存档 id，`open()` 误判「已经打开」直接返回 Done，行没恢复 → `fresh.rows` 为空。改成读取后生成（必然大于所有存档 id），
   加确定性回归测试（冻结时钟）。

## 1. 改了什么

| 文件 | 改动 |
|---|---|
| `agent/.../EngineSession.kt` | planner 协程里 `AppKnowledge.forText` + memory block 放进 `withContext(Dispatchers.IO)`（在问 planner 之前，顺序不变）；「记住/忘掉」的 store 读写 + 回复文案移出主线程，回复行用「预留的 id + 锚点插入」保住原位，`conversationEpoch` 只在新会话/恢复历史时丢弃迟到的回复 |
| `agent/.../memory/MemoryRuntime.kt` | 构造时不再 `reload()`；所有入口（`items`、`byApp`、`brokenFile`、remember/forget/undo/remove/setPinned/clearAll/block）先 `ensureLoaded()`。读取仍只发生一次，且必然在任何写入之前（否则会写空列表覆盖存档） |
| `appui/.../ui/Drawer.kt` | `Chats.current` 改为 init 读完存档后 `nextId()`；`now` 变为可注入参数（测试用） |
| 测试 | `MemoryFromChatTest` 新增 4 个（写入/读取/plan block 不在主线程；迟到回复的落点；新会话丢弃迟到回复）；新增 `MemoryRuntimeLazyLoadTest`（构造 0 次读取、首次 block 1 次、写入前必读、二次不读）；`ChatsTest` 新增 id 碰撞回归 |

**没动 UI/Compose 代码**（除 `Chats` 这个非 Compose 的状态类）。没有改行为：prompt 内容、回复文案、行的顺序、失败路径都保持。

## 2. send() 前后对比（debug 包，交错 A/B，3 轮中位）

测量方法：`--ez autoSend true`（debug 限定的自发送），临时 probe 打点（未进 commit）。`send()` 在 UI 线程调用，
`Dispatchers.Main.immediate` 的 launch 会内联执行到第一个挂起点，所以「UI 线程被占用的时间」= launch 前段 + 内联段。

| 项目 | before（UI 线程） | after（UI 线程） |
|---|---|---|
| `AppKnowledge.forText`（含首次 65 文件加载 216–243 ms） | 222.5 / 226.8 / 249.5 ms | **0**（同段代码在 IO：207.6–274.7 ms，不占帧） |
| `memory.block` | 2.3 / 5.0 / 8.9 ms | **0**（在 IO：23.1–135.2 ms，含首次解密） |
| launch 前段 | 2.1 / 4.6 / 12.5 ms | 2.7 / 4.7 / 7.9 ms |
| **send() 占 UI 线程合计** | **236.4 / 243.9 / 253.9 ms（中位 243.9）** | **2.7 / 4.7 / 7.9 ms（中位 4.7）** |

（「合计」是三项之和；after 的 IO 段墙钟 307–543 ms 含首次 keystore 解密——它以前发生在冷启动构造时，现在发生在第一次 send，且都在 IO。）

### 「记住…」的主线程写入（debug，交错 A/B，3 轮）

| 项目 | before | after |
|---|---|---|
| `memoryCommand`（keystore 加密 + fsync + 文件替换） | 30.9 / 66.5 / 117.7 ms（中位 66.5） | UI 线程 ≈ 0；墙钟在 IO 89.0 / 287.0 / 412.4 ms |
| 冷启动时 `MemoryRuntime.reload`（1 条记忆） | 13.5–53.2 ms，主线程 | **0**（挪到首次 send，在 IO） |

## 3. 冷启动（`am start -W`，`--ez skipWelcome true`，force-stop 后冷启动）

| 环境 | TotalTime | Skipped frames | first decor draw | onCreate→session |
|---|---|---|---|---|
| debug before（安静，3 轮） | 1349 / 1138 / 1302 | 48 / 43 / 48 | 530 / 467 / 495 ms | 92 / 92 / 89 ms |
| debug after（安静，3 轮） | 1519 / 1390 / 1266 | 60 / 54 / 47 | 544 / 609 / 545 ms | 97 / 98 / 92 ms |
| release before（安静，3 轮，0 条记忆） | 580 / 611 / 578 | **0 / 0 / 0** | 132 / 136 / 136 ms | 24 / 29 / 24 ms |
| release before（load 84，3 轮，1 条记忆） | 3890 / 1656 / 1519 | 128 / 75 / 41 | 879 / 306 / 190 ms | 199 / 96 / 132 ms |
| release after（load 84，3 轮，1 条记忆） | 1756 / 3300 / 1737 | 83 / 141 / 60 | 226 / 543 / 252 ms | 90 / 124 / 99 ms |

读法：
- **Skipped frames 由首次组合 / ART 决定，不由 IO 决定（推断，依据 simpleperf）**。debug 与 release 的帧数差（43–60 vs 0）是 debug 的 ART 解释执行/校验成本；
  load 84 那批里同一版本能差 41→141 帧，说明这列在本机噪声极大，不能拿单格当结论。
- 我们真正挪走的冷启动主线程东西是可测的：`onCreate` 里 `MemoryRuntime.reload`（1 条记忆 13.5–53.2 ms）→ after 为 0。
  `onCreate→session` 的其余部分（Readiness、VdPairing、TriggerRuntime、checkpoint 扫描）逐项都在 0–57 ms 量级，见 §3.1（安静时 debug）。
- **198 帧没在本机复现**：release 在安静时根本不打 Skipped；debug 是 43–60。simpleperf 采样（`/tmp/pa-perf-measure/simpleperf-base.txt`）
  主线程占比最高的是 `art::interpreter::ExecuteSwitchImplCpp`、方法校验 `MethodVerifier`、`DexFile` 类查找、以及首次组合；
  没有文件 IO 的采样集中在主线程顶部。tt 看到的 198 帧（≈3.3 s）更像「debug 包 + 首次安装后的 ART 校验 + 首次组合」，
  这类成本不在这张单的 IO 范围内。

### 3.1 安静时 debug 冷启动 `onCreate` 分段（3 轮中位）

| 段 | ms |
|---|---|
| edge+seedModel | 12.8 |
| Readiness.start | 50.6 |
| VdLink/install | 6.0 |
| LegacyModelMigration | 1.6 |
| MemoryRuntime.reload（0 条记忆） | 0.1 |
| EngineSession.init: TriggerRuntime.rearm | 3.0 |
| EngineSession.init: markInterruptedRuns | 0.0 |
| SessionHolder.get（含 EngineSession 构造） | 18.3 |
| onCreate→session 合计 | 92.0 |
| setContent→first draw | 467–530 |

## 4. ChatsTest:139 偶发（`openingAChatRestoresItsRows`）

**根因（行号先看）**：失败在 `ChatsTest.kt:139` 的 `fresh.rows.single()`，说明 `open()` 返回了 Done 但行没恢复。
`Chats.open` 第一行 `if (chat.id == current) return Done`；`Chats` 的 `current` 是 `mutableLongStateOf(nextId())`，
**在 init 读存档之前**就生成了。新进程若正好落在「这条会话被保存的那一毫秒」，`current` 与存档 id 相同 →
被判「已经打开」→ 不 `restore` → 空行。`flushWrites` 很快时（空闲机器）整个测试可以在一毫秒内跑完，所以偶发。
**修法**：`current` 在 init 读完存档后 `nextId()`，`lastId` 已经抬到所有存档 id 之上，生成的 id 必然大于存档 →
该 guard 只在真正打开着那条会话时命中。
**验证**：`ChatsTest.aSavedConversationOpensEvenWhenItsIdIsTheConstructionMillisecond`（冻结时钟 1000 ms，两代 `Chats` 都落在同一毫秒）：
旧代码红（`expected 1001 but was 1000`，行不恢复），新代码绿。

## 5. 测试

**红→绿**（把产品代码/`MemoryRuntime` 退回修复前，保留新测试）：
`MemoryFromChatTest` 2 挂（`theStoreIsWrittenOffTheMainThread`、`thePlansMemoryBlockIsBuiltOffTheMainThread`），
`MemoryRuntimeLazyLoadTest` 3 挂（构造即读 → 读取计数全不符），`ChatsTest` 新回归 1 挂。恢复修复后全绿。

**变异**：把 `Chats` 的 id 生成改回「构造时」（保留 `now` 参数）→ 新回归测试红（`expected 1001 but was 1000`，行没恢复）；恢复→绿。

**测试适配**（不是新覆盖，是异步化后的等待方式）：`EngineThoughtTest` 里两处 `planner.entered/planning.await(5s)`
原来直接阻塞测试线程；现在 planner 之前有 IO→Main 的一次恢复，Robolectric 的 main looper 归测试线程所有，
必须边 idle 边等 → 新增 `awaitPlanner(latch, what)`。产品行为不受影响（真机上 main looper 由系统转）。

**四模块全量**（`heavy.sh` 锁内，`--rerun-tasks`，树指纹 `d7b0a8d9` 跑前跑后一致）：

| 模块 | 用例数 | failures |
|---|---|---|
| `:m0c-core:test` | 608 | 0 |
| `:m0c-lib:testDebugUnitTest` | 183 | 0 |
| `:agent:testDebugUnitTest` | 858 | 0 |
| `:appui:testDebugUnitTest` | 364 | 0 |
| **合计** | **2013** | **0** |

（第一次全量在旧树上还抓到两个真实回归：① `NoHardCodedCopyTest` 抓到我注释里的中文引号 → 改注释；
② 上面 `EngineThoughtTest` 的两处等待。修完在同一冻结树上重跑全绿。）

## 6. 最终验收

**四模块全量**：见 §5 表（2013 用例，0 失败，树指纹 `d7b0a8d9` 前后一致）。

**负载压测**（`heavy.sh` 锁内，`/tmp/spin.py 10 4` 四个自旋进程 + `ChatsTest --rerun-tasks` 连续 10 次）：

```
run1..run10 OK      STRESS_FAILS=0       （共 276 s；跑时宿主 load 由 20 抬到 70+，别的 worker 也在跑）
```

压测期间树的指纹不变（`d7b0a8d9`）。日志：`/tmp/pa-perf-measure/stress/run-{1..10}.log`。

**没拿到的数**：release 包在 load 84 时的冷启动 A/B 抖动到 41–141 帧，不能用作对比（同一版本自己就能差 3 倍）。
安静时的 release 冷启动（§3 第三行）是 578–611 ms、0 条 Skipped；debug 是 43–60 帧。这个量级的差异应由「release vs debug」
和「首次安装后的 ART」决定，不是这次 IO 改动能移动的东西。

## 7. 证据路径

- send A/B：`/tmp/pa-perf-measure/send-{base,after}-{1,2,3}.log.txt`
- 记忆写入 A/B：`/tmp/pa-perf-measure/mem-{base,after}-{1,2,3}.log.txt`
- 冷启动：`/tmp/pa-perf-measure/cold-{debug,release}-{base,after}-{1,2,3}.{start,log}.txt`
- simpleperf：`/tmp/pa-perf-measure/simpleperf-base.perf` + `simpleperf-base.txt`
- 测试 XML：`appui/build/test-results/testDebugUnitTest/…`
