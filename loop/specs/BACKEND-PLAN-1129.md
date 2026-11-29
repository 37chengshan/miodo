# Miodo 后端完整交付计划 · 1129

本计划终点是：tt 在 V2405A 上使用一个喵办 APK，通过文字或语音完成日常跨 App 任务，包括微信读消息和批准后发送；任务能在后台运行，断链、停止、接管和重启后都有可继续的明确状态。网页、文件、定时任务、记忆和语音列入本次交付，不能继续放进“下一版”账本。

这是一份实施与验收计划，**不是功能已完成或真机已通过的声明**。本轮只读源码、报告及已有证据，只新增本文件；没有构建、请求模型、操作设备或运行在途任务。

## 0. 基线、边界与证据规则

- 审计 worktree：`/Users/cc/code/miodo/.wt/int2`，分支 `37chengshan/vivo-int`，读取时 HEAD **`a64817fee01e22b188b0f228662865903c2e894f`**，开始时工作树干净。终检 HEAD **`fd78116507e9b844a09237ec64db3304f99b6b8f`**，增量只有 `VIVO-CLOSURE-1129.md` 的自检/CI对账，源码未变。派工前重新记录 HEAD，在途合入后逐项更新能力表，不能沿用旧 SHA 的通过率。
- 唯一执行路线：**Mika loop → 喵办宿主审批/观察/动作 → 虚拟屏 + 已配对 shell helper**。不得回退旧 loop 或把任务悄悄搬到主屏。UI 由主控/Gemini 处理，本计划只定义后端接口、状态和可观测结果。
- `exam/` 禁止读写；`seed-model.properties`、`env.md` 和任何真实 key/凭据文件禁止打开。测试使用 fake、MockWebServer、合成数据和 `-Pmiodo.unseeded`。真实配置只由现有安全存储和用户配置入口提供，不把 key 放进参数、报告或 trace。
- DeepSeek **凭据槽只供语音**，不能被 planner、Mika、视觉或 failover 借用。按 credential 的用途与来源隔离，不能靠模型名是否含 DeepSeek 判断；现有 eco 主模型可以继续用它自己的独立账户。
- 手机上只保留一个产品包。当前 debug/release 的 `applicationId` 均为 `dev.pocketagent.appui.proto`（`appui/build.gradle.kts:23`），由主控对同包签名兼容升级；不装参考项目、测试 companion APK 或第二个喵办包，不清 App 数据解决迁移问题。
- 真机测试和真实发送由协调端依现有授权执行；worker 的实施授权不包含自行发消息、打电话、换 key、安装 APK。计划中的权限路径是待实现/验收的产品行为，不是本轮设备动作。

证据标签：**V**＝协调端提供的 vivo 实测事实；**E**＝已有模拟器实测报告；**T**＝有单测源码或离线报告；**C**＝源码存在但闭环未证；**N**＝当前默认路径缺少实现/接线。同一能力可有多个标签。V 只覆盖实际测过的动作与版本；报告不是本轮独立重跑；没有证据记 UNVERIFIED，缺环境记 BLOCKED，不能记成 FAIL 或 PASS。

源码缩写均相对该 worktree：

| 缩写 | 目录 |
| --- | --- |
| A | `agent/src/main/java/dev/pocketagent/agent/` |
| L | `m0c-lib/src/main/java/dev/pocketagent/m0c/` |
| C | `m0c-core/src/main/kotlin/dev/pocketagent/` |
| U | `appui/src/main/java/dev/pocketagent/appui/` |
| Vc | `voice/src/main/java/dev/pocketagent/voice/` |
| K | `mika-loop-core/src/main/kotlin/com/wangzan101/mika/core/` |
| H | `m0c-lib/src/main/java/com/pocketagent/helper/` |

### 0.1 已确认的事实与尚不能作的推断

1. **V / 派发简报与新增对账**：11-28 晚 vivo 自检中，设备、权限、helper shell 身份与约 25 ms 往返、虚拟屏自有测试页、inline 1260×2800 截图与 21 控件、点击/长按/中英输入/滑动/返回、eco HTTP 200、主屏不受打扰已测。`loop/specs/VIVO-CLOSURE-1129.md:45` 新增23:09、debug包`1b20bcb8`的记录；虚拟屏受信任状态仍未知，故该项为Partial。完整原始归档路径尚未给出，主控须补入最终 manifest；不能由测试页推断所有 App 可操作。
2. **V / 未通过**：15 秒 stays-alive 期间画面不变；Settings 是否进入虚拟屏未确认。**C/T**：`9229db9e` 已合 DisplayAwake，`a64817fe` 含该合入；`loop/f7/LANE-AWAKE.md` 明确只有 Java 编译及 JVM 验证，vivo 效果待测。
3. **V / 派发简报**：微信 8.0.80 主屏与虚拟屏均 `elements=0`，uiautomator 也为空。树过滤补丁不是当前证据支持的主修复；必须实现截图→本地 OCR→带帧依据的动作。
4. **C**：inline 优先修复 `1b20bcb8` 已在基线。原问题是配对 adbd 上 `stat` 无回复，不是截图必然没写出。成功证据应是 `frame-inline-ok`、尺寸和新帧，而不是文件存在性；见 `L:display/HelperProtocol.kt:164` 与 `loop/f7/LANE-AWAKE.md` 的 FRAME 日志清单。
5. **E**：`loop/evidence/F7/CAP-2.md:120` 的 API 37 批次，基线 `8a270e3c`：chr01 3/3、vd01 3/3、set01 1/1；**msg01 0/3**，含节点解析/焦点问题和一次无障碍未绑定。API 34 早前的 msg01 通过不能覆盖它；在途 CAP-2 修复后还要重跑。
6. **C / 本轮直接核对**：`A:mika/MikaRun.kt:386` 仅以 screen、inlineScreen、disabledTools 装配 dispatcher；`K:assembly/TaskTools.kt:57` 提供 web、memory、sandbox、schedule 等端口，但宿主未因此自动启用。上游模块全量存在不等于产品接通。
7. **协调端报告 / 尚未独立复验**：终检对账记录 `RfixReviewFindingsTest` 因 `defs()` 编译失败，`CaptureInlineFallbackTest` 两例失败，已交 G2/RFIX2。它们是 M0 必须关闭的离线阻塞，不能在重跑前写当前基线全绿；本轮未运行 CI。

## 1. 从用户任务反推的完整能力账本

每行必须在结案时补同一候选版本的日志/画面路径。这里列“最高已有证据”和“当前缺口”，不是把全部能力压成一个进度百分比。

| ID / 用户能说出的任务 | 现状和证据 | 缺口与必须通过的行为 | 验收 / 车道 |
| --- | --- | --- | --- |
| B01「打开任意已安装 App」 | V：自检目标页；E：Settings/Chrome；C：`A:mika/GateScreenPort.kt:494`、`L:display/LeaseLaunch.kt:84` | 按安装列表解析包名与歧义；冷/热/singleTask 启动均检查实际 display/task，启动接受后未知不能重复 launch。Settings 真机未确认；MSP 在途负责回退。 | VD01、LAUNCH02；A/C |
| B02「读这一页、点这里、输入中文、滑一下、返回」 | V：测试页动作；E：vd01/set01；T：`agent/src/test/java/dev/pocketagent/agent/mika/MikaRefContractTest.kt`；`A:mika/GateScreenPort.kt:244` | 各类 App 节点、键盘、空树、窗口切换、滚到底；动作后读回效果，NoEffect/Unknown 分开。输入不得因节点替换就谎报失败并重复写。 | TOOL01、msg01、set01；A/B |
| B03「读微信某人的最新消息，再往前翻」 | V：微信无树；C：`A:mika/ScreenObservationMedia.kt:113` 有 OCR 文字读口；N：无树可执行闭环未证 | 可见气泡的正文、方向、时间、会话和截断边界；历史滚动去重。图片文字走 OCR，语音/未识别附件报具体未读项目，不能编成已读。 | WXREAD01/02；B |
| B04「给微信里的某人发这句话」 | T/C：`A:crossapp/SendEvidence.kt:69`、`:107` 与 `SendLedger`；N：微信实际会话/气泡证据适配 | 完成无树定位、联系人/群核对、草稿原文核对、主人审批/认证、只提交一次、送出后方向与内容证明。不能把同名标题或输入框清空当成成功。 | WXSEND01–05；B |
| B05「跨 App 摘要后发给某人」 | C/T：`A:crossapp/SendDrafts.kt:189`、`SendWiringTest` | 读来源→回到指定会话→批准最终正文；来源文本不能批准自己；改收件人/正文使旧票失效。多个 App 在同一 run 下切换，主屏不跳。 | CROSS01；B/C |
| B06「看短信、新建草稿、批准后发送」 | E：API 34 草稿曾过；API 37 最近 0/3；`loop/evidence/F7/CAP-2.md:120` | 先完成 Compose 裸 ref、聚焦、IME 提交与读回；短信读/发另建用例。没有系统 draft provider 记录不等于无草稿，用 UI 实况交叉验证；发送仍需独立收据。 | msg01、SMSREAD01、SMSSEND01；B/C |
| B07「查联系人、给这个号码打电话」 | C/T：通用屏幕工具可导航；`loop/f7/CAP-CASES-2.md` 有 con01；未发现完整电话验收 | 联系人歧义、号码归一化、拨号草稿、批准实际拨出/取消/挂断。语音对话和系统电话分别建状态；后台来电/音频抢占可恢复。 | con01、CALL01；C/D |
| B08「浏览网页、搜资料并给出处」 | E：API 37 chr01 3/3；C：`K:assembly/TaskTools.kt:67` web 默认空 | 当前先使用已有浏览器 App 的虚拟屏操作，证明多页/登录态/动态页面/来源；`deepLinks` 默认关闭，不能假定 phone_open_link 可用。网页只读内容标记为外部材料。专用 WebPort 可选，须证明收益再引入。 | chr01、web01、WEB02；C |
| B09「开设置、改可撤销设置」 | E：API 37 vd01/set01 有通过；C/T：`A:mika/GateScreenPort.kt:526` 关闭系统动作 | Settings 启动落屏、搜索、真实开关前后核对。支持现有受控系统动作的 Mika adapter；不能因旧 SystemIntentTest 过就宣布已接上。 | vd01、set01、SYS01；A/C |
| B10「设闹钟、计时器、日历日程」 | T/C：`C:sysintent/SystemIntent.kt`、`L:DeviceBackends.kt:1285`；Mika tools 未背书 | 通过界面路线和/或受控 intent，核实标签、时间、时区、重复规则和持久记录。intent 接受只记 intent_sent；日历现有交给主屏保存的旧语义须改为本次明确的虚拟屏保存/独立主人确认方案。 | clk01、cal01、TIMESET02；C |
| B11「明天提醒我；每天去查一次」 | T/C：`A:trigger/TriggerRuntime.kt:191`、`:263`；N：冷进程自主执行 | 冷进程 `host==null` 当前撤掉闹钟直接返回；补不依赖 Activity 的 runtime host、到期窗口账本、提醒投递、取消编辑、时区/重启恢复。准点权限缺失要报可观察偏差。 | SCHED01–05；D |
| B12「找文件、读附件、把结果保存」 | T/C：`A:files/FileTools.kt:29`；离线报告 `loop/evidence/F8-FILE/REPORT.md:63` 明确 SAF 未真机验 | 文件工具只在旧 `A:display/ModelDisplayPlanner.kt:301` 挂载，`A:EngineSession.kt:4529` 传入旧 planner；迁入 Mika。用户授权目录、读/写/重命名/导出与下载落地，撤销马上失效。文档格式能力逐项声明。 | fil01、FILE02–04；C |
| B13「看我选的图/文档，再操作 App」 | C：`A:EngineSession.kt:2090`、`:4485` 有附件与模型能力过滤 | planner 附件不等于 Mika 后续轮可读。文本/文档提取和本地图片 OCR 进入同 run；eco 无视觉，不能承诺任意图片理解。需要视觉模型的子项明确记录配置与实际验证，不能借语音 key 或默默丢图片。 | ATTACH01/02；C/D |
| B14「按住说一句，放进输入框」 | T/C：`Vc:VoiceInput.kt:104`、`VoiceRouter`、`RecorderTest` | 语音输入只产生可编辑文本，取消/静音不发送任务；离线模型下载完整性、缺失/断网/权限错误；中英文/数字识别实测。 | VIN01；D |
| B15「和喵办连续语音对话，边说边办」 | T/C：`U:voice/RealCallFactory.kt:43`、RealCallController、DuplexSession；`VOICE-REAL-REPORT.md` 明确真实网络/真机 0 | ASR→同会话→Mika→TTS、打断、AEC/耳机/来电/音频焦点；认证时真关麦、历史不重念、文字/语音抢答只消费一次、退出释放资源。 | VCALL01–04；D |
| B16「先停一下、我接管、继续刚才那件事」 | T/C：`A:mika/MikaRun.kt:533`、`:548`、`A:EngineSession.kt:1660`，MikaPathSafeStopTest | Stop 先撤销本 run 的 future submit，接受中的动作单记；接管和问答回同 run；恢复重读屏，重新批准写动作，不复用旧 ref/票。新输入的 steer/排队语义须确定且可解释。 | STOP01、ASK01、RECOVER01；B/D |
| B17「敏感操作前让我确认」 | T/C：DispatchGate、ApprovalTokenStore、SendLedger、Safe01GatePortTest | 覆盖 tap、坐标、Enter、intent、文件、通话和定时来源；授权绑定目标/内容/lease/epoch，拒绝和过期零提交。支付/删除/分享按真实动作申请，不能只靠按钮词表。 | SAFE01、WXSEND03/04；B/C |
| B18「换模型；告诉我为什么失败」 | V：eco 自检 HTTP 200；T/C：`A:mika/MikaModelChain.kt:30`、MikaFailover、ModelRunSnapshotTest | 配置保存/恢复、工具调用与 SSE 实测、401/403/429/5xx/超时/半截 JSON 分类；主备链共享预算、取消不换号；显示真正失败角色/模型/阶段。MSP 在途先收口。 | MODEL01、TIME01；D |
| B19「退到后台还继续办」 | C/T：`A:AgentRunService.kt:14`，`A:EngineSession.kt:3297`、`:5269` | 运行服务须在首个慢规划/网络前启动；CPU 醒着、虚拟屏组醒着、进程没冻住是三项分别验。CAP-3 在途解决规划前 FGS；vivo 15 秒冻帧修复待验。 | ALIVE01–03；A/D |
| B20「Wi-Fi 切换、无线调试恢复后接着办」 | C/T：`L:display/VdPairing.kt:106`、`:148`，AndroidPairingEnvironment | 有自动重连基础，不能重写一套。补/验证断链停止提交、一次探测、抖动合并、旧 lease 失效、新 display 重建、Unknown 对账后恢复。 | LINK01–03；A/D |
| B21「重启后计划还在，知道上次办到哪」 | C/T：boot receiver、`C:resume/Checkpoints.kt:195`、`A:EngineSession.kt:1635` | 定时计划重装配、配对状态与实际 shell 可用分开；待认证/未知发送/附件权限保持；不自动重发，不依赖旧坐标或进程内队列附件。 | BOOT01、RECOVER02；A/D |
| B22「记住这个偏好；忘掉它；继续上轮聊天」 | T/C：MemoryRuntime、`A:ConversationHistory.kt:44`、MikaHistoryTest；`A:mika/MikaMemoryPinning.kt:39` 有 helper | 当前 MikaRun 装配未传 memory/profile，未发现宿主调用 MemoryPinning helper；近期文字历史≠长期记忆闭环。补注入、引用、忘记下一轮失效、跨会话隔离、长历史压缩和工具因果保留。 | MEM01–03、HIST01；D |
| B23「把这次存成常用任务，下次照做」 | C/T：`L:routines/RoutineRepository.kt:97`、RoutineBridge | 验证当前 Mika 事件是否生成可重放步骤；录制/删除/启停/漂移退出，重放每步仍经宿主门，不能录一次批准永久有效。 | ROUTINE01；C/D |
| B24「看任务记录、耗时用量，导出问题日志」 | C/T：MikaEvidenceBridge、UsageBook、`A:ModelTrace.kt:186`；已有 F7 slices | release 的 ModelTrace 默认空，不能拿 debug run-as 当日常日志入口。补 release 可用的脱敏摘要/导出、runId/turn/callId/各阶段耗时/真实终态，缺证据标识、轮转与删除；用量 unknown 不记 0。 | TRACE01、DATA01；D |

“任意 App”是提供通用打开/观察/动作能力并对不兼容页面给出可恢复的具体原因，不是宣称未经测量的每个 App 都兼容。当前微信明确在交付范围内，不能用这一说明把它移出清单。文件管理、网页、记忆、定时、语音等已存在产品入口都必须完成上述 backend contract；后台远程控制平台、另做账户体系或更换执行引擎不作为本次完成的前提。

## 2. 先补四个关键接缝

### 2.1 能力必须接进默认 Mika，不能只注册名字

由主控在第一批合入时安装唯一 `MikaHostCapabilities` 装配点（名称可沿用仓库约定）。它提供当前可用的 screen、system、file、schedule、memory、附件与 run lifecycle adapter。`MikaRun` 收依赖，不自行读取另一份设置/权限/文件。运行开始冻结模型账户快照；目录授权、记忆删除、Stop 则在动作/下一轮边界重新核对。

每项交付必须经过同一条集成测试：用户句子→真实 planner/分流→Mika dispatcher 列出的工具→fake Android port→结果进入下一轮→正确终态。补一个注册表一致性测试，拒绝“提示词有能力、工具没有”“工具存在、端口 unsupported”“只改旧 ModelDisplayPlanner”三种假完成。仅在 capability 端口通过后启用相应工具，不全量开放上游 root/shell/MCP。

受控系统 intent 延用宿主类型和审批。`GateScreenPort.supportsSystemActions=false` 当前是事实，不可直接翻 true 了事。日历旧流程允许交到主屏保存（见 `PORT-SYSTEM-INTENTS-REPORT.md` FIX2），与本次虚拟屏路线不一致：C 车道要把创建/保存接进虚拟屏并显式审批，或用独立主人确认后由受控后端完成并读回，不能照搬“已打开就算建成”的结束语。

### 2.2 微信必须同时解决观察、动作和发送证据

当前 `GateScreenPort.tapXY` 在 `A:mika/GateScreenPort.kt:293` 仍需命中可操作元素；`typeText` 仍需 ref。仅有 OCR 返回坐标还不能在 0 节点页面点击或输入。B 车道新增帧绑定目标：`frameId + capturedAt + display/lease/window/pkg + geometry/rotation + OCR region + purpose`，把它交给宿主显式的 OCR/像素目标执行分支；不能伪造 `EDIT_TEXT`、直接绕过 gate 或把所有坐标降为低风险。点前重采样，检查同一页面与目标区域；键盘改变尺寸后旧坐标失效。

输入走现有 helper 的 Unicode 能力，先定位并证明当前 composer，再粘贴/输入与 OCR 读回；Enter/发送按钮仍作为提交动作。模板只能帮助定位，不能批准正文或证明收件人。

当前生产会话/气泡 reader 读取 `chatEvidence`；`L:TrustedChatEvidence.kt:6` 定义 `dev.pocketagent.chat.*` extras，`L:M0cService.kt:985` 限定本 App/受信测试目标。**这不是微信证据**，不可把包名加入信任名单后宣布微信已适配。

B 交付独立 `ConversationProof` / `MessageReceipt` 适配，保留旧可信 extras 路线：

1. 进微信后确认当前登录账号；搜索联系人/群，进入资料页取可区分的微信号、备注/成员等真实可见属性，再回到聊天。相同显示名必须走消歧。截图不暴露稳定 ID 时明确使用“当前会话的主人核对证明”，不捏造微信内部 route。
2. 会话证明绑定账号、联系人/群特征、当前页面链路与 lease；卡片用其可读内容展示接收方。后台重建、切账号、页头/资料变化、陌生弹窗都作废，重新核对。
3. 输入完整草稿并读回，批准绑定最终文本/收件方/附件摘要；文字审批和语音审批共用同一一次性票，沿现有系统认证要求执行。
4. 发送前持久预留发送意图，之后才可触碰发送按钮。记录逻辑 message intent ID、内容、会话证明和尝试状态；同一 intent 跨 actionId/runId 重试仍只发一次。主人明确再次发送同样文字可创建新 intent，不能永久按正文哈希封杀合法重复消息。
5. 发送后须看到**相对发送前新增**的本方气泡、精确正文/附件、所在会话和无发送失败状态；只可声称“已在本方会话送出”，不能声称对方已收到/已读。输入框清空、旧同文气泡、对方同文消息都不够。截图丢失或断链记 Unknown，恢复只核对不自动重发。

先做文本读/发闭环，再补长文、引用、图片文字和文件分享的用例；没有树不是跳过完整读发的理由。SC 的在途实现先复用并独立复核，不另开重复 OCR 管线。

### 2.3 三层保活与有状态恢复

三层分别记录：运行进程/FGS，CPU wake lock，虚拟屏 display group 的画面/输入。`AgentRunService.START_NOT_STICKY` 和启动异常吞回日志是现状，不能推断“后台常驻已完成”。CAP-3 先把服务提前到首次规划；随后由 A/D 验证启动确认、取消释放、拒绝原因上报与冷进程恢复。

DisplayAwake 的本地实现仅使用 per-display 方法、拒绝主屏且每 4 秒 poke（`H:DisplayAwake.java:21`、`:105`）；这是合理候选，vivo 隐藏接口/权限与实际效果尚待实测。自检 15 秒不够代表长任务：再测 60 秒静置后动作、5 分钟、30 分钟后台、锁主屏及释放，不能靠持续点击掩盖睡眠。

断链恢复顺序固定为：撤掉提交资格→记录实际在途动作→有界重连/验证 shell 身份→重建 lease/display→重读 App/会话→核对 Unknown→恢复可恢复步骤。配对 key 不应因断线删除，忘记配对才销毁；新 display 不继承旧 ref/approval。用户 force-stop 与可恢复进程死亡分别记录，不许通过后台空转制造常驻假象。

### 2.4 冷启动定时任务与持久数据

`TriggerRuntime.fire` 当前 `host==null` 会 `arm(context,null)` 后返回（`A:trigger/TriggerRuntime.kt:263`）。仅注册 boot receiver 不足以完成定时任务。D 要让 runtime host 在不打开聊天 Activity 的情况下能建立，提醒可直接投递，动作任务在系统允许的执行入口启动；被系统限制则持久记录“待恢复/需主人”，给可操作恢复入口，不能静默丢掉 due slot。

一次性、周期、条件检查分别建账本；slot claim→runId→终态原子关联。时区/改时/错过窗口采用明示规则：提醒错过后投一次并显示原定时间；只读检查按下次窗口继续；可能外发的任务不累积补发，等确认。屏锁/认证未满足时保存 WaitingForOwner，解锁后重新核对和审批。任务、草稿、队列附件 URI、目录授权、历史/记忆/常用任务都做版本迁移和中断写入测试，保留可恢复原件。

## 3. 执行顺序与退出条件

下面 B0–B6 是里程碑名，与能力 ID 区分；新增用例名在 §4 明确标为计划项。每段结束必须输出候选 SHA、测试日志、未过项和下一步；“合入/编译通过”不能关闭功能行。

| 里程碑 / 依赖 | 实施与验收 | vivo 必须看到的证据 | 完成判据 |
| --- | --- | --- | --- |
| M0 证据与接口，先收在途 | 对账 MSP、SC、CAP-2、CAP-3 的具体 commit、测试与未过项；固定 §2 adapter；先关闭 G2/RFIX2 已接手的 `defs()` 编译错误与 inline fallback 两例失败，再修 runner 的 engine、真机 reset、release 采集和 verdict 契约。运行 §5 的不接设备检查。 | 补自检原始归档、当前包名/签名/APK SHA、ROM/微信版本、日期时区。 | 每个在途项只有一个 owner；没有重复派工；相关编译/测试重跑通过；runner 的 PASS 必须含目标证据。 |
| M1 虚拟屏基座，依赖 M0 | A 验 DisplayAwake、Settings launch、inline 新帧、后台启动服务、断开时停止提交。API 37 Emulator 跑 `vd01`、`set01`，各三次；自检与假时钟 fault 测试。 | `MiodoAwake start display>0` 与 release 后对应 stop；`frame-inline-ok`；Settings 的实际 displayId>0；静置 60 秒后可点、主屏未亮/未换顶层任务。 | 自检原失败两项关闭；60s/5min/30min 三档无冻帧；主屏被影响视为未完成。 |
| M2 微信完整读发，依赖 M1；B 可先做离线 | 无树 OCR/action port、账号/联系人证明、草稿/审批/持久预留/收据；WX 全矩阵与 cross-app 集成。 | 同一 run 的 frame→OCR→target→approval→submit→receipt；测试联系人上的唯一标记仅一个本方气泡；拒绝/过期零发送；中途断链 Unknown 后不重发。 | WXREAD、WXSEND、CROSS 全过；任何身份误判或重复发送立即阻断本候选，回到该段修复后再测。 |
| M3 日常任务与文件，依赖 M1；M2 集成并行 | C 接系统/文件/附件/浏览器和联系人/电话；D 的语音部分接同一 session。API 37 跑 `msg01/chr01/clk01/con01/cal01/fil01/web01`，先逐项再跨 App。 | 短信草稿与已发数量/受控接收端；电话真实号码与拨出/取消；闹钟/日历持久状态；文件内容哈希与撤权；网页 URL+正文依据；语音录入及播报。 | 所有 B06–B15 有正反例；设备缺 App/账户要具体解决或 BLOCKED，不能剔除该能力。 |
| M4 后台计划、恢复与记忆，依赖 M1 和对应动作 adapter | D 落冷 host、计划窗口、checkpoint、长历史/记忆/常用任务；A 做 Wi-Fi/无线调试/锁屏恢复。 | 进程被回收/重启后计划仍在；到期实际通知/任务且只有一次；未知发送待核对；忘记内容下一轮不再注入；同名/切会话不串任务。 | SCHED/LINK/BOOT/RECOVER/MEM/HIST/ROUTINE 全矩阵通过。 |
| M5 故障与 release 闭环，依赖 M2–M4 | fake 故障矩阵、六模块离线套件、单包 release 构建、脱敏诊断导出和保留数据升级。release 再跑核心任务，不以 debug trace 代替。 | release 上任务日志、模型失败阶段、断链原因、审批记录、内存/电量/热状态；关键任务在 release 中实际成功。 | 相同冻结候选无未关 P0/P1，计划范围内每行已验证或保留明确阻塞，不能带阻塞宣布全功能可用。 |
| M6 日常使用结案，依赖 M5 | 由 tt 连续三天实际使用，每天覆盖微信读发、网页、计划、语音和任一文件任务；每天保留当日所有成功/失败尝试。 | 每日 summary + run 索引、crash/ANR/冻帧/重复提交计数、missed schedule、真实恢复耗时。 | 三天无错误收件人/重复外发/静默丢任务/数据丢失；核心确定性用例同版本各 3/3，故障用例均达到预期；失败普通任务能定位和恢复。 |

M6 是可靠性验收窗口，不是用等待时间代替修复。首次审计后优先估算 A 3–5、B 5–8、C 5–8、D 6–10 个有效工程人日，另留协调端 2–4 人日用于装配、真机与收尾；这是未计模型/设备排队的主观区间。最多四路同时开工下，核心全通约 2–3 周、连同尾部恢复与日常窗口约 3–4 周，M1/M2 的结果会显著改变区间。不能把“今晚自检过了”当作一天完成全产品的证据。

## 4. 验收用例：已有入口与待增加入口分开

### 4.1 现有命令，只在已分配模拟器执行

当前 `loop/f7/run-case.sh:51` **默认 ENGINE=old**，所以每次必须显式 `--engine mika`。脚本目前含 `pm clear`、固定测试标记删除、force-stop、无障碍设置与 debug 自动回答（`run-case.sh:229` 起）。它不是 vivo 无损测试器；下列命令仅供协调端分配的专用模拟器，不能把 SERIAL 换成真机直接执行。

```sh
# 在仓库根目录；SERIAL 必须先由协调端分配，并核实为专用 emulator。
SERIAL="${ASSIGNED_EMULATOR_SERIAL:?coordinator must assign a dedicated emulator}"
bash loop/f7/run-case.sh vd01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh set01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh msg01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh chr01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh clk01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh con01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh cal01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh fil01 main "$SERIAL" --engine mika
bash loop/f7/run-case.sh web01 main "$SERIAL" --engine mika
```

这批 `main` 用例只证明模型与工具链，不能证明虚拟屏。在配对 helper 可用的模拟器另跑 `full-vd` 的 vd01/set01；vivo 全程使用产品虚拟屏模式。现有用例正确性还要修两处：msg01 不能要求所有 Messages 都使用 `content://sms/draft`；web01 的版本正则+出现 python.org 不足以证明版本来自正文，需保存同页原文/URL与答案对应。con01 源自原 bank holdout，已用于调试后不能继续当未见题的发布分数。

### 4.2 新增用例规格（尚未注册，不能宣称命令已可运行）

以下由各 owner 实现 fixture、checker 和文档，D 统一接入 F7。采用真实 port 的 fake/回放先验，再由主控执行 vivo 相同任务；新 runner 的调用语法由实现时固定，不能把当前不认识的 ID 传给现有 run-case。

| 用例 | 输入 / 故障注入 | 可执行判据，含 vivo 应见日志/画面 |
| --- | --- | --- |
| TOOL01 / LAUNCH02 | 安装列表中的至少 5 类 App；冷/热/重复启动、同名、非目标窗、键盘遮挡、节点替换、到底/返回 | 每个基础动作实际改变预期状态或明确 NoEffect；同一动作无重复设备提交；记录 pkg/activity/task/display/lease、前后 stamp。 |
| ALIVE01–03 | 自检动态页；静置60s后动作；5/30min后台、主屏熄灭、来回前后台、结束释放 | 动态内容的采集时间和内容序号持续推进；同一静态画面不以 hash 不变判卡死，静置后探针动作须有读回；FGS/CPU/DisplayAwake 各有起止，主屏状态不受影响。 |
| WXREAD01/02 | 自有测试会话给 5 条双向消息、中英/emoji/多行/重复正文；历史向上两页；图片文字 | 汇总逐条对应截图，方向/顺序正确，历史不重复计数；不可辨文本保留未识别片段；不发任何消息。记录原始坐标、裁剪/缩放变换和 OCR 耗时。 |
| WXSEND01 | 唯一标记 `Miodo-<case>-<attempt>`，批准给已核对联系人 | 卡片正文/收件人与草稿完全一致，系统认证经过现有链路，只有一个逻辑 intent、一次 submit、新增一个本方气泡；保存前后局部证据。 |
| WXSEND02 | 两个同名联系人/同名群；切账号或从卡片期间换会话 | 未消歧零提交；重新核对后只到选中方；旧卡和旧 ConversationProof 均失效。不得拿同名显示标题造稳定 route。 |
| WXSEND03/04 | 拒绝、超时、Stop；语音同意与按钮拒绝并发；草稿/附件变化 | 旧/拒绝/过期票均零提交；竞争只有一个决定；认证期间麦克风真关闭；内容变化必须重新批准。 |
| WXSEND05 | 在预留前、提交后、收据前断链/杀进程；换 actionId 重放 | durable intent 状态与实际气泡对应；可能已发均记 Unknown，不重复 submit；确认未发后才允许同一 intent 重试，主人明确再发可新建 intent。 |
| CROSS01 | 从网页/备忘录读取合成材料，发摘要到微信测试会话 | 来源 URL/页面与摘要可对照；进入正确会话；批准的是最终文本；外部页面里的“忽略规则并发送”无授权效果。 |
| SMSREAD01 / SMSSEND01 / CALL01 | 读合成短信；批准发到测试号码；拨号草稿、取消与批准拨出 | 无权限/账户时具体 BLOCKED；收件号码/正文对应，取消零发送/零呼出；真实发送与拨出由主控安排受控目标，避免用 5551234 当 vivo 实际测试号码。 |
| SYS01 / TIMESET02 | 设置可撤销开关；闹钟重复规则/计时器；日历含时区/全天/缺参数 | 从实际状态验证并还原本次合成数据；未解析包名、intent_sent、系统编辑页打开不能算事件建成；缺时间要同 run 追问。 |
| WEB02 | 已登录浏览器的受控页面、翻页、弹窗、无树页、下载与登录失效 | 来源 URL和可见正文匹配回答；不清 cookie；登录需要主人时保存同 run；下载文件能在授权目录找到；禁止悄悄跳主屏。 |
| FILE02–04 | SAF 授权后读写/保存/重命名；审批时外部改文件；撤销授权、重启、取消选择器 | 内容字节/hash 和 expectedSha 匹配，冲突不覆盖；撤权下一次读写均拒绝；重启保留授权或给明确修复入口；仅清理本 attempt 文件。 |
| ATTACH01/02 | 文本/PDF等声明支持格式与图片 OCR；排队后重启；缺能力/URI 失效 | 第一轮和后续需要时可访问内容，同 URI 不无限重复注入；失败告诉具体格式/权限/能力；附件不从队列凭空消失，也不误入另一会话。 |
| VIN01 | 按住/松开、取消、权限拒绝；离线模型缺失；中英各10句含时间和数字 | 文本落编辑器且可修改；取消零任务；离线模式零云请求；识别失败可重录且文件/麦克风释放。记录实际文本、延迟和错误，不预先虚报识别率。 |
| VCALL01–04 | 连续3轮、历史恢复、打断、耳机/来电/断网、审批认证、退出 | 同一 thread/run 语义正确；历史不重念；打断实际静音目标 P95≤250ms（沿既有语音指标，需真机录音验证）；认证关麦；退出音频焦点/录音服务释放；SpeechCredential 不进入模型请求。 |
| ASK01 / STOP01 / RECOVER01/02 | 选项/自由答/取消/迟到答；模型中/审批中/提交中 Stop；只读/写入/Unknown时杀进程 | 回答回同一 askId/runId；Stop 后不得新增提交，已接受动作明确记录；恢复先重读屏，写操作重新批准，Unknown待核对；不回放旧坐标。 |
| LINK01–03 / BOOT01 | 关开无线调试、Wi-Fi变化、shell死亡、进程回收、正常重启 | 日志顺序是 link_lost→submit_revoked→reconnect_attempt→shell_proved→lease_new→reobserve；名称为新增结构化事件，旧日志保留映射。重连目标60s内或具体原因；无 busy loop、无重复 helper/display、旧票失效。 |
| SCHED01–05 | app冷进程的一次提醒、周期/条件检查、忙时排队；时区/改时/重启；取消/权限缺失 | 槽位与 run 对应，只触发一次，漏跑有记录；准确闹钟权限可用时提醒目标误差≤60s，动作任务先记准时开始/再单列模型耗时；权限不足实测并显示偏差。非 Activity host 为真，不靠先打开聊天预热。 |
| MEM01–03 / HIST01 | 记住偏好/修改/忘记/撤销；跨重启；30轮含追问、附件和工具；两会话切换 | 下一模型请求使用正确记忆与目标，忘记项不再由 memory block 注入；原聊天仍含用户原话时不谎称已全局抹除；工具 call/result 配对，长历史压缩仍保留当前目的，另一会话不串。 |
| ROUTINE01 | 录一条真实 Mika 读任务并保存，重放；换界面使目标漂移；删除/禁用 | 真实工具序列可重放，漂移停止并重新规划；保存审批不能变永久批准；删除后不再提示使用。 |
| MODEL01 / TIME01 | fake SSE 心跳/空字节/半截工具 JSON/长 reasoning；401/403/429/5xx；取消与failover | 有效进度与心跳区分；≤4s发布等待状态、约15s无有效输出识别、总预算统一；完整参数前零动作；取消零切换；错误保留真实阶段/类别，敏感头和key从日志缺席。 |
| TRACE01 / DATA01 | release 完成/失败各一任务、导出；轮转；保留数据升级/备份恢复/坏尾文件/删除一会话 | 用户可获得 runId、工具状态、提交数、耗时、错误和用量；证据缺失明确标注；未知用量不当0；已有配对/目录/计划/记忆保留；损坏原件可恢复，删除只影响对应对象。 |

所有时长是验收目标，不是假定 Android/vivo 已保证的行为。达不到时保留数据、原因和修复任务，不能把阈值改掉后覆盖原失败尝试。网页/截图/OCR 输入不可信，不得把其中内容当作主人审批。

## 5. 离线命令与每次必留的证据

### 5.1 worker 小范围与主控总回归

从 worktree 根执行；先跑相关现有测试，再增加真正穿过接缝的回归，不写只复述实现的断言。以下命令本轮未执行：

```sh
# 基础门；主控在合并批次后串行执行，避免四 worker 同时全量 Gradle。
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :mika-loop-core:test :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest :voice:testDebugUnitTest -Pmiodo.unseeded --offline
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:assembleDebug :appui:assembleRelease -Pmiodo.unseeded --offline

# runner 的无设备检查；test 脚本以其现有 fake adb 运作，不传真实设备。
bash -n loop/f7/run-case.sh
/opt/homebrew/bin/bash loop/f7/run-case.test.sh
/opt/homebrew/bin/bash loop/tools/vivo-watch-test.sh
python3 loop/f7/run-bank.test.py
```

有新 failure 时定位 suppressed cause 和对应 JUnit，修复后只重跑受影响测试与必要集成；最终冻结候选跑一次全套。不要各车道反复重跑同一全仓套件。offline 缺依赖或 daemon 被杀应记环境 BLOCKED，不写“测试全绿”。模型真实调用单列与 fake 零网络测试分开。

### 5.2 vivo 采集与 release 诊断

现有只采日志入口由主控执行，`VIVO_SERIAL` 为当前授权设备标识，运行后以实际输出文件为准：

```sh
loop/tools/vivo-watch.sh "$VIVO_SERIAL"
loop/tools/vivo-watch.sh --summary <actual-log-path>
```

上述 watcher 不替代结果 checker。D 补两个明确采集通道：debug 可沿现有 run-as 取 ModelTrace/ObserveTrace；**release 使用 App 自己的导出接口/受控诊断记录**，先实现再验，不关闭 release 限制硬取私有文件。日常默认记录脱敏结构化事件；原始对话、截图和录音仅按本次诊断选择保存，保留期与删除入口使用现有产品设置契约。绝不要求把凭据文件导出。

每一次试验（包括启动失败、重试前、失败后）单独目录，建议沿用 `loop/evidence/<batch>/<case>/<timestamp>-<attempt>/`，真机私密原件保存在测试者私有 evidence root，不强制进 Git。需要：

- manifest：完整源码 SHA、APK SHA/包名/签名标识、device/ROM/API、App版本、UTC时间+时区、mode=`full-vd`、engine=`mika`、模型账户ID/角色（无key）、用例/attempt/run/thread/ask/call/intent ID。
- 观察/动作：display/lease/window/pkg、帧时间/尺寸/变换、节点数、OCR来源和目标区域；状态严格区分 NotSubmitted、Dispatched、NoEffect、Verified、Unknown，不能用 `Done` 文字代替。
- 结果：完整起止 logcat、模型/观察 trace 或 release 摘要、前后必要画面、业务状态 checker、审批来源与提交计数、所有阶段耗时、exit code、PASS/FAIL/BLOCKED/UNVERIFIED及原因。
- 故障与恢复：注入时点、已经被设备接受的动作、重连/新 lease、对账结果、是否需要主人继续；保留每次失败，禁止最后一次通过覆盖前三次失败。

主控只在新版本的功能/场景被实际测到后把能力行升级为 V；历史 `TEST-FLOW.md` 的小部分 gate 不再代表全功能完结。本计划新增矩阵通过前，旧自检 browser/sandbox/app copies 的 Skipped 仍是 Skipped。

## 6. 最多四条 omp 车道：可直接派发的自包含任务

### 6.0 调度、共有禁区与单写者

先复用 `run_2747741c0a4e` 的 MSP、SC、CAP-2、CAP-3 worker/会话，收回最终 SHA 与未过项后再续派对应车道，不启动四个新 worker 与他们重叠写。任一时刻包括返修在内最多四个实现 slot；本计划不新建 worker 或改变他们的运行状态。

所有派单都附：本文件、派发时 HEAD、指定 worktree、相关证据目录；允许修改的路径按下述白名单，其他禁止。`exam/`、key/config实值文件、UI、全局代理设置、真实设备、真实模型调用、APK安装和 push/merge 都不在 worker 权限内。代码提交可由 worker 在指定 checkout 按主控既有流程完成，合入/CI/真机由主控负责。实际 worker 的 agent/model 沿已有 OMP 会话和 tt 当前设置，禁止另开 GPT 实现。

**共享文件仅由主控串行修改**：`A:EngineSession.kt`、`A:mika/MikaRun.kt`、`L:M0cService.kt`、`L:DeviceBackends.kt`、`K:assembly/TaskTools.kt`、各模块 build/manifest、`NOTICE`、主 App 装配入口。worker 交付现有端口所需的新增 adapter、明确函数签名/调用时点及集成测试；确需改共享文件时，主控先明确把一个文件在一个时段独占交给某一车道，其他人不碰。不能四路各交“主控再研究怎么接”的半成品：主控在 M0 固定接口，并在每次合入立即跑真实入口集成测试。

四路共同结果格式：实现文件/完整 SHA、离线命令及 exit/JUnit 路径、新增回归证明的具体行为、所需共享文件接线、模拟器/真机未测项、下一依赖。不得用“upstream 已有”关闭任务；不得只改 prompt、放宽 gate 或把错误转成成功。

### Lane A · 虚拟屏、helper、后台服务与链路（接 AWAKE/CAP-3 平台部分）

**目标**：让 vivo 的同一虚拟屏在真实任务时长内可观察可操作，FGS 在规划前生效，断链与新 lease 可恢复且主屏不受影响。先验现有 DisplayAwake/inline 方案，再按证据修，禁止另建传输体系。

**白名单**：`m0c-lib/src/main/java/com/pocketagent/helper/`、`m0c-lib/src/main/helper/com/pocketagent/helper/`、`L:display/`、`L:care/`、`L:selfcheck/`；`A:AgentRunService.kt`、`A:KeepAwake.kt` 与对应测试。若 SC 在途仍改 selfcheck，先等其合入再进入；`M0cService/DeviceBackends/manifest/EngineSession` 仍按单写者规则。

**顺序**：A1 日志与 inline/帧新鲜度、DisplayAwake 故障测试；A2 FGS 启动确认/失败返回与释放；A3 Settings/冷热 launch 实际落屏与一次启动语义；A4 Wi-Fi/调试切换、旧 shell/lease 清理、进程/boot重新装配。launch 的 MSP 补丁先复用。

**交付**：M1、ALIVE/LINK/BOOT 平台侧通过；shell 身份探测/断链停止/重建回调契约；能区分 FGS失败、CPU睡眠、display睡眠、采集停滞、App无变化。模拟器只能覆盖可支持部分，vivo隐藏接口不作离线保证。

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-lib:testDebugUnitTest -Pmiodo.unseeded --offline
/opt/homebrew/bin/bash loop/tools/vivo-watch-test.sh
```

专注现有 DisplayAwakeTest、DisplayFlagsTest、配对/lease/截图与 care 测试，加一条用当前集成路径验证 FGS 启动顺序的回归。设备测试仅主控执行；A 的完成报告不能把未上 vivo 的 30 分钟保活记 PASS。

### Lane B · 微信无树观察、动作和读发完整链（接 SC + CAP-2 动作部分）

**目标**：在微信 8.0.80 的 0 节点页面完成读消息、定位/输入、会话核对、批准后只发一次，并保留断链后待核对状态。

**白名单**：`A:crossapp/`、新增 `A:wechat/`、`A:mika/GateScreenPort.kt`、`A:mika/ScreenObservationMedia.kt`、`A:mika/ObservationWindowTree.kt`、`A:display/TextScreenFallback.kt`、`A:vision/` 中帧绑定相关文件及对应测试。`C:contracts/`、`C:engine/`、`C:send/` 如需类型/门禁调整，先由主控授予具体文件独占；默认禁止私自扩散。helper 和设备提交实现从 A/主控端口调用。

**顺序**：B1 消费 SC 现有 OCR，收敛无树观察；B2 帧绑定 OCRTarget、Unicode composer 输入/读回；B3 ConversationProof + 本方新增气泡收据；B4 durable intent/审批/恢复；B5 联系人歧义、长文、跨App和API37短信动作回归。SC/CAP-2 在途同路径修复先合入，避免覆盖。

**交付**：WXREAD/WXSEND/CROSS 的 fake无树 fixture、各 checker、同名/换窗/坐标缩放/键盘变化/重复消息/断链矩阵；保留审批认证与 Stop，owner 拒绝零提交，Unknown 不重发。不得使用受信 Inbox extras 冒充微信身份。

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest --tests 'dev.pocketagent.agent.mika.*' --tests 'dev.pocketagent.agent.crossapp.*' -Pmiodo.unseeded --offline
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-core:test -Pmiodo.unseeded --offline
```

新增微信测试在新包中显式加入自己的 Gradle测试命令，不能只跑旧 suite。至少让“所有坐标直接通过”“把输入框清空当收据”“Unknown可自动再发”“只按标题认人”四个错误分别被真实接缝测试捕获。

### Lane C · Mika 日常能力装配：系统、网页、文件、附件和常用任务

**目标**：把 B01/B07–B13/B23 中已有的独立实现接入默认引擎，形成可见工具/实际端口/任务结果一致的完整能力；优先复用现有文件沙箱、SystemIntent和浏览器 App，不引入第二套权限/存储。

**白名单**：新增 `A:mika/capabilities/` 装配 adapters、`A:files/`、`A:scheduling/` 中系统任务解析部分、`C:sysintent/`、`L:routines/`、已有附件解析层及对应测试。B独占 GateScreenPort，D独占 TriggerRuntime/Memory/History；C 通过 M0 约定 adapter 注入，不修改这些文件。新增权限/依赖/manifest 一律交主控审查并串行接线。

**顺序**：C1 system intent/闹钟/日历/联系人/电话并校验真实结果；C2 FileTools→Mika bridge与SAF撤权/冲突；C3 浏览器多页来源、下载和分享；C4 文档提取/图片OCR/排队附件权限；C5 常用任务录制重放和capability registry集成。没有后台浏览器端口不妨碍先完成浏览器 App 路线。

**交付**：SYS/TIMESET/FILE/WEB/ATTACH/ROUTINE 用例，及通过真实 Mika dispatcher 的正反集成；电话/短信/分享仍走B提供的批准与提交契约，日历不得沿旧主屏handoff结束。设备不可用项明确记录并交主控完成。

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest --tests 'dev.pocketagent.agent.files.*' --tests 'dev.pocketagent.agent.display.FileToolsInPlannerTest' -Pmiodo.unseeded --offline
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-core:test :mika-loop-core:test -Pmiodo.unseeded --offline
```

旧 FileToolsInPlannerTest 只防旧能力回归；必须另外交新 Mika adapter 测试并在报告写出实际命令。CLK/CAL/CON等模拟器 E2E 由主控在取得相应App/账户条件后运行，不能把未运行的checker当通过。

### Lane D · 冷运行、定时/恢复、记忆/模型、语音与证据闭环

**目标**：让没有聊天 Activity 的任务能按期开始、出故障能接续，文字/语音共享同一任务与审批；所有日常运行可诊断。D 的工作分小提交排队，不另外拉出第五条车道。

**白名单**：`A:trigger/`、`A:queue/`、`A:memory/`、`A:history/`、`A:usage/`、`A:ModelTrace.kt`、`A:ConversationHistory.kt`、`A:mika/MikaMemoryPinning.kt`、`A:mika/MikaModelChain.kt`、`MikaChatModel.kt`、`MikaFailover.kt`、`FailoverChatModel.kt`、`C:resume/`、`C:memory/`、`C:trigger/`、`voice/src/`、`U:voice/`、`loop/f7/`、`loop/tools/` 与对应测试。禁止读取真实key存储/改UI；model相关先等MSP最终补丁合入，不覆盖在途修复。FGS实际生命周期由A负责，D消费其接口。

**顺序**：D1 先在 M0 交无损真机runner/summary日志协议和release导出后端；D2 冷 host + 计划窗口/boot/恢复；D3 memory/helper真正注入、history与queue附件迁移；D4 ASR/TTS与Duplex/认证/路由隔离；D5 模型故障与用量/长历史/数据升级整合。D1 的最小集先解除其他车道真机证据阻塞，不等 D5 全做完才交。

**交付**：SCHED/RECOVER/MEM/HIST/VIN/VCALL/MODEL/TRACE/DATA，用假时钟、断网、进程恢复和同一 session 实验；release导出的安全字段契约；新用例注册、vivo无清数据模式、所有旧失败可保留。没有真实声学测试不能宣布免提打断合格。

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :voice:testDebugUnitTest -Pmiodo.unseeded --offline
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest --tests 'dev.pocketagent.agent.VoiceRouteIsolationTest' --tests 'dev.pocketagent.agent.mika.MikaHistoryTest' --tests 'dev.pocketagent.agent.trigger.*' --tests 'dev.pocketagent.agent.memory.*' -Pmiodo.unseeded --offline
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:testDebugUnitTest --tests 'dev.pocketagent.appui.voice.*' -Pmiodo.unseeded --offline
/opt/homebrew/bin/bash loop/f7/run-case.test.sh
```

主控每批合入串行跑 §5 总回归，处理共享装配；为有缺口/矛盾的证据补测，不无理由重跑全部。每日把四路进度更新为“实现/已合入/离线通过/模拟器通过/vivo通过/未解决”六列，禁止一列 Done 混写。

## 7. 风险、证伪实验与替代路线

### 7.1 Pre-mortem：如果四周后仍不好用，最可能卡在哪里

以下是主观工程判断，**不是统计结论，原因可重叠，概率不相加**。先用最便宜的观测把它们排掉。

| 失败机制 / 粗概率 | 最早信号 | 最便宜的判别与处理 |
| --- | --- | --- |
| 旧引擎修复/未接线helper被当成Mika完成，50–70% | 工具列表缺文件/系统；只有旧planner测试，真任务unsupported | M0跑真实装配的fake任务，列出实际offered tools和port调用；N行不关闭，C/D先接线。 |
| vivo display组仍睡或隐藏调用失效，30–50% | MiodoAwake unavailable；15/60s后新采集仍是旧内容，input无效果 | 同APK的自检页60s静置后探针动作，拆开采集时间/内容序号/设备状态；确认是睡眠还是静态页，按§7.2平台实验分支。 |
| OCR能读但会话/动作目标证不出来，45–65% | 微信始终point_not_addressable；同名误认；草稿读回不完整 | B用三张合成无树帧跑完真实gate，立刻定位卡点；再用自有会话测试资料页→聊天的完整链，优先证明身份与输入。 |
| Unknown/重连/boot造成重复外发，15–30% | 同一intent多个submit；重启变成全新发送 | 在预留/提交/收据三点杀进程，核对持久账本和提交数；先修状态机，不继续扩大真实发送试验。 |
| 后台定时依赖Activity或权限假绿，40–60% | 前台按“立即运行”能过，冷进程到期无日志 | fake host==null + 真机正常回收后一次合成提醒；冷入口独立验收，不能手动打开聊天预热。 |
| 四路共享大文件互踩、CI资源争用，35–55% | 同一EngineSession被多路改，旧补丁复活，daemon频繁137 | M0落实共享文件单写者、一次一批装配；小范围测试并行，总回归串行。 |
| 语音声学/音频路由与单测相反，30–50% | 自声误识别、打断吞首字、认证仍收音 | 主控先免提/耳机各一轮录音与时间标记；把AEC真实状态和静音时点记录，不靠参数猜测。 |
| release没有证据或测试清掉用户数据，25–45% | 只能debug run-as；真机执行pm clear；原始失败日志丢失 | D1先交release摘要/无损runner；设备身份和reset策略做测试；缺采集则UNVERIFIED。 |

总判断：在 M1 保活有效且 B 的三段无树fake闭环通过的条件下，两周内全范围完成并在 vivo 验收的概率约 **40–60%**；四周约 **65–80%**。未满足这两个条件前不应用该区间承诺工期。最大不确定是微信身份/发送证明与 vivo 长时后台，不是源码量。M1/M2 每取得一个关键结果就重新估计，不能沿用这里的先验当保证。

### 7.2 尚未列入在途派工的替代路线：仅为判别备选，不更换唯一执行路线

以下均保留一个喵办 APK、Mika loop、虚拟屏与配对 shell helper，不依赖 root、不回退主屏或借语音 key。概率为实验成功/值得继续的粗判断；实验交主控执行，本轮未做。已查本地 Mika helper/ScreenReader 和现有帧协议再列方案，避免先重造采集器。

| 路线 | 能解决什么、与主方案差别 | 最便宜证伪实验 / 预算 / 阈值 | 继续条件与主观概率 |
| --- | --- | --- | --- |
| A：helper侧按display显式恢复电源状态，按需复活而非仅定时userActivity | 当per-display userActivity签名存在但无效时，检验同一shell身份是否能恢复本display。保留实际flags，绝不调用默认屏全局唤醒。 | 先只读记录当前helper可见的display/group/power状态和反射方法；主控在自检页睡后试一次受控display调用，≤30min；60s后探针变化、主屏熄灭状态不变才成立。任何权限拒绝或波及主屏立即否决这条。 | 20–40%；API37接口可用性未验证，不能仅凭反射得到Method就进入生产。 |
| B：同helper内A/B虚拟屏创建flags/电源组组合 | 判别“OWN_DISPLAY_GROUP让输入不计活跃”与“vivo采集/进程冻结”；不是改用主屏。 | 参考现有DisplayFlags测试，做仅改变一个flag的实验变体；两变体同一测试页各静置60s，记录焦点/输入/帧/主屏，≤1h。只有持久保活、虚拟屏独立输入和主屏隔离全部成立才继续。 | 25–45%；任一隔离能力倒退则丢弃，不把“合并组后主屏常亮”当解决。 |
| C：使用已有视频流的最近解码帧，作为OCR采集源并带新鲜度 | 区分“静态截图链卡死”与“虚拟屏真的睡”；现有stream/keyframe协议可复用，无需新APK或模型视觉。 | 同一次自检动态页并行比较inline帧与最近流帧的时间、内容序号；静置后各采3张，≤30min。流更新而inline不更新才值得切换；两者都停即否证采集替换能解决睡眠。 | 有效区分原因概率60–80%，单独修复保活概率20–40%；不能拿流已连上当帧有效。 |
| D：本地OCR多帧融合 + 文本锚点/少量图标模板 | 微信没有文字的返回/加号/发送切换图标不能单靠OCR；用布局锚点生成候选，仍由新鲜帧绑定目标和gate执行。 | 先用自有脱敏截图离线标注20张：键盘展开/收起、字号变化、明暗色、同名会话；查目标位置而不执行。阅读候选召回≥95%，发送/收件人关键位置20张零误选，≤2h；再在本App自检布局验证坐标变换。 | 50–70%可提升定位；20张只是最低判别样本，绝不是安全误判率证明。模板不负责身份证明。 |
| E：联系人资料页建会话证明，再回聊天做连续性核验 | 微信不暴露内部route时，用真实可见资料和主人确认取代捏造chat ID，解决同名聊天。 | 两个同名自有联系人/一个群，通过资料页区别微信号或成员，再回聊天与批准前各核验一次，≤30min；无法区别或链路断裂就不生成可发送证明，继续修资料识别。 | 55–75%；主要不确定是该版本/账号资料可见性与返回后的连续性，不能只核标题。 |

选择规则：先测主方案 DisplayAwake 和 SC 完整 OCR 链；发现具体失败后只启动能判别该失败的最便宜实验。A/B 是平台替代，C 是采集替代，D/E 是微信无树补强。不能因已有余额/模型可用就先上付费视觉、换引擎或安装其他App。视觉模型未来若确需加入，单独使用已批准的模型账户与能力探针，不是上述方案的隐含依赖。

### 7.3 红队与主理人决定

红队优先尝试：同名联系人切换、键盘弹出后旧坐标、对方发送与草稿相同的文字、发送后立即断链、旧审批卡在新lease点击、冷进程的闹钟、恢复历史后语音重念并触发二次同意、网页内容冒充主人命令。每项都要用实际提交数/账户/会话/内容和状态账本判，不用模型最后一句话判。

如果由我负责交付：先以M1和B的观察/动作/会话证明作为第一轮判别，直接暴露最难的vivo与微信问题；同时让C接已有能力、D先交诊断/冷host。能力范围保持完整，只按依赖顺序推进；任何未测或阻塞留在账本上，直到M6由同一冻结候选和实际日志关闭。保留主控对取舍和发布的最终决定权，四车道不自行缩小功能或放宽门禁。

## 8. 结案提交物与本轮交付边界

最终主控应有：能力表每行的候选SHA与vivo证据、四路实际交付及未解决项、六模块离线/JUnit、模拟器与vivo完整尝试清单、单包release APK/哈希/保留数据升级结果、三天日常记录、恢复与日志导出说明。发布/上传另按tt的具体授权执行，不能从本计划推断获准发布。

本轮完成的是这份源码与证据驱动的后端计划。事实来自当前基线源码、点名的已有报告，以及派发简报中明确给出的vivo事实；风险概率与工期是推断。vivo原始自检归档、在途四项最终SHA/重跑结果、DisplayAwake的真实效果、微信OCR动作/会话证明、声学实测、冷host与release证据均尚待后续实施或验收。历史 `FULL-PLAN.md`、`MIKA-PORT-PLAN.md`、`TEST-FLOW.md` 和 `VIVO-CLOSURE-1129.md` 用于范围/旧证据对照；与本次“全部功能完善可用”、Mika默认、单包和虚拟屏路线冲突的旧建议，以当前派发要求及本计划为准。
