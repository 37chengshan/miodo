# Mika 屏幕循环移植方案

将 Mika 的 planner → tool → tool result → 下一轮历史作为一个完整单元移植。首个可比较版本使用锁定的 Mika 源码 `6408516c6639e474fbd9953be4c4bf7f0e21b763`（本机 `/Users/cc/code/esp32/refs/mika`）。Pocket Agent 的 Android 设备与授权层继续做最终裁决。所有产线切换放在各阶段证据通过之后。

## 来源和文件边界

下表的 Mika 路径以 `core/src/main/kotlin/com/wangzan101/mika/core/` 为根。第一步须把构建实际需要的传递依赖固定到清单，保留原包名，避免在上游拷贝时同时做重构。基线初期保持 Pocket Agent 入口可切回。

| 归属 | 文件与边界 |
| --- | --- |
| 原样引入 | `agent/AgentLoop.kt`、`ModelCaller.kt`、`TurnPolicy.kt`、`RetryPolicy.kt`、`TaskState.kt`、`TaskProgress.kt`、`TaskStages.kt`、`ReplyCalls.kt`、`RecordOrder.kt` 及编译所需同目录文件。保留上游回合关闭、一次工具结果配对、异常分类和事件时序。需要变动时在后续独立提交维护。 |
| 原样引入 | `agent/ContextBuilder.kt`、`ContextCompressor.kt`、`ContextLimits.kt`、`ContextRecovery.kt`、`HistoryPruner.kt`、`Conversation.kt`、`TokenEstimate.kt`、`ScreenElementTable.kt`。保留消息 author、固定目标、模型答案和工具结果的边界。屏幕压缩仅改模型视图，重放保留可审计观察。 |
| 原样引入 | `agent/SystemPrompt.kt`、`prompt/Prompts.kt`、`prompt/PromptVersion.kt`、其用到的 `core/src/main/resources/prompts/` 资源，先完整保留路径和变量。宿主根据实际注册的能力生成 capability 列表。 |
| 原样引入与受限挂接 | `tool/ToolDef.kt`、`ToolDispatcher.kt`、`ToolRegistry.kt`、`ToolContext.kt`、`ToolResults.kt`、`ToolGroups.kt`、`Args.kt`、`tools` 所需接口、`general/OutcomeTools.kt`（`AskUser`、`HandToUser`、结束结果）、`tool/AskPort.kt`、`observation/Observation.kt`、`uistate/ScreenSession.kt` 和 `uistate/tools/{ReadTools,TextTools,KeyTools,ScrollTools,VisionTools}.kt`。仅把能完整映射现有能力与安全约束的工具加入 registry。 |
| 原样引入与事件桥接 | `record/{RunEvent,RunSink,RunRecords,Redactor,Playback}.kt`、`agent/UserExchange.kt`、`model/{ChatModel,Messages,InferenceRequest,ModelError}.kt`。保留 Pocket Agent 的 `ModelTrace` JSONL 作为设备证据读口，桥接上游 record event。 |
| 留在 Pocket Agent 实现 | `DisplayRun` 的 lease、生命周期和前台/虚拟屏选择，`LeaseVirtualDisplayDevice`、M0cService 的无障碍观察/执行，`DispatchGate`、`ApprovalTokenStore`、`CrossAppGate`、`SendDraft`/已注册收据链、`RunOptions`、`WaitingForOwner`、UI 状态和任务服务。调用方停机与资源释放使用同一个 run ID。 |

Mika `AgentLoop` 的 constructor 对 task stages、clock、tool dispatcher、interaction、trace 和 model router 已有 seam。上游全量编译可暂留插件、root、shell、任意脚本、文件操作等传递依赖，产品装配把相应工具、能力提示和入口省略。在运行时授权中，同样由 Pocket Agent 按观察 stamp、display、lease、目标和 approval token 核对可执行动作。危险域策略和审批超时采用现有宿主语义。Mika 关闭、重试、接管前后应各有一个可相关联的事件。

## Worker 任务

### MIKA-01 · 可编译的上游基线

依赖无。新建 JVM 模块（建议 `mika-loop-core`），带指定上游提交、路径、SHA-256、CC/许可类型的 `UPSTREAM.md`，把上表原样项与编译需要的子图一起引入。优先沿用锁定的 coroutine/serialization 版本。交付模块构建和 upstream `AgentLoopReplayTest`、`AgentLoopInputTest`、`PromptSurfaceTest`。验收条件是 offline 编译，能跑假的 ChatModel 和行为可重现的工具端口，源码首提交与 upstream 的差异有明确列表。应用入口仍使用原 loop。

### MIKA-02 · 模型、上下文与记录适配

依赖 MIKA-01。将现有 `ChatClient.start`、`PendingTurn.cancel`、`TurnListener` 包装为 Mika ChatModel。模型请求的 system/user/assistant/tool role、tool call ID、结果顺序和附件 MIME 都保留。规划目标含题目、App、计划步骤、用户原话和已完成的相关问答，上游 history 中保留一次；屏幕文字标为不可信数据，记录中的工具回参按来源裁剪。将 `ModelCaller` 时间和错误分类映射到本地 trace 的 `runId, turn, phase, attempt, firstTokenMs, durationMs`。明确由一层决定逻辑重试，避免 adapter HTTP backoff 与上游两次叠乘。验收用 TEST-FLOW 的超时用例和 compaction 回放，Stop 后没有继续请求，断流前未执行的调用才允许重新问模型。空内容包和 keepalive 不刷新有效输出 deadline。

### MIKA-03 · Android 快照、工具和授权桥

依赖 MIKA-01，可与 MIKA-02 平行。增加 Mika ToolDispatcher 的 Android 宿主接线。完整快照以当前绑定 display、lease、window、generation 取树、归并内容提示并生成 refs。只把宿主 `Observation` 中可核对的字段放进 Mika screen schema。局部差分必须能重放到完整基线，窗口变化时重新获取快照。坐标从当前 observation 或经授权的图片证据建立；无效 ref、陈旧 epoch、非该 display、审批拒绝、结果不确定都转换成有类型的 tool result。所有真正的动作只能走 `DispatchGate`，继续使用既有 pending/unknown/receipt 语义。完成 `ToolDispatcherStableRefTest`、`AgentLoopGateTest` 和本地 safety tests 的双向映射用例。验收条件为陈旧观察零输入、拒绝零输入、未知发送零自动重放、手动 Stop 后释放资源。

### MIKA-04 · Ask、任务卡和完整会话入口

依赖 MIKA-02、MIKA-03。用 `Outcome.Input` / `AskPort` 映射已有 `WaitingForOwner`，模型问题显示气泡，2–8 选项和自由输入都绑定 wait ID。同一个 `runId` 接到用户答案，超时不会自动同意；`HandToUser` / 审批走宿主独立安全通道。用 `TaskProgress` 和 `RunEvent` 驱动任务卡的计划、reasoning、工具状态。把 `EngineSession.startEngine/startCrossApp` 的新路径接到 Mika loop，保留 direct reply 与应用导航需要的外层自有入口。验收条件为先问后答、取消、重入、计划显示与工具结果均有回放断言。

### MIKA-05 · 切换与删除

依赖 MIKA-04 和 TEST-FLOW 的设备验收。保留单一选择开关，基线、候选在同一录像 fixture 下比较。通过后切换默认，旧 `DisplayAgentLoop`、`ModelDisplayPlanner` 控制流与 `ModelPrompts.displayLoop*` 退出主路径。将 `DisplayAgentStep` 中被安全层调用的只读观察及 dispatch wrapper 移到宿主适配处，再删掉剩下的旧工具循环。恢复时可按旧开关回到同一个已验证版本。设备通过前任一 worker 都不删除旧入口。

## 许可与对照实现

Mika 根 LICENSE 为 Apache-2.0，NOTICE 为 Mika / Copyright 2026 wangzan101。分发时保留 LICENSE 和适用 NOTICE，版权头保留或增加变动说明，`NOTICE` 和 `UPSTREAM.md` 登记 commit、路径和修改。工具子目录有独立许可，首批只核对并移植上述 core 文件，不把工具套装一并引入。

Poki 的 iOS 任务追问与确认 UI 可作为行为参考，原生实现语言及许可证不同。PhoneGo 更适合作设备接线参考，其 Python 循环会带来另一套消息/运行时接口。Portal 更贴近设备观测和 action 适配。对本项目，Mika 的 Kotlin 循环、已带测试的上下文整理与工具历史编排所需的跨语言适配最少。京东的 dump 已看到不可点「搜索栏」、上层可点 ViewGroup 和建议词「可口可乐330ml24瓶」。先比对发往模型的元素表是否保留提示词与可点 ref，再依据记录决定是否需要取得截图。截图走现有证明和同意链，受保护窗口照旧拒绝。


## JD01 设备证据对应的四道验收

协调端用 trace 提交 `bceebc46` 的 vivo 复现，归档在集成侧 `loop/evidence/2026-11-27-jd-m6mini/`。下面把该设备复现逐条绑定到 worker 与通过条件。

1. **固定已解析目标（MIKA-02）。** Trace 的第 3 条 user 消息只以 `m6mini

- ...` 开头，缺规划和上一轮问答。给定同一 fixture，首轮及之后每轮的输入必须有京东、m6mini 和搜索目标。缩短历史时断言这三项仍在。基线数据应反向证明该断言能抓到退化。
2. **核对虚拟屏元素选择（MIKA-03）。** 归档中的 system 已含京东知识，模型说搜索栏没有 ref。主屏 XML 有不可点「搜索栏」、可点搜索提示容器和「搜索」按钮，虚拟树只剩 `(not actionable) other: 搜索栏`。先在宿主 `M0cService.collectElements` 前后记录同一虚拟显示的 display/window、节点路经、package、边界、`isVisibleToUser`、clickable、聚合 label 及裁剪来源，分清源事件缺失和宿主裁剪。全虚拟验收需在送模表内保留可用搜索输入 ref，或走第 4 项的可证明替代。没有证据的不可见节点不能直接变为可点。
3. **工具错误是工具回参（MIKA-02/04）。** 注入 `swipe({})`，必须在对应 callId 下返回参数错误，实际设备输入次数为 0。下一轮保留原目标与当前观察，错误说明出现在观察之后或 tool 结果中。复现里错误 Notice 放在目标前，第 4 轮模型说没收到具体任务。通过标准为第 4 轮仍有原目标且继续已指定搜索，不出现重复追问。
4. **树不全时用有证据的视觉定位（MIKA-03/04）。** 构造只剩不可点「搜索栏」的 VDisplay fixture。能力和权限齐备时，在允许的同一 display/lease/window 上绑定图片尺寸、时间、观测和 ref 几何，要求 trace 有该次图片证据且定位轨迹能解释搜索入口。受保护、许可缺失、设备状态改变或未找到候选时，返回明确原因，坐标提交次数为 0。
