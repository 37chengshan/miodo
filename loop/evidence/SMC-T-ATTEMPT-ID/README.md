# SMC-T · 记账的 attempt id 必须跨实例、跨重启唯一

基线 `f5e01183`（ui-model，含 `c2a8cbee`）。设备复跑发现：第一次 chat 发送记上了，之后每一次都被当成重复丢掉了。

## 事实：为什么第二次就被拒

`attemptId` 的发送序号来自 **`LlmPlanner` 实例上的 `AtomicInteger`**，而 `PrefsPlanner` 每次 `plan()` 都新建一个
`LlmPlanner`：

```
send 1 → LlmPlanner#1 → "no-run/planner/1/1"   ✅ 写入
send 2 → LlmPlanner#2 → "no-run/planner/1/1"   ❌ UsageBook.record 认为是同一 attempt，返回 false
```

于是 `usage.json` 一天只有一条。更糟的是 `UsageBook` 的 `knownAttempts` 是**从文件里重新载入**的
（这是对的：防的是同一次调用被成功回调和结束回调各记一遍），所以**重启后当天的第一次发送也会撞上文件里
昨天/上次的 `1/1` 而被丢掉**。

「按 attempt 记账」这条规则本身没错，错在 id 的生成位置：id 的唯一性必须覆盖「跨实例」和「跨进程重启」。

## 修法：`UsageAttempts`

id = `<runId>/<role>/<boot>-<n>/<withinSend>`，三部分各司其职：

| 部分 | 作用 |
|---|---|
| `boot` | 每次进程启动随机 8 位。**跨进程**唯一，所以新进程的计数器从 1 开始也不会撞上文件里的旧 id |
| `n` | 进程内严格递增（`AtomicLong`）。**跨实例**唯一，无论 `PrefsPlanner` 新建多少次 planner |
| `withinSend` | 调用方自己的重试序号。**只在一次发送内**要求唯一 —— 所以传输层重试仍是 1 条，「没答复再问一次」仍是 2 条 |

`boot` 用随机而不是「启动时间戳」：两个进程真的可能在同一毫秒启动（app 和驱动它的测试 JVM），
而那种碰撞的表现和原 bug 一模一样——静默丢账。

`UsageAttempts` 是类而不是单例 object，构造函数带 `boot` 参数，于是测试可以造一个**真正的第二个进程**
（自己的 boot、自己的计数器从 1 开始）；生产的 `LlmPlanner` 默认用 `UsageAttempts.current`。

另外两条记账路径本来就安全，没有改：`EngineSession.recordDisplayUsage` 的 id 带 `runId/phase/step/attempt`，
`MikaUsageRecord` 的带 `runId/turn/attempt` —— 两者的 runId 已经是唯一的。

## 测试

`PlannerUsageTest` 新增 2 例（共 6）：

| 用例 | 断言 |
|---|---|
| `twoSendsThroughTwoPlannersAreTwoEntriesAndSurviveARestart` | **两个 `LlmPlanner` 实例**（生产每 plan 一个）过同一本书发两次 → 2 条、tokens 330、id 互不相同；然后 `flush` + 新建 `UsageBook`（重新载入已知 id）+ 一个**新 `UsageAttempts`**（新进程）再发一次 → 第 3 条、tokens 660 |
| `twoProcessesCannotMintOneId` | 两个 `UsageAttempts` 的 `1/1` 不相同；同进程内两次调用不同；同一进程的所有 id 共享 boot tag，`withinSend` 是唯一变化段 |

**为什么第二个用例是直接断言 id**：一个 JVM 里的计数器不会回退，所以「新进程从 1 开始」这件事在单元测试里
只能通过构造第二个 `UsageAttempts` 表达——而 `UsageBook` 看不到那次回退。把契约断在 id 上，才是断在真正
会冲突的地方。

### 红-先（三项都确认变红）

| 变异 | 变红 |
|---|---|
| id 里把 `boot-n` 换回常量 `1`（复现设备 bug） | `twoSendsThroughTwoPlannersAreTwoEntriesAndSurviveARestart` |
| `boot` 改成固定串（两个进程会撞） | `twoProcessesCannotMintOneId` |
| （上一轮已覆盖）`record` 不被调用 | `PlannerUsageTest` 4 例 |

## 三套件

| 套件 | 用例 | 失败 |
|---|---|---|
| `:agent:testDebugUnitTest` | 2105 | 0 |
| `:appui:testDebugUnitTest` | 729 | 0 |
| `:mika-loop-core:test` | 1576 | 0 |

`./gradlew --offline -Pmiodo.unseeded :agent:testDebugUnitTest :appui:testDebugUnitTest :mika-loop-core:test`
→ BUILD SUCCESSFUL in 2m 55s

## 不确定

- 设备上「同一天连发两次、重启后再发一次 → 三条」还没有实测；代码侧由上面 6 例覆盖，设备复跑是主控验收项。
- `withinSend` 仍由 `LlmPlanner` 的实例计数器给出。它在一次发送内单调递增，够了；若将来一个 planner 实例
  跨多次发送复用，`n` 仍然是唯一的，不会退化。
- 一个进程内如果时钟/随机数被劫持（测试里注入固定 boot）就会撞 —— 这正是变异 2 验证的行为，不是新风险。
