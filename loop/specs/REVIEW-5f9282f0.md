# 5f9282f0 收尾审查

审查范围为 `4f87635e` → `5f9282f0` 的单提交。P1 两条，P2 三条。建议先修错误的停机摘要和不可接续的末回合追问，再跑 vivo 验收。

## P1

### 1. 完成步骤与停机摘要可能互相矛盾

位置：`m0c-core/src/main/kotlin/dev/pocketagent/engine/StopSummary.kt:49`、`agent/src/main/java/dev/pocketagent/agent/EngineSession.kt:412` 和 `:3690`。

事实：正常 display run 的完成动作在 `DisplayAgentLoop.kt:1536` 追加到任务卡。该分支和 `EngineSession.kt:2731` 的完成动作回调都没有把动作写入摘要读取的 `RunObserver`。该 observer 写入的事件都是这次过滤掉的类型（`RunObserver.kt:45`、`:59`、`:73`、`:86`）。只要 timeline 有诊断记录，`stopSummaryLines()` 就会调用摘要。过滤后 `actions.size == 0`，于是全量计划进入“没做”（`StopSummary.kt:59` 和 `:112`），无计划时则可能显示“还没开始做就被停下了”（`:119`）。

失败场景：首屏短暂空白并恢复 → 打开目标页并完成表单输入，卡上有已完成行 → 后续读屏失败或预算耗尽触发 handback → 同一 run 的通知把含已完成输入在内的计划全列为“没做”。设备已发生的副作用因此可能被再次尝试。新增测试只构造了纯诊断 timeline，没有覆盖卡片已经有完成步骤的生产路径。

最小修复：在 handback 用这次 run 的已验证动作证据生成摘要，或把动作和效果直接接入 observer。计划项只在有对应关系时才能标“没做”，证据不足就省略该断言。加一条用真实 observer 的回归测试，固定 `blank → completed action → handback`，检查卡和通知一致。条件已满足时，判断置信度约 95%。

### 2. 末回合直接追问，聊天无法接续原 run，语音也没有投递问题的入口

位置：`agent/src/main/java/dev/pocketagent/agent/display/DisplayAgentLoop.kt:1424`、`agent/src/main/java/dev/pocketagent/agent/LoopOutcome.kt:38` 和 `:46`。

事实：普通 `AskUser` 在末回合直接返回 `LoopResult.Ask`，跳过创建 `waitingFlow`（`EngineSession.kt:914`）。结尾清除 `activeRunId`（`:3662`）并完成 checkpoint（`:3717`）。普通输入仅在活跃的 Answer wait 中路由给旧任务（`:1646`）。新卡会显示 question 且 mood 为 Waiting，但 `waiting = null`。语音监听只读新 assistant 行（`RealCallController.kt:317`、`:326`），也没有把 YourTurn 当作可显示的结果（`CallMapping.kt:67`、`:104`）。`modelWords()` 在父提交就过滤 Ask，这次新增的是直接进入该终态的路径。

失败场景：用户让 agent 查账单，末回合返回“要查哪个账户？” → 聊天里的卡写“轮到你”，用户只回“工作账户”时会进入新规划，原 run 的问题与步骤没有走 Answer 路径。语音调用在同一场景下连卡片问题也不会念出，直接回到听取输入。另有相邻边界：最后一轮 `need_verification` 的 `FinishedMyself` 能完成，但“已处理/跳过”之后没有下一轮，仍会以 TURNS 结束（`DisplayAgentLoop.kt:1432`、`:1451`、`:783`）。现有测试覆盖前者。

最小修复：区分可以回答的 live wait 与已结束的终态问题，让终态明确指向带完整上下文的新一轮输入，或用显式的后续交互绑定原问题。语音直接走问题/任务结果通道，保留聊天气泡的原话规则，也保留模型调用预算。给 submit 后的状态和语音投递各加一条验收。代码路径置信度约 95%，设备上的具体提示表现待测。

## P2

### 3. 数字按字符串比较，且会把不间断空格分组的尾段当作完整金额

位置：`m0c-core/src/main/kotlin/dev/pocketagent/engine/Grounding.kt:56`、`:67`、`:115`。

事实和失败场景：屏幕“余额1.20元”，答“余额1.2元”，新代码保留小数尾零，返回 Unverified，父提交的子串匹配能命中。屏幕“总额1 234元”（U+202F），NFKC 后会被拆成 `1` 和 `234元`，答“总额234元”会拿到 Verified 和错误引用。另有 `.5%` 完全无 token，以及 `8\n%` 只取裸 `8`、因太短没有 claim 的边界。JVM 探针直接从本提交提取 NUMBER 模式，复现上述 token；也验证了中文紧贴数字、Unicode 负号、全角数字及逗号分组的正常路径。

最小修复：先把支持的分组样式识别为一个完整 token，再用精确十进制值比较，保留量级、单位和正负规则。至少固定 `1.2元 ↔ 1.20元` 和 `234元 ↔ 1 234元` 两个反向用例。比较器路径置信度约 99%。本次静态检索只找到 `onObserved` 的接口与实现，未找到 app 的生产调用点，因此设备上是否已有替代证据入口需要现场检查。以上 verdict 以向 `Grounding.check` 提供相应 evidence 为前提。

### 4. 合法空数组后带损坏尾部，仍被当作主动删除

位置：`agent/src/main/java/dev/pocketagent/agent/history/ChatHistory.kt:84`、`:96`，`agent/src/main/java/dev/pocketagent/agent/history/FileChatStorage.kt:24`。

事实和失败场景：主文件为 `{"version":1,"chats":[]} trailing`，备份仍有聊天。使用项目的 org.json 20250517 实测，`JSONObject(String)` 会接受前面的对象。Android 14 的本地运行库字节码也显示该构造函数只读取一个 `nextValue()`，不检查末尾。于是 `decodeStored()` 返回合法空 list，`load()` 跳过备份，用户看到空历史。父提交只有与规范的空文档完全相等才接受空列表，遇到这个输入会回退。

最小修复：校验整个顶层 JSON 已耗尽，并保留格式化空数组作为删除；另测非法尾部、全坏非空数组和单条记录损坏的现有恢复边界。对该合成输入置信度约 99%，正常原子写入产生这种内容的概率未测。

### 5. Wait 的 stall 修复漏过两种生产路径

位置：`agent/src/main/java/dev/pocketagent/agent/display/DisplayAgentLoop.kt:1222`、`:1287`、`:1316`，`agent/src/main/java/dev/pocketagent/agent/display/DisplayAgentStep.kt:1250`。

事实和失败场景：在尚未 dispatch 的稳定树上，连续两次 WaitTimedOut 会更新 identical 计数。第三次读取在规划前触发 STRANDED，模型拿不到第二次超时的 nudge。已 dispatch 后则是另一条路径：`wait_until` 成功返回 Refresh，直接进 stale refresh 分支，既不 reset stall，又累计 refresh。四次成功的等待可以在四个模型 turn 后被报作 STRANDED。后一行为继承自父提交，但提交所称的“等待重置 stall”仍未覆盖它。新增测试覆盖先有 Back 再普通 Wait 的动作连续计数，未覆盖这两个输入。

最小修复：为完成的等待单独返回结果，重置相应连续计数并重新观察。保留 stale refresh 上限和真实规划的扣费。覆盖无 dispatch 的两次超时后模型能读到 nudge，以及数次成功等待后能进入下一回合。静态路径置信度约 90%，取决于选用原生树、屏幕签名稳定及工具返回序列。

## 已核对的边界

- Pre-plan stale 在调用 `plan()` 前返回，不扣 turn。Post-plan stale 已进 `aroundPlan`，扣一次并保留独立刷新计数。对支持当前视图的 production planner，Done、非末轮 WaitTimedOut、AskUser 所走的分支没有再次扣费。末轮的 answer-only gate 会在执行 WaitUntil 前拒绝它。OCR/视觉 planner 缺对应接口时，`DisplayAgentStep.kt:1084` 仍会给内部 Wait 计一轮，常规 `ModelDisplayPlanner` 与测试注入需按各自接口判断。自动弹窗清理仍按原规则单独计一轮。这里核对的是 run budget，provider 用量是另一条记录链路。
- `LoopOutcome.finish()` 保留了已验证的步骤、Done receipt、已有 ownerCompletedTaskId（常规有 task 的路径）和 HandedBack 的 suggestion 映射。Mood 的变化明确：Done 喜报，Ask 等待，Declined Ready，其他 handback Tripped。模型答复仍用旧的 `modelWords()` 筛选。找不到 Task 时，ownerFinished 会清空 ownerCompletedTaskId，与旧行为相同。新实现会清空普通 Done/Ask 的既有 suggestion，静态检查未找到正常活动卡先带 suggestion 的入口。
- 有效空列表不再受 JSON 排版影响。非空列表全部坏时回退，部分能读时仍优先主文件可读记录。StepKind 旧数据缺字段时回到 Normal。另核对了 RunRecord 的异常 usage 字段拒绝、trigger 到期排序、TTS 未完成不会开放语音确认、`-Pmiodo.unseeded` 配置分支跳过读种子文件，以及 frame stat 诊断仅第一 poll 会打点。
- 本轮读取了提交的全部生产 diff 和相关测试，执行 `git diff --check`、JVM 正则与 org.json 探针、Android 14 仪器库字节码检查。五模块全绿和触发器变异结果来自派单。未独立运行 Gradle、APK 构建或 vivo，未读取种子凭据。

## vivo pre-mortem

假设验收出现上述改动相关失败，我估计最先暴露的排序是：约 45% 为界面转场中连续 stamp 变化、刷新/预算提前结束，随后摘要与卡不一致；约 30% 为预算吃满后追问断链，语音直接回到待听；约 15% 为 OEM 数值格式导致引用错误或缺失；约 10% 为其他因素。这是排查优先级判断，非线上频率。

- 先看同一 run 中 `step-refresh` 的前/后阶段、实际模型请求数和末态原因。用只读 Settings 路径先制造一次短暂空帧，让卡完成一两个步骤后受控 handback，对比卡和通知中的已完成项。
- 用两轮测试预算固定末轮普通追问，查看任务卡、可输入状态、语音面板及下一句是否带上原上下文。用合成验证屏再分别检查“我做完了”和“已处理”的结尾。
- 在测试页放 `1.20元`、`1 234元`、`−8℃` 和分行的 `8 %`，先观测实际保存的 evidence，再对照 verdict 及引用。TTS 超时则用合成卡确认没有语音窗口、手动按钮仍呈现，且没有动作提交。
