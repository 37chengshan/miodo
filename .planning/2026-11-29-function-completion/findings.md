# 当前发现

- 迭代基线 c13b40de，工作树只有上一轮 TASK 文件未跟踪。
- 上一轮最终测试：五模块 6053 项，0失败、1设备跳过；runner104/0；仅 API37 主屏短信六次矩阵。
- 当前代码仍有 PendingSendRescue.attempt 仅进程内保存、跨App send阶段缺 Mika factory、MainActivity 新建 ledger 三个接缝。
- 记忆索引历史 F-1 提醒 Activity recreation 可复现 ledger 分叉，必须在当前源码上重新验证；历史结果不当作本轮测试。
- 当前任务沿用已有模块和接口作缺口修复，不引入新第三方组件。

- Mika 缺口包含三处：cross-app subtask、send stage、main continuation。已补同引擎 factory；新增每任务时间线合并事件，分段 Done 不结束父任务，工具 call ID 按段区分，公共预算计数并约束模型等待时间。
- SendLedger 在最终 revalidation 后、物理提交前收到 fresh observation；恢复证据与 Dispatching 在同一 prefs transaction 加密保存。重启只自动接受明确的本方新增气泡、同会话和保留上下文锚点；不会凭保留草稿自动推断 NotSent。
- UI owner 分支 37chengshan/ui-1129 已有 68ac2e5e 的 About 问题日志入口（已合入上一轮 backend）；本分支没有自行覆盖 UI owner 的变更。
- 冷 session/Activity recreate 共用 TaskRunHold.getOrCreate，32并发获取和正常Activity重建回归已通过。

- 主控最新集成分支已进入本分支（98cc1bb1）；About问题日志入口现在确实在当前源码中，后续要执行ProblemLogEntryTest和App集成验证。
- 发送持久记录若route含@，原分隔格式会截断内容标识并破坏防重；新bodyKey字段Base64定界、读取兼容原格式。
- 旧式尚无恢复证据的Unknown继续保留，不能由解密失败、空草稿或重启自动解除。新的恢复OwnerReview只更新账本，不自动发起任务或生成审批票。

- 追加Title问题：当前源码和e5665e1e均没有调用conversation_title.md；它只是内置资源。LlmPlanner将所有onReasoning/wholeTurn.reasoning交给PlanContext.reasoning，EngineSession无条件append到Row.Thought，是可复现的元数据流入口。截图那次具体provider原始响应尚未提供，不能断言具体次请求的确切来源。
- 计划按来源隔离：保留raw reasoning给diagnostics；增加明确顶层thought字段及snapshot回调，只让该用户可见进度写入Row.Thought。保留Mika任务thought、回答stream、8KB/4Hz/Stop约束；不按Title文本做黑名单过滤，不加额外模型调用。
