# PORT-WIRE-TRUST 报告

分支 `port/wire-trust`（worktree `/tmp/pa-trust`），基线 `fd150bd`。
把已合但未接线的 W3a/W3b/W5c 接上。**全部走旁路**：没有改 `DisplayAgentLoop` 的决策逻辑，只在它上面挂了一个
observer（任务明确要求的形态，A/C 都在动那个文件）。

## 1. 服务商故障转移（W5c 运行时）

`agent/.../model/ProviderFailover.kt` 是 `ModelFailure` 与 `Failover.decide` 之间的桥。

**它不重新分类**：`ModelFailure` 存在的理由就是「401 必须说『你的 key』而不是『手机不肯做这一步』」，两张表迟早
会分歧。这里只回答故障转移需要的那一个问题——「换一家会不会更好」。

| 失败 | 判定 | 理由 |
|---|---|---|
| KEY / CREDIT | `REPORT` | 同一把 key 在哪家都错；走完列表会花掉主人的额度换来八条一样的错，还盖住他唯一需要看的那句 |
| RATE / SERVER / UNREACHABLE / REPLY | `NEXT_PROVIDER` | 这次什么都没生成，换一家不会让副作用翻倍 |

`LlmPlanner` 在**没有列表时保持 W5c 之前的样子**：一个存储的服务商、自己的拒绝文案、不切换。
有列表时**从任务已经在用的那家开始**（不是列表顶部），否则一次故障会变成「每步浪费一个失败请求」。

### 三个我自己的测试抓出来的 bug

1. **streaming 标志是照着「计划的第一个服务商」算的**，切到非流式适配器时仍然 `stream=true`，适配器在发 HTTP
   之前就 `Malformed` —— 看起来像服务商故障，掩盖了真正的原因。现在这个标志是**实际要发的那个请求**的属性。
2. **`ModelSettings` 从 provider id 派生适配器**，自定义 profile 的 id 不在 `Providers.all` 里，于是静默回落到
   默认 flavor、发错线格式。现在 id 取 flavor 对应的内置 spec，地址与模型仍是 profile 的。
3. **适配器自己会重试 429/5xx 三次**，我的 mock 只排了一条失败响应，队列空了之后最终错误变成连接失败 ——
   那测的是重试策略而不是故障转移。测试现在按适配器的尝试次数排队。

## 2. 证据核对（W3a）+ 停止交代

`agent/.../agent/display/RunObserver.kt`，挂成 `LoopObserver`：

- 每读一屏 → `EvidenceLedger`；
- `done` 时 → `Grounding.check(answer, ledger.checkable())`，**不另调模型**；
- 判定三值，`Unverified` 的意思是「屏幕没显示过这个」，**不是**「答案是错的」——文案里也不出现「错」字（有测试钉住）。

**停止的运行没有判定**：`unverified` 会声称「屏幕没显示过某内容」，而实际上只是运行结束了。所以在 `onStopped`
里不产出 verdict，只记一条 `stopped`。

`StopSummary`：`m0c-core` 里已有（W3 已合），它的输入是 `RunRecord.Step` 列表——正是 observer 记的那份，所以
这条接线不需要新代码，只需要 observer 的 timeline 传给它（报告里写明）。

## 3. 运行记录（W3b）

`RunRecordStore`：一次运行一个文件，走 `RunRecord` 自己的原子写；有上限（50 次）；最新一次以 `StateFlow` 发布，
页面不用轮询。

- **只发布摘要**（steps / outcome / usage），要看详细就按 run id 取 —— 让 flow 便宜。
- **被杀掉的运行没有记录**：写在结束时，这是诚实的结果而不是要粉饰的缺口。
- **截图不进记录**：帧属于 S2 的通道，一记录全是 PNG 的运行记录没人读得动、也定不了上限。

### 给 UI 的接口

```kotlin
store.latest: StateFlow<RunRecord?>       // 最新一次运行
store.load(runId): RunRecord?             // 某一次的完整时间线
store.sessions(): List<String>            // 时间线页要列的东西，新的在前
observer.verdict: Grounding.Record?       // 本次运行的核对结果
observer.verdictLines("zh"): List<String> // 给主人看的一行
```

## 4. 测试（25 条）

`ProviderFailoverTest`（11）：429 切换并记录 `a -> b reason=rate_limited`；5xx 同样切；**401/402 报出来且第二个
服务商一次都没被请求**；全部失败时报原始错误而不是「所有服务商都失败」；单服务商列表就是旧行为；切换行不含
key/URL；桥的判定就是 `ModelFailure` 的判定；取消不算模型失败且绝不切换；非模型异常保持自己的上报；**模型名跟着
回答的那家走**。

`RunObserverTest`（14）：引文在屏上=verified 且引用带步号与包名；不在=unverified 并列出未核实的原话；无事可核
=两者都不是且不产生文案；停止的运行**没有** verdict；**助手自己打的字不能证实自己的回答**；每屏都进记录；
done 那步带 verdict 让人能在时间线上看到；文案只说核对得到什么（不含「错」）；回调和 flow 都通；
结束时落盘、能读回、`latest` 会更新；被杀掉的运行不留记录；上限只留最新的。

## 5. 没做 / 需要主控知道

1. **没跑四模块全量**：主控说 C 在做 appui 去抖的 10 次串行验收、需要机器安静，全量等通知。我跑的是
   `--tests '*ProviderFailoverTest*' '*RunObserverTest*' '*LlmPlanner*'`，全绿。
2. **`LoopObserver` 还没有在生产路径上被接上**：`DisplayRun` 构造 `DisplayAgentLoop` 时传一个 `RunObserver` 即可
   （一个参数），但那是 C 正在改的构造点，我留给你接。`ModelDisplayPlanner` 的故障转移同理——它是另一条 planning
   路径，接法与 `LlmPlanner` 相同（同一个 `ProviderFailover` 与 `ProviderListStore`）。
3. **`StopSummary` 的调用点**同样在停止/交还路径上，属于 C 的改动范围。

## 6. FIX1：三个调用点（主控：也归你接）

三处都接上了，**每处配一条测试，删掉接线就会红**——这是「真的接通了」唯一说得过去的意思。

### 1. `DisplayRun` → `RunObserver`

`DisplayRun` 多一个 `observer` 参数（默认 `LoopObserver.NONE`，所以既有调用点与测试一行都不用改），
`EngineSession` 每次运行**新建**一个 `RunObserver(store, runId, onVerdict)` 传进去。

「每次运行新建」不是随手写的：共用一个会让两个任务的时间线交织在一起。

`EngineSession` 另外暴露 `runObserver` 与 `verdictForRun`，页面要看判定时直接读，不需要轮询。

### 2. `ModelDisplayPlanner` → `PlannerFailover`

`PlannerFailover` 是**同一个** `ProviderFailover` + `Failover` 的薄封装——不是第二份策略实现。它只做策略做不到
的那部分：给下一个 profile 建 client、把请求改成那家的模型名。

- 429 → 切到第二家（测试断言第二家真的被调用了一次）。
- **401 → 报出来，第二家一次都不碰**（与 `LlmPlanner` 同一条规则）。
- 第一次尝试成功 → 列表一次都不看。

### 3. 停止/交还路径 → `StopSummary`

交还时在原有的原因后面追加摘要（「做了几步 / 哪几步改了东西 / 哪几步确认不了 / 没做的是哪些」），
数据来自 `RunObserver` 的时间线——它本来就在记。**不调模型**。

`StopSummary.lines` 在没有记录时返回空列表，所以交还路径只显示原因，不会多出一段空话。

### 一个只有接线测试能抓到的 bug

**第一次切换从来没被记录。** `onSwitch` 只在**内层** catch 里触发，而最常见的情况是「第一家失败、第二家成功」——
那次切换在记录里**不留任何痕迹**，恰恰是主人最需要看到的那一条。现在把调用方自己的失败作为第一次切换的原因。

组件测试抓不到这个：`Failover.record` 的单元测试是绿的，`PlannerFailover` 的行为也对，**少的是那一次回调**。

### 测试（新增 10 条，`WiringTest`）

完成一次运行 → `RunRecordStore` 里真的多一条、`latest` 会更新、verdict 回调被调用；观察者按循环的调用顺序收到
`obs/done`；`PlannerFailover` 429 切到第二家且记录切换、401 不切、首次成功不看列表；`StopSummary` 说清做了几步 /
确认不了 / 没做什么、什么都没做时说「还没开始」；观察者的时间线正是摘要读的那份；默认 `NONE` 不改变任何既有行为。

## 7. 状态

- 三个调用点：**已接**（`c9c9add`）。
- 四模块全量：**未跑**，等主控信号（C 还在跑 10 次串行）。
- 最新 integrate 仍是 `fd150bd`，没有新东西可合；A/D 提交后需要再合一次。

## 8. 主控修正（我的流程失误）

**`recordStore` 被我插在 `EngineSession` 第 2 个位置参数**，而 appui 里 `MainActivity` 和 9 个测试按位置传 `planner`——
`EngineSession(context, planner)` 直接编不过。**我只编了 `:agent` 就交付了**，这是我的流程错误，不是运气问题。

主控的 `2174ec4` 做了两件事，我把它 cherry-pick 进分支（不重复写一份，避免两份同时改同一个文件）：

1. `recordStore` 挪到构造参数**最后**——位置传参的调用方不该被迫察觉新参数。
2. `MainActivity` 接上 `RunRecordStore(filesDir/runs)`——**原先没有任何地方构造 store，真机上一条记录都不会写**。
   这条比第一处更严重：它意味着 W3b 在真机上是完全空转的，而我的测试全是内存里的 store，一个都发现不了。

### 以后的做法（写进这里，不只记在脑子里）

**改公开构造或签名后，交付前至少跑一遍 `:appui:compileDebugUnitTestKotlin`。** 我这次的教训不是「忘了跑测试」，
而是「跑错了模块」——`:agent` 绿说明不了任何关于 appui 的事。
