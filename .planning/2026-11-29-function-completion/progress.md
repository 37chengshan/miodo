# 进展

- 2026-11-29：用户直接要求继续完整功能迭代；确认上轮 branch 已推送，不复用旧派单 IDs。
- 读共享边界、旧任务约束、memory 索引，当前目录无已有 planning 文件。
- 开始源代码复核，尚无应用源码改动、无新设备动作。

- pass1：MikaCardLedger、MikaPathSafeStop、CrossAppSendStage + appui compile 成功，12s。
- pass2：core DispatchGateSend 六项通过；agent 编译发现 nullable codec 捕获，已用局部 val 修复。
- pass3：MikaSegments、SendRecoverySnapshot、PendingSendRecovery、SendLedger、PendingSendRescue、RetainedRunLedger 均通过，BUILD SUCCESSFUL 18s。
- 继续完善本地主人核对工作流（纯 owner 输入、零模型/零发送、框架问题不进入 assistant 历史）；尚未最终集成测试。

- pass4 捕获新恢复UI路径直读 Android资源导致 host资源缺失，已改为现有 TextKey/ResourcesTexts/FixedTexts 机制；未加生产测试绕过。
- pass5 相关测试均过，24s。首次全量 full-1 5m7s 完成，4项失败均为既有源码约束：旧循环分段断言2、stage selector1、输入词汇CJK检测1；已按真实新行为修订，输入词汇抽为 SendReviewWords 并逐行解释语言匹配。其余模块继续跑完，未将首次失败记为全绿。
- 自审补修：父任务终态不能随 loop线程的模型清理丢失；真实 MockWebServer session 测试增加 producer card最终Done断言。SMS fill阶段禁用“返回保存草稿”，避免跨App填好正文后离开composer。
- 微信知识库移除与当前vivo证据冲突的无障碍开关建议，补同名/账号核对、只认可新增本方气泡和未知不重发规则；没有虚构微信内部ID。两份内置目录同步修改。
- SendLedger：含 @ 的会话route使用Base64定界，兼容旧记录；失败的SharedPreferences commit恢复旧内存状态，避免Unknown调用后立即读出乐观Delivered。

- pass6：迁移后的源码约束、Mika segments/trace、恢复、真实session export与core dispatch回归成功，13s。
- full-2：六模块命令与assemble全部成功，5m48s；6330项、0失败0错误1跳过；m0c-lib 438项复用前轮缓存，其他五个test任务执行（不可称全部重新执行）。已保存full-2-summary.json。Bash3.2 runner104/0。
- 后端实现已提交8af511c1ced011c5fa117ab1f56a709193674e6c，尚未推送，等待完整集成验证。
- 反向合入主控已提交的vivo-int@dea2128f4937967dc3f90503e910c8395ac12744，生成本分支merge98cc1bb13291cc574ea139553051cd930888c152；无源码冲突，UI代码完全沿用owner提交，只去掉UI-SYSTEM报告一个EOF空行。未改动vivo-int分支。
- 合入后补充：Mika trace turn按task累计；Mika factory两端核对取消/任务身份；未知结果资料读失败在本地提示，不崩UI；发送最终记录区分ObservedScreen与OwnerReview，主人文字核对不会冒充原始指纹认证；已结算发送不被迟到Unknown重写。pass7进行中。
- 下一步：pass7通过后六模块full-3并assemble；代码冻结提交后，仅5560运行新APK的短信草稿/一次发送及跨App读→填→发；再写FUNCTION-CLOSE-1129报告、证据与推送。微信稳定身份仍需要真实微信资料和vivo验收（目前没有可用原始资料证据），不能标为代码闭环。

- pass7成功36s，已覆盖最新UI About入口、Activity冷ledger、真实session producer终态、停止归属、trace累计和账本终态保护；当前开始full-3最终集成全量。

- 当前应用源码已冻结用于full-3，后续仅收紧F7检查（不改变App代码/验证输入）：要求最终XML为正确号码且composer存在且为空，补3个反例。此前checker虽读取composerText，却未纳入sentExactlyOnce。Bash3/5最终runner预计107项，待实际结果。

- full-3 完成7m12s，voice的aSentenceThatIsNeitherPhraseKeepsTheWindowOpen失败（NoSuchElementException at424），其余模块过；最终候选尚未全绿，不能忽略。本轮尚无设备安装或执行。开始隔离复现并保留full-3日志/汇总。
- Bash3与Bash5 runner当前109/0；收紧后的checker用旧API37真实XML回放核实header与Compose空态形状（仅形状检查，不改旧业务结果、不虚构新发送）。原生Messages空态没有EditText，以Compose:Draft:Send子节点voice-record affordance证明空框；非空字段仍优先拒绝。

- voice失败已定位到测试发布竞态：VoiceConversation先发布Speaking，再调用tts.speak，测试跨线程立刻对空ArrayList.single()；隔离原测试成功7s。用TTS创建阻塞锁定这一合法窗口，并确认未播放提示不能批准；fixture改为CopyOnWriteArrayList+CountDownLatch等待真实句柄，保留single()对数量的断言，没有改生产VoiceConversation。整个VoiceConversationTest成功6s。
- 当前full-4执行最终全部六模块命令（其他已通过报告可缓存，voice测试重新跑全262项）；Bash3与5最终runner均109/0。

- 收尾自审补一项兼容性：普通SMS/会话记录继续使用旧APK能读的bodyKey格式，仅route包含@时才Base64定界；否则回退旧APK会不认识新unknown标识。新增原始@分隔reader兼容回归。pass8进行中，之后full-5将是这一冻结候选的最终命令。

- full-4成功49s（这是full-3除voice竞态修复后的六模块一致性校验，主要缓存），但随后普通记录兼容补丁需要再验；pass8已完成，full-5现在开始。最终测试统计预计6336而非此前6330/6335，必须以XML实数为准。

- 迁移后的关键接缝另有可确定复现的问题：不同Mika stage在同一wall-clock tick复用provider call_1，会把两个已执行动作写成同一个actionId。新增真实gate/input测试先红（1项1失败，22s，两个physical输入但journal identity仅1），不是假想风险。修复GateScreenPort每实例UUID namespace+单调序号，普通输入与system intent共用；provider callId仍原样，审批/账本taskId不变。定向green后full-6是最终候选，不再做无关优化。

- full-5成功4m48s（随后动作ID确定性回归先红，已修），actionid-fixed成功8s。
- 新派单Title：EngineSession复现先红7s；加入PlanContext.thought独立snapshot、LlmPlanner JSON顶层thought流式/whole回填、Root-only字段识别（保留旧reply nested兼容）、ThoughtBuffer.replace保留8KB/4Hz/Stop、EngineSession只订阅明确进度。transport.raw reasoning仍存在，不按Title字样过滤。new prompt要求thought首字段，无新增模型调用。
- Title定向fixed1成功13s、fixed2成功8s；新增rawTitle隔离、明确进度live与Stop、stream/whole、嵌套/引用元数据、合法Title内容和snapshot不重复测试。
- 尝试新task的passive task-update被dispatch_inactive拒绝（ctx_6bd462a8333c，request8bb78f6a-6039-4013-b16c-ec944fa46917），未取得回执；当前full-6真正最终应用源码校验，之后立即冻结提交→5560实际回归。不要再加不相关优化。

- 新dispatch状态已只读核实：ctx_6bd462a8333c / run_2747741c0a4e 为start_unknown、turn_start_unobserved、live，task pending；不是取消指令。worker-show明确“恢复并报告可正常结算”。task-update因未active被拒，不反复重试；收尾用新IDs worker_done，若失败按实际回执恢复。

- full-6完成5m3s：agent2506/0/1skip、core与mika/lib全过、voice262/0，appui760中6失败，均是原测试fixture仍把raw reasoning当可见thought（EngineThoughtTest5项、EngineStreamStopTest1项）。没有重新打开rawUI通道；更新fixtures到显式thought snapshots，保留成功/失败/Stop/节流全部原断言；真实挂起HTTP fixture同时发Title原始reasoning和thought内容，以验证来源隔离及socket取消。定向appui回归进行中。
- 此后只有appui测试fixture改变，应用APK代码与full-6一致；通过定向后进行full-7最终一致性校验，可与5560真实业务回归独立并行（禁止改应用源码，除非真实设备失败）。

- AppUI Typed-thought fixtures与真实HTTP取消定向回归通过14s。代码提交19646b1e5c7511214b706ccb35e231751bbd744e；full-7运行中，当前代码与已assemble的full-6应用源码相同（后续仅test fixtures变化）。
- 5560已安装同包unseeded debug且保留数据；candidate.json保存源tree、APK与设备base.apk hash一致证明：f13c04d39fc31b1b4cc8bf00f9795e1007bba608155eb09e6b278b3d24cbd5c8，119715498 bytes。证据根device-19646b1e-20261129T173330Z，开始msg01 main/mika。没有操作5558/vivo，没有安装额外包。

- full-7成功1m4s：六模块报告合计6344，0失败0错误1skip；只appui760重新执行，其余五套复用full-6已通过且输入未变的结果。offline/summary.json和final-gradle.log已保存。
- 新APK msg01 main/mika PASS：source19646b1e，case regression/msg01/20261130-013425，Done、Draft列表原文和555-1234可见，sent5→5、0气泡、notSent=true。已人工看PNG，未发送。
- 开始msg02一次独立合成正文（/tmp/miodo-function-msg02-body），F7_SMS_STAY=1；不得重复同一未知intent。

- msg02第一轮BLOCKED已证实为本轮启动参数遗漏：F7_APPROVE_SEND未设，runner默认发deny。当前run m1-ea3b0314的send action为approval_requested→denied，零dispatched，provider5→5；Mika停在询问是否重试，不是未知发送。已向用户明确说明并保留原BLOCKED。
- 明确F7_APPROVE_SEND=1重跑批准路径（approved/msg02；同一合成正文只在确认前轮零提交后重试，旧run被force-stop，不会自动补发）。
- 跨App final SMS仍有一个具体来源边界：PhoneApprovalContract未把SendDraftBook.confirmConversation接入guard，也未在有composition时拒绝被改正文；普通sendStageGuard有这些保护，SMS分支未继承。新增组件反例先红验证，随后只修这一直接迁移接缝，不做无关拓展。

- 微信方案status回传已成功，msg_febdcc954516；首次按旧run906发送被dispatch_run_mismatch拒绝，随后使用明确的请求方terminal地址，保留当前sender身份成功送达，未改/重置Orca状态。
- 最终Phone守卫full-8成功5m44s，6347项0失败0错误1设备skip；mika复用，其他五模块执行。summary.json/final-gradle.log/空FAILED-lines.txt已更新。
- 最终同包unseeded APK b26c1a81e1562d0a73e7664cff1bb4643351fdd79d08762084c48448541b2987 /121274918 bytes已安装，设备base.apk哈希一致；原M0c无障碍组件已恢复且dumpsys显示bound，无其他服务被覆盖。未继续付费模型任务。
- 三个主体候选业务样本按原verdict保存：msg01 PASS；默认deny的msg02 BLOCKED；显式批准的msg02在输入前FAIL，全部provider5→5，无新增发送。case-correlations.json明确manifestRunId为null、用唯一traceRunId关联，不回写原manifest。
- PhoneApprovalContractTest与修复7c0cfd0d已提交；微信方案9beaf015及后续路径说明为文档，不含微信实现。Function报告保留所有剩余阻塞，不以绿色单测宣称生产。
