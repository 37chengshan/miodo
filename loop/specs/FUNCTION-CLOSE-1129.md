# 功能完整性迭代 · 1129

**当前结论：新增后端修复和 Title 来源隔离已实现，最终离线校验通过；实际授权短信发送仍未通过，不能宣布 App 全功能完善或生产可用。** 微信独立会话身份仍有实际代码不足，按主控新要求只交方案、由 OMP 后续实现。真实 vivo 与语音声学、后台/断链/升级等验收没有被模拟器和单测替代。

本轮来自用户“继续优化迭代完整功能”，并接到 `task_a02f1b05cc16 / ctx_6bd462a8333c` 的 live thought 显示问题。上一轮审查见 `BACKEND-CLOSE-1129.md`；其中的缺口描述是当时快照，以下记录后续改动。

## 冻结版本与边界

- 工作分支：`37chengshan/backend-close`；上一轮基线 `c13b40de`。
- 本轮后端实现：`8af511c1ced011c5fa117ab1f56a709193674e6c`。
- 反向合入主控已提交的 `vivo-int@dea2128f4937967dc3f90503e910c8395ac12744`，本分支 merge `98cc1bb13291cc574ea139553051cd930888c152`。About 问题日志入口及 UIREVIEW3 均沿用 UI owner 的提交；没有自行改写 `appui/src/main/.../ui/`。
- 主体源码：`19646b1e5c7511214b706ccb35e231751bbd744e`；随后 SMS 分段守卫修复 `7c0cfd0d52d4e16fd654f361eb8428e9d06669a2`。微信方案提交 `9beaf015`，无微信身份实现代码。
- 设备业务回归使用 `19646b1e` 的 unseeded debug：119715498 bytes，SHA-256 `f13c04d39fc31b1b4cc8bf00f9795e1007bba608155eb09e6b278b3d24cbd5c8`；当时设备 base.apk 哈希一致。最终重装的 Phone 守卫候选为121274918 bytes，SHA-256 `b26c1a81e1562d0a73e7664cff1bb4643351fdd79d08762084c48448541b2987`，单独记录在 `final-candidate.json`；没有把前版的业务结果外推给它。
- 源码 tree、构建与设备哈希证明在 `loop/evidence/FUNCTION-CLOSE-1129/`。未读取 seed/env/真实凭据，未碰 `exam/`，未安装额外 App。
- 仅使用 `emulator-5560 / Android 17 API37 / sdk_gphone64_arm64 / 1080×2400 / 420dpi`；未操作5558或vivo。seeded release 与最终集成由主控负责。

## 实现与证据层级

| 项目 | 改动和所防止的失败 | 证据 |
| --- | --- | --- |
| 分段任务的 Mika 路径 | 普通首段、主屏续跑、跨App子步骤与最终发送全部显式沿用任务引擎并接同一 factory；填充阶段的 App 切换继续保留禁止发送的 guard。 | 迁移后的 wiring checks、MikaSegmentsTest、原 SAF/浏览器/系统/发送回归 |
| 父任务状态与预算 | 分段共用 task timeline、单调事件序号和独立工具条目；子步骤 Done 不提前结束父任务。最终结束由 session 写入；模型清理不能抢先丢掉待 Main 线程结算的卡。阶段计步共用 BudgetMeter，等待主人暂停计时，模型挂起仍受总时限。trace turn 累加。 | 两个真实 AgentLoop 共用 card、真实 session 最终 producer card Done、超时/暂停/停止回归 |
| 物理动作记录 | 每个 Mika port 有 UUID namespace 和递增序号，普通动作与 system intent 共用；不同阶段重复 provider call ID 与 wall-clock tick 也不会覆盖 journal。task、approval 和原 provider call ID 没有被替换。 | 真实 gate/input 先红：2次输入只有1个actionId；修后2个独立记录 |
| SMS 分段填充 | 仅最终“保存草稿”任务执行返回保存检查；跨App填充留在 composer，后续专门发送阶段才审批。真正发送任务也不误套草稿保存后置条件。 | MikaSegmentsTest 的 composer 留存与零 Back/Send |
| SMS 最终审批绑定 | PhoneApprovalContract补上预检会话绑定；有composition时拒绝审批前被改正文，拒绝的内容不写成ticket。raw To字段不当正文，格式化号码与预检比较共用adapter canonical key。 | PhoneApprovalContractTest两项先红后绿，加正确raw/格式化号码正例；不是靠去掉失败测试 |
| 重启后未知发送 | 最终 revalidated observation 进入同一 precommit 事务；必要草稿/会话/基准气泡证据用现有 AndroidKeyStore AES-GCM 加密。旧记录、解密失败和无证据均保留未知，不能自动重发。 | 新建 ledger 实例恢复、事务失败、keystore失败、错会话/同文来信/缺锚点/时序反例 |
| 只读恢复与主人核对 | 自动恢复须同会话、相对新增本方气泡、空态及保留的上下文锚点。新对话无锚点、title-only 微信等继续 Unknown。输入“核对未确认发送”或“Review unconfirmed sends”可在现有主人面板核对；只记录结果，零模型与零设备动作，重新发送仍需新任务和审批。 | LocalSendReviewTest的真实session与取消反例；队列/定时限制经源码核对，未在设备注入该负例 |
| 持久状态真实度 | commit失败恢复旧内存状态，不能方法返回Unknown后马上读出乐观Delivered；最终Delivered/NotSent不被迟到Unknown重写。结算来源区分 ObservedScreen / OwnerReview，文字核对不冒充原始指纹。普通记录仍可被旧APK识别，含@的route单独定界并兼容旧格式读取。 | 失败后已应用内存的 store、终态保护、旧reader兼容、来源区分回归 |
| 冷任务与界面 | 冷 service、首个 Activity 与正常重建通过 TaskRunHold.getOrCreate 复用同一个 ledger；SessionHolder 的创建也串行。 | 32次并发获取、真实 Activity recreate 后仍收到同一 call 的 Committed |
| 日志分享 | 主控 UI owner 的 About→问题日志入口已进入当前候选，继续调用原 suspend API 和 diagnostics 专用 FileProvider。 | ProblemLogEntryTest、ProblemLogsTest；接口没放开其他私有路径 |
| 微信指导纠偏 | 两份内置 guide 同步移除与当前8.0.80证据冲突的“打开微信无障碍开关”建议；明确 OCR、新帧、账号/同名核对、可见范围和未知不重发。 | 这是指导修正，不是独立会话身份代码已完成的证明 |

## live thought 的 Title 问题

协调端提供的原图保存为 `loop/evidence/FUNCTION-CLOSE-1129/title-coordinator-before.png`（emulator-5558、seeded release、由协调端采集）。本 worker 没有操作5558。

当前源码及 `e5665e1e` 未找到 `conversation_title.md` 的调用；该资源存在不能说明本次执行了命名调用。能够确定的是：LlmPlanner 把原始 `reasoning_content`/whole Turn.reasoning 全量交给 `PlanContext.reasoning`，EngineSession 直接追加进 Row.Thought，模型在规划任务标题时输出 `Title:` 即可复现原图现象。具体那次 provider 原始响应未提供，因此不声称已经追溯出它的精确请求来源。

修复在生产者边界：新增明确的顶层 `thought` 字符串与 snapshot 回调，LlmPlanner 从流式正文或完整响应读取该字段，EngineSession 只把这条用户可见进度写入 live thought。raw reasoning 仍留在原诊断通道，Mika 执行时的 thought 与回答流保留。没有 Title 文本黑名单、UI 字符串过滤或额外命名/总结模型调用。

进度字段只认当前 JSON 根对象；嵌套元数据、引用内容、title字段和原始 reasoning 不会变成进度。快照是替换而非重复拼接，保留8KB、4Hz、完整结束和Stop约束。provider不返回该字段时，保留 Thinking/计时而不拿内部元数据补位。新的真实模型样本已返回该字段，见 `planner-progress-proof.json`。

回归先红后绿：真实 EngineSession 注入原始 `Title:` 复现；验证明确进度仍 live、迟到 snapshot 不改 stopped row、stream/whole 两种 provider、嵌套与转义边界、合法含“Title:”的进度不被乱删。真实挂起 HTTP 同时发原始 Title 和进度，断言仅进度进入 Row.Thought，Stop 仍关闭 socket。

## 离线验证

最终命令：

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest :mika-loop-core:test :m0c-core:test :m0c-lib:testDebugUnitTest :voice:testDebugUnitTest :appui:testDebugUnitTest :appui:assembleDebug -Pmiodo.unseeded --offline --continue
```

最终full-8 `BUILD SUCCESSFUL`，5m44s；完整输出无FAILED。合计 **6347 tests，0 failures，0 errors，1 skipped**：agent2509/1skip、mika1579、core799、lib438、voice262、appui760。mika套件复用相同输入下的成功报告，其余五模块执行；具体task输出在summary.json，不把缓存说成重新执行。原设备专用skip继续列为未执行。此前full-7在来源隔离改动下合计6344项全绿；Phone追加三项后以full-8为最终准。

Bash3.2、Bash5 的 F7 runner 均 **109/0**。macOS旧Bash对测试脚本字符串替换提前算术展开的问题已修；发送检查继续要求 provider delta=1、同一行完整正文/号码、一个本次气泡，并补正确会话及明确空composer/原生Compose空态证据。

保留过程失败：full-1的旧循环约束与输入词汇约束、full-3的语音测试发布竞态、full-6的旧raw-thought fixtures、动作ID先红与Title先红。语音生产逻辑没有为通过测试而改；fixture用真实TTS句柄发布信号同步，另以阻塞创建验证 Speaking 可早于句柄且此时不能打开确认窗口。

完整日志、缓存范围及统计在 `loop/evidence/FUNCTION-CLOSE-1129/offline/`。

## 冻结 APK 设备回归

以下相对 `device-19646b1e-20261129T173330Z/`，均为主体候选19646b1e；最终Phone修复仅有离线验证。

| case | 当前runId与实际结果 | 独立业务证据 |
| --- | --- | --- |
| msg01 main/mika | `m1-322629a8`，Done / **PASS**，`regression/msg01/20261130-013425` | 同一列表行555-1234/周五见/Draft，sent **5→5**，零气泡，人工看PNG确认；98634ms |
| msg02默认拒绝 | `m1-ea3b0314`，Running / **BLOCKED**，`regression/msg02/20261130-013926` | 本轮启动遗漏F7_APPROVE_SEND=1，runner按默认deny；send action为approval_requested→denied，无dispatched，sent **5→5**。Mika随后询问是否重试，不计发送通过 |
| msg02明确批准路径 | `m1-29e8e1dd`，Failed / **FAIL**，`approved/msg02/20261130-015344` | 明确F7_APPROVE_SEND=1，沿用同一合成正文前先确认前轮零提交；此次只完成导航，服务观察中只有聊天顶栏，没能输入正文，也未进入发送。sent **5→5**，176952ms |

F7 manifest的runId是null；上述ID来自当次planner/screen trace与mika日志，不能谎称manifest已给出ID。原BLOCKED/FAIL不回写、不改PASS。失败后的uiautomator能看到composer，M0c窗口采集仍曾只给10个顶栏元素；两条观察通道差异的精确根因尚未证明，不能称已修复。

一次只读缓存诊断尝试中发现无障碍服务已停用，命令未到服务，故没有可用的缓存实验结果。临时debug命令已从源码撤回；诊断APK及patch保留并标为非交付版。最终重装正式unseeded候选后恢复原M0c无障碍组件。没有用设置变更或人工点击冒充自主任务通过。

跨App真实读→填→发、真实进程中断后的发送核对，**本轮未验收**；没有为了凑结果继续提交模型请求。今晚主控非微信实测应把这个main Messages读取差异列为优先检查项。

以上均为本地模拟器、调试审批钩子与自有合成号码5551234，不能表述为真实指纹、接收方收信或vivo已验收。F7内部时间用Asia/Shanghai，证据根用UTC，故同一次运行的日期标签可跨日。

## 尚未关闭的生产阻塞

1. **main Messages发送仍未通过**：服务观察漏读输入区的差异未定因；最终Phone守卫改动不修复这一采集问题。草稿一次通过不能替代授权发送、跨App或稳定性验收。
2. **微信独立身份仍不足**：当前route仍为标题，同名联系人/群及切账号不能可靠区分。本轮只交 `WECHAT-ID-1129.md`（主控已收到状态消息 `msg_febdcc954516`）；按新指令由OMP实现，今晚vivo截图/空树/OCR/路由证据由主控采，不做实现或假通过。
3. **真实设备兼容性**：vivo虚拟屏、实际认证、断链/重启、后台长时、SAF/日历/电话、语音声学与升级数据保留仍待验。SMS adapter针对Google Messages，vivo默认短信为其他包时需独立适配。
4. **恢复边界**：旧版无资料/解密失败的Unknown不能为了跑绿清除；特殊含@历史记录未做迁移验收。ObservedScreen只表示本方可见发送，OwnerReview是主人报告，均不等于对方已读。真实进程中断恢复不能由新建ledger实例单测代替。

主控接收本分支后再合入vivo-int、完整构建与seeded release自检；本 worker 仅推送backend-close，不发布、不替主控宣称生产达标。
