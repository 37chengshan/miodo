# M1-wire-fix2（OCR 复审 6338c78，2026-11-17）

在 m1/wire（/tmp/pa-m1）上修，红灯先行：每条先写会挂的测试/探针，再修。禁读：m0/out/、m0/llm/results/、local.properties、esp32-phone-agent/exam/。主控已逐条对源码核实，全部成立。

## 必修
1. **[high] runId 过滤太宽**：AgentLogic.acceptsRun 改为 activeRunId != null && incoming 非空 && 相等。所有事件（含 scenario-start / rejected / approval / flow）都必须带 runId。
2. **rejected 事件的 runId / 路由**（M0cService.startScenario ~753）：plan_running 拒绝时 **不改** agentPackage 和 currentTaskId；直接用请求方的 agentPackageName 和 requestedRunId 发 rejected（给 agentEvent 加可选 pkg/runId 参数，或单独发送函数）。正在跑的任务的事件路由保持不变。测试：A 在跑时 B start → B 收到 runId=B 的 rejected，A 的后续事件仍发往 A 的包。
3. **body_equals_hint 终态发了两次**（ScriptedPlan ~66）：删掉显式 agentEvent，只靠 recordEnd 发一次。确认 recordEnd 确实带 status/reason。
4. **stop / reset 后的 receiptJob**：stop 和 reset 都 cancel receiptJob，并把 activeRunId 置 null（之后迟到的事件被丢弃）。加 send→stop、send→reset（未回执）后 6s 不再改状态/不追加消息的测试。
5. **NOT_DISPATCHED 措辞**：NEEDS_OWNER/HANDOFF + NOT_DISPATCHED（如 no_secure_lock、target_unobservable）→ 明确说"这条消息没有发出去"，状态可保留 NeedsYou；"请人工确认是否已发出"只用于 UNKNOWN 或缺 status。
6. **AgentLogic 与生产代码分叉**：EngineSession 的 agent-flow 分支必须调用 AgentLogic.terminalState / terminalMessage（单一决策），删掉重复的 when。body_equals_hint 统一为 Failed（与当前生产一致），改 AgentLogicTest 期望。测试要覆盖生产实际走的路径。
7. **agentdemo ProbeActivity 导出无权限**：把带 text extra 的探针入口移到 debug source set（agentdemo/src/debug/AndroidManifest.xml），main 里不暴露可传正文的导出组件；release 合并后的 manifest 里不应出现它（用 processReleaseManifest 产物验证）。

## 交付
:m0c-core:test、:agent:testDebugUnitTest 全绿；E2E 5556 重跑（含 WAITING=Approve、hint 回归、新增 plan_running 拒绝场景）；更新 loop/specs/M1-WIRE-FIX2-REPORT.md；commit 不 push；完成后 worker_done 回报。
