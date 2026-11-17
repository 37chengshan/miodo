# M1-wire-fix1（OCR 审查，2026-11-17）

在 m1/wire（/tmp/pa-m1）上修，红灯先行：每条先写失败测试/探针再修。禁读：m0/out/、m0/llm/results/、local.properties 内容、esp32-phone-agent/exam/。

## 必修（阻塞合并）
1. **approval 事件发错地方**：agent-approval 只在未使用的 CapsuleApprovalUi 发；实际用 BallApprovalUi → 真实任务 agent 永远进不了 Waiting.Approve。改为在共享审批路径（AndroidAuthenticator 或 ApprovalUi 调用处）发一次。E2E 断言 probe 观察到 WAITING=Approve。
2. **hint 等于正文的审批错配**（安全）：M0cService.collectElements（~308/366 行）丢弃等于 hintText 的文本 → plannedBody="输入消息" 时审批绑定空串、实际发出提示文字。用 node.isShowingHintText 区分；加回归测试：plannedBody == hint 时审批卡显示该正文且发送一致，或被拒。
3. **事件通道无发送方认证**（安全）：EngineSession 用 RECEIVER_EXPORTED 收 AGENT_EVENT。声明 signature 级权限（M0-C 持有），registerReceiver 带 broadcastPermission；命令通道同理（release 前必须，debug-only 也先加）。
4. **事件与任务不关联**：每个 AGENT_EVENT 带 runId（scenario-start 的 taskId），EngineSession 只接受当前 runId；startScenario 被 plan_running 拒绝时回发关联的 rejected 事件。
5. **忙时重复 send**：任务运行/等审批时拒绝新 send（或排队），不替换 plan。
6. **终态措辞**：非 COMPLETED 不等于"没发出"：按 payload status 区分 NOT_DISPATCHED（确实没发）与 UNKNOWN/NEEDS_OWNER（请人工确认是否已发）；Failed/Stopped 不把所有步骤标 Done。
7. **启动无回执**：start 后 N 秒没收到 scenario-start（或 rejected）→ 任务 Failed，提示"引擎未就绪/无障碍未开启"。
8. **ScriptedPlan 异常路径**不发终态事件 → 补发 agent-flow（失败/需人工），dispatch 可能已发生时不得声称未发送。
9. **目标不一致**：ScriptedPlan 固定发 m0target/测试收件人，而 UI 显示 plan.to/app。M1 阶段：plan 目标与引擎实际目标不符就拒绝，并在 UI 显示真实目标。
10. **LlmPlanner**：检查 turn.stop==EndTurn；校验 body/to 必填且类型正确，否则 PlannerUnavailable；不要用整句指令兜底 body。
11. EngineSession：runCatching 不吞 CancellationException；步骤只标当前一步 Current，其余在 upcoming；NeedsYou 后 stop 本地收尾。

## 记账不阻塞（T4 客户端，后续 T4-fix）
OkHttpChatClient：取消 join 超 500ms、序列化不受 deadline、InterruptedIOException 被当 Http、同 chunk 多 choice 越过 finish、CRLF 不计字节、authenticator 未置 NONE、非流空 content 被当成功、SSE BOM。另 FakeAgentSession stop 后可续、固定索引 1/2。

## 交付
core/agent 测试全绿 + E2E 5556 重跑（含 WAITING=Approve 断言、hint 回归）；更新 M1-WIRE-REPORT.md；commit 不 push；status 消息回报。
