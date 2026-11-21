# Poki → Miodo 对照与移植清单（只读调研）

前缀：**R**=/Users/cc/code/esp32/refs/poki-latest　**P**=R/native　**app**=P/ios-app/Poki　**core**=P/ios/PokiCore/Sources/PokiCore　**mac**=R/agent
**O**=/Users/cc/code/pocket-agent-int　**A**=O/agent/src/main/java/dev/pocketagent/agent　**UI**=O/appui/src/main/java/dev/pocketagent/appui　**E**=O/m0c-core/src/main/kotlin/dev/pocketagent/engine　**L**=O/m0c-lib/src/main/java/dev/pocketagent/m0c

新=11-15 之后进入（git log）；[推]=推断（注释/提交信息/grep 无命中）。进行中项（Mika KB、任务队列、定时/条件触发、树质量+OCR）记 HAVE-wip。参考端没有定时、触发、任务队列。

## 1. 参考端功能清单

**循环、规划、提示词**
- 单工具循环 + report_plan/finish_task：app/Chat/Harness/Harness.swift、同目录 agent-system.md、app/Chat/PiLoop.swift。PARTIAL：A/display/ModelDisplayPlanner.kt（每回合 1 动作，无计划工具，planner 先选 app）。
- 批量 do（≤20 动作）与 path（按文字命名目标，expect/dismiss/read）新：core/Computer.swift、core/Actions.swift、core/Repair.swift。MISSING（我们刻意逐动作过闸门）。
- 卡死监视（同调用同屏×6、交替对×4、等待不计）新：app/Chat/PiLoop.swift 的 StallWatch。PARTIAL：A/display/DisplayAgentLoop.kt 只数相同屏幕（3 次）。
- finish_task 的 details/answer 引用校验 + 独立核验模型：Harness.swift、mac/verify-result.mjs、mac/answer-current-screen.mjs。MISSING（我们的 done 是自由文本）。
- 多轮上下文 + 每次读屏附截图：PiLoop.swift。PARTIAL：我们每回合无状态纯文本，A/../llm/ChatClient.kt 已有 Part.Image。
- 单一路线规则（聊天/网页/手机）新#479 #460：agent-system.md。MISSING [推]（planner 总要选 app，见 A/ModelPrompts.kt）。
- 续做被中断任务（先问清，带时间限定要确认）11-14：app/Sessions/SessionStore.swift:142 ChatContinuation。MISSING（A/EngineSession.kt 的 restore 只当历史）。

**读屏**
- look：编号稳定、+新/~移 差异、标签截断、full 模式：core/Screen.swift、core/Computer.swift。PARTIAL（我们每回合整表重发，T6 聚合已有）。
- OCR 补充（无名区带 ≥1/3 屏高才追加）：R/src/ocr-supplement.mjs、core/TextRecognition.swift。HAVE-wip。
- 遮挡/触点计算：core/Layout.swift。HAVE：E/HitTest.kt。

**动作与输入**
- scroll_to 文字（拖动+每次读，不跳读）、wait_until 文字/消失/settled：core/Actions.swift、core/Computer.swift。MISSING / PARTIAL（A 有 settle 与 wait，但无条件）。
- type 失败恢复（全在=已打、空=再试一次、其它不重打）、粘贴后备、聊天 App 回车后“发送核对”：core/Computer.swift 约 1311–1326、1624–1635。PARTIAL：E/TextLanded.kt 有回读，无重试规则与发送核对。
- Humanize（触点抖动、最小急动度滑动、打字节奏）：core/Humanize.swift。MISSING（L/M0cService.kt:910 点击固定 60ms），收益未证 [推]，低优先。
- handoff（密码/验证/支付）状态机：core/Computer.swift。HAVE：ask_user、A/EngineSession.kt 的 dismissHandoff、notif_handoff。
- find_app 按名找 App（装机列表+别名表+商店兜底）新#331：app/App/InstalledApps.swift、P/ios-app/Shared/KnownApps.swift。PARTIAL：A/InstalledApps.kt 只按包名解析，planner 要自己写 pkg（正是 Poki #331 修的失败模式 [推]）；Mika KB wip。
- 内置浏览器 web_open/read/click/type/handoff，带弹窗/登录/付款守卫、登录态保留：app/Browser/*。MISSING。

**安全与审批**
- SensitivityRules 词表/整词匹配：core/Approvals.swift。HAVE 且更强：E/RiskWords.kt（11 语言、繁简分表）。
- 审批范围（同控件重发才放行）、应用封锁：Approvals.swift。HAVE：E/ApprovalEngine.kt、DispatchGate.kt、AppBlocklist.kt。
- 审批方式 reply/confirm/off + 等级 + 模型自动审批：core/ApprovalChoice.swift、app/Sessions/ApprovalClassifier.swift。PARTIAL：L/HandsOffAutoApprover.kt（T9 设计：模型只能升级）。
- 审批卡“不再询问”新：P/ios-app/Shared/ApprovalIntents.swift。MISSING。
- 通知内允许/拒绝/回复：app/Activity/ApprovalNotice.swift。PARTIAL：UI/TaskNotifier.kt 只跳转，无动作（我们要鉴权，见 §3）。

**模型/供应商**
- 多个自定义供应商、多地址故障转移、Responses API、模型发现与开关 新#566 #458：app/Chat/CustomProviders.swift、CustomEndpointClient.swift、CustomModelDiscovery.swift、ModelCatalog.swift。PARTIAL：A/../model/Providers.kt 只有单一 custom；Test Connection 已有（A/../llm/probe/ModelProbe.kt）。
- SSE `data:data:` 修复：CustomEndpointClient.swift:208。MISSING（我们 StrictJson 刻意严格）。

**语音**
- OpenAI Realtime/WebRTC、语音能看屏并按名开 App 新#498、8s 静默收尾：app/Voice/*。PARTIAL：O/voice 自研双工 ASR/TTS/打断，经 UI/voice/RealCallFactory.kt 走 session.send，看不到屏幕。

**记忆/技能**
- Skills 录制回放（目标=类型+文字+位置，参数化，失败自动标陈旧）+ 笔记 + 锁定/撤销/导入导出 新#518：core/Routines.swift。MISSING（与 KB 互补：KB 是静态知识，这里是学来的路径）。
- Memory 页（按 App 分组、Recent Updates、撤销）新#505：app/Connect/Memory*.swift。MISSING。
- 首页快捷词条：HAVE（UI/ui/Shortcuts.kt）。Mac 端学习路线 mac/routes.mjs 依赖 Mac，N/A。

**任务/历史**
- 归档/搜索/AI 命名会话：app/Sessions/*。PARTIAL：A/history/ChatHistory.kt、UI/ui/Drawer.kt 只有删除。
- Activity Log、ChatDebugLog 分享日志：app/Sessions/ActionLog.swift、app/Chat/ChatDebugLog.swift。PARTIAL [推]：m0c-core journal 有记录，无用户界面/导出。
- 附件（图 1568px、PDF 前 4 页）：app/Chat/Attachments.swift。PARTIAL：UI/ui/Composer.kt 能选，只渲染第 0 页，Chat.kt 发送只传文字 [推：未见送模型]。
- Markdown/表格流式渲染：app/Chat/MessageBubble.swift:332。MISSING（UI/ui/Chat.kt 的 Bubble 是纯文本）。

**入门/入口/UI**
- 首启引导、问题条：app/App/FirstRun.swift、Health.swift。HAVE：UI/ui/Setup.kt。
- 入口：Action Button/Siri/Shortcuts、Control Center、通知回复：app/Entry/*、P/ios-app/PokiWidgets。MISSING：grep 无 TileService/RoleManager/ShortcutManager，仅有 ACTION_VIEW 深链。

**设备/厂商**：Poki 无 vivo/OriginOS 代码（其项为 Duo、DDI、回环 VPN、签名，均不适用）。我们自己的发现：m0/findings.md F1（i管家清无障碍开关）、F3（关联启动）、loop/progress.md:52（accessibilityDataSensitive）——非移植。
**测试/评测**：Gym 难屏集（动画、重名元素、1500 格、中断弹窗、付款）+ 记分卡 P/ios-gym/*、mac/test/prompt-contract.test.mjs、R/docs/production-bar.md。PARTIAL：m0target + R5 契约；难屏清单可挪进 m0target。

## 2. 值得移植 Top 12（按 vivo/Android 17 日常价值）
通则：凡动手的移植一律经 DispatchGate/ApprovalEngine，一次一个动作。
1. **Skills/笔记录制回放**（L，非 UI，UI 后补）：core/Routines.swift（SkillTarget 27–81、replay 1121–1400、brief 829）。目标键改为 class+text+resource-id+bounds；每步等目标、唯一匹配、屏幕不符即停。依赖 gate、树质量，与 Mika KB 合并设计。
2. **弹窗自动关闭规则**（M，非 UI）：core/Repair.swift（静止 0.7s 才关，每步 ≤2、每次 ≤5）。开屏广告/升级框是国内 App 的主要失败源 [推]。依赖树质量/OCR，点击走闸门。
3. **卡死监视含交替对**（S，非 UI）：app/Chat/PiLoop.swift StallWatch。接进 DisplayAgentLoop，等 ask_user 不计。无依赖。
4. **scroll_to + wait_until**（M，非 UI）：core/Actions.swift、core/Computer.swift（读-滑-读，不跳读）。新增两个 ToolSpec，每次拖动单独过闸门。
5. **type 恢复 + 发送核对**（M，非 UI）：core/Computer.swift 约 1311–1326、1624–1635。扩展 E/TextLanded.kt，微信类回车后核对输入框与最后气泡。
6. **有证据的 finish**（M，非 UI）：app/Chat/Harness/Harness.swift finishTask、mac/verify-result.mjs、mac/answer-current-screen.mjs。读类任务要求引用屏上节点；独立核验多一次模型调用，只对读/发送任务开启。
7. **续做中断任务**（M，小 UI）：app/Sessions/SessionStore.swift:142、app/Chat/ChatModel.swift 约 404–520。依赖会话持久化（已有 ChatHistory）。
8. **Android 入口**（M，UI+清单）：思路来自 app/Entry/SendTaskIntent.swift、TalkHereIntent.swift，用 QS Tile、ROLE_ASSISTANT、分享目标、App Shortcuts 实现。依赖后台启动限制（vivo F3），审批仍走 ApprovalActivity。
9. **按名找 App**（S–M，非 UI）：app/App/InstalledApps.swift、P/ios-app/Shared/KnownApps.swift（只取中文别名，不要 iOS bundle id）。依赖 Android 11 包可见性（`<queries>`）与 Mika KB。
10. **内置 WebView 浏览器工具**（L，UI+非 UI）：app/Browser/PageReader.swift、WebTools.swift（付款/登录/弹窗正则）、PokiBrowser.swift。不占虚拟屏、成本低，依赖同样的 handoff 机制。
11. **审批方式 + “不再询问”**（M，UI）：core/ApprovalChoice.swift、P/ios-app/Shared/ApprovalIntents.swift。只移植档位与 UI，**不移植**“模型可放行”（与 T9 相反）。
12. **附件送模型 + Markdown 表格渲染**（M，UI）：app/Chat/Attachments.swift:65–140、app/Chat/MessageBubble.swift:332（MIT 衍生，带声明）。接已有 Part.Image。

候补：多供应商故障转移（CustomEndpointClient.swift）、分享诊断日志（ChatDebugLog.swift，S）、Memory 页（app/Connect/Memory*.swift）。

## 3. 我们更强处 / 不移植
**勿退化**：虚拟屏不占用户屏；模型不能选 app（open_app 刻意缺席）；敏感点击用语义 ACTION_CLICK + 内容版本绑定；风险词 11 语言整词匹配；六类模型失败各有文案（Poki 只有字符串 words()）；离线 ASR/TTS/打断。
**不移植**：Never Ask 默认（从未保存即不询问）；无逐动作闸门的批量 do/path；Backtape/Screen History（隐私重，上游已降为实验）；ChatGPT OAuth；Duo、relay/MCP/WDA/DDI/签名/回环。
**许可陷阱**：
- app/Sessions/ThreadsDrawer.swift 源自 OpenBot（PolyForm Noncommercial），不可入 AGPL 仓库。
- 小熊/图标/动画不受 AGPL（BRAND.md），永不复用。
- AnswerTable、MessageBubble、Marquee、TalkEdgeGlow、ActivityController 为 MIT 衍生，需带 THIRD_PARTY 声明。
- PiSwift 无 Android 对应，PiLoop 只能移植逻辑，不能搬代码。

**需你定夺的政策冲突**：loop/backlog.md T10 写“不复用 Poki 的 UI 代码/动效/品牌”，而 11-16 22:05 tt 说 AGPL 部分可直接移植。建议：非 UI 逻辑直接移植并保留来源声明；UI 只照行为重写；品牌一律不用。

未逐行读：Routines.swift replay 细节、Backtape、AppModel.swift（仅读注释与提交信息，相关判断带 [推]）。