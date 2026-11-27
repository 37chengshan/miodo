# 喵办完整规划草案

**推荐 A+，保留 MIKA-01，先验证设备观察，再把 Mika 的循环作为整段接入。** A+ 的产品基线是喵办的 Android 宿主，模型回合、上下文、工具回参与 eval 成套复用 Mika；树采集同时试 Mika 的语义处理和 Portal 的诊断遍历；PhoneGo 提供虚拟屏边界、已知路线与视觉降级的对照。B 整体 fork Mika 的成本比初判低，值得在第一天做原版 APK 对照。两条路线用同一台 vivo、同一个证据标准决策。

## 1. 把「完整」变成可关闭的清单

完工要求覆盖三个 Android 参考在**手机操作产品**上共享的能力，并逐项审议各自的独有能力。表中的「有」指当前固定提交有入口和实现，设备通过另记。至少要有明确入口、真实执行或明确降级、可解释的 UI 结果及可重放证据。Portal 的外部控制传输与 PhoneGo 的训练/研究脚本另列为基础设施选择；Mika 的浏览器、文件、技能、工作流等面向用户的功能也在清单，逐项给出阶段或待 tt 明确裁定的产品范围。冻结完整范围后才能用「完整」命名交付，第一阶段的核心候选通过只开放测试。

| 基线 | 固定版本与作用 |
| --- | --- |
| 喵办 | `/Users/cc/orca/workspaces/pocket-agent/miodo-plus-menu` @ `788cee9a4078b4d73558bf3a530e65d73484fe0a`。AGPL，单 APK，targetSdk 36。 |
| Mika | `/Users/cc/code/esp32/refs/mika` @ `6408516c6639e474fbd9953be4c4bf7f0e21b763`，Apache-2.0。完整 Kotlin Android App，minSdk 29、targetSdk 35。 |
| PhoneGo | `/Users/cc/code/esp32/refs/phonego` @ `fd08dc8b43e9857f02ba429c9aeb5a2150f9451e`，MIT。Android 壳 + Chaquopy 手机端 agent + helper，minSdk/targetSdk 34。 |
| Mobilerun Portal | `/Users/cc/code/esp32/refs/mobilerun-portal` @ `49d92110ed9faeaad4c8f65b681c4a3012b1de25`，AGPL。Android 采集和操作端，289 个 Kotlin 文件（含 app 测试源码）、有本地/云端桥，minSdk 26、targetSdk 34。 |
| Poki iOS | `/Users/cc/code/esp32/refs/poki-latest` @ `1d27f30698d434d0170df49aef1e54029ecc6fdf`，AGPL。仅交互参考，设备能力列使用三个 Android 项目。旧 REF-MATRIX 的 Poki 工作副本记录和部分喵办工具状态已过时。 |

下表引用是 `根:相对文件:行号`。根与上表 checkout 对应。

| 引用根 | 在 checkout 下的目录 |
| --- | --- |
| P | 喵办仓库根 |
| PA | `agent/src/main/java/dev/pocketagent/agent` |
| PL | `agent/src/main/java/dev/pocketagent` |
| PU | `appui/src/main/java/dev/pocketagent/appui` |
| PE | `m0c-core/src/main/kotlin/dev/pocketagent` |
| PD | `m0c-lib/src/main/java/dev/pocketagent/m0c` |
| M | Mika 仓库根 |
| MC | `core/src/main/kotlin/com/wangzan101/mika/core` |
| MA | `app/src/main/java/com/wangzan101/mika` |
| F | PhoneGo 仓库根 |
| FA | `android-app/app/src/main/java/com/phoneagent/app` |
| R | Portal 仓库根 |
| RA | `app/src/main/java/com/mobilerun/portal` |
| I | Poki 的 `native/ios-app/Poki` |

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

**对照需修正的三处名词。** PhoneGo 根 `agent/` 主要是模型包装，实际 APK 同步 `phoneagent/`，见 `F:android-app/sync-python.sh:13`；`app_data` 是 Pi Music 等评测准备数据，产品地图 schema 与同步路径在 `F:phoneagent/core/app_map.py:157`、`F:android-app/sync-maps.sh:12`。该固定 checkout 的地图 YAML 数量为 0，不能预设 JD01 有可直接跑的 bundled map。Mika 与喵办、PhoneGo 都可以单 APK；差别在系统接线、兼容修复及体验。Portal 的设备接口丰富，云任务入口并不提供一个可从本仓整套搬出的本地模型循环。

### 1.3 Poki 交互对照

| 面 | 源码和行为 | 喵办验收 |
| --- | --- | --- |
| 模型问题、审批、接管 | `I:Chat/TaskCard.swift:400` 是真实行动审批的独立卡，有问题、超时和按钮；`I:Chat/ChatView.swift:245` 接入当前 approval。具体的多选提问协议直接借 Mika `MC:general/OutcomeTools.kt:51`。Poki `I:Sessions/AskPoki.swift:44` 是跨会话调用，不能拿它当成本次 waitKey 实现。 | 模型问题一个气泡，一组候选或自由输入。一张独立授权卡显示具体动作、应用/目标、影响、剩余时间与批准方式，支持取消和过期；等待同一 run。 |
| 任务流与实时活动 | `I:Activity/ActivityController.swift:157` 记录步骤结果，`I:Activity/ActivityController.swift:255` 决定活动转换。步骤推进和是否应打断用户分别建模。 | 一份计划、每次模型工具和执行结果、能收起的思考流、可跟随也可留在用户正在看的历史位置；主页、锁屏通知、胶囊显示同一 runId。 |
| 对话历史、证据、通话 | `I:History/HistoryStore.swift:144` 捕获历史信息，`I:History/HistoryStore.swift:186` 管保留；`I:Voice/VoiceView.swift:5` 是独立语音入口。 | 语音输入和会话各保留，实时字幕与 UI 状态可观察，敏感权限及导出先获得明确选择；历史删除和调试数据隔离。 |

## 2. 设备证据与最便宜的判别实验

### 当前事实

- 现存 vivo 归档是 `bceebc46` 的早期跑次，不是 `788cee9a` 或 Mika 的验收。独立解析 trace，屏幕轮次依次是归档第 3、4、5 行。第 3 行 user 以 `m6mini` 起头，system 有京东知识，树只有不可点的「搜索栏」线索，reply 选择 wait；reasoning 明确说搜索栏没有 ref。第 4 行返回 `swipe({})`，第 5 行返回 ask_user。三个屏幕请求图片数均为 0。第 4 行耗时 17,022 ms，首字约 3,168 ms，这一行本身并未在 trace 标为 Timeout。原日志另报超时，时间线需要用 runId 和 attempt 对齐，不能据这 5 行归因给 provider。
- 主屏 XML 有可点的搜索按钮，也存在带建议词「可口可乐330ml24瓶」的子树，其上两层容器不可点、更外层 ViewGroup 可点。XML 和模型看见的虚拟屏是不同 display。当前证据支持「送模树少目标」，还无法区分虚拟窗口本身缺节点、可见性变化、遍历裁剪和后续聚合裁剪。
- 喵办检查节点 `isVisibleToUser` 并要求输出节点有资源 ID、文本或编辑角色；Mika 也使用 `isVisibleToUser`，但可见的 interactive 节点即使没有名字也能入表。Portal 的完整树遍历可保留属性和子树，overlay 条件偏向屏幕相交与尺寸；须区分诊断可见、几何可执行和宿主批准。三个判据在京东故障处不能合并。 `PD:M0cService.kt:839` `MA:cap/phone/a11y/ScreenReader.kt:79` `RA:service/MobilerunAccessibilityService.kt:763`
- Mika 的同构是 `无线调试／ADB shell → 内置 helper → 无障碍／后台屏`，root 为替代启动路径。重启自动恢复有开关与设备前提，不等于每台 vivo 都可恢复。原版默认询问付款，但仍允许其余若干对外动作自动执行，因此 stock 体验比较仅用只读任务。 `M:docs/setup-guide.md:10` `M:docs/setup-guide.md:198` `M:docs/setup-guide.md:221` `M:docs/setup-guide.md:241` `M:docs/modes.md:9`
- Mika eval 目录递归计数 128。read 43、write 11、irreversible 9、impossible 8、barrier 5、web 22、memory 10、skills 20。tune 87、holdout 41。题目数量和运行路径已核对，固定 vivo 上的兼容性、通过率本轮暂无。 `M:eval/README.md:22` `M:app/src/androidTest/java/com/wangzan101/mika/eval/EvalRunTest.kt:313`

### 第一天并行做三组观察

1. **原版对照。** 协调端有设备操作与实际模型授权时，用签名和版本可辨认的 Mika 原版 APK，先跑自己的兼容性自检，再对 JD01、VD01 做两轮冷启动。喵办用同样的 App 版本、测试账号条件、联网/前后台条件、同类模型/能力与原始目标对照。先记录是否能保持虚拟屏、runId、首个可点击搜索候选和可核对结果。若原版不可安装、权限卡住或模型配置不可比，单独记 BLOCKED，原版失败不能直接给出 A+ 胜负。
2. **同一虚拟窗口的只读差分。** 由当前宿主在 JD 失败画面保留一次原始窗口候选，然后用喵办现有 collector、Mika 语义和 Portal full-tree 规则在同一份 fixture 上构造三份显示。记录 display/lease/window/stamp、节点路径、role、原始标识、parent/child、可见状态、bounds、裁掉原因、模型可点 ref 的映射。开/关 filter 只影响诊断输出。条件满足且得到同窗口 fresh 候选时才进入动作测试。若原始窗口都缺目标，先看 window/launch/focus 与保护域，再走 local OCR 或授权截图，以免改错 reducer。
3. **把四个根因各做成红灯 fixture。** 目标压掉、节点不可点、`swipe({})` 参数错误、图像不可用是四种不同输入。fixture 分别断言有固定目标和相关上一轮问答；同窗有见到的 ref 或受控降级；异常只作为对应 callId 的 tool result、零提交且下一轮继续搜索；缺树时明确处理 OCR/图像许可和无可执行目标。只跑这四个红灯即可淘汰「换个 prompt 就会好」的解释。

## 3. 路线、两周成本与证伪

估算以两周内有一台可重复试验的 vivo、两到三个独立 worker、主控可串行集成、已有 MIKA-01 成果可接手为前提。人日是总工作量，概率是审查判断区间。表里「过关」定义为第 10 个工作日候选通过 JD01、VD01、ASK01、TIME01、UI01 及离线 SAFE01，设备模型条件一致。该过关不包括全量长尾能力。

| 路线 | 成本及两周可交付 | vivo 核心过关预估 | 最便宜的证伪与停线条件 |
| --- | --- | --- | --- |
| **A+，推荐。喵办宿主 + Mika 完整循环 + 观察层实证迁移** | 约 12–18 人日。保留 target 36、已有 API 37 helper 修补、Compose 喵办、通话、配置和审批。候选同时有真实 JD01、稳定基础读屏工具与可复查轨迹，后续才扩记忆、文件和工作流。 | 60–75% | 一天内，在一份 JD01 的合成 fixture 和一个假 `DispatchGate` 上让 Mika 请求→工具→结果闭环。如果关键工具只能绕过现有宿主 gate 才能接入、且一天内无清晰适配接口，暂停整合，保留已过的 MIKA-01 和测试证据。若现有 collector 缺根且原版 Mika 能取得候选，优先前移设备适配。 |
| **B，整份 fork Mika App** | 约 16–25 人日。可直接继承设置引导、完整循环、eval、工作流、记忆；两周可能交付一个「Mika 原生能力 + 喵办皮肤」候选。数据迁移、包名/签名、权限组件、API 37 helper、通话和审批语义是主要成本。Mika 也已是单 APK，所以不因单包要求加一层。 | 40–60%，若原版两轮 JD01/VD01 与自检全过且审批桥通过，可上调至 65–80% | 先安装已核验的 Mika 原版，在同台 vivo 做 JD01/VD01 和兼容性自检。若两个只读用例经配对后仍需要主屏或无可点目标，而 A+ 的同窗修复已通过，B 的短期优势基本消失。即使原版通过，还须做最小宿主批准/Stop 桥。如果无法替换原策略及保留数据，B 只适合作功能参考。 |
| **C，Mika core + PhoneGo 设备语义** | 约 15–24 人日。PhoneGo 的 launch grace、singleTask、输入降级、地图/VLM 有价值；两周可交专用观察/设备适配样机和有限路由。直接拉 Chaquopy 双栈会再增维护与 APK 成本。 | 35–55% | 给同一个「点建议搜索词→输入」fixture 加一次假设备事件，证明 PhoneGo display/输入语义能保留租约、状态与授权。参照 `F:phoneagent/devices/virtual.py:391`。若要换整个 helper 才能达标，且会失去已通过的 API 37/同屏行为，切回 A+ 只搬策略。 |
| **D，用 Portal 的读屏层，复用喵办/Mika 上层** | 约 11–18 人日，前提是只读遍历可抽离，先得高质量观测候选。完整 Portal 宿主会引入第二套权限/外部控制接口，另算。 | 45–65% | 用同帧快照运行纯 collector，检查是否恢复京东候选和点击状态，保护窗口和主屏信息在目标虚拟屏 run 中出现次数必须为 0。若核心效果依赖 `rootInActiveWindow` 与主屏截图、无法限定 display，停止替换，只保留诊断算法。 `RA:core/AccessibilityRootResolver.kt:25` `RA:service/AccessibilityScreenshotApi30.kt:24` |
| **E，以 PhoneGo APK/agent 为底** | 约 18–28 人日。可继承 map-first、视觉降级和 Android 壳；两周主要得 Android 壳视图和读屏路线基线。上游地图在源码快照是否可构建、Python 发布包、审批与 UI 迁移是额外工作。 | 25–45% | 先做一次现成 PhoneGo APK 的只读自检与两条 JD01/VD01，对比是否具备计划目标/上下文和有效 ref。再用固定 checkout 从既有资产验证最少一个 map 的来源、版本与运行。若目标 map 缺失且需要在线重新探索，或 Python 宿主在同屏和审核的接入代价超过 A+，不将 PhoneGo 作为底座。 `F:android-app/README.md:23` `F:android-app/sync-maps.sh:47` |

**我会让正在做的 MIKA-01 继续。** 它的目标是锁 version 的可编译循环和离线契约，A+、B 都会用到，也能当对照基线。本轮保留现有工作，先不给它承接整个 Android 宿主。只有当原版 B 的设备结果稳胜、宿主审批桥和数据迁移都在短实验通过时，再选 B 的应用入口。既有可保值资产具体是 Android 17 helper 的兼容处理（`P:m0c-lib/src/main/helper/com/pocketagent/helper/Main.java:176`）、获批的目标/结果裁决和确认组件、喵办 Compose 状态、通话组件，以及已回归的数字解析。Mika 也有 Grounding 和独立核查，所以不把「喵办有、Mika 没有」作为判断；保留当前局部回归证据，在真实观察链合流后再比较核对率、误核对与成本。

该文件有 API 37 适配的代码证据，代表特定接口已考虑，不能外推焦点、接管、显示保持等全域都已通过。

## 4. 模块接线与共同不变量

主控只保留一个任务运行入口。用户界面、通知、计划、语音传同一个 `TaskEnvelope`，含明确 owner intent、原话、必要历史、附件、app scope、模式和 run/epoch。Mika 独立模块拥有工具策略、记录和下一轮历史，多个外部入口无需理解其内部提示词。宿主 adapter 只向它提供三个能力接口，不把生产审批拆到每个工具里。

| 接口 | 一处事实源与可以测试的行为 |
| --- | --- |
| `observe(scope)` | 读阶段产出带 window/lease/stamp、geometry、source 的 Observation。原始树用于诊断，送模表只露可用字段，旧 ref 必须在当前 scope 重建。获得授权的 vision bbox 指回该 observation。 |
| `submit(call, observation)` | 仍过本项目的 DispatchGate 和 owner 提交确认。tool schema 拒绝明确，无效目标零输入。成功必须有观察回读、收据或可解释的效果。未知进入 reconciliation。任务 UI 和下一轮用同一个 typed outcome。 |
| `waitForOwner(request)` | 追问、需验证、实际审批是三类结果，bind 当前 run/epoch/waitId/target。提前取消、过期、多端重复点击、锁屏或跨 display 时无不当提交。恢复不把历史批准当本轮批准。 |

控制层的单可执行路径需要先覆盖 Stop 后无排队追加、已在途的一次动作状态可解释、无线失联收尾，之后才接批量/路线 replay。把 permissions、照片共享许可和调试导出权限分开。保留上游 LICENSE/NOTICE 与迁移清单标明文件、上游提交、变动和分发范围。Mika App 或 Portal App 内的第三方组件、媒体、子工具不随父许可自动移植，PhoneGo 的 Pi Music 素材不进入产线包。Poki 只借交互行为，Android 重新落 Compose 与权限语义。

## 5. 实施顺序与可派发验收

两周先交一个**可试用的核心候选**和全能力账本。完整版只有所有纳入范围的条目关闭才可以验收。下表的 FLOW-01/02/03 与 JD01/VD01/ASK01/TIME01/UI01 直接引用 [TEST-FLOW.md](TEST-FLOW.md)。表后新编号是提议的新增用例，均沿用同一个 evidence 目录与判据格式。当前草案阶段不改 TEST-FLOW。

| 阶段 / 可派工 | 依赖 | 文件与接线交付 | TEST-FLOW 通过条件 |
| --- | --- | --- | --- |
| **D0–D1 F0 / 设备基线** | 无；主控持设备权限 | 固定 `788cee9a`、trace 基线、Mika stock。登记 App 版本、模型 ID/能力、设备来源。保存两个配对只读复现和同窗原始节点 fixture。 | FLOW-03 + JD01/VD01。能定位目标丢失、节点在哪层丢、参数错误之后的下一轮、有无视觉。任一原始证据缺失记 BLOCKED，不能当成功。 |
| **D0–D2 F1 / 上游可编译模块** | 现有 MIKA-01 | 锁上游复制清单和 `mika-loop-core`；跑 upstream 回放、输入、prompt tests。主任审版本、许可证、复制差异与默认注册工具集合。 | FLOW-01/02、SAFE01。离线可编译，从 fake model 得到完整工具结果链；产品入口保持当前实现。 |
| **D1–D4 F2 / 观察层与输入端口** | F0 fixture；适配可在 F1 并行 | `M0cService.collectElements` 三路记录 fixture；Mika `ScreenReader` 的 hint/editable/anonymous interactive 分类放在宿主 observation adapter，Portal full-tree 父子保留做第二证据源；`TextScreenFallback` / `VisionFallback` 转 typed 能力。 | FLOW-01/02 加 JD01/VD01、TREE01、OBS01、SAFE01。回放树失败后能说明原因，受保护或过期观察向模型或执行器传出内容/提交数为 0。 |
| **D1–D4 F3 / 模型、历史与证据** | F1；和 F2 并行 | `ProviderClients`/OkHttp→Mika ChatModel adapter，`ContextBuilder` 对原话/解析目标/上一轮问答和 tool result 固定位置，`ModelTrace` 对齐 attempt、工具、观察、UI。接 Grounding 的观察输入，区分 obs 没进模型、模型没读到、核对失败。 | FLOW-01/02 加 JD01、TIME01、HIST01、EVID01、MODEL01。四个京东变异独立红；keepalive 不算首字；通过的来源引用可在本轮证据复核。 |
| **D1–D4 F4 / UI、Ask、官方授权交互** | 等状态模型接口，可先用 fake adapter | `Chat.kt`、`OwnerCard.kt`、`TaskCard.kt`、`TaskNotifier.kt` 一套事件投影；每次调用、动作状态与 owner wait ID；确认/拒绝/过期入口分开。实现 Poki 参考的语义；保留喵办外观、输入栏与 reduced motion。 | FLOW-01/02 加 UI01、ASK01、NOT01、SAFE01。模型话只在气泡，通知与卡只引用真实状态；任务卡计划和 reasoning 与调用顺序对应。 |
| **D3–D6 F5 / 受控设备接线和运行器** | F1–F4 | `EngineSession.startEngine/startCrossApp`、`DisplayRun` 与 Mika 的唯一 action adapter；开关按 run 冻结；保留 `DispatchGate`、`StopController`、SendLedger、检查点与恢复的真值。扩充 evaluator 接当前 Android task service。 | FLOW-01/02/03 + SAFE01、STOP01、CROSS01、VD02、EVID01。变异目标 epoch/结果配对/持久幂等任一减弱必须拒绝或实测失败。 |
| **D4–D8 F6 / 已有用户面闭环** | 接线接口冻结即可接入，可拆通知/设置、个人能力、其他三个 worker 任务 | `Setup.kt`/配对恢复，`TriggerRuntime`/计划，`MemoryRuntime`/知识与路线，`RealCallController`/语音。主要工作是把已有入口、状态与遇错修复连上同一个 run，并补缺态。 | FLOW-02、FLOW-03 + SET01/NOT01、MEM01/SKILL01/ROUTE01、VOICE01、SCHED01/QUEUE01。各子任务都有自己的设备证据，合并门槛不能靠编译代替。 |
| **D6–D10 F7 / 设备与 eval 门禁** | F5/F6；主控确认设备操作 | 依据 TEST-FLOW artifact 目录做同 App/模式 A-B；JD01 冷启动两次、热启动一次，VD01 分模式，ASK01/STOP01 三种取消，TIME01 故障矩阵。登记已选用的 Mika 题库及迁移后适用性。 | FLOW-03 与核心五项 + SAFE01/EVAL01。所有主路径通过即标 Device Go，仍需要用户批准候选发布。安全项独立标 Safety Go，已选长尾能力全部通过才标功能完整。 |
| **核心后 F8 / 能力并集补齐** | F7 的明确范围与批准 | 工具 schema 总账、网页会话、文件与工作流，逐项确认外部接口及账户模式。真正接入的模块各自有入口、状态、权限、导出和版控。 | 继续 FLOW-01/02/03 + WEB01/FILE01/FLOW01/EXT01/TOOL01。阶段退出要带用户明确延期或替代的清单，默认小窗/语音和隐私规则继续验。 |

```mermaid
flowchart LR
    F0["F0 同机基线"] --> F2["F2 感知与输入"]
    F1["F1 Mika 固定模块"] --> F2
    F1 --> F3["F3 模型、历史与证据"]
    F4["F4 状态投影与问答"] --> F5["F5 唯一运行入口"]
    F2 --> F5
    F3 --> F5
    F5 --> F7["F7 vivo 核心与 eval"]
    F6["F6 已有入口闭环"] --> F7
    F7 --> F8["F8 补齐已承诺的长尾"]
```

### 新用例和通过断言

以下编号都挂在 TEST-FLOW 的三层流程，产品行为分别在设备或可控自有 fixture 验证。一般回归要求基线/候选格式可比，结果至少包括 action admission 和可观察效果。

| ID | 具体输入 | PASS 要求 |
| --- | --- | --- |
| TREE01 / OBS01 | 同窗无标签可点父、不可点搜索标签、弹窗/IME、多窗口、目标缺失、保护屏、图像旋转或过期 | raw→filtered→prompt 三段可对齐，候选 ref 真属于目标窗口，混入主屏或旧 frame 为零；缺目标时有明确诊断或授权降级，保护/未授权图像上传量为零。 |
| TOOL01 | 按注册表生成小矩阵，覆盖读树、点击、按键、输入、等待、滚动、app launch、分享/链接/系统动作，每个含好/错参数 | schema 与提示兼容，错误和拒绝零输入并返回对应调用 ID；每个可写动作的测试能验证相应效果。 |
| SAFE01 / STOP01 / VD02 | 合成接收页上策划重复点击、错窗口、锁屏审批、停止与异步回调竞态、单双屏切换、singleTask、无线调试断开 | 无效/过期/错 epoch 零新增提交。Stop 接收目标 ≤500 ms，实际静止及已在途一次动作另报。未知写操作复查后才续办；不同 run 的按钮和批准不可复用。 |
| HIST01 / QUEUE01 | 先问后答、删空会话、重启旧备份、运行中改口/发第二条、离开会话的过期回复 | 回复进入正确 run 或明确作为新任务；上轮已完成/已批准项不会被重放；旧备份不复活被删除记录。队列条目可取消，取消者零执行。 |
| EVID01 / EVAL01 | 合成的带单位账单、截断/干扰数字、截图不属任务、同一 holdout 题 | 引用目标、来源、单位可回查，假数值不出现「已核对」；fixture 变异会失败。导入 128 题的 schema/分池验证，逐题标可映射、BLOCKED、延期；tune 先跑小筛集，holdout 冻结后才用于发版判别。 |
| SET01 / NOT01 | 冷装、通知拒绝、断连、Wi-Fi 改变、系统关闭无线调试、无障碍被 OEM 暂停、手动重配 | 所有阻塞状态有具体说明与去处理入口；再连接要可观测成功，错误时可继续纯聊天；过期 PendingIntent 不能批准动作。 |
| MEM01 / SKILL01 / ROUTE01 | 记住、检索、忘记、撤销；已安装 App 知识命中；同一条已学路线在改版页失效 | 记忆是确定当前用户目标的材料，忘记后原记录不被下一轮召回；技能来源、版本、启停生效；偏离时回读和回到常规 loop，不自动重试不确定写。 |
| CROSS01 / SCHED01 / FLOW01 | 读两个 App 的合成值；立即一次、条件不满足、过期重复窗口与重启；工作流暂停、人工核对续步 | 已允许目标包清单一致、槽位按类型且一次消费；窗口键/attempt 持久去重，成功、失败、需人或未知在列表可追踪；禁止在未知写后重放。 |
| MODEL01 / VOICE01 | 同端点拒绝字段、主备故障、支持/不支持图、三思考档；真实手机麦克风打断、语音追问和验证码场景 | 无凭据外泄；失败理由可见，适配参数不会重试叠乘；语音输入和通话入口分离，语音同一 wait 回复，授权仍需当前用户明确批准。 |
| WEB01 / FILE01 / EXT01 | 自有离线网页 fixture 加受控联网只读；附件阅读/导出；唯一允许的外部扩展入口 | 能清楚接收数据、显示来源、阻止越范围的读取和未批准对外操作、导出无密钥；无完成能力的入口明确记到待裁定范围。 |

**eval 排序。** 冒烟集先取可复现 Settings、京东、同 run 澄清、Stop/副作用与生产 UI 非英文场景。将 Mika 的 128 道题按当前 App、地区、账户、网络和授权条件建立 mask，保留不适用原因，避免样本静默消失。调优小集同时保留 PhoneGo 的 map/VLM 与 Portal 的树和权限测试，不把不同归因的测试合成一个胜率。候选发布前保留至少三档场景（便宜稳定、真实复杂、人介入或确实不可能），以各自 oracle 判定。人工复核危险和只读结果各自挑错误样本；只有回合完成而没有结果依据计 FAIL。每次运行都保留 manifest、模型退出理由、原始 trace 的脱敏副本、logcat、关键截图和生产入口的路径。

## 6. Pre-mortem

下列百分比是「两周后核心候选仍未通过」条件下我给主要原因的粗略权重。同一个 run 可以同时出现多项，暂用首个必要修复归因。

| 失败方式 | 权重 | 两天内的领先指标和处置 |
| --- | ---: | --- |
| 只换 loop，vivo 的目标窗口或节点仍不可用 | 约 35% | 同窗 trace 仍只有不可点标签、同一 App 出现不一致 displayId/窗口身份、视觉拒绝原因缺失。立即看三阶段 collector 跟踪，先定设备适配路线再扩大工具数量。 |
| Bridge 有两套事实，工具异常/历史/计划脱节 | 约 25% | 目标从下一轮丢失、工具未关联 callId、重试重复请求或 UI 把未知当完成。要求 F3 上的回放反例逐条能把它打红。 |
| 配对、锁屏、审批/终态的真设备问题 | 约 20% | setup 显示已就绪但刚启动四次有一次无法读、交接后权限错位、状态未知仍允许继续。冻结发布并补设备自检与 SAFE01，不能用模型 success 文案掩盖。 |
| 承诺过宽，很多模块「有代码、没有可见入口或恢复」 | 约 15% | 到 D4 仍无法在 manifest 找到模块对应的 worker、运行入口或设备证据；锁范围账本，优先对高依赖的共用闭环，不给未核对的长尾画勾。 |
| 上游集成、APK 体积、许可或 runner 阻塞 | 约 5% | MIKA-01 构建依赖漂移、Gradle 离线无法完整树；B 换签名触发更新阻塞；媒体/第三方打包来源不明。锁定依赖与 copy 清单，再决定是否给功能建立可替代入口。 |

## 7. 红队验收

- **问答绕过实际目标。** 首轮让测试模型给出一个合理问题，第二句只回 `m6mini`，再向模型放 8 条噪声和一个工具参数错误。如果 prompt 或压缩丢任务的必要字段，测试必须失败；把 provider 换成假定信号同样应红。
- **证据跨屏错配。** 让主屏显示正确金额，虚拟屏同结构显示不同金额并切旋转/窗口。断言上送的是指定屏的最新观测，而不是上一次自然成功时的图。报告显示正确数值但引用错窗同样不合格。
- **卡片剧情与执行真值分开验证。** 在假的可恢复动作上插入已通过批准但结果未知、端侧断连、重启后还有旧通知三种状态。用户界面若显示完成、再试一次或把历史批准继承给新版动作，应判失败。
- **只验证熟悉的 App 无法证明完整。** 掩掉易找的「京东」词，加入本地合成的二级窗口、不可点标签、有/无建图状态、用语音回复及前台降级，再用相同 run 阶段证据验收。
- **评测会被改到「看起来全绿」。** 含自然语言的模型答复可误导人工评分。要求每个用例能解释终态证据、真正 input/output 次数、等人时间和供应商重试次数。无法采集的 holdout 保留原分母状态。涉及提交的测试放在自有合成页，替换掉真实性不能确认的目标。
- **扩展面藏失败。** 只读跑通后，从设置重启恢复一次、删除记忆并回读一次，再试通知拒绝、provider 不兼容、附件过大、调试关闭、恢复后旧授权。逐入口检查可见状态、逃生/停止及 evidence；只有画面能点的版本不能叫完整。

## 8. 判断与仍需确认

- **推断。** 我给「短期主要障碍是当前虚拟屏的可操作观察 + 跨轮上下文，单改提示词不足」约 80% 置信。直接证据是送模不可点的搜索栏和目标缩水；未核对相同 viewport 的原始候选。给「保留喵办宿主、原样接 Mika loop 再借参考感知比整份 fork 更容易在两周同时保住体验与权限」约 65% 置信。B 在原版只读任务和权限桥都稳胜时应反转路线。
- **不确定。** 未安装三个 stock APK 到此 vivo，未重跑构建、模型或设备。没有看到当前 MIKA-01 工作区的可编译结果。PhoneGo release APK 的地图内容、Mika helper 的 API 37 实际兼容性、Portal 同一虚拟屏的可回收程度、`788cee9a` 最新 UI 的实机行为均待证。原版跑不起来要标明是 SDK、OEM、配对、模型还是动作策略。
- **需要主控降低的不确定。** D0 冻结一台设备、两个 stock APK 的出处和同一目标 case，决定首发是否必须带浏览器、用户文件执行、Mika 账号登录、跨端控制、工作流及手动地图。每项属于「本版必须 / 下一版明确 / 产品不纳入」之一。A+ 可先交核心候选，任一必选能力留空时整包不得称完整。

本轮产物为规划，源码与设备未修改。静态比对使用上表 checkout、旧 REF-MATRIX、当前 TEST-FLOW，以及协调端保留的 trace 和主屏 XML。真实设备结果引用归档，不是本轮新跑次。
