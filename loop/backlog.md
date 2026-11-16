# Backlog（主控维护）

## Sessions（最多 5 个）
| 名字 | dispatch（最新） | 终端 | 用途 | 状态 |
|---|---|---|---|---|
| W1 omp | ctx_d30ad53e0ff1 | term_0532bd82-e174-4c6c-acc9-c0e2160afda7 | OkHttp 客户端 / APK 体积 | 空闲（T4b 完成） |
| W2 omp | ctx_6b6d06769eda | term_b5b50386-3375-45fc-8b08-421db48e957f | SDK 客户端 / 共享 runner | 在跑 T9a（OCR 和头像哈希，只在本机） |
| A omp | ctx_5d032af22f4f | term_37aabf47-1f81-4e69-82f6-fbb3091d1f2c | T5-A m0c-core + m0target（工作区 pocket-agent） | 在跑 T5-fix（Codex P0/P1） |
| Codex | ctx_a00a5d6e0b2d | term_5c74e701-b9cd-4875-a7d7-610a9c946fa3 | 交叉审查（gpt-6.1-sol xhigh，工作区 pocket-agent） | M0-C 第 1 轮审完（P0 × 1）；T4 第 2 轮复审排在后面 |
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
| T4b | 冻结 HEAD 后重建 release APK（记哈希），在 Android 自带的 org.json 上回放 tool call 和故障 case（Codex 指出的证据缺口） | T4 | no（模拟器） | done | 17/17 在 R8 release + Android org.json 上通过；APK okhttp 286,281 B（sha256 记在 apk-size/NOTES.md） |
| T5-UI | 胶囊 + ApprovalActivity 的正式 UI（主控，按 ui-37-design 全流程；悬浮窗的 Compose 要接 lifecycle 和 SavedState owner） | T5-B 场景全过 | no | doing（主控） | 组件完成，commit eebc0c7（中英文、RTL、伪语言、2 倍字号压测都过了）；**等 A 的 T5-fix 完成后**接进 M0cService，再跑 E2E |
| T6 | 读屏序列化：把文字聚合到可点击节点上（D2），加单测 | — | no | todo | |
| T7 | M0-F 文档：出处清单、Safety Go 确定性用例清单 | T5 | no | todo | |
| T9 | 自动模式（白名单免确认，模型只能升级，支付必须认证）：草案在 specs/T9-auto-mode-draft.md | T5-fix 复审通过 + tt 的 3 个决定 | no | doing（主控：调研中） | tt 已定：模型只能提议、主人认证后才降级；安静发送；微信要支持（备注名 + 头像哈希 + 设备上 OCR） |
| P0-push | **第一次公开推送前**：tt 的昵称已经写进了已提交的文件（goals.json 的题目文字、UiGalleryActivity 的样例数据，results JSONL 里可能也有）→ 换成占位符，并在建远程仓库之前清理 git 历史 | — | no | todo | 挡住推送 |
| D1 | M0-B 剩余项：收集提交类按钮做规则召回（≥ 60 个）；5 种输入框 × 文本变体；微信聊天页标题和输入框能否读到（小号） | — | **yes** | todo | |
| D2 | M0-E vivo 生命周期矩阵：清后台、重启、过夜 8 小时、force-stop；固定任务 | T5 | **yes** | todo | |
| D3 | 用小号重新截干净的微信、支付宝页面，补跑评测 | — | **yes** | done | 支付宝小号 g33–g43、微信分身 g44–g51，都已完成（findings D3 / D6） |
| T8 | 只有截图时的坐标定位：对照实验（叠网格 / 两段式裁切放大 / 换模型），拿微信分身那张图和 g44–g51 离线跑 | — | no | done | 像素坐标：微信 23/24、淘宝 11/15；严格 ref 命中掉到 14/18（要盯） |
| D4 | vivo 真机复验 T5-P：无障碍服务拉起 ApprovalActivity 时，会不会被 vivo 的「关联启动」弹窗（F3）或后台启动限制拦住 | T5-B | **yes** | todo | |
