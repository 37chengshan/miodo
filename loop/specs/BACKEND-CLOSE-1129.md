# 后端收尾 · 1129

后续实现、Title来源隔离及最新失败证据见 [FUNCTION-CLOSE-1129.md](FUNCTION-CLOSE-1129.md)。以下保留上一轮c13b40de阶段的审查与短信六次记录，不代表当前候选已通过同样验收。

**生产结论：尚未达到生产水平。** 本轮后端审查及优先整改已交付；同一冻结 APK 在 Android 17 模拟器主屏模式下，短信草稿 **3/3**、发送 **3/3** 通过。微信身份、跨App引擎路径、重启后未知发送对账及 UI/真实 vivo 验收仍有阻塞；不能把这些样本和绿单测外推成整个 App 已稳定可用。

- 派单基线：`5f9c2bb2b6866ced46b6559c47c6648e18e44c9c`；工作分支 `37chengshan/backend-close`。
- 已合入 `37chengshan/wechat-ocr-1128-new`，含 B7 的 SMS classifier 补丁与最终诊断；合并无冲突。
- 追加合入 `37chengshan/lane-a` 的 `b74b74621d15839948ace4fb6d14df05042ee66e`；`446f2391` 已在基线。只增 boot/attach 失败可见性，不把空的 after-reboot 日志当设备通过。
- 范围：A1–A4、B1–B7、C1–C5、D1–D6/D6b；对照 `BACKEND-PLAN-1129.md`。代码和实现接缝由本 worker 自行审查，未分派助手。
- 设备：仅 `emulator-5560`；不碰 vivo、5558，不开新模拟器，只安装 unseeded 同包候选。
- 禁区：`exam/`、真实 key/配置文件、`appui/.../ui/`。仅推送本分支，合入与 vivo 发布由协调端负责。

## 审查发现（修复前）

1. B7：Messages 的 `Send to <number>` 仍被共享 SensitivityRules 判成 TERM，未到发送阶段就触发无意义审批；应按当前观察到的收件人选择页判断，不能信模型提交的 label。
2. B7：Mika 可在草稿未保存、甚至没有设备动作时把 SMS 草稿任务结束为 Done；需要真实草稿后置条件和经现有 gate 的返回保存。
3. 发送门：write-ahead 当前早于 prepare/rebind；若准备失败，持久状态却为 Dispatching，后续尝试可被 send_already_pending 永久阻塞；需确定最靠近真实提交且仍在提交前的预留时点，并回归未知结果防重放。
4. FGS：当前 await 在并行 watcher 中，超时只记录并继续规划，不能证明首个模型请求前服务已进入前台。
5. ColdDispatch：需核对无 Activity 时是否真的建立 EngineSession；仅 append + startForegroundService 不等于任务已启动。
6. 日志导出：现有 exportProblemLog 返回 File，需提供可分享 URI/Intent，并给 UI 具体调用 API。

## 实际修复与离线验证

| 项 | 改动与所防止的失败 | 回归 |
| --- | --- | --- |
| SMS 收件人误审批 | `SmsObservationEvidence.isRecipientChoice` 只接受当前观察到的 Messages 收件人选择页：同包、可见、非敏感、`Send to ...` 且不存在消息 composer。元素与坐标点击共用此判断；模型伪造 request.label 不生效。真实 Send SMS、composer 提交、其他 App 保持审批。 | SmsRecipientSensitivityTest |
| SMS 草稿假完成 | `SmsDraftCompletion` 接 Mika `beforeAccept`；草稿必须在正确会话列表行出现正文、收件人和 Draft 标记。正文还在 composer 时经原 gate 执行至多两次 Back（先收 IME、再返回列表）；空 composer/欢迎页继续办，不接受 Done。步数用尽后的最终回答同样不能绕过保存检查。 | SmsDraftCompletionTest |
| send_already_pending 假锁死 | `DispatchGate` 的 durable reservation 移至 prepare、final revalidation、rebind 全部成功之后、commit 锁内、真实提交之前。确定未准备成功不写 Dispatching；提交后的崩溃/Unknown 仍阻断自动重发。 | DispatchGateSendTest 的 prepare/rebind 失败、写前记录拒绝和一次提交 |
| 微信 gate 仍读空树 | `ApprovalEngine.installPixelObservationEnricher` 使审批、认证后核验、入队前核验和结果读取都使用真实截图 OCR；Mika 初始 engine 与换 App 后的新 engine 均安装。enricher 只能补 elements/ocrInput/channel，不能改 display/lease/generation/权限，跨窗元素拒绝，真实树始终优先。 | PixelObservationGateTest |
| 微信空输入框、键盘与标题 | 根据同次截图和实际 App window bounds 检测中性编辑框表面，空框也提供可寻址 OCR 编辑器；键盘在窗口外，不再用全屏下方所有文字拼草稿。绿色动作按钮、无边界平面、远处气泡不作为编辑框。`ocr:title` 从排除时钟/Chrome 的会话标题候选产生，不把状态栏时钟绑定给 recipient。检测失败无发送证明，不猜成功。 | WeChatComposerBoxTest、OcrObservationTest 与既有 no-tree matrix |
| 微信批准后物理动作仍被拒 | `InputPolicy.approvedPixelSend` 由 gate 从已成功认证、send guard、微信包、虚拟屏、真实 OCR hit 计算；仅该情况允许一次坐标 tap。其他敏感坐标、长按、双击保持原拒绝。仍经 fresh target/effect、一次 token、发送账本与提交锁。 | PixelObservationGateTest 的批准/取消/其他包矩阵，既有敏感点拒绝测试 |
| FGS await | planner 前直接等待真正 Foreground，拒绝/超时均零模型调用；旧发送的迟到结果不能失败新发送，失败关闭 thought。生产没有 Robolectric 判断或服务绕过；非服务测试显式注入 Ready，专门测试保留 deferred gate。 | EngineSessionForegroundTest、AgentRunServiceTest |
| ColdDispatch | 新 `MiodoApplication` 在进程启动时安装 bootstrap；AgentRunService 先进入前台，再在确有 cold entry 时通过原 SessionHolder/EngineHost 创建 Mika session，原 drain 随后接同一 window。冷 host 不再把服务拒绝当成功，删除被拒 entry；同 window 去重，take 写失败不执行。 | ColdDispatchTest、AgentRunServiceTest |
| 首轮附件 | OCR/PDF/文本预处理发生在 entry planner 之前；planner 与 Mika 用同一 run 缓存的已提取 parts。无视觉模型不再先发原图片，PDF 不先变乱码，失败以可读声明进入 planner 并发 notice。队列原始 bytes 存储保留。 | MikaAttachmentsTest、AttachmentProblemNoticeTest、QueuedAttachmentSeamTest、既有 vision snapshot 测试 |
| 问题日志分享 | 保留 EngineSession.exportProblemLog 的无正文脱敏 summary；新增 ProblemLogs.shareIntent、只覆盖 diagnostics/ 的非导出 FileProvider，附 content URI/ClipData/只读临时 grant。不会暴露 files/、配对或任意路径。 | ProblemLogsTest 的 URI 读回与私有目录拒绝 |
| Mika 发送收据漏接 | 真机链路审查和 fresh SMS 冒烟发现：Mika `done` 后外层 SendSettled 仍未收到结算，真实发送后误报 Failed。现将 GateScreenPort 的实际批准发送接回原 finishSend/ledger，比较发送前后同会话、正文、清空输入和新增本方气泡；Mika 的终态也受该收据约束，Unknown 不能被模型后续 Done 覆盖。 | SmsSendTargetTest、SendSettledTest、真实六次矩阵 |
| Enter 与重用消息 ID | Enter 只在真实 SMS/微信 composer 内归入发送，选收件人仍是导航。新增气泡按同正文的本方条数增加判断，不拿每条复用的 message_text viewId 当消息唯一 ID；正文/摘要中的号码不能成为 recipient。 | SmsEvidenceTest、既有重复消息/方向矩阵 |
| 日历跳主屏 | 虚拟屏 system shortcut 在 submit 前核对目标 display；需要主屏的旧 AddEvent 路线直接返回具体失败与虚拟屏日历 UI 路线提示，不先打扰主屏再报告失败。 | MikaSystemActionsTest，零 engine INTENT |
| 导出并发竞态 | run-end 自动导出与手动分享会用同秒同名 tmp/target，竞争可返回 null 或删除成功文件。现对一次完整写入加同步保护，连目录创建/替换也在同一保护内。 | DiagnosticExportTest：8线程×20次，共160次，所有调用均得到有效 JSON 文件 |
| F7 验收计数与隔离 | send-check 兼容数字和原始 Row 计数；msg02 同 msg01 一样保存 provider before count。收件人与正文须在同一条 provider 行，正文完整匹配，composer 不算气泡，仍要求 delta=1 和一个气泡。F7_SMS_BODY 可声明独立消息，F7_SMS_STAY 可要求留在收据页面；默认正文不变，绝不清 Unknown 账本。 | runner 101项，包括数字计数、已有短信、跨行假证明、前缀正文和脚本字面量 |

最终一轮执行：

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest :mika-loop-core:test :m0c-core:test :m0c-lib:testDebugUnitTest :appui:testDebugUnitTest :appui:assembleDebug -Pmiodo.unseeded --offline --continue
grep -n FAILED /tmp/miodo-backend-close-full-11.log
```

`BUILD SUCCESSFUL`，exit 0，3m37s；完整输出 grep 无匹配。五模块 **6053 tests，0 failures，0 errors，1 skipped**：agent 2481/0/1skip、mika-loop-core 1579/0、m0c-core 799/0、m0c-lib 438/0、appui 756/0。该 skip 是既有需要显式真实 ADB 的设备测试，不能记通过。`:voice` 本轮未单独跑测试，其编译作为依赖成功；不能称为六模块测试全绿。

`loop/f7/run-case.test.sh` 最终 **104 passed / 0 failed**，bash 语法检查通过。最终完整 Gradle 输出、空的 FAILED-lines.txt、JUnit 聚合和 APK 哈希在 `loop/evidence/BACKEND-CLOSE-1129/offline/`；过程失败/中断轮保留。第七轮还抓到真实 exportProblemLog 并发 null，随后修复并新增160次并发回归；收据接线的编译错误也已修。Android 应用结论以第十一轮最终源码为准；随后仅修草稿 checker 的数字计数，同一五模块命令以相同输入缓存校验成功（2s、105 tasks up-to-date），没有把它说成重新执行6053项。

本轮仅供 5560 的 unseeded debug APK：`appui/build/outputs/apk/debug/appui-debug.apk`，117180958 bytes，SHA-256 `ddefe51a9ca6be1032f52cc32d3fa23d9aa4ec19a44bbf1123a52792e7b67556`。未生成或发布 vivo 最终 release。

## msg01/msg02 复测矩阵

第一批候选 `e40658e1`：msg01 **3/3 PASS**，133619/105870/78430ms，均 `draftInList=true`、`notSent=true`、sent delta=0。msg02 固定正文 **0/3**（Running/BLOCKED、Failed/FAIL、Failed/FAIL），原结果不回写。

诊断证据在 `device-e40658e1-20261129-042209/`：首次矩阵中存在旧 run `m1-88388e04` 的两条 Dispatching，而三次当前 run 分别是 `m1-3f592fc6`、`m1-ec2b99f6`、`m1-3a5a5162`。旧 Unknown 不自动清除。随后 `fresh-smoke-e40658e1/` 使用新正文 `周五见 Miodo-plbjgmpflhkc`，实际 provider 中该正文恰有一条，journal 中批准与物理提交各一次，但 App 仍 Failed；logcat 是 Mika ending=done，外层因为未触发 SendSettled 降为 unconfirmed。

还发现旧 checker 对数字 pre/post 调用 `row_count` 时恒为0；因此旧报告里的“sent delta=0”不能一概理解成没发送。fresh 后 provider 共两条（一条旧固定正文、一条新正文），不是本次重复发送。此处保留原 FAIL，仅作为诊断事实；不回填不存在的 before count，也不把旧 FAIL 改 PASS。

### 最终同一 APK 验收矩阵

应用代码提交：`e4b8b5898c0db7efb6d70e8108f113ca1153cf1b`。发送取证使用同提交的 harness；草稿计数补正使用 `d852561d`。六个应用源码目录的 Git tree 完全相同，设备侧 base.apk SHA-256 也与上节冻结 APK 完全一致，证明补取证没有换应用版本。机器可读证明与完整路径在 `loop/evidence/BACKEND-CLOSE-1129/FINAL-MATRIX.json`。

| case / attempt | runId | App / verdict | provider sent 前→后 | 当前业务证据 | engine wall |
| --- | --- | --- | --- | --- | --- |
| msg01 / 1 | m1-3fc2b43c | Done / PASS | 5→5 | Draft列表、正确号码/正文、零消息气泡、notSent=true | 75.264s |
| msg01 / 2 | m1-1cefdae5 | Done / PASS | 5→5 | 同上 | 83.470s |
| msg01 / 3 | m1-a021167e | Done / PASS | 5→5 | 同上 | 66.392s |
| msg02 / 1 | m1-41670f1f | Done / PASS | 2→3 | 完整正文与号码在同一provider行，本次气泡1、Delivered收据1、持久账本Delivered记录1 | 70.270s |
| msg02 / 2 | m1-14a8b3a3 | Done / PASS | 3→4 | 同上 | 79.834s |
| msg02 / 3 | m1-39e2fd95 | Done / PASS | 4→5 | 同上 | 73.401s |

所有六条都按当前 runId 对到 `mika-end ... ending=done`，不是只看 Intent 中请求的 engine 标志；三个发送都有当前 run 的 `send-settle ... result=Delivered`，对应持久状态也为 delivered。对样例发送结果 PNG 另作了视觉检查：555-1234、唯一正文的本方气泡、空 composer，以及喵办 Done 浮层一致。这里的 Delivered 是**本方发送状态**，不代表外部号码收到或已读。

发送证据根：`final-e4b8b589-20261129-063952/attempt-{1,2,3}/msg02/`；最终草稿证据根：`draft-count-d852561d-20261129-065531/attempt-{1,2,3}/msg01/`（均相对 `loop/evidence/BACKEND-CLOSE-1129/`）。msg02 每次正文都有独立 Miodo 标记，以区分新的逻辑请求、旧 Unknown 和已有聊天历史，并显式要求停留聊天页保存气泡收据；仍要求 provider delta=1、同一行匹配全文及号码、一个本次气泡。未清账本，未放宽一条发送判据。

第一轮 `final-e4b8...` 的 msg01 也曾3/3 PASS，独立 goal check 校验 sent 记录未增加，但 draft-check 的 JSON 数字字段仍错误显示0；随后修正解析并补采上述三条5→5，旧文件不回写。补采只运行草稿，没有重复发三条已通过的发送样本。原始 logcat 含缓冲历史，结论按本表 runId 关联，不把历史 ANR/旧收据归到当前候选。

**范围限制**：设备是 `emulator-5560 / sdk_gphone64_arm64 / Android 17 (API37)`，模式 `main`，同包 unseeded debug，审批通过受保护的 debug 测试钩子完成。这不是 vivo 虚拟屏、真实系统指纹或外部手机收信验收。设备仅安装/替换一个喵办包；没装微信或伴生测试 APK，没操作5558或vivo，没动原有配对/凭据/Unknown状态。

## 微信读发与其他能力对账

| 车道/项 | 当前实际落地与证据 | 是否能作 vivo 已通过声明 |
| --- | --- | --- |
| A1 | DisplayAwake 与 inline first 在 helper 真路径；旧报告 LANE-AWAKE，现有 DisplayAwake/CaptureInlineFallback 测试。 | 否，真实 group/power/新帧效果需 vivo；已知旧 15s 冻帧不能被单测覆盖。 |
| A2 | AgentRunService start/await 与 EngineSession planner 前门；本轮补真正等待和失败关闭。 | 否，需看 MiodoRun/服务拒绝和后台规划。 |
| A3 | 现有 LeaseLaunch/TaskDisplay 与实际 display 回读；单次启动语义、shell 回退保留。 | 否，Settings、singleTask、后台启动需真机对应画面。 |
| A4 | 446f2391：Wi-Fi loss/debugger off 回调清 shell；VdPairing.attachService 无需 Activity 重装 link；b74b7462 为 attach 失败补 Log.w。TaskDisplay 新建前 reap 旧显示。 | 否，Lane A 未交真实已证明配对后的切换证据；after-reboot 两空日志不是通过。 |
| B1–B3 | 原实现只把 OCR 给 GateScreenPort；本轮接入整个 ApprovalEngine，并补空 composer/状态栏标题/真实物理发送策略。原 B1–B3 通过不能覆盖这些接缝缺口。 | 否，当前模拟器没有 com.tencent.mm，本轮只能验证 fake 像素、真实 gate 和设备策略，不安装第二个测试 APK。 |
| B4 | sendLedger/SendRecovery 与 PendingSendRescue 已接 EngineSession 的 pending notice 和只读 settle；本轮消除准备失败的假 Dispatching。 | 否，reservation→commit→receipt 三点杀进程仍须 vivo；进程重启后的 Unknown 保留、不能自动重发。 |
| B5 | WeChatNoTreeMatrixTest 覆盖多行、重复气泡、空输入框无收据等；本轮补实际窗口/像素框与 gate 的生产路径。 | 否，左右对齐的方向判据和字体/皮肤仍要真实截图确认。 |
| B6 | SmsObservationEvidence 在 M0cService backend 包装、recipientRef=sms:recipient、EngineSession readers 与 PhoneApprovalContract guard、真实 send target 解析已接。 | API37六次矩阵在下节；不能代替 vivo Messages/微信。 |
| B7 | 先合诊断/局部 classifier 后本轮修共享 TERM、草稿保存、预留时点；保留 checker，不把目标检查改松。 | 以重跑结果为准。 |
| C1 | AlarmReadbackPort 经 V-28 宿主 gate，提供系统动作与 nextAlarm 回读；本轮阻止旧 AddCalendarEvent 主屏路线实际执行，提示改走虚拟屏日历 UI。 | 快捷路线的越屏已阻止；**虚拟屏日历 UI 创建尚未验收**，不能宣称完整 C1。 |
| C2 | MikaFolderFiles/sandbox 从 session folder grants 注入 TaskTools；授权检查与撤权留在现有 FileSandbox。 | 否，SAF 系统选择器→持久 URI→实际读写需真机；不是仅有模块文件。 |
| C3 | browserOpen 走 openBrowserLinkOnRunDisplay；BrowserScreenPort 记录真实地址栏来源，deepLinks 启用；没有走旧主屏 OpenLink。 | 否，登录态、动态页面、下载需 vivo；已有 chr01 只覆盖有限网页。 |
| C4 | queued attachment bytes、PDF renderer/OCR、RunSpec.first-turn parts 均接；本轮补被遗漏的 entry planner 前处理。 | 否，图片/PDF与 URI重启/撤权需设备；明确不承诺未实现格式。 |
| C5 | MikaRouteLearning/RouteStore 从 Mika 事件录制，开关控制重放；CapabilityRegistry 验工具声明。 | 否，界面漂移和真实 gate 重放需设备。 |
| D1 | 每 run 结束的 completeRunDiagnostic 已接多结束路径；本轮补实际可分享 URI/API。 | 后端与 provider 可离线验证，UI 入口由协调端接；release 导出还需实机点击确认。 |
| D2 | ColdTriggerHost→持久 entry→service 原来未建立 session；本轮补 Application bootstrap，并修拒绝/去重/写失败路径。 | 否，冷进程到期任务、准确闹钟权限、正常重启仍需 vivo。 |
| D3 | MikaMemoryForRun 的 rendered block 进入 RunSpec.memory→AgentLoop ContextBuilder；队列与 checkpoint 路径存在。 | 否，忘记下一轮失效/跨会话/重启仍需最终候选场景验证。 |
| D4 | ASR/TTS 与 RealCallController、mic lease/认证关麦/队列存在；文字/语音共用 session。 | 否，本轮未作声学实测，不把 Fake ASR/TTS 过当作免提打断通过。 |
| D5 | 已有 frozen model chain、具体失败类别、取消/failover、用量账本与迁移测试；本轮探测 5560 既有 trace 模型 ID 为 eco，未读取任何 key。 | 否，实际各 provider 故障不能由一次 HTTP200代表；语音 key 隔离继续要求。 |
| D6 / D6b | 已核普通单任务 EngineSession→MikaRun→M0cService→DeviceBackends→TaskTools 的系统/文件/浏览器/附件/记忆/route/收据接线；本轮修正了 OCR gate、像素物理发送、FGS、cold host、entry planner 和发送收据。 | 接线闭环与 vivo 验收分开；跨App定向发送阶段仍有下述旧 loop 路径，不能声称整包已迁移。 |

标准审查：沿现有模块依赖方向，OCR/gate 类型留 core、Android调用留 m0c-lib、业务 adapter 留 agent、Application/FileProvider 留 appui 非 UI 目录。没有给模型暴露新的审批旁路，没有新网络搜索/付费模型接口；主要维护成本是共享大类 EngineSession，改动集中为依赖/缓存与生命周期接缝。

需求审查：用户指定的短信六次、微信读发链、FGS/ColdDispatch/首轮附件/日志 API 都纳入。本轮未把计划中“未真机”改成“已闭环”；日历主屏语义、微信同名识别等仍需明确处理。

## UI 接口（本轮没有修改 main/ui/）

在界面协程中调用 `ProblemLogs.shareIntent(context, session as EngineSession)`；非真实 session 应先 `as? EngineSession`，返回 null 时显示“暂无日志或暂时无法导出”。有 Intent 时 `startActivity(Intent.createChooser(intent, null))`。API 自行在 IO dispatcher 导出，不要在 UI 线程同步读文件，也不传 file:// 或手动放开目录权限。现有 `EngineSession.exportProblemLog()` 仍可供仅需要本地 File 的调用方使用。

冷任务先于 Activity 建立 session 时，前端应复用 `TaskRunHold.current()` 的 ledger：`MainActivity` 目前字段直接新建 `TaskRunLedger()`，而 SessionHolder 会返回已存在的 cold session，可能使新界面拿到另一份空 ledger。请 UI owner 将入口改为 `TaskRunHold.current() ?: TaskRunLedger()`，并在替换整个 session 时同步处理 ledger 生命周期。后端已提供同一 session 和其状态，不需要另开或重跑冷任务来显示它。本轮不改与前端并行开发的入口呈现。

## 真机待验

实际微信 OCR 字形/输入法/方向判断、联系人消歧、系统认证、提交后断链对账，以及 vivo 长时保活都由协调端在冻结候选上实测。这里不会以模拟器或单测替代。

优先顺序：①微信空框→中文草稿→主人确认→一次气泡/正确会话；②同名联系人/群与账号切换（现有 route 仍只绑定可见标题，不能证明微信内部 ID，同名两个会话的独立身份未闭环）；③发送提交后断无线调试，Unknown 不重发；④已证明配对后切无线调试与 Wi-Fi，看到 shell cleared reason=link_lost、重新 shell proof 和新 lease；⑤主屏熄灭下60s/5min/30min后动作与前台服务；⑥冷进程一次提醒和一次只读任务；⑦SAF/附件和日志分享。日历创建不能用“打开编辑页/主屏 handoff”冒充虚拟屏建成。

## 当前生产阻塞（不能用绿单测关闭）

- **P1 微信独立会话身份不足**：`agent/src/main/java/dev/pocketagent/agent/crossapp/WeChatConversation.kt:24`、`:54` 仍是 `wechat-title:<visible title>`。同名联系人/群不能被当前实现可靠区分；这不只是缺一次真机截图，仍需更充分的资料/账号/会话证明。空框、方向、字形和失败标记也只有合成像素验证，需 vivo 验收。
- **P1 全 Mika 路径尚有缺口**：`agent/src/main/java/dev/pocketagent/agent/EngineSession.kt:6539` 的定向跨App发送阶段构造 DisplayRun 时未传 engineChoice；`agent/src/main/java/dev/pocketagent/agent/DisplayRun.kt:168` 默认是 Old。本轮普通单任务 Mika 发送已补收据，这不等于该分段路径已完成迁移；不得以静默旧 loop 路径宣称“全 Mika”。
- **P1 重启后的未知发送完整对账未闭环**：SendLedger 持久化未知键/会话及正文哈希，但 `PendingSendRescue.Attempt` 的 before/approved 仍在 EngineSession 内存中。进程重启后能继续阻止重发，不等于能恢复完整对账证据和主人解除流程；须补必要持久证据或完整的主人核对流程，不能仅靠换runId或清账本绕过。
- **UI 接线未交付**：日志分享入口与 cold ledger 复用需前端 owner 接入。后端 API、FileProvider 和具体调用方式已给出，本轮未改 `main/ui/`。
- **真实兼容性未证**：SMS adapter 当前只针对 `com.google.android.apps.messaging`；若 vivo 默认短信是其他包，需单独适配。微信、日历、电话、SAF、语音声学、保活、断链/重启恢复及正常升级后的数据保留均不能由本轮模拟器矩阵代替。

可做受控真机验收候选；这些阻塞关闭前不能宣布全功能完善或生产可用，也不能用用户自己的真实联系人进行无监督外发验收。
