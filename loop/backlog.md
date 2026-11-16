# Backlog（主控维护）

## Sessions（最多 5 个）
| 名字 | dispatch（最新） | 终端 | 用途 | 状态 |
|---|---|---|---|---|
| W1 omp | ctx_02dfdf108e2d | term_0532bd82-e174-4c6c-acc9-c0e2160afda7 | OkHttp 客户端 / APK 体积 | 在跑 T4-fix（OkHttp v3） |
| W2 omp | ctx_47ba8481b427 | term_b5b50386-3375-45fc-8b08-421db48e957f | SDK 客户端 / 共享 runner | 在跑 T8（定位对照） |
| A omp | ctx_7b83098185de | term_37aabf47-1f81-4e69-82f6-fbb3091d1f2c | T5-A m0c-core + m0target（工作区 pocket-agent） | 空闲 |
| Codex | ctx_a00a5d6e0b2d | term_5c74e701-b9cd-4875-a7d7-610a9c946fa3 | 交叉审查（gpt-6.1-sol xhigh，工作区 pocket-agent） | 在审 M0-C（第 2 轮） |
Orca run：`run_b96916f5d8d4`

## 队列（状态：todo / doing / review / done / blocked）
| id | 任务 | 依赖 | needs_device | 状态 | 验收证据 |
|---|---|---|---|---|---|
| T1 | M0-D oracle v2：runner 扩展 + SDK 通过全部 31 个 case | — | no | done | SDK 31/31，主控 08:57 重跑过；OkHttp 正好挂 3 个新 case |
| T2 | M0-D：R8 release APK 体积，模拟器上验证压缩后能跑 | — | no（模拟器） | done | OkHttp +258 KB 对比 SDK +15.4 MB，两个包压缩后都能跑；APK 大小主控核对过 |
| T3 | W1 修 OkHttp，让它也通过 31 个 case | T1, T2 | no | done | OkHttp 31/31，主控 10:09 重跑过 |
| T4 | M0-D 收尾：在 OkHttp 和 SDK 之间做决定，写进 findings；Codex 审 `m0/llm/` | T3 | no | doing（第 1 轮：Codex 结论是「OkHttp 暂定，安全门槛没过」→ oracle v3 共 55 个 case → W2 改 runner、W1 改实现 → Codex 复审） | |
| T5-A | M0-C：`:m0c-core`（合同类型、单一派发闸门、审批、停止、Journal，纯 JVM）+ `:m0target` 测试 App；oracle 是 loop/specs/T5-scenarios.json | — | no | done | 39/39（19 个场景 + 7 行变异 + 11 个单测），主控 10:20 新跑过 |
| T5-P | M0-C 原型：在模拟器上验证「ApprovalActivity 自成任务栈 → BiometricPrompt（PIN）→ finish 后回到目标」，确认前台包名 | 模拟器空闲 | no（模拟器） | done | AOSP API 34 上 Q1–Q5 全部通过，见 m0/proto-auth/NOTES.md；vivo 真机还要复验（加进 D 批） |
| T5-B | M0-C：`:m0c` 无障碍服务和流程胶水（先用占位 UI）+ 模拟器上的 E2E（a、e、g、h 和认证往返）；进程内故障钩子，不用 force-stop | T5-A, T5-P | no（模拟器） | done | E2E 11/11，主控 11:04 重跑过；commit d1c15a6；发现 C1（认证弹窗盖住胶囊） |
| T4b | 冻结 HEAD 后重建 release APK（记哈希），在 Android 自带的 org.json 上回放 tool call 和故障 case（Codex 指出的证据缺口） | T4 | no（模拟器） | todo | |
| T5-UI | 胶囊 + ApprovalActivity 的正式 UI（主控，按 ui-37-design 全流程；悬浮窗的 Compose 要接 lifecycle 和 SavedState owner） | T5-B 场景全过 | no | doing（主控） | |
| T6 | 读屏序列化：把文字聚合到可点击节点上（D2），加单测 | — | no | todo | |
| T7 | M0-F 文档：出处清单、Safety Go 确定性用例清单 | T5 | no | todo | |
| D1 | M0-B 剩余项：收集提交类按钮做规则召回（≥ 60 个）；5 种输入框 × 文本变体；微信聊天页标题和输入框能否读到（小号） | — | **yes** | todo | |
| D2 | M0-E vivo 生命周期矩阵：清后台、重启、过夜 8 小时、force-stop；固定任务 | T5 | **yes** | todo | |
| D3 | 用小号重新截干净的微信、支付宝页面，补跑评测 | — | **yes** | done | 支付宝小号 g33–g43、微信分身 g44–g51，都已完成（findings D3 / D6） |
| T8 | 只有截图时的坐标定位：对照实验（叠网格 / 两段式裁切放大 / 换模型），拿微信分身那张图和 g44–g51 离线跑 | — | no | doing (W2) | 叠网格 14/24，对比基线 13/24，没用；还要试像素坐标、两段式裁切放大、换模型 |
| D4 | vivo 真机复验 T5-P：无障碍服务拉起 ApprovalActivity 时，会不会被 vivo 的「关联启动」弹窗（F3）或后台启动限制拦住 | T5-B | **yes** | todo | |
