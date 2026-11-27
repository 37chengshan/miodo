# 喵办完整实施规划

**默认 A+，MIKA-01 继续。** 保留喵办 Android 宿主与授权链，接入 Mika 循环/eval，借 PhoneGo、Portal 和 Poki。原版同机领先且审批、停止、迁移小样通过时再转 B。两周核心过关先验 A+ 60–75%，B 40–60%；随 D0 更新。范围账本关闭才叫完整。

## 1. 固定对照

保留 [草稿](FULL-PLAN-DRAFT.md) 的 30 行 Android 对照与 Poki 表。引用根和版本沿用草稿 §1，基线为喵办 `788cee9a`、Mika `6408516c`、PhoneGo `fd08dc8`、Portal `49d9211`、Poki iOS `1d27f306`。

### 1.1 执行、感知、审批

| 能力 | 喵办 788cee9a 与差距 | Mika | PhoneGo | Portal | 裁决与验收 |
| --- | --- | --- | --- | --- | --- |
| 任务入口与分流 | 有外层规划、直接回复及运行入口，真实跨轮还需验。 `PA:LlmPlanner.kt:159` `PA:EngineSession.kt:1671` | 统一循环可按意图区分讨论和动作。 `MC:agent/AgentLoop.kt:128` `MC:agent/AgentLoop.kt:537` | 预检后按路线、宏与 VLM 分层。 `F:phoneagent/core/agent.py:585` `F:phoneagent/core/agent.py:747` | APK 接收任务并接云端，端上本地循环未见于该入口。 `RA:taskprompt/PortalTaskLaunchCoordinator.kt:20` | 搬 Mika 调度语义，保留喵办纯回复入口。 JD01、VD01、UI01。 |
| 一轮工具和结果历史 | 有动作循环，但 app 工具、屏幕工具和 nudge 组合仍需回放证明。 `PA:display/DisplayAgentLoop.kt:1272` | 完整任务 history、计划推进与工具回参。 `MC:agent/AgentLoop.kt:568` `MC:agent/AgentLoop.kt:700` | 宏与 VLM 两个执行路径。 `F:phoneagent/core/agent.py:1105` `F:phoneagent/core/agent.py:1422` | 请求/动作结果是控制端契约，模型历史在控制端。 `RA:events/PortalWebSocketServer.kt:101` `RA:events/PortalWebSocketServer.kt:163` | 搬 Mika，单一调用 ID 和 outcome。 JD01、TIME01。 |
| 原话、先问后答、长历史 | 有原话、历史和解析目标；长历史压缩保留工具因果没有同等证据。 `PA:ConversationHistory.kt:37` `PA:ConversationHistory.kt:88` | 分层/带信任标记的 context，压缩与固定项。 `MC:agent/ContextBuilder.kt:42` `MC:agent/ContextCompressor.kt:73` | run 接收 context，任务分流补记忆。 `F:phoneagent/core/agent.py:585` `F:phoneagent/core/agent.py:793` | 云端提交与状态查询，未见相当的会话压缩。 `RA:taskprompt/PortalTaskLaunchCoordinator.kt:20` `RA:taskprompt/PortalTaskStateMonitor.kt:134` | 搬 Mika 历史策略；目标不可被压掉。 JD01、ASK01、HIST01。 |
| 轮次计时、失败、退避、failover | 有 SSE、whole-call 与重试，逻辑层和 HTTP 尝试须独立计。 `PA:display/ModelDisplayPlanner.kt:399` `PL:llm/okhttp/OkHttpChatClient.kt:299` | ModelCaller、重试预算、路由。 `MC:agent/ModelCaller.kt:174` `MC:agent/RetryPolicy.kt:17` | 运行预算、卡住判定、失败结果。 `F:phoneagent/core/agent.py:387` `F:phoneagent/core/agent.py:1892` | 有请求耗时与 dispatch 契约；任务模型 retry 在外侧。 `RA:events/PortalWebSocketServer.kt:163` `RA:taskprompt/PortalTaskStateMonitor.kt:134` | 搬策略，合并各层预算并记录取消。 TIME01。 |
| 虚拟屏采集、窗口选择、OWN_FOCUS | 有无线调试、lease、同屏观察；vivo 已见虚拟屏上运行，覆盖仍不足。 `PD:display/LeaseVirtualDisplayDevice.kt:20` `PD:M0cService.kt:741` | 内置 helper + 无障碍 + 后台屏；自检测自己窗口。 `M:docs/setup-guide.md:10` `MA:selfcheck/AndroidSelfCheck.kt:169` | 内置 helper、专用 display 和焦点。 `F:android-app/README.md:5` `F:phoneagent/devices/virtual.py:391` | 多窗口 root 候选采用 active root / service.windows；当前文件未看到按喵办 lease 选屏。 `RA:core/AccessibilityRootResolver.kt:25` `RA:core/AccessibilityRootResolver.kt:131` | 保留宿主；同屏比较三种 collector。 JD01、VD01。 |
| 诊断全树、可见性与子节点保留 | 有 flat 元素与访问上限；可见且具标签/ID/编辑资格才输出。 `PD:M0cService.kt:799` `PD:M0cService.kt:839` | 遍历子节点、可见节点树和 UI 元素表；薄节点可不占一个 ref。 `MA:cap/phone/a11y/ScreenReader.kt:66` `MA:cap/phone/a11y/ScreenReader.kt:113` | 有 display dump、settle 与屏幕签名。 `F:phoneagent/devices/virtual.py:391` `F:phoneagent/devices/virtual.py:754` | full tree 子先于父，保留通过筛选的子树，有 filter-off 对照。 `RA:core/AccessibilityTreeBuilder.kt:30` `RA:core/AccessibilityTreeBuilder.kt:121` | 搬 Portal 只读诊断和 Mika 窗口语义。 JD01、TREE01。 |
| 可交互性、建议词和稳定 refs | 有 clickable 父节点聚合标签，但无标签、无 viewId 的可点容器仍可能落空。 `PD:M0cService.kt:818` `PD:M0cService.kt:839` | 把无名字却 interactive 的节点列入，保留 hint、searchField、状态和重定位信息。 `MA:cap/phone/a11y/ScreenReader.kt:79` | 地图元素含目标，以及 VLM 坐标兜底。 `F:phoneagent/core/app_map.py:116` `F:phoneagent/core/prompts.py:43` | overlay index 按交屏与尺寸产生，full tree 另保存 clickable/visible/action，index 本身不是授权。 `RA:service/MobilerunAccessibilityService.kt:763` `RA:core/AccessibilityTreeBuilder.kt:164` | 拿 Mika 语义，借 Portal 保留原始证据；动作端保持 fresh ref / epoch。 JD01、TREE01、SAFE01。 |
| OCR、截图与视觉定位 | 有 OCR、图像能力和坐标确认；能读文字依然可能找不到动作目标。 `PA:display/TextScreenFallback.kt:28` `PA:vision/VisionFallback.kt:110` `PA:display/DisplayAgentLoop.kt:999` | observe、screenshot、find_visually 按工具供给，定位有单独路径。 `MC:uistate/tools/ReadTools.kt:29` `MC:uistate/tools/VisionTools.kt:70` | 陌生页面用配置的视觉；APK 虚拟屏可截图。 `F:README.md:197` `F:phoneagent/devices/virtual.py:258` | 有截图 API；这里的无障碍截图选择 DEFAULT_DISPLAY。未以截图 API 当作同屏视觉 agent。 `RA:service/AccessibilityScreenshotApi30.kt:15` `RA:service/AccessibilityScreenshotApi30.kt:24` | 在缺少可执行目标时升级本地 OCR 或当前 lease 视觉，授权、图像绑定和点前再核验分别验。 JD01、OBS01。 |
| 显示、前台降级、singleTask 与输入降级 | 有 Auto/全虚拟/前台，API 37 接管仍需单验。 `PA:RunOptions.kt:23` `PD:display/TaskMove.kt:22` | 自检实际试读、点、输入、滑、退；Android 14+ 独立焦点。 `MA:selfcheck/AndroidSelfCheck.kt:274` `M:README.md:141` | singleTask 分流、launch grace，VLM 提示输入和接管策略。 `F:phoneagent/core/agent.py:2234` `F:phoneagent/core/prompts.py:125` | 前台事件按 application 窗口取证；动作支持坐标及手势。 `RA:service/ForegroundApplicationWindowResolver.kt:33` `RA:service/GestureController.kt:21` | 借 PhoneGo 与 Mika 自检；前台切换须说明并由用户决定。 VD01、VD02、SET01。 |
| 基础工具全集 | 有 list/open、tap、OCR tap、type、long press、swipe、scroll/scroll_to、press_key、wait/wait_until。旧工具矩阵须重验 schema。 `PA:display/ModelDisplayPlanner.kt:885` `PA:display/DisplayAgentStep.kt:836` | 工具按 registry、能力组、读取与动作类型管理。 `MC:tool/ToolDispatcher.kt:41` `MC:uistate/tools/TextTools.kt:84` | agent tool schema、VLM 与已知 macro。 `F:phoneagent/core/agent.py:125` `F:phoneagent/core/agent.py:915` | 动作、输入、文件、剪贴板、overlay 有 release 检查。 `R:agent-test-flows/release-checklist.md:19` | 保留可用工具，表驱动逐工具验证 schema、结果和一次提交；计划中 capability 与 registry 一致。 TOOL01。 |
| 受控系统动作、分享、网页及文件 | 有系统 intents、用户选择附件；通用独立浏览器/文件任务尚无同等接入证据。 `PA:display/ModelDisplayPlanner.kt:920` `PU:ui/Composer.kt:108` | 浏览器、文件沙箱、分享与系统入口。 `M:README.md:95` `MC:cap/phone/AppTools.kt:193` | 内置浏览器及 web 工具，按已知地图与视觉切换。 `F:android-app/README.md:18` `F:phoneagent/web.py:154` | 深链和文件/剪贴板操作属于接口能力。 `RA:api/ApiHandler.kt:782` `R:agent-test-flows/release-checklist.md:26` | 分享/链接继续走当前审批。网页、下载、附件处理列为用户能力；开发者文件桥单列。 TOOL01、WEB01、FILE01。 |
| Ask、自由回复与选项 | 有模型气泡、waitKey 和候选，真实场景、超时与多端抢答待验。 `PA:EngineSession.kt:900` `PU:ui/OwnerCard.kt:130` | 模型声明选项，带 ID 的输入、取消与等待恢复。 `MC:general/OutcomeTools.kt:51` `MC:agent/UserExchange.kt:87` | Python server 等待 ask 回复与超时。 `F:phoneagent/server.py:262` | 云任务状态与通知取消；未见对应的端上追问会话。 `RA:taskprompt/PortalTaskStateMonitor.kt:134` `RA:taskprompt/TaskPromptNotificationActionReceiver.kt:30` | 搬 Mika 同 run 接续，Poki 形式落 UI。 ASK01。 |
| 授权、不可逆操作与结果未知 | 有 DispatchGate、Stop epoch、区分未知的 SendLedger；端到端幂等需故障验收。 `PE:engine/DispatchGate.kt:112` `PA:crossapp/SendEvidence.kt:533` | 默认询问付款，其他风险策略和喵办不同；wait 与 confirmation 分型。 `M:docs/modes.md:9` `MC:agent/AgentLoop.kt:148` | 支出确认和接管，外部动作策略在 Python 主循环。 `F:README.md:229` `F:phoneagent/core/agent.py:2553` | 控制接口认证 UID；它不等同于面向用户的逐次授权。 `RA:service/ContentProviderAccessPolicy.kt:8` `RA:service/GestureController.kt:21` | 流程可搬，宿主保持批准来源、当前目标、文案绑定和持久去重。 SAFE01、STOP01。 |
| 停止、接管、失联与恢复 | 有 Stop、接管和恢复检查点；断电与待核对恢复需要实测。 `PE:engine/StopController.kt:57` `PA:EngineSession.kt:1027` `PA:EngineSession.kt:1376` | 停止、改口、续办、重启恢复为现成用户入口。 `M:README.md:99` `MA:cap/phone/setup/BootRestoreHandler.kt:1` | server 取消和 singleTask 交回主屏。 `F:phoneagent/server.py:1220` `F:phoneagent/core/agent.py:2553` | 有云任务取消、连接状态恢复检查；设备操作必须以真实结果另证。 `RA:taskprompt/TaskPromptNotificationActionReceiver.kt:30` `R:agent-test-flows/release-checklist.md:19` | 搬清晰状态与接管交互；保留宿主判定，未知提交进人工核对。 STOP01、VD02。 |

### 1.2 完整产品入口与证据

| 能力 | 喵办 788cee9a 与差距 | Mika | PhoneGo | Portal | 裁决与验收 |
| --- | --- | --- | --- | --- | --- |
| 任务卡、实时思考、工具与接管 | 已有计划/流式思考/工具状态、小窗；任务卡的证据串联、稳定滚动、旧任务隔离待设备验。 `PU:ui/TaskCard.kt:221` `PA:EngineSession.kt:3671` | 卡片按 working/question/takeover/held/result 分型，支持 steer/answer/continue/start。 `MA:capsule/CapsuleCardModel.kt:61` | 悬浮胶囊和 per-task steps/frame。 `FA:CapsuleService.kt:54` `F:phoneagent/server.py:9` | 有元素高亮及云任务状态通知，非本地逐轮模型思考。 `RA:service/MobilerunAccessibilityService.kt:544` `RA:taskprompt/PortalTaskStateMonitor.kt:134` | 按 Mika 状态接 UI，Poki 视觉层次，单 run 事件时序。 UI01、ASK01。 |
| 对话/任务历史、删除、恢复 | 有行 codec、备份和恢复，相同 ID 的历史不能误触新任务，恢复的工具轨迹范围有限。 `PA:history/ChatHistory.kt:13` `PA:EngineSession.kt:1376` | 独立会话存储、真实记录和续办。 `MA:chat/ConversationStore.kt:1` `MC:record/RunEvent.kt:252` `M:README.md:99` | 会话可备份/恢复，备份说明含敏感材料。 `F:android-app/README.md:64` `F:android-app/README.md:69` | 有设备状态与云任务记录入口，未见同等对话历史/删除。 `RA:taskprompt/PortalTaskStateMonitor.kt:134` | 保留喵办数据，搬一致的历史事件；迁移验证删除、备份、只读续办，敏感字段排除在导出之外。 HIST01、STOP01。 |
| 个人记忆 | 有加密、记住/忘记/撤销及上下文注入；真实多轮检索与删除未见 vivo 完成证据。 `PA:memory/MemoryRuntime.kt:93` `PA:EngineSession.kt:1740` | 记忆存储的新增、更新、删除及 undo 独立。 `MC:memory/MemoryStore.kt:11` `MC:memory/MemoryStore.kt:29` | 任务检索与本地持久化。 `F:phoneagent/core/agent.py:793` `F:phoneagent/core/memory.py:144` | 设备控制与云任务状态入口，未证实端上记忆。 `RA:taskprompt/PortalTaskLaunchCoordinator.kt:20` | 改上下文适配，复用当前加密与删除约束。 MEM01。 |
| App 知识、可编辑 skill 和 teach | 有 bundled 知识及模型注入，技能编辑、显式选用和版本更新没同等入口证据。 `PA:knowledge/KnowledgePrompt.kt:19` `PA:LlmPlanner.kt:188` | App/站点/技能资源和本地知识加载，loop 接 guide catalog。 `MC:knowledge/KnowledgeStore.kt:118` `MC:agent/AgentLoop.kt:162` `M:README.md:106` | 实际 Android 运行地图由同步脚本从 phoneagent/maps 带进；固定 checkout 未见可打包的 YAML。app_data 当前是 eval 样本数据。 `F:android-app/sync-maps.sh:12` `F:phoneagent/core/app_map.py:157` `F:app_data/README.md:1` | 有应用与深链元数据，范围内未见本地技能目录。 `RA:api/ApiHandler.kt:782` | 搬知识/技能载入契约；原有用户知识保持可用。技能与新地图需版本、来源、启停与事后验证。 SKILL01。 |
| 录到的路线、复用与漂移 | 有 Routines、已验证步骤和运行记录，真实误命中/改版回退需测试。 `PA:routines/RoutinesForTasks.kt:73` `PA:routines/RoutinesForTasks.kt:99` | RouteRecorder 和 Replayer 带分歧与确认状态。 `MC:replay/RouteRecorder.kt:17` `MC:replay/Replayer.kt:32` | 地图生成的 macro 为核心路径。 `F:README.md:103` `F:phoneagent/core/agent.py:915` | 有动作/树的诊断流程，未见 APK 内自动学可复用路线。 `R:agent-test-flows/release-checklist.md:26` | 搬带断言的 route replay，按 App 版本、标签、窗口与 effect 识别偏离，偏离即退出已录路线。 ROUTE01。 |
| 跨 App 与队列 | 有批准 App 集合、staged run、queue 与余额联动接口；微信/跨 App 的非测试收件场景未证实。 `PA:crossapp/CrossAppGate.kt:17` `PA:crossapp/StagedCrossAppRun.kt:218` `PA:EngineSession.kt:1276` | loop 支持 task stages，后台交互与改口。 `MC:agent/AgentLoop.kt:189` `M:README.md:99` | 跨 App 携带 context 是产品能力。 `F:README.md:92` `F:phoneagent/core/agent.py:1092` | 多 app 状态/launch 类型接口，编排由控制端完成。 `RA:api/ApiHandler.kt:782` `RA:taskprompt/PortalTaskLaunchCoordinator.kt:20` | Mika stages 和历史桥接到现有允许集，slot 去重与发送门保持宿主裁决。 CROSS01、QUEUE01。 |
| 定时、条件触发、计划编辑 | 有创建/编辑/列表和 TriggerRuntime，重启、错过窗口、条件合规尚需设备验。 `PU:ui/SchedulesPage.kt:70` `PU:ui/SchedulesPage.kt:87` `PA:trigger/TriggerRuntime.kt:520` | 用户可以设置提醒/条件，编辑器和 workflow 已有。 `M:README.md:98` `MA:ui/PlanEditorDialog.kt:102` | APK 活跃任务/后台执行；所读入口未见对应计划编辑器。 `FA:AgentService.kt:80` `F:android-app/README.md:64` | 有 triggers/通知与外部事件测试；未见本地会话计划编辑器。 `R:agent-test-flows/triggers-and-notifications.md:1` | 保留本地计划库，借 Mika 重启与计划交互；无人在场的需批准任务暂停/跳过。 SCHED01。 |
| 多步工作流、暂停与人工续步 | 有跨 App 与复用路线，未见等价的多任务 workflow 编辑、暂停与核对界面。 `PA:routines/RoutinesForTasks.kt:73` `PA:crossapp/StagedCrossAppRun.kt:218` | WorkflowStore 按 attempt 生成、领取、暂停、恢复与人工确认。 `MA:workflow/WorkflowStore.kt:38` `MA:workflow/WorkflowStore.kt:138` | PhoneGo macro 内连续动作，未见等价工作流编辑。 `F:phoneagent/core/agent.py:915` | 控制服务的 task endpoint，未见端上 step store。 `RA:taskprompt/PortalTaskLaunchCoordinator.kt:20` | 拆独立后续批，搬 workflow 状态模型并接宿主 checkpoint。 FLOW01（扩展用例）。 |
| 模型配置、路由与思考档 | 有多 provider 及兼容策略、三档 effort，运行配置页和故障切换需闭环。 `PL:model/ProviderFailover.kt:24` `PL:model/ThinkingDepth.kt:3` `PL:llm/ProviderClients.kt:67` | 提供方模型目录、角色路由、协议能力与账户入口。 `MC:model/ModelCatalog.kt:153` `MC:agent/ModelRouter.kt:27` `M:README.md:128` | 安卓 UI 有 provider base/model/vision/step。 `F:README.md:158` `F:phoneagent/server.py:933` | 云控制配置入口，模型设置在相关产品/控制端。 `R:agent-test-flows/task-start-and-cloud.md:13` | 现有安全存储与 UI 保留，搬能力选择和健康测试。账户登录作为独立范围决策。 MODEL01、TIME01。 |
| 可追踪的证据、调试可见性与核对 | 有 debug trace、耗时和 Grounding。静态搜索仅见 `onObserved` 定义与 override，未看到当前生产 loop 把真实 screen 证据喂给它的调用点；不能宣传已核对。 `PA:ModelTrace.kt:20` `PA:display/RunObserver.kt:47` `PE:engine/Grounding.kt:36` | RunEvent 同时记录 model/tool/observation/source，Grounding 与独立核查分工。 `MC:record/RunEvent.kt:61` `MC:record/RunEvent.kt:152` `MC:verify/Grounding.kt:19` | task 状态可见 steps/frames，研究工具有 JSON recorder。 `F:phoneagent/server.py:9` `F:recorder/json_recoder.py:28` | 有 snapshots、release logs 和 run-context 指南。 `RA:api/ApiHandler.kt:274` `R:agent-test-flows/README.md:9` | 搬 Mika 的 observation/tool evidence 关联，保留喵办确定性数字/单位回归与 debug 文件。 EVID01、JD01。 |
| 录制回放与 eval 题库 | 有 ReplayDisplayPlanner、离线测试与证据文档，尚无对应的真实 TaskService 题库覆盖。 `PA:ReplayDisplayPlanner.kt:19` `P:loop/specs/TEST-FLOW.md:9` | 128 题，独立调优/保留池，androidTest 走 TaskService。 `M:eval/README.md:4` `M:eval/README.md:22` | `eval.py` 与 evaluation 研究评测，以及 Android 夹具；二者不自动证明 APK 主路径成功。 `F:eval.py:34` `F:evaluation/evaluation.py:60` | 设备发布流程与窗口 instrumentation tests，文档流程分活设备/云入口。 `R:agent-test-flows/README.md:3` `R:app/src/androidTest/java/com/mobilerun/portal/core/AccessibilityTreeBuilderInstrumentedTest.kt:17` | 搬题库 schema、runner 和历史对照，不用证据题训练同一轮。 EVAL01。 |
| 语音输入、通话与听回读 | 有分开的语音输入和通话、系统验证门，真机音频/打断与问答待验。 `PU:ui/VoiceBar.kt:1` `PU:voice/RealCallController.kt:36` `P:voice/src/main/java/dev/pocketagent/voice/VoiceConversation.kt:148` | 按住说、编辑后发支持系统/提供方，文档没有承诺喵办式双工通话。 `M:README.md:100` `MA:voice/SpeechSession.kt:1` | 以文字任务/后台为主，APK 文档入口未证实独立双工语音。 `F:README.md:172` `F:android-app/README.md:12` | 音频采集权限与云控制设备能力，非语音聊天。 `RA:ui/DeviceAudioPermissionPrompt.kt:1` `R:README.md:26` | 保留喵办两入口，参考 Poki 通话可见性与 Mika dictation。 VOICE01。 |
| 通知、前台服务及锁屏状态 | 有任务通知、配对与定时通知，持久队列、终态、点击去重和锁屏边界待验。 `PU:TaskNotifier.kt:27` `PA:AgentRunService.kt:105` `PA:trigger/TriggerRuntime.kt:520` | 配对与问题提示、用户任务续办。 `MA:cap/phone/setup/PairingNotifier.kt:28` `M:docs/setup-guide.md:130` | pairing、agent 与 capsule 有通知。 `FA:AgentService.kt:80` `FA:CapsuleService.kt:86` | 本地运行通知、通知事件流与云任务推送。 `R:README.md:61` `R:README.md:73` `RA:taskprompt/TaskPromptNotificationManager.kt:16` | app 私有事件到 Android 通知，显示失败原因/入口；Poki 式优先级和终态停留。 NOT01。 |
| 首次设置、权限、自检与断线修复 | 有 Welcome、Readiness、PairingPage，已配对和已连上有区别。带原地恢复的系统自检还不够完整。 `PU:ui/Setup.kt:70` `PU:ui/Setup.kt:344` `PU:ui/VdPages.kt:153` | 配对后 helper 在用户同意下恢复无线调试/无障碍，自检和失败定位。 `M:docs/setup-guide.md:83` `M:docs/setup-guide.md:241` `MA:selfcheck/AndroidSelfCheck.kt:104` | 按 mDNS/配对、无障碍、配置模型的路径上设备。 `F:android-app/README.md:53` `FA:PairingService.kt:37` | 权限设定、连接、自检运行文档。 `R:README.md:37` `R:agent-test-flows/install-permissions-and-setup.md:1` | 搬自检任务与断点引导；不用静态打勾替代实际连接、采集和执行的检查。 SET01。 |
| 看当前屏幕、查看小窗和主动接手 | 有 live window/overlay 和显式接管；用户当前主屏分享、后台/锁屏策略待独立验收。 `PU:ui/LiveWindow.kt:227` `PU:LiveOverlay.kt:55` `PA:EngineSession.kt:1027` | 胶囊发送当前画面、屏幕保留与状态。 `M:README.md:97` `MA:capsule/CapsuleCardModel.kt:57` | virtual free、主屏接管、finish 释放。 `F:README.md:93` `F:phoneagent/core/agent.py:670` | Overlay 可视树与媒体投影，WebRTC 有设备测试。 `RA:service/MobilerunAccessibilityService.kt:544` `R:agent-test-flows/streaming-webrtc.md:1` | 保留喵办小窗，当前主屏上传需单独分享授权；显示与上传按不同权限验。 OBS01、UI01、VD02。 |
| 扩展入口、桌面调用、浏览器与文件 | 当前产品是单 APK、本机任务与附件；外部设备控制和文件执行的完整入口未证实。 `P:appui/build.gradle.kts:23` `PU:ui/Composer.kt:108` | 自带 browser/sandbox、桌面 MCP、语音等独有入口。 `M:README.md:95` `M:README.md:101` | 研究/安卓一体，同时有端内 web bridge 和离线 map。 `F:android-app/README.md:18` `F:README.md:298` | 设备控制桥含 HTTP/WS/CP 和云外接，可作为对照基础设施。 `R:README.md:53` `R:README.md:78` | 浏览器与用户批准的文件工作列后续。外部控制服务、系统后台桥、沙箱及账号接入逐项评估，完整范围冻结前不得默认为已完成。 WEB01、FILE01、EXT01。 |

### 1.3 Poki 交互对照

| 面 | 源码和行为 | 喵办验收 |
| --- | --- | --- |
| 模型问题、审批、接管 | `I:Chat/TaskCard.swift:400` 是真实行动审批的独立卡，有问题、超时和按钮；`I:Chat/ChatView.swift:245` 接入当前 approval。具体的多选提问协议直接借 Mika `MC:general/OutcomeTools.kt:51`。Poki `I:Sessions/AskPoki.swift:44` 是跨会话调用，不能拿它当成本次 waitKey 实现。 | 模型问题一个气泡，一组候选或自由输入。一张独立授权卡显示具体动作、应用/目标、影响、剩余时间与批准方式，支持取消和过期；等待同一 run。 |
| 任务流与实时活动 | `I:Activity/ActivityController.swift:157` 记录步骤结果，`I:Activity/ActivityController.swift:255` 决定活动转换。步骤推进和是否应打断用户分别建模。 | 一份计划、每次模型工具和执行结果、能收起的思考流、可跟随也可留在用户正在看的历史位置；主页、锁屏通知、胶囊显示同一 runId。 |
| 对话历史、证据、通话 | `I:History/HistoryStore.swift:144` 捕获历史信息，`I:History/HistoryStore.swift:186` 管保留；`I:Voice/VoiceView.swift:5` 是独立语音入口。 | 语音输入和会话各保留，实时字幕与 UI 状态可观察，敏感权限及导出先获得明确选择；历史删除和调试数据隔离。 |

## 2. 派工

**OMP 最多四并发，每任务独立 worktree。** F4 由 Codex 做，设备、集成和收尾由主控做。派发时附此前缀：「仅改所列文件与测试。设 `ANDROID_HOME=/Users/cc/Library/Android/sdk`，执行 `./gradlew <targets> -Pmiodo.unseeded --offline`。用假模型；`loop/evidence/<任务号>/` 存命令、日志及 JUnit/变异。」用例见 [TEST-FLOW](TEST-FLOW.md) 与草案 §5。

- **F0 主控。** 执行 §3，交两轮 JD01/VD01、同窗 raw→filtered→prompt 和京东四根因红灯。
- **F1 OMP（MIKA-01）。** 固定上游循环、资源、依赖和许可。改 `mika-loop-core/`、模块接线、`NOTICE`。`:mika-loop-core:test`。FLOW-01/02，回放、Ask、prompt tests 过。
- **F2 OMP。** 修观察缺 ref，三段同窗对齐。改 `M0cService.kt`、`display/TextScreenFallback.kt`、`vision/` 和观察适配。`:m0c-lib:testDebugUnitTest :agent:testDebugUnitTest`。TREE01/OBS01、JD01 树/无图红灯；错屏、过期零送图和提交。
- **F3 OMP。** 钉目标和上一轮问答；错误按 callId 入回参；接有效输出计时和 trace 证据。改 `llm/`、`ConversationHistory.kt`、`ModelTrace.kt` 与模型适配。`:mika-loop-core:test :agent:testDebugUnitTest`。JD01 目标/空参数、TIME01/HIST01/EVID01。
- **F4 Codex。** 状态投影、计划、思考、工具结果、追问/批准。改 `appui/.../ui/{Chat,TaskCard,OwnerCard}.kt`。`:appui:testDebugUnitTest`。UI01/ASK01，同 wait 消费选项或输入，气泡只出模型原话。
- **F5 OMP 实现、主控并接。** 改 `EngineSession.kt`、`DisplayRun.kt` 及单一工具适配，沿用 DispatchGate、Stop、SendLedger。`:m0c-core:test :agent:testDebugUnitTest`。SAFE01/STOP01/CROSS01，错 epoch 零提交，未知先核对。
- **F6a OMP。** 首启、断连、通知。改 `Setup.kt`、`VdPages.kt`、`TaskNotifier.kt`。`:appui:testDebugUnitTest :m0c-lib:testDebugUnitTest`。SET01/NOT01，过期通知零批准。
- **F6b OMP。** 记忆、知识、路线。改 `agent/.../{memory,knowledge,routines}/`。`:agent:testDebugUnitTest :m0c-core:test`。MEM01/SKILL01/ROUTE01，删除有效、漂移退出。
- **F6c OMP。** 定时、队列、语音。改 `TriggerRuntime.kt`、`agent/.../queue/`、`RealCallController.kt`。`:agent:testDebugUnitTest :appui:testDebugUnitTest :voice:testDebugUnitTest`。SCHED01/QUEUE01/VOICE01，重启不重放。
- **F7 主控。** TEST-FLOW 五模块、assemble、FLOW-03；核对 eval 分池、vivo 证据。核心五例与 SAFE01 全过才切默认。
- **F8 OMP，获批后逐项派。** WEB01/FILE01/FLOW01/EXT01 对应网页、文件、工作流、外部桥。按获批项仅改 `agent/{web,files,workflow,ext}/` 中对应新模块、UI 入口和测试。`:agent:testDebugUnitTest :appui:testDebugUnitTest`。交入口、权限和恢复证据。

```mermaid
flowchart LR
 F0 --> F2 --> F5 --> F7 --> F8
 F1 --> F2
 F1 --> F3 --> F5
 F4 --> F5
 F6 --> F7
```

## 3. D0 主控清单

**待 tt 分别批准** 原版临时安装、填 key 与只读模型用量。逐装逐卸。主控亲填测试凭据，输入停录；先做桌面校验。

1. 取 Mika [v0.1.49](https://github.com/wangzan101/Mika/releases/tag/v0.1.49) 的 `Mika-v0.1.49-arm64.apk`，SHA-256 `3d593b31c39bfe2b729d45d13fb7360c253edab9217c1f9dc16e27c97ef4630a`。PhoneGo [0.4.2 预发布](https://github.com/HKUDS/PhoneGo/releases/tag/phonego-v0.4.2) 的 `PhoneGo-0.4.2-arm64.apk`，SHA-256 `81be9339552c1757453b6f1733f2e1961894f2ac55832d8b6404ff4144ad0d54`（另比 release `.sha256`）。二进制和读源码 pin 各自登记。
2. `shasum -a 256 "$apk"`、`apksigner verify --verbose --print-certs "$apk"`、`apkanalyzer manifest application-id "$apk"` 和 `apkanalyzer manifest version-name "$apk"`。包名预期 `com.wangzan101.mika`、`com.phoneagent.app`。证书与可信旧版或发布方指纹比；没独立指纹把风险交 tt，任何不一致停。存资产、证书、版本和输出到 `D0/<app>/provenance.txt`。 [apksigner](https://developer.android.com/tools/apksigner)
3. vivo 记录系统、京东、喵办配对/系统开关，确认 stock 包原先均无，有则停。按向导配对、授权无障碍，Mika 自检；获批后填同等模型。存 display 状态和 `setup.png`、`selfcheck.txt`、manifest；不存配对码和 key。
4. 各版两轮冷启动 JD01/VD01。JD01 发「在京东查一下价格」，收到澄清只回 `m6mini`；VD01 在 Auto/全虚拟读 Settings 版本。与喵办同条件，逐例存用时/结果、`model-trace.jsonl` 或原版事件、同窗树、`logcat.txt`、前中后截图。缺 trace 记缺，配对失败或需主屏记阻塞原因。
5. Stop，撤销临时 key 和该 App 权限，只卸临时包，恢复初始开关/配对。原喵办读 Settings 复验，存 `restore.txt`、截图、`results.md`。恢复失败交主控，不动喵办数据。

## 4. 视觉

当前路由 `deepseek-v4.1-flash-eco` 的 `image_url` **待验证**。公开清单确认 Eco 可选，三次历史零图只证明没发图。喵办 `VisionAccess.kt:57` 按 preset 准入；Custom 附件路与屏幕视觉分开。Mika 主模型须工具调用，视觉可独立、初装默认关闭，light 默认主模型。 [OpenDesign API](https://open-design.ai/help/cloud-api/) · [模型目录](https://go.open-design.ai/models/) · [Mika 模型能力](https://github.com/wangzan101/Mika/blob/6408516c6639e474fbd9953be4c4bf7f0e21b763/docs/models.en.md)

tt 批准后，主控同端点/模型发一条文字对照及两张 240×160 合成 PNG，互换色块位置。Chat Completions 同一问，content 使用 `type=image_url`、`image_url.url=data:image/png;base64,…`。两图答案各须匹配。明确拒绝记 unsupported；401/429/超时 BLOCKED，200 答错或复读未确认。key 从本机安全存储读，命令和日志无 key/头/图，存模型、HTTP 状态、耗时、fixture 哈希和结果。

Eco 未通过，文本/工具保留 Eco，视觉单独选 OpenDesign **DeepSeek V4 Flash Vision Exp**。从账号清单取 ID，双图过才接入独立 `VisionAccess` profile，失败走同窗 OCR 或交还。真图另获授权，绑定 display/lease/window/stamp，坐标仍过动作门。

## 5. 范围账本，待 tt 拍板

| 项 | 参考 | 人日 | 建议 |
| --- | --- | ---: | --- |
| 浏览器、登录态与来源 | Mika README:95、PhoneGo Android README:18 | 3–5 | 下一版，先稳原生读屏。 |
| 附件阅读 / 文件沙箱 | Mika README:101、Portal release-checklist:26 | 2–3 / 5–8 | 附件本版必须；沙箱下一版，另验授权。 |
| Mika 账户登录和目录 | Mika README:128 | 3–5 | 下一版，先使用已有 provider 设置。 |
| 跨端控制 HTTP/WS/MCP | Portal README:53、Mika README:102 | 5–8 | 不纳入本机产品范围。 |
| 工作流编辑与暂停续办 | Mika WorkflowStore.kt:38 | 4–6 | 下一版，先验 Stop/恢复。 |
| 手动建图或教学 | PhoneGo app_map.py:157、Mika Replayer.kt:44 | 4–6 | 下一版，本版先验路线漂移退出。 |
| 缺树视觉、观察证据与 eval | Mika VisionTools.kt:70、EvalRunTest.kt:313、Portal TreeBuilder:121 | 3–5 | 本版必须，JD01 的验收条件。 |
| Root、任意脚本/外部文件桥 | Mika setup-guide:221、Portal release-checklist:26 | 6–10 | 不纳入，保留受控输入。 |

## 6. D0–D10 里程碑

D0 **tt 手机及批准**、同机对照；D1 锁 F1 与 holdout，派 F2/F3，Codex 开 F4；D2 固定接口与四红灯；D3 fake 闭环；D4 接 F4/F5，按空闲 slot 启 F6；D5 **tt 手机**做只读 smoke；D6 安全故障矩阵与 F6 回放；D7 **tt 手机**做候选核心；D8 验回退、SET/SCHED/VOICE；D9 锁候选、复核证据；D10 **tt 手机及发布决策**，F7 结案。F8 随账本。

Pre-mortem（35/25/20/15/5）看同窗 ref、目标/callId、配对/锁屏假绿、缺入口、依赖/许可。红队六项为短回复加错误、双屏异数、过期批准重启、无图无地图/语音降级、holdout 假终态、删除/拒绝/附件与 provider 错误。设备和探针待批。
