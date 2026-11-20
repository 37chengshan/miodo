# W4b 技能：录制成功路线 → 参数化回放 - 报告(port/routines)

分支 `port/routines`,工作区 `/tmp/pa-routines`,基线 **`686fb00`**(`t10/integrate`)。**未 push**。

一句话:一次成功的 VD 运行按**已有步骤行**抽成路线(不调模型),回放时**每步先核对屏幕、不符即停**并把剩下的交回模型,**每个动作照旧过 `ApprovalEngine`**,连续两次失败标 stale 不再选用。

## 0. 落点(为什么冲突很小)

A 在改 `DisplayAgentLoop` / 观察层。本单**没有改循环本体**,只接三个已经存在的点,每个一行:

| 接线点 | 原有用途 | 我加的一行 |
|---|---|---|
| `EngineSession.applyStep` 里 `StepEvent.Appended` 分支 | 写任务卡步骤、写恢复检查点 | `routines.stepVerified(event.text)` |
| `finishRun(runId, result, p)`,在 `endLoopTask` 之前 | 决定卡片状态(Done/YourTurn/Failed) | `routines.runFinished(result, p)` |
| `startEngine(userText, p)` 首行 | 开新一轮 | `routines.runStarted()` |

三处都包在 `runCatching` 里:录制失败不能影响任务本身。

## 1. 模块划分

决定性的逻辑全在 `m0c-core`(**可脱离手机证明**),绑定层在 `m0c-lib`,`:agent` 只做接线:

| 文件 | 模块 | 内容 |
|---|---|---|
| `routines/Routines.kt` | m0c-core | 路线/步骤/目标的形状,停止原因,ledger(`stale`),匹配打分 |
| `routines/RoutineRecorder.kt` | m0c-core | 步骤行 → 步骤,抽参,**脱敏** |
| `routines/RoutineResolver.kt` | m0c-core | 目标解析(标识 > 标签+角色;容器/picture 排除;位置只做平局裁决) |
| `routines/RoutineReplay.kt` | m0c-core | 回放状态机 resolve → act → **verify** |
| `routines/RoutineStore.kt` | m0c-core | 按 App 存,原子写,坏文件挪 `.bad` |
| `m0c/routines/RoutineBridge.kt` | m0c-lib | `Observation`→`ReplayNode`,`EngineReplayHost`(过闸门),录制钩子 |
| `m0c/routines/RoutineRepository.kt` | m0c-lib | `StateFlow` + 偏好键 + 列表/删/存 |
| `agent/routines/RoutinesForTasks.kt` | :agent | 三个接线点 + `PlanParameters` + 步数上限 |

## 2. 抽参(不调模型)

**关键决定:值绝不落盘。** Poki 存 `params: [name: value]`,并在记忆页显示值。这里只存**参数名**,值在录制时就被替换成 `{{name}}`。

字段对应的参数由**字段自己的标签**决定,不是位置:

| 字段标签含 | 参数 | 为什么 |
|---|---|---|
| 搜索/查找/search/query | `query` | 查询任务唯一的变量 |
| 收件人/发给/联系人/to | `recipient` | 发给谁 |
| 其它 | `message` | 正文 |

位置法会错:只搜索的任务只有一个 type 步,按顺序会把正文当成收件人,靠运气才对。一个值只会被**一个** type 步认领(`available.remove`),所以正文叫「妈妈」不会同时变成 `query`。

`AgentPlan` 的映射是确定的:`to`→`recipient`,`body`→`message`。**`query` 不填**——任务标题是整句话,不是搜索词;把它当搜索词会让每次回放都问一个用户没见过的字段。真需要 query 的步骤会以 `PARAMETER_MISSING` 停下,那是诚实的结局。

**测试抓到的一个真实漏洞**:路线名来自任务标题(「给妈妈发消息」),所以收件人本来能**经由 `name` 落盘**。现在录制时把值从 name 和 title 里也脱掉,存成 `给{{recipient}}发消息`——顺带让用户看见这条路要问什么。

## 3. 回放:不符即停

状态机三阶段:`resolve`(在当前屏找录制元素)→ `act`(过闸门)→ `verify`(**下一次观察**必须带上录制的期望文字)。

**"派发成功"不等于"这步成了"**——没有 verify 阶段,回放就会在 App 跳错页之后继续往下点。这是我第一版的缺陷,测试逼出来的。

| 情形 | 结果 |
|---|---|
| 找不到元素,屏幕可读 | 等 `waitTurns` 次观察,仍无 → `TARGET_MISSING` |
| 屏幕为 null(加载中) | 等待,不判错 |
| 多个同名匹配、无位置依据 | `TARGET_AMBIGUOUS`(**不选**) |
| 位置能明确区分 | 选近的;平局仍 `TARGET_AMBIGUOUS` |
| 派发后屏幕无期望文字 | `EXPECTATION_MISSING` |
| 缺参数 | `PARAMETER_MISSING`(**不输入空收件人**) |
| 闸门要审批 | `NEEDS_APPROVAL`(停下,**不代办**) |
| 闸门拒绝 | `GATE_REFUSED` |
| 观察过期 `Stale` | 重试**一次**,再 stale → 停 |

**回放绝不绕过闸门**:`EngineReplayHost.submit` 走 `ApprovalEngine.submit`,用**当前观察**的 ref(不是录制时的),`AWAITING_APPROVAL`/`NEEDS_OWNER` 一律上传并由回放停下。因此长按「立即购买」在回放里和在正常循环里一样需要批准——这是 W5e 加的 `LongPress` 契约的直接收益。

tap 只发给**解析出来的元素**,不发给坐标(位置只用于在多个同名元素间裁决)。这是路线和宏的区别。

## 4. 陈旧与选用

- 每次回放结果记入 ledger;`failuresInARow >= 2` → `stale`(Poki 的阈值)。
- 成功一次清零 streak。
- stale 路线**不再被提议**,但**仍列在列表里**(灰显):用户要能看到坏掉的那条才知道该删还是重录。
- 选用在**规划之前**,确定性匹配:任务词 ∩ 路线名/标题 × 3 + 同 App × 4,`MIN_SCORE = 6`。**App 必须相同**——跨 App 的路线第一步就会失败。
- 词项:汉字 bigram(单字段保留)+ 拉丁词,去掉两族停用词。

## 5. 存储

`filesDir/routines/<pkg>/<id>.json`。与 `runs/` **并列而非其内**:删日志不能删用户的路线。

- 原子写:同目录 `.tmp` → rename;失败才 delete+rename(窗口一个 syscall)。
- 坏文件 → `name.<ts>.bad`(**保留**,不删):那是用户唯一的副本,而且坏的原因值得留。
- 版本不符(新版本写的文件)→ 同样挪开,不猜。
- `recordRun` 先读再写;**路线已被删则不复活**(晚到的回放结果不该把删掉的路线带回来)。

## 6. 给 UI 的接口(UI 我做)

```kotlin
// 状态:常用任务列表(StateFlow,启动时和每次变更后 refresh)
val repository = RoutineRepository(File(filesDir, "routines"))
repository.rows: StateFlow<List<RoutineRow>>
repository.refresh()                                   // 进页面时
repository.delete(appPackage, id)                       // 删除
repository.save(routine)                                // 「存为常用任务」
repository.recordRun(routine, ok, step, reason)         // 回放结束后(内存列表会跟着变)

data class RoutineRow(id, name, appPackage, steps, parameters, runs, ok, stale, lastStopReason, lastUsedAt)
//  name 已脱敏,形如「给{{recipient}}发消息」;parameters 如 ["recipient"]
//  stale = 连续失败>=2(still listed, sort last)

// 两个开关(偏好键,默认都关)
RoutinePreferenceKeys.REPLAY_ENABLED = "routines.replay.enabled"
RoutinePreferenceKeys.RECORD_ENABLED = "routines.record.enabled"
// 两者都写在 appui 已有的 SharedPreferences 文件 "app";EngineSession 直接读同一个文件,不缓存(关掉立刻生效)
```

**默认全关**的理由和自愈开关一致:在用户手机上重放动作的功能应该由用户打开,而不是被用户发现。

## 7. 测试(75 个用例,全绿)

| 文件 | 条数 | 覆盖 |
|---|---|---|
| `RoutineRecorderTest` | 14 | 抽参、**值不在路线任何字段**、字段标签决定参数、一个值只被认领一次、wait/ask 丢弃、截断标签、无目标步 |
| `RoutineResolverTest` | 14 | 唯一匹配、异页即 miss、**两个同名且无依据 = ambiguous**、位置裁决、平局仍 ambiguous、identifier 优先、容器排除、picture 排除、前缀匹配、部分匹配 |
| `RoutineReplayTest` | 15 | 全过、**缺元素停并报步号**、**期望不符停**、**敏感步要批准就停**、拒绝停、缺参不输入、一次 stale 重试、持续 stale 停、加载等待、永不出现停、back/scroll 无目标、ambiguous 停、ledger |
| `RoutineStoreTest` | 12 | 往返、**盘上无值**、按 App 隔离、坏文件挪 `.bad`、新版本文件挪开、空步骤不提供、替换不留 `.tmp`、ledger 落盘、删后不复活、位置往返、空目录 |
| `RoutineMatchTest` | 8 | 同 App 匹配、跨 App 拒绝、stale 拒绝、无关词不提供、共享词多者先、同分按新、无步骤/无 App 拒绝、分词 |
| `ReplayNodesTest`(m0c-lib) | 7 | 中心→分数、不可见排除、他 App 排除、零面积不产生 NaN、越界 clamp、空观察、空包名 |
| `RoutinesForTasksTest`(:agent) | 8 | 完成才录、问答/交回不录、关开关无写入、新一轮清空、只等待不录、提议需开关+同 App、plan 映射、步数上限 |

## 8. 验收

```
:m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest
  --offline --rerun-tasks
BUILD SUCCESSFUL
EXIT=0
```

命令取 `EXIT=${PIPESTATUS[0]}`(gradle 进程本身,非管道末端)。见 §9 的最终运行。

`NoHardCodedCopyTest` 拦下了我注释里的中文示例,已改——门禁没有例外,这是对的。

## 9. 最终门禁(已提交树上,HEAD `8274c61`)

```
> Task :appui:testDebugUnitTest
BUILD SUCCESSFUL in 2m 24s
96 actionable tasks: 96 executed
EXIT=0
```

| 模块 | 用例 | 失败 |
|---|---|---|
| m0c-core | 548 | 0 |
| m0c-lib | 154 | 0 |
| agent | 712 | 0 |
| appui | 340 | 0 |
| **合计** | **1754** | **0** |

其中本单新增 **75** 条(上表 §7 按文件列出)。

## 10. 按设计与**未做**

- **回放没有 auto-run 选项**:回放结果只作为「已知路线」提供给规划,是否走由 `REPLAY_ENABLED` 决定;真正的逐屏驱动只由 `RoutineReplay` 提供,尚未接进 `DisplayAgentLoop`(A 在改那个文件)。**这是待办的第一项**,接入点是 `RoutineReplay.turn()`,一个 tick 一次观察。
- **`identifier` 恒为 null**:`contracts.Element` 不带资源 id。解析器已经优先用 id,等观察层(或 A 的 ocr-fallback 分支)带上 `viewIdResourceName` 就自动生效,不需要改解析器。
- **坐标分数以显示为参照,不是窗口**:`Window` 不带 bounds。后果已写进代码注释:两个不同窗口里同名同位置的元素无法靠位置区分,会被判 ambiguous 而不是猜。
- **「教喵办」示范录制(用户自己在前台操作、我们录)未做**,按要求写进后续:需要的是一次会话级无障碍事件流 + 一次「这条算」确认;它与现在的「成功运行自动录」共用同一份 `Routine`/`RoutineStore`,只是入口不同。
- **未做:定时任务直接回放**。队列(C 的 `port/queue-triggers`)触发时同样走 `proposal`,但目前没有回放驱动,所以只能当提示。

## 11. 源与许可

Poki(AGPL-3.0,`refs/poki-latest` @ `1d27f306`;`native/ios/PokiCore/Sources/PokiCore/Routines.swift` 最后改于 `68dcf875`)。NOTICE 已记,含**四处实质改动**:值不落盘、无 `dismiss`/`optional`、每动作过闸门、无批量 `do`。

**没有搬**的部分及原因:批量 `do`(≤20 动作不过闸门,与本仓底线相反)、`dismiss` 列表(等于在没看屏幕的情况下选输入路径)、`optional` 步(「这步可能不在」应由看得到当前屏的循环判断)、Poki 的记忆笔记页(本仓已有 memory 模块)。

## 12. 待真机/联调验证

1. 观察层带上 `viewIdResourceName` 后,identifier 优先是否真的提高了匹配率。
2. 一个真实 App 上录制一次微信发消息,回放第二次;把中间屏改掉,确认停在正确的步号。
3. 敏感步(支付确认)回放时必须弹审批——用测试替身证明了逻辑,**真机闸门路径未验**。
4. 进程被杀时 `.tmp` 不残留、`.bad` 只有一份。
