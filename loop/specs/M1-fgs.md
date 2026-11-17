# M1-fgs：任务期间的前台服务（主控，2026-11-17）

## 证据
5556 上 m1_e2e.sh（APPROVAL_WAIT 已改 30s，主控改的）：审批前一切正常、sent 恰好 1 次，但 agentdemo 在目标 app 在前台时是 **CAC（cached），被冻结**：probe 的 200ms 循环都停了，终态 agent-flow 没被处理（probe 停在 NeedsYou/Approve）。真 App（appui）在每次任务中都在后台 → 同样冻结，状态和进行中通知都会卡住。

## 要做（在 :agent，m1/wire）
1. `AgentRunService`（:agent 的 manifest 里声明）：`android:foregroundServiceType="specialUse"` + `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Runs one user-started phone task to completion and reports its progress"/>`；权限 FOREGROUND_SERVICE、FOREGROUND_SERVICE_SPECIAL_USE。exported=false。
2. 通知由 App 提供：`AgentRunService.notificationFactory: ((Context) -> Pair<Int, Notification>)?`（App 启动时设置，返回 id 和初始通知）；没设置时用库里一个最简的低优先级通知（自建 channel "agent_run"）。App 之后用同一个 id `notify` 就能更新这条前台通知。
3. EngineSession：startEngine 时（此时 App 在前台，用户刚点发送）`startForegroundService`；收到该 run 的终态 agent-flow、reset()、close() 时停止服务。stop() **不**立刻停（要等终态 agent-flow，和 runId 保留同理），但加 15s 兜底超时后停止。服务被系统杀/启动失败（ForegroundServiceStartNotAllowedException）不能让 EngineSession 崩：捕获并记日志。
4. 纯逻辑可测部分（何时 start/stop）放进 AgentLogic，写单测（先红后绿）。

## 验收
- `m0c/e2e/m1_e2e.sh emulator-5556` 连续 **2 次** 默认正文 PASS（probe 最终 STATE=Done、WAITING=none、sent=1）+ plan_running A/B PASS。脚本里 APPROVAL_WAIT_SECONDS=30 是主控改的，保留。
- 任务进行中 `dumpsys activity processes` 里 agentdemo 不是 CAC（贴一行证据到报告）。
- agent / core 测试全绿；报告追加到 M1-WIRE-FIX2-REPORT.md；commit 不 push；worker_done。
