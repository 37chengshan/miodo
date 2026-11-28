# SMC-T · M9 记账漏了一条路 + 思考档位按模型家族识别

基线 `12d71b0a`（ui-smc + smc-m + smc-t `371f22d9` + mika-port）。模拟器 emulator-5554，seeded Open Design
账号（legacy 单服务商配置已迁移）。无 Compose/布局改动。

## 1) 事实：用量从来没被记下来

`files/usage/usage.json` 在一次完整 chat run 之后根本不存在。原因不是记账写错了，而是**少了一条路**：

| 路径 | 记不记账 |
|---|---|
| 旧引擎屏幕循环（`ModelDisplayPlanner.onUsage`） | 有 |
| Mika 引擎（`MikaChatModel.onUsage`） | 有 |
| **规划调用（`LlmPlanner.plan`）** | **没有** |

每一次 chat 发送都走 `PrefsPlanner -> LlmPlanner.plan`：它自己发一个模型请求（流式），拿回 `Turn`，解析成
`AgentPlan`。这条路上没有任何 usage sink，而屏幕循环和 Mika 引擎那两条只有**任务**才走。所以「模型回了文字」
的那次 run 一次都没到 `UsageBook.record`，`UsageBook` 的懒字段也就没被创建，文件自然不存在。

`UsageBook` 本身没问题（有测试：`record` 后 2 秒落盘，`summary().today.tokens > 0`），漏的是接线。

### 修法

- `LlmPlanner` 新增两个接缝：`usage: (UsageWho, Usage?) -> Unit` 和 `usageSource: () -> UsageWho`，
  在 `startOn`（唯一发请求并拿回 `Turn` 的地方）记账：成功记 `Turn.usage`，失败记"一次没有 token 的请求"
  （401 也是请求），取消不记（主人的 Stop 不是账单）。attemptId 带发送序号 + 尝试序号，
  所以「没答复时再问一次」是两条真实请求、两笔账，而传输层自己的重试仍是一笔。
- `LlmPlanner(context, …)` 二级构造函数原样转发这两个接缝。
- `PrefsPlanner`（app 实际用的规划器）接上 `UsageBook.forApp(app)` 和
  `ModelSnapshots.forApp(app).snapshot().main` —— 记账的 account/model 就是这次请求真正用的那一对。
- 新增 `UsageScope`（thread-local 的 runId）：`EngineSession` 在 run 开始时 `enter(runId)`、
  run 结束时 `exit()`。于是任务内的规划调用记在那个任务卡上，任务外的 chat 发送仍计入今天总量（只是没有 runId）。
  thread-local 而不是进程字段：两个任务可重叠（一个在等审批），进程字段会把账记到别人卡上。

**记账的 model 来自请求本身**（`request.model`），不是 attribution lambda 猜的：failover 可能换一家答，
记错模型会让排行说谎。

## 2) 事实：模型家族识别不看 provider

`ReasoningCatalog.detect(provider="custom", model="deepseek-v4.1-flash-eco")` 以前答 `Generic`。
原因是旧表按 `deepseek-reasoner` 这种**固定后缀**匹配，而且那张表在语义上被当成预设（provider）的一部分。
网关（Open Design / OpenRouter / 公司代理）用别人的 provider id 供同一个模型，于是同一个模型在两个 id 下
得到两个答案。

改成**一张按模型 id 的家族表**（`FAMILIES`），每行 = 正则 + 该家族官方文档写明的档位，另有两个可选细化：

- `require`：家族里只有部分是思考模型（`qwen-max-latest`、`moonshot-v1-8k`、`glm-4-flash`、embedding 都不是）；
- `refuseOff`：家族里有模型关不掉思考（`deepseek-reasoner` 没有 `none` 这一档）。

覆盖：deepseek（含版本号与 `-flash`/`-eco` 后缀）、claude、gpt-5、o1/o3/o4、gemini 2.5/3（flash 与 pro 分开）、
qwen/qwq、glm、kimi/moonshot。结果一律是 `ReasoningSupport.Inferred` —— 代理可以随便改名，所以是「推断」
而不是「服务商声明」；在 DeepSeek 自己的 provider 上，预设（`Declared`）仍然优先，档位相同。

新增 `familyOf(model)` 给页面说「我认出了哪个家族」。

## 测试

| 套件 | 用例 | 结果 |
|---|---|---|
| `agent` `PlannerUsageTest`（新） | 4 | 全绿 |
| `agent` `ReasoningLevelsTest`（+1 表驱动） | 14 | 全绿 |
| `:agent:testDebugUnitTest` | 2103 | 0 失败 |
| `:appui:testDebugUnitTest` | 729 | 0 失败 |
| `:mika-loop-core:test` | 1576 | 0 失败 |

（命令：`./gradlew --offline -Pmiodo.unseeded :agent:testDebugUnitTest :appui:testDebugUnitTest :mika-loop-core:test`
→ BUILD SUCCESSFUL in 3m 49s）

`PlannerUsageTest` 每一例都是产品行为，不是实现细节：

| 用例 | 断言 |
|---|---|
| `aChatReplyLeavesANonEmptyBook` | 一次真实 `LlmPlanner.plan` 之后 `book.all()` 有 1 条、`today.tokens == 1234`、缓存数保留、model 名对 |
| `aFailedPlanningCallIsStillARequest` | 401 也记一笔（`callsWithoutUsage == 1`） |
| `aRunChargesItsOwnPlanningCalls` | `UsageScope` 内记到 `m1-abc` 的 run 上，且 `runUsage` 有摘要 |
| `anAskAgainIsTwoEntriesAndARetryIsNotAskedAgainAtAll` | 「没答复再问」= 2 条；5xx 由传输层重试，仍是 1 条 |

`ReasoningLevelsTest.aModelIdsFamilyIsRecognisedWhateverProviderServesIt` 是表驱动的：19 行正向（每行断言
档位 + support + source），7 行反向（没有家族的、非思考的 id 必须还是 `Unknown`），外加「同一个 id 在两个
provider 下答案相同」。

### 红-先（每项都确认变红）

| 变异 | 变红 |
|---|---|
| `LlmPlanner.startOn` 里删掉记账调用（回到改前） | `PlannerUsageTest` 4/4 |
| `inferById` 跳过 deepseek 家族（即原来的 provider-keyed 行为） | `aModelIdsFamilyIsRecognisedWhateverProviderServesIt` |
| 家族匹配忽略 `require`（`qwen-max-latest` 之类也被认成思考模型） | 同上 |

## 推断（未在设备上验证）

- 模拟器上重跑同一条 chat run 应当出现 `files/usage/usage.json` 且 `today.tokens > 0`；这一步是主控的验收项。
  代码侧已由 `PlannerUsageTest` 覆盖（真实 `LlmPlanner` + 真实 OkHttp 客户端 + SSE fixture）。
- 任务内规划调用的 runId 依赖 `UsageScope` 的 thread-local 语义：`plan()` 在规划协程上被调用，与
  `startEngine` 在同一 job 链上。若将来把规划挪到另一个线程池，scope 会读不到（退化成"无 runId，仍记账"），
  不会记错 run。

## 不确定

- `glm` / `kimi` 的档位表是「开关式」（`none`/`high`）：两家文档没有像 DeepSeek 那样写 low/medium/high，
  所以没有编造分级。
- `gemini-3` 的 pro/flash 都按 2.5 的预算式给档；3.x 实际发的是 `thinkingLevel` 名字，映射在 `ReasoningWire`。
- `PlannerUsageTest` 用的是 primary 构造函数（`agent` 模块没有 Robolectric），`context` 那个构造函数只是把
  这两个接缝原样转发，所以覆盖的仍是生产路径。
