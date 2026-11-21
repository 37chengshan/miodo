# Mika 与 Miodo 的非 UI 能力对比：可移植清单

**路径简写**：`M:core/`、`M:app/` 分别是 `refs/mika/core/src/main/kotlin/com/wangzan101/mika/core/` 和 `refs/mika/app/src/main/java/com/wangzan101/mika/`。我们这边 `agent/`、`eng/`（m0c-core 的 engine）、`m0c/`（m0c-lib）。

**证据口径**：只靠文件名或注释摘要判断的条目标〔推断〕。UI 层已另行清点，这里不列。

**许可**：Mika 是 Apache-2.0。移植的文件保留原头部，并在 NOTICE 里加一条，做法同 PhoneGo。

**关键事实**：
- Miodo 的循环只能在一个预先选定的 App 里跑。`DisplayPlanningView.from` 会拒绝其他包名的窗口。
- 模型每回合只收到「目标 + 已做行 + 屏幕文字行」，没有对话历史，也没有截图。
- 工具只有 7 个：tap、type、scroll、back、wait、done、ask_user（`ModelDisplayPlanner.TOOLS`）。
- 预算是 12 回合、90 秒。
- 遇到 HANDOFF 就结束这次运行（`DisplayAgentLoop.kt:301`）。

## 1) 参考项目功能清单

状态含义：HAVE 已有；PARTIAL 部分有；MISSING 没有；〔进行中〕指移植已在路上，只列不排名。

### 循环与提示词
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| 主循环、单入口执行 | `M:core/agent/AgentLoop.kt`（1153 行）、`action/ActionExecutor.kt` | PARTIAL：`agent/display/DisplayAgentLoop.kt`，单 App、无历史 |
| 回复兜底：空回复、截断、文字泄漏工具调用 | `agent/TurnPolicy.kt`、`LeakedToolCall.kt`、`model/LeakedToolMarkup.kt`、`prompts/feedback/loop.md` | MISSING：`ModelDisplayPlanner.parse` 把无 tool call 当 `Wait` |
| 上下文压缩与旧屏裁剪 | `agent/ContextCompressor.kt`、`HistoryPruner.kt`、`ContextBuilder.kt` | MISSING（我们无历史可压） |
| 卡住阶梯与建议 | `guard/GuardRules.kt`、`OperationGuards.kt`、`agent/StuckAdvice.kt` | PARTIAL：只有「3 屏相同则 STRANDED」 |
| 任务进度和验收标准 | `agent/TaskProgress.kt`、`TaskStages.kt` | MISSING |
| 停止后的交代 | `agent/StopSummary.kt` | MISSING |
| 回答后判结局 | `agent/OutcomeJudge.kt`、`IntentGate.kt` | MISSING |
| 子任务 | `general/SpawnAgent.kt` | MISSING |

### 读屏与定位
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| 树质量判定加 OCR 补读 | `uistate/TreeQuality.kt`、`app/…/a11y/PhoneOcr.kt` | 〔进行中〕 |
| 稳定 ref、过期找回 | `uistate/RefStabilizer.kt`、`Accuracy.kt` | PARTIAL：我们每次观察重新铸造 ref，安全但不跨屏 |
| 屏幕状态诊断（需人、防截屏、黑屏） | `uistate/ScreenDiagnosis.kt` | MISSING |
| 视觉定位（框选、核对名字、红框复看） | `vision/Locator.kt`（311 行）、`roles/locate.md` | MISSING：T8 只在 `m0/llm` 做过离线实验 |
| 往树里看不到的输入框打字 | `uistate/UnseenField.kt` | MISSING |
| 滚动式长列表采集、查询、抽取 | `cap/phone/PhoneAutomationTools.kt`、`PhoneAdvancedTools.kt` | MISSING |

### 动作与输入
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| 点击通道兜底与效果判定 | `app/…/a11y/ClickFallback.kt`、`ChangeWait.kt`、`uistate/ActionEffect.kt` | MISSING：`SemanticClickPolicy` 把 performed=true 记为 COMPLETED |
| 返回控件降级 | `uistate/BackAffordance.kt`（52 行） | MISSING |
| 开 App、列 App、分身选择框 | `cap/phone/AppTools.kt`、`uistate/LaunchChooser.kt` | PARTIAL：`agent/InstalledApps.kt`，只在开局由规划器选一次 |
| 链接和设置深链 | `cap/phone/OpenLink.kt` | MISSING |
| 闹钟、计时器、日历（Intent） | `cap/phone/SystemActionTools.kt`、`app/…/shell/SystemIntents.kt` | MISSING |
| 滑动、长按、按键、手势、滚轮、批量 | `uistate/tools/*`、`BatchRunner.kt` | MISSING（只有 tap/type/scroll/back） |
| 打字与读回核对 | `app/…/a11y/TextInput.kt`（541 行） | PARTIAL：`eng/TextLanded.kt` |
| 节奏拟人（发送间隔、翻页停留） | `action/OutwardPacing.kt`、`cap/phone/AppPacing.kt` | MISSING（不建议移植） |

### 安全与审批
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| 不可逆词表 | `gate/IrreversibleDetector.kt`（655 行） | PARTIAL：`eng/RiskWords.kt`、`RiskLabels.kt` |
| 付款同意绑定 | `gate/ConfirmationGate.kt` | HAVE，且更强：`eng/ApprovalEngine.kt`、`DispatchGate.kt` |
| App 访问控制 | `core/access/*` | HAVE：`eng/AppBlocklist.kt` |
| 输出脱敏 | `record/Redactor.kt` | PARTIAL：`eng/CredentialFields.kt`、`SensitivityRules.kt` |
| 最终回答核查 | `verify/Grounding.kt`（533）、`EvidenceLedger.kt`、`Verifier.kt` | MISSING。Mika 开发阶段把核查关了，roadmap 里写明 |

### 模型与服务商
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| OpenAI、Anthropic、Gemini | `model/*Model.kt` | HAVE：`agent/llm/*`，且有 55 个 conformance case |
| Responses API、账号登录（ChatGPT、OpenRouter、xAI） | `ResponsesModel.kt`、`core/oauth/*` | MISSING |
| 重试、限流、失败转移、Key 池、熔断、轻量模型分工 | `RetryPolicy.kt`、`Failover.kt`、`KeyPoolManager.kt`、`CircuitBreaker.kt`、`ModelRouter.kt` | PARTIAL：`llm/http/WireClient.kt` 有重试 |
| 用量账本和预算 | `core/usage/*` | MISSING |
| 网页搜索 | `core/search/*`（Jina、Exa、Searxng 等） | MISSING |

### 语音
Mika 有 `app/voice/*`、`LiveAsr` 和 Doubao、Bailian、FunASR 协议，还有 PSTN 来电去电（`app/calls/*`，约 7k 行）〔推断，未通读〕。我们的 `voice/` 模块（双工、VAD、打断、离线 ASR、TTS 路由）基本持平。PSTN 通话 MISSING，且不建议做。

### 记忆、技能、教学
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| 记忆（事实、偏好、做法批准、加密） | `memory/*`、`SensitiveFilter.kt` | MISSING |
| 经验路线录制、匹配、回放 | `replay/*` | MISSING：`agent/ReplayDisplayPlanner.kt` 只是测试用脚本 |
| 个人技能起草、试用、自动停用 | `skills/SkillDrafter.kt`、`SkillOutcomes.kt` | MISSING |
| 教 Mika（示范录制） | `teach/Teach.kt`（471 行） | MISSING |
| App 和网站知识库 | `core/knowledge/*`、`resources/knowledge/`（36 个 App、29 个网站） | 〔进行中〕 |

### 任务与历史
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| 对话历史 | `chat/ConversationStore.kt` | HAVE：`agent/history/ChatHistory.kt` |
| 任务队列 | `task/FollowUpQueue.kt` | 〔进行中〕 |
| 定时与条件触发 | `core/trigger/*` | 〔进行中〕 |
| 运行恢复、送达账本 | `task/RunRecovery.kt`、`core/run/Outbox.kt` | MISSING |
| 运行事件与回放 | `core/record/*`、`trace/*` | PARTIAL：`m0c-core/journal/*` |
| 对话导出 | `core/export/*` | MISSING |

### 引导、权限、设备兼容
| 能力 | Mika 文件 | 状态 |
|---|---|---|
| 无线调试配对 | `core/adb/*`、`PhoneSetupFlow.kt` | HAVE：`m0c/display/pairing/*` |
| 无障碍自动修复、开机恢复、自动开无线调试 | `core/shell/AccessibilityRepair.kt`、`RecoveryPolicy.kt`、`WirelessDebuggingAutoOn.kt`、`HelperRestore.kt` | MISSING（grep 无 WRITE_SECURE_SETTINGS 和 BOOT_COMPLETED） |
| 亮屏锁、锁屏暂停 | `M:app/task/KeepAwake.kt`、`DeviceStateWatcher.kt`、`TaskGate.kt` | MISSING |
| 接管：任务挪到主屏、交还 | `M:app/takeover/Takeover.kt` | MISSING：我们 HANDOFF 即结束 |
| 任务期间静音（appops 加持久账本） | `M:app/task/AppMuter.kt`、`AudioMuteLedger.kt` | MISSING |
| 兼容性自检 | `core/selfcheck/*`、`M:app/selfcheck/AndroidSelfCheck.kt` | MISSING |
| 诊断信息收集 | `M:app/about/DiagnosticsCollector.kt` | MISSING |
| 解锁屏输入 PIN | `M:app/…/shell/DeviceUnlockInput.kt`、`device/Keyguard*` | MISSING（凭据敏感，不建议） |
| 备份恢复 | `M:app/backup/BackupEngine.kt` | MISSING |
| Shizuku、root 启动 | `ShizukuController.kt`、`RootControl.kt` | MISSING（暂不做） |
| 口袋防误触 | `M:app/pocket/PocketGuardManager.kt` | MISSING（可选） |

### 其他能力（均 MISSING，规模大，不建议整体搬）
- 内置浏览器：`core/cap/web/*`、`M:app/cap/web/*`，约 11k 行。
- Linux 沙箱：`cap/sandbox/*` 加 proot 资源。
- MCP 客户端和服务端、CLI、`tools/relay`（Go）。
- 微信渠道、插件、终端。

### 测试与评测
Mika 有 `eval/tasks/*.json`（含 answer_grounded 核对、调优池与保留池）和 `core/eval/*` 打分，跑在真机。我们有 conformance 和 oracle 测试，没有真机任务评测，状态 MISSING。

## 2) 值得移植的 12 项（按普通 vivo/Android 17 用户的价值排序）

规模：S 约 1 天以内，M 数天，L 一周以上。

| # | 项目 | 源文件 | 规模 | 类型 | 依赖与说明 |
|---|---|---|---|---|---|
| 1 | 回复兜底（D3 光说不做、D4 DSML 泄漏） | `model/LeakedToolMarkup.kt`（192）、`agent/LeakedToolCall.kt`、`TurnPolicy.afterEmpty`、`feedback/loop.md` | S | 非 UI | 依赖 kotlinx.serialization，需改写到 org.json 或加依赖。接在 `ModelDisplayPlanner.parse` 和 `OkHttpChatClient` 的 Turn 上。我们 `m0/findings.md` 已记录这两个问题 |
| 2 | 任务期间保持亮屏，加锁屏暂停 | `M:app/task/KeepAwake.kt`（139，只依赖 PowerManager 和 TaskState）、`DeviceStateWatcher.kt` 的 LockState、`TaskGate.kt` | S–M | 非 UI，附一个「等解锁」状态 | 我们没有 wake lock、没有锁屏判断。要用 `isDeviceLocked` 加轮询，因为 HyperOS 等 ROM 会漏发广播（#590、#638）。`DisplayAwake` 不必移：`m0c-lib/src/main/helper/com/pocketagent/helper/Main.java:243` 用的是 FLAG_PUBLIC，该屏随主屏休眠〔推断〕 |
| 3 | 点击效果判定加通道兜底（F6：ACTION_CLICK 返回 true 但无变化） | `uistate/ActionEffect.kt`（含 InterfaceDiff）、`app/…/a11y/ChangeWait.kt`、`ClickFallback.kt`、`BackAffordance.kt`、`GuardRules.kt`、`OperationGuards.kt`、`StuckAdvice.kt`、`feedback/tools.md` 的 effect.* | M | 非 UI | 依赖 Mika 的 `ScreenSnapshot`、`UiElement` 和帧亮度网格，要做到我们 `Observation`、`Element` 的适配层。先移 diff 加提示语（S），阶梯后做。**保持 `SemanticClickPolicy`：敏感点击不补第二通道**。我们的 back 走 `input -d N keyevent 4`，已定向，但在 Android 17 上未验证 |
| 4 | 接管并续跑（登录、验证码、付款后继续） | `M:app/takeover/Takeover.kt`（343）、`ScreenDiagnosis.kt`、`general/HandleObstacle.kt`、`TaskGate.pauseForUser` | M–L | 非 UI（卡片已有） | 要从 `ShellService.kt`（1918 行）里只抽出挪任务到主屏和挪回的命令〔推断〕。循环要有 `WaitingUser` 状态，而不是结束。这是日常最常撞墙的场景 |
| 5 | 系统 Intent 工具：闹钟、计时器、日历、设置深链 | `cap/phone/SystemActionTools.kt`（353）、`OpenLink.kt`（68）、`M:app/…/shell/SystemIntents.kt`（88） | S–M | 非 UI | 不用点时钟或日历的界面，也避开 OriginOS 菜单差异。要经过我们的 DispatchGate 和 AppBlocklist |
| 6 | 无障碍和助手自愈，开机恢复 | `core/shell/AccessibilityRepair.kt`（163）、`RecoveryPolicy.kt`、`RecoveryPermissions.kt`、`WirelessDebuggingAutoOn.kt`、`HelperRestore.kt`、`M:app/…/setup/BuiltinShellRecovery.kt` | M | 非 UI，设置页加开关 | 需要经 adb 授予 WRITE_SECURE_SETTINGS，可复用我们的 `AdbShellTransport`。我们实测 vivo 的 i管家会清掉无障碍开关（F1、F2）。**〔推断〕悄悄重开可能让 i管家把本 App 标得更危险**，应默认提示、让用户确认 |
| 7 | 视觉定位：二次框选、红框复看 | `vision/Locator.kt`（311）、`VisionService.kt`、`roles/locate.md` | M | 非 UI | 需要 helper 截图（已有 frame 命令）、`Part.Image`（已有）、一个看图模型角色。**冲突**：Locator 用归一化 0–999，我们 T8 实测归一化 13/24、像素 23/24。只移「二次框选加复看」，**保留像素坐标**。对应微信 0 元素的问题（F5、D6） |
| 8 | 回答落地核查 | `verify/Grounding.kt`（533，纯字符串）、`EvidenceLedger.kt`（185） | M | 非 UI | 只移确定性核对，不带 Verifier 模型调用。要在循环里累积每次读屏文字作证据。我们的 `done(answer)` 目前无任何核对 |
| 9 | 多 App 任务与更全的动作 | `AppTools.kt`（242）、`LaunchChooser.kt`（81）、`uistate/tools/{Tap,TextTools,ScrollTools,KeyTools}.kt`、`prompts/tools/*.md` | M–L | 非 UI | 要放开 `DisplayPlanningView.from` 的单包名限制，并重新设计「模型能开哪个 App」的闸门，因为 `ModelDisplayPlanner` 注释里是有意不给 `open_app`。再加滑动、长按、按键、清空。F3「关联启动」弹窗目前会让我们 NO_VIEW，需要对话框处理 |
| 10 | 记忆 | `memory/MemoryStore.kt`、`MemoryExtractor.kt`、`SensitiveFilter.kt`（72，纯逻辑）、`M:app/memory/EncryptedMemoryFile.kt` | M | 非 UI | 加密可用我们的 `AndroidKeystoreCrypto`。我们的无历史循环先接「开局注入相关记忆」。**不要照搬模型自动提取，先只做用户明确说记住** |
| 11 | 任务期间静音，带持久账本 | `M:app/task/AppMuter.kt`、`AudioMuteLedger.kt` | S–M | 非 UI | 经 lease shell 跑 appops。**必须带账本**：进程被杀后下次启动要把声音还回去。Mika 的 triage 说 `ignore` 会抢焦点（#483、#228），改 `deny` 的修法未真机验证 |
| 12 | 兼容性自检 | `core/selfcheck/*`（321）、`M:app/selfcheck/AndroidSelfCheck.kt`（688）、`SelfCheckTargetActivity.kt` | M | 非 UI，附一个结果页 | 可驱动我们现成的 `m0target` 测试 App，做点按、打字、滚动、返回的读回检查，出一份可分享的诊断报告。对 vivo 回归最有用 |

**暂排名外（待 9 落地后再说）**：
- 经验路线和技能（`replay/*`、`skills/*`、L）。
- Redactor 加诊断报告（`record/Redactor.kt`、`about/DiagnosticsCollector.kt`、S–M）。
- StopSummary（`agent/StopSummary.kt`）。
- 网页搜索工具（`core/search/*`，S–M，需用户自备 Key）。
- 任务评测集（`eval/*`，L）。
- 上下文压缩（`ContextCompressor.kt`）：等循环改成带历史再说，那时借鉴设计，不搬 `AgentLoop`。

## 3) 不要退步的，和不该移植的

### 我们做得更好的
- 观察戳绑定：规划后画面变了就重读，不拿旧 ref 动手（`DisplayAgentStep`、`eng/DispatchGate.kt`）。
- ref 每次观察重新铸造，重复或被改名的 ref 不可操作；UNKNOWN 之后绝不重试。
- `ApprovalEngine` 加生物认证、审批令牌，`HandsOffAutoApprover`；`AppBlocklist`、`CredentialFields`、`SensitivityRules`、`HitTest`（遮挡判定）、敏感点击只用 ACTION_CLICK。
- 严格 JSON 与 55 个 conformance case，Mika 用的是宽松解析。
- 冷启动的盲读预算按实测定（12 秒），`PausableClock` 让等待审批不占预算。
- helper 的 H.264 实时流、自有配对与 `Crypto`、`DISPLAY_DESTROY_CONTENT` 加 `OrphanReaper`、`DisplayTaskRemoval`。
- 语音双工、打断、离线 ASR。

### 不该移植的
- **Mika 的审批策略和自主模式**。`principles.md` 让模型对发送、发布、删除不先问，只拦花钱。`ConfirmDecision` 的自主分支会跳过自身 App 保护，`roadmap.md` 也说核查在开发阶段关着。这与我们更严的闸门相反。
- **`IrreversibleDetector` 作闸门**。其词表可当数据喂给 `RiskWords`，判定逻辑不要。
- **`BackupEngine` 原样**。它导出明文 Key 的 ZIP；要做必须加口令加密，且 Mika 自己的备份 PR 被指出过 P0 问题。
- **主动通知学习**（`proactive/*`，LearnRunner 一个文件 1855 行）。隐私面大，与「普通人办事」关系弱。
- **proot 沙箱**：增大 APK，与我们 T2「OkHttp 换 SDK 省 15 MB」的取舍冲突。
- 其余：PSTN 通话、微信渠道、MCP 与 relay、root、短信登录自动填码、KeyPool 与熔断、拟人节奏（`OutwardPacing`、`AppPacing`）。这些对普通用户的收益小，或增加风险面。