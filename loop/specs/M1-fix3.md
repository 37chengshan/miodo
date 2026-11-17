# M1-fix3（OCR 复审 6338c78..61ce3f2，主控已核实，2026-11-17）
红灯先行；禁读同前。
1. EngineSession：receipt 超时路径和 "rejected" 处理都要：cancel receiptJob、清 activeRunId、AgentRunService.stop。否则失败任务留下前台服务和通知。加测试（经由生产调用的纯逻辑）。
2. AgentRunService.onStartCommand：factory 调用和 startForeground 包 try/catch，失败记日志并 stopSelf()（startForegroundService 后的异常发生在这里，start() 里的 catch 抓不到）。
3. AgentLogic.shouldStopRunService 与生产不一致（NEEDS_OWNER/HANDOFF 返回 false，生产却对所有终态 agent-flow 都停）。定一个策略：**该 run 的任何终态 agent-flow 都停服务**（引擎那边 plan 已结束）；helper 改成这个策略并由 EngineSession 实际调用；测试覆盖 COMPLETED/STOPPED/NEEDS_OWNER/HANDOFF/body_equals_hint。
4. M0cService plan_running 拒绝：请求方没给 agentPackage 时**不发** rejected；没给 runId 时 payload 的 runId 用空串，不要回落到 currentTaskId（agentEvent 的 null 覆盖语义要区分"没传"和"传了 null"——rejected 路径单独发送最简单）。
5. m1_e2e.py A/B：不要靠发送方日志。probe 记录收到的 rejected 事件的 runId（如 probe.txt 加 LAST_REJECTED=<runId>），断言 runId=B 且 A 仍 NeedsYou/Approve，之后 A 完成 Done、sent=1。
验收：m1_e2e.sh 5556 全过 + 测试全绿；报告追加；commit 不 push；worker_done。
