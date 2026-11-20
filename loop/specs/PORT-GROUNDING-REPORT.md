# PORT-GROUNDING 报告（W3）

分支 `port/grounding`，基线 `t10/integrate ae21192`。

## W3a 有证据的完成

三个纯 JVM 组件，都在 `m0c-core/.../engine/`，**不调模型**：

### `EvidenceLedger` — 这次运行真读到过什么

按步记下每一屏的文字、步号、包名；**同一屏读两次只算一条**（否则一条主张会显得比实际更有支撑）；
总量有上限（20 万字符），超了从最早丢。助手自己**打进去的字**单独记下，且永不为自己的回答作证 ——
否则每条回答都会被它刚写的那条消息「证实」。

### `Grounding` — 确定性核对

只核两件它核得准的事：**引号里的原文**、**值得核的数**（带单位 / 有小数 / 三位以上 / 日期）。

- 判定三值：`Verified` / `Unverified` / `NothingToCheck`。
- **`Unverified` 的意思是「屏幕没显示过这个」，不是「这个答案是错的」。** 这个区别必须守住：一个声称
  能判对错的检查器会被信过头。
- 小的裸整数不核（「发 2 条消息」是计数不是观察）；核它会让每条回答都变成未核实，然后没人再看这个判定。
- 归一化：全角折半角、千分位、零宽字符、大小写。同一句话两种写法是同一个主张。
- 结果带**引用**：`step 4 / com.android.settings / 那段文字`。徽章没用，能顺着找回原屏才有用。

一处自查：`Grounding.check` 一开始直接读 `Entry.text`，而 `withoutTyped` 算完就被丢掉了 —— 于是
「打字不算证据」这条规则**实际没生效**。改成 `EvidenceLedger.checkable()` 作为唯一入口（`all()` 留给展示
原始屏的地方），并写进注释：验证必须走前者。

另一处：claims 最初在折叠后生成，于是报告给主人的是 `office5g` 而不是他说的 `Office5G` —— 换个大小写
看起来就像另一条主张。改成保留原文，只在比对时折叠。

### `StopSummary` — 停下来时的交代

从运行记录算，不调模型。分三件事回答主人真正关心的：**做到第几步**、**哪几步改了 App 里的东西**、
**哪几步没做**。

- 只有 `type` 算「改了东西」：这是这个循环唯一会留下的痕迹，其它都是导航和阅读。
- 效果未判定的步进**单独的「确认不了」桶**，不算进「什么都没做」—— 这是诚实的区分。
- 没做的部分按**计划里的步骤**列出，因为「第 4 / 7 步」不告诉主人 5 到 7 是什么。

Mika 原版会请模型写这段（带 plain 兜底）。这里只用 plain 路径：W3a 的重点就是「可信任的交代」，而让模型
再写一遍「刚才发生了什么」是多一个可能出错的东西。

## W3b 运行记录

### `RunRecord` — 时间线与用量

- 时间线：步号、动作、目标、效果、耗时、时刻。
- 用量：每次模型调用的 token 入/出、**缓存输入的 token**、**推理 token**、耗时。后两个字段是 `usage` 里
  本来就有、容易顺手丢掉的：缓存让前缀变便宜，推理 token 是主人看得见账单、看不见内容的输出。
- `usage().known`：只要有调用没报用量就是 `false`。缺报当成 0 会让总账**静默偏低**，那是关于账单的谎。

### 持久化

- 按会话一个文件，上限 500 步（最早的先丢）。
- **原子写**（`.tmp` + rename）。
- **坏文件挪开不删**：`*.corrupt-<ts>`。那是唯一能复现 bug 的字节，删掉就是把可复现的失败变成不可复现的。
- 格式是**制表符分隔的行**，不是 JSON。这个模块是纯 JVM、无依赖，手写一个 JSON 解析器正是那种「看起来
  没问题、三个月后被一个转义引号咬」的代码。字段里不会出现制表符，所以 split 无歧义；头部带版本号，未来
  改格式可以拒绝旧文件而不是误读。

### 给 UI 的接口

主控说时间线/报告页由你做，所以这里只承诺**数据形状**，不写页面：

- `record.timeline(): List<RunRecord.Step>` —— 有序，最新在后。
- `record.usage(): Usage`、`record.modelLatencyMs(): Long`。
- `RunRecord.load(dir, sessionId)` / `sessions(dir)` / `save(dir, sessionId, record)`。
- **没有 StateFlow**：记录是运行**结束**后的东西，运行中要实时只能靠每次 `step()` 后重新取 —— 如果页面
  需要实时进度，接入点应该在 `DisplayAgentLoop` 每步回调处，而那是主控解冲突的区域，我没有动。

## 测试（25 条）

`GroundingTest`（13）：引文在屏上=verified；引文不在=unverified **并列出未核实的原话**；无事可核=neither；
值得核的数是核的、小裸整数不核；日期算主张；全角/千分位不改变主张；**打字不算证据**；同一屏读两次不算
互相印证；上限会把最早的挤掉；空账本什么都证不了；引用带步号与包名；快照可恢复且引用仍指向同一步。

`RunRecordTest`（12）：时间线保序带效果与耗时；用量求和；**缺报用量时 `known=false`**；上限丢最早；
往返不丢字段；字段里的制表符/换行不破坏格式；坏文件挪开不删；截断文件被拒而不是半读；原子保存且不留
`.tmp`；停止摘要把「做了」与「改了东西」分开；什么都没发生时不输出「0 件」；中英各自的语言。

## 验收

四模块 `--rerun-tasks`，真实退出码 **EXIT=0**：**1428 tests / 0 failures**
（m0c-core 358、m0c-lib 138、agent 608、appui 324）。本轮新增 25 条。

过程中出现过一次 `SessionQueueTest > initializationError`（`NoClassDefFoundError: TriggerDefinition`）：
那是别的 worker 合进来的测试与当时的 `build/` 输出不同步，**在 base 上全量跑是绿的**，清理后复跑也绿。
不是本轮的改动。

## 没做 / 需要主控知道

1. **没有接线进循环**：`EvidenceLedger.add` / `RunRecord.step` 是接口，真正在 `DisplayAgentLoop` 每步调用
   它们要改循环本体，而你说了 A 和 C 都在那里。这是接线，不是实现。
2. **`Turn.usage` 已经在契约里**（`inputTokens / outputTokens / cachedInputTokens / reasoningTokens`），
   `ModelCall` 与它一一对应；把 `Turn` 喂进 `step(modelCall=…)` 只需要一处调用。
3. **效果判定到记录**：`RunRecord.Step.effect` 收的是 W1b `ActionEffect.Kind.wire`，两边名字已经对齐，
   接的时候不用转换。
