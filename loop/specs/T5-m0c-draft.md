# T5 / M0-C 审批纵切，草案 v0（主控）

目标（PLAN §8.2）：在自建测试 App 上走通一次完整的审批闭环：胶囊 → 认证页 → 回到目标 → 重新核对 → 恰好一次提交 → 独立核验；全程随时可停止；Journal 记录全过程。**只在模拟器上做。** M0-C 不接 LLM，用脚本化的计划（FakeModel）驱动，重点验证审批、停止、Journal 这几条路径。

## 模块（spike，挂在 root build 里）
- `:m0target`：测试 App「M0 Inbox」，debuggable。聊天页有标题（收件人，`id/title`）、输入框（`id/input`）、「发送」按钮（`id/send`）。发送就往 app 私有文件 `files/sent.jsonl` 追加一行。**独立 oracle**：`adb shell run-as dev.pocketagent.m0target cat files/sent.jsonl`。另有一个调试广播，用来在认证途中篡改输入框（模拟效果被改）。
- `:m0c-core`（纯 JVM，单测）：
  - SensitivityRules：「发送」等词要求审批；
  - ApprovalToken：approvalId、taskId、epoch、ttl、action、targetDigest、effectDigest（收件人 + 正文），只能消费一次；
  - Journal：只追加，阶段为 intent → authorized → dispatched → completed / unknown → reported，派发前校验 actionId 没派发过；
  - StopController：记录停止的三项指标。
- `:m0c`（Android）：
  - 最小无障碍服务（从 m0host 拿 observe、click、setText）；
  - 脚本化计划：打开 M0 Inbox → 填正文 → 点发送；
  - 胶囊 overlay（TYPE_ACCESSIBILITY_OVERLAY），有「允许 / 拒绝 / 停止」；
  - ApprovalActivity：BiometricPrompt，强度 BIOMETRIC_STRONG | DEVICE_CREDENTIAL；
  - 认证后：回到目标 → 重新观察 → 比对 effectDigest → 一致才派发，令牌恰好消费一次。
- 认证在模拟器上用 PIN 自动化：`adb shell locksettings set-pin`，再用 `adb shell input text` 输入。

## E2E 场景（模拟器，adb 脚本，按 oracle 判定）
| 场景 | 期望 |
|---|---|
| a 正常走完 | sent.jsonl 正好 1 条，正文一致 |
| b 拒绝 | 0 条 |
| c 等审批时停止 | 0 条；停止之后派发的动作数为 0；记录三项停止指标 |
| d 令牌重放 | 第二次消费被拒 |
| e 认证后效果被篡改 | 不发送 → handoff |
| f 令牌过期 | 不发送 |
| g 派发后、回报前杀进程 | 重启后进入「待核实」，不重发 |
| h 没设锁屏密码 | 没有「允许」按钮，只能 handoff |

## 分工
- 主控：胶囊和 ApprovalActivity 的 UI（按 ui-37-design）、本 spec、各场景的 oracle、验收。
- omp worker A：`:m0target` + `:m0c-core`（含单测）+ E2E 脚本框架。
- omp worker B：`:m0c` 的服务和流程胶水（等 A 的 core 好了再开始）。
- 模拟器同一时间只给一个 worker 用（W1 的 T2 现在正占着）。
