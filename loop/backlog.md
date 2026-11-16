# Backlog（主控维护）

## Sessions（最多 5 个）
| 名字 | dispatch（最新） | 终端 | 用途 | 状态 |
|---|---|---|---|---|
| W1 omp | ctx_a3356e2e439e | term_0532bd82-e174-4c6c-acc9-c0e2160afda7 | OkHttp 客户端 / APK 体积 | 在跑 T2 |
| W2 omp | ctx_0617830daa5e | term_b5b50386-3375-45fc-8b08-421db48e957f | SDK 客户端 / 共享 runner | 在跑 T1 |
| Codex | — | — | 交叉审查 | 未启动 |
Orca run：`run_b96916f5d8d4`

## 队列（状态：todo / doing / review / done / blocked）
| id | 任务 | 依赖 | needs_device | 状态 | 验收证据 |
|---|---|---|---|---|---|
| T1 | M0-D oracle v2：runner 扩展 + SDK 通过全部 31 个 case | — | no | doing (W2) | |
| T2 | M0-D：R8 release APK 体积，模拟器上验证压缩后能跑 | — | no（模拟器） | doing (W1) | |
| T3 | W1 修 OkHttp，让它也通过 31 个 case | T1, T2 | no | todo | |
| T4 | M0-D 收尾：在 OkHttp 和 SDK 之间做决定，写进 findings；Codex 审 `m0/llm/` | T3 | no | todo | |
| T5 | M0-C：自建测试 App 的审批纵切（胶囊 → BiometricPrompt → 回到目标 → 重新核对 → 恰好一次提交 → 核验，加上停止和 Journal），在模拟器上跑，UI 由主控用 ui-37-design 做 | T4 | no（模拟器指纹） | todo | |
| T6 | 读屏序列化：把文字聚合到可点击节点上（D2），加单测 | — | no | todo | |
| T7 | M0-F 文档：出处清单、Safety Go 确定性用例清单 | T5 | no | todo | |
| D1 | M0-B 剩余项：收集提交类按钮做规则召回（≥ 60 个）；5 种输入框 × 文本变体；微信聊天页标题和输入框能否读到（小号） | — | **yes** | todo | |
| D2 | M0-E vivo 生命周期矩阵：清后台、重启、过夜 8 小时、force-stop；固定任务 | T5 | **yes** | todo | |
| D3 | 用小号重新截干净的微信、支付宝页面，补跑评测 | — | **yes** | todo | |
