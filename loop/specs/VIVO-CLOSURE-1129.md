# vivo 对账表 · 2026-11-29 真机测试前（V2405A，OriginOS，Android 17 / SDK 37）

来源：VIVO-BUGS-1123（A–H18）、VIVO-FINDINGS-1123PM（F1–F16 + 虚拟屏探针）、VIVO-CHECKLIST-1124、参考项目真机清单 V-01..V-28（Mika/PhoneGo 文档 + 我们的 vivo 历史）。
三份代码审计（haiku，只读，cap-1 @ 68fa5c36）+ 主控复核。**11-24 的清单那一轮没在真机上跑过**，其中各行都算「待真机」。

关键事实：11-27 起任务循环是 Mika 移植版；旧循环（DisplayAgentLoop）上的修复**不算** Mika 路径已修。候选包把默认引擎切到 Mika（release 也是，0f7d82eb）。

## 1. 今晚在修 / 已合入候选
| 项 | 来源 | 状态 | 谁 |
|---|---|---|---|
| Mika 默认引擎（release 也走 Mika） | 审计 gap | 已合 0f7d82eb | 主控 |
| swipe/scroll 到底/launch/list apps | G1 #1 #4 | 已合（CAP-3 c6e84099） | omp |
| 点击兜底、双击、返回兜底 | G1 #9 #10、V-16 | 已合（G4 668087b1） | Gemini |
| 等屏幕安静、inlineScreen/tablesAtBirth 提速 | G1 #7 | 已合（G3 bd141d2a） | Gemini |
| 完成动作不再谎报「屏幕变了」(NoEffect) | set01 失败根因、G1 #8 | 已合（23bbdee9 + OBS） | omp/Gemini |
| 窗口树/提取/对话框工具、失败提示、截图/OCR/诊断接口 | G1 #3 #7 #8 | 已合 vivo-int（OBS 4119f6ab） | Gemini |
| 短信收件框可编辑、Enter 走门、clear_text 提示文字、元素属性 | G1 #2 #3、msg01 | 已合 vivo-int（CAP-2 31aac81c） | omp |
| Mika 路径：对话历史（C1/C7）、已装应用列表（C4/C6） | VIVO-BUGS | 已合 vivo-int（MSP c3590532） | omp |
| Mika 路径：屏幕丢失/进程没了/空树空转（H8、A2/A3/F5、V-17）、app 跳主屏（H17）、交接原因（F2/F3）、结束日志（F12）、无端口快速失败（F6） | VIVO-BUGS/FINDINGS | 已合 vivo-int（MSP 14985038 + c3590532） | omp |
| release 可用的完整自检（设备/权限/助手/虚拟屏焦点/设置落屏/非黑帧/返回效果/存活/模型） | V-03/06/14、SC-1..9 | 已合 vivo-int（SC 0e3803ba）+ 设置页「完整自检」卡（主控） | omp/主控 |
| vivo 静态截图永远出不来 → 用视频流最近一帧；「读不到屏幕」改成具体原因 | C3/H3/H18、F14 | 进行中 FRAME | Gemini |
| Mika 追问（ask_user / 确认）走主人卡片，答案回到同一任务（H11） | VIVO-BUGS | 已合 vivo-int（MSP e1bb5e3f） | omp |
| 后台启动兜底 am start --display、系统 intent 钉包名、模型失败具体原因（V-04/V-28/H17） | 参考清单 | 进行中 MSP | omp |
| 排队规则（H9）、静音提示每 app 一次（C2/H2）、发送白名单位置报告（C5） | VIVO-BUGS | 进行中 SC | omp |
| 候选包合并结果独立审查（门禁绕过、合并错误） | — | 进行中 REVIEW | Gemini |

## 2. 代码里已修、只差真机确认
A1 A2 A4 A5 B1 B3 D1 D2 D3 E1（UI/配对/帧拷贝/诊断）；F4 canTakeScreenshot；F9/A5 停止不进聊天；F10/A6 配对假成功；F13 断开≠没配对；F16；探针：TRUSTED 标志、setDisplayImePolicy 兜底、Android 17 WindowManager；V-01 targetSdk 36（release 包实测 36、v2 签名）；V-05 WRTE；V-08；V-15 静音 deny；V-23 不静默跑主屏；V-26。

## 3. 部分修 / 仍开着（明天测试前会列给 tt）
- C2/H2 静音失败提示是否「每个 app 只说一次」；C5 发送白名单（微信）未查；D4 D5 浮窗生命周期；H4 无画面时浮窗占位；H5/H12 步骤样式（11-28 已改 RunProcess，待真机看）；H7/H9 排队规则；H11 追问卡；H14 失败卡下一步；H15 输入框流光已关；A3/A7 对话进入抖动；B2/B4 按压与震动；H1 深色冷启动白闪。
- V-04 后台启动被拦（走 shell am start --display，需真机）；V-09 Wi-Fi 变化重新连；V-20 受限设置引导没接；V-21 release 仍是 debug 签名（侧载够用）；V-24 120Hz；V-27 步骤重复；V-28 时钟等系统 intent 未钉包名。
- 看图：eco 模型不能看图（FULL-PLAN §4），微信这类 0 节点的 app 只能靠 OCR 文字；视觉模型接入需 tt 批准。

## 4. 只能真机验
淘宝冷启动跳回主屏、悬浮球可点区域、多 App 到发送（指纹、只发一次）、首页流畅度（release）、锁屏、通知 RemoteInput 配对、无线调试开关路径与真授权（ro.adb.secure=1）、后台被杀是否关无障碍。

## 5. 明天的顺序
1. 装 release 包 → 无障碍关一下再开（V-03）→ 跑自检，看模型是 eco。
2. 只读冒烟：设置看版本、飞行模式状态。
3. 核心任务：设置搜索、时钟建闹钟、联系人、浏览器读网页、短信草稿不发送、一个 tt 常用 app。
4. 故障：中途停止、关无线调试、授权取消、错配对码。
主控全程看 logcat（MiodoSelfCheck、engine-ended、model-failed、frame-refused），问题当场修、当场重装。

## vivo 真机自检 11-28 23:09（tt 在场，debug 包 1b20bcb8）
- 通过：设备、权限、helper（shell，25 ms）、读屏（frameb64 inline 1260x2800，21 个控件全部找到）、动作（点击、长按、英文/中文输入、滑动、返回）、模型（eco 200）、主屏不受影响。
- 部分：虚拟屏（受信任状态未知）；app 启动（这一轮 Settings 没被确认，上一轮通过）。
- 失败：stays alive，15 秒内画面不变 → 已合入 DisplayAwake（9229db9e），还没上真机验证。
- 根因（已修）：helper 写出了 PNG，但通过配对 adbd 执行 `stat` 收不到回复（service_to_fd），所以改为 inline 优先（1b20bcb8）；另外修了 in_use_on_main 误判自己的包（468eeec0）。
- 微信 8.0.80：没有任何无障碍树 → 只能走截图 + OCR + 坐标点击（SC 车道）。
- tt 11-29：基础功能确认没问题。后端完整计划交给 GPT（BACKEND-PLAN-1129.md），前端由我和 Gemini 负责。
- CI 待处理：RfixReviewFindingsTest 编译失败（defs()），CaptureInlineFallbackTest 2 个失败 → 已交给 Gemini G2（RFIX2）。

## 11-29 00:05 集成（37chengshan/vivo-int，六模块单测全绿）
- 已合入：
  - Gemini RFIX2 734a885e
  - MSP fecc2b31（launch 两条路、V-28 系统 intent、模型失败原因细分、review #3）。冲突已解，统一成一条启动通道：GateScreenPort.launchApp（suspend），内部先走 MSP 的 openApp，再做 rebind；失败统一为 launch_blocked_by_system，并附提示。
  - CAP-3 d165ada7（无障碍清理竞态）
  - CAP-1 6bd87fdeb7（msg01 草稿检查、msg02 用例）
  - SC fb5734f6（微信 OCR B1–B3：无树页面 → OCR 元素、坐标点击、粘贴后回读、发送前核对标题和草稿）
  - Lane D D1 e33a4ac1a0（vivo-run.sh、run-summary 判定契约、DiagnosticExport）
  - UI 1b5cdb9c + f68d1e4d（UIAUDIT P0/P1：紧凑输入框、VIRTUAL_KEY 震动、头像淡出、引用条折叠、分享/选择文本、Sheet 回弹、云端提示取消、草稿可保存、开关滑动动画、麦克风折叠）
- 计划：BACKEND-PLAN-1129.md（GPT）。车道分配：
  - A → CAP-3 终端（ctx_1dc9d1a7ee11）
  - B → SC（ctx_df21e0158b72，做 B4/B5）
  - C → MSP 终端（ctx_9facc901f608）
  - D → CAP-1 终端（做 D2）
- 主控待办：
  - DiagnosticSource 适配器和两个调用点（EngineSession 运行结束时、UI 的导出按钮）
  - 等 Gemini 审完 UI 两批后做下一批（审批卡 / OwnerCard / NoticeStrips 退场、触控区域 ≥44dp、MenuScrim 淡入淡出）
- 需上 vivo 才能验证：VIRTUAL_KEY 是否真的震、DisplayAwake 保活、微信 OCR 读和发、输入框真机尺寸。

## 11-29 00:38 集成第二批（六模块单测全绿）
- 合入：
  - Lane A a8579f0f（A1 帧新鲜度 at/seq、frameAgeMs；A2 AgentRunService 启动结果和前台等待）。
    - 主控接线 e1abab81：规划前先 start；startForeground 被拒或失败时，本次发送带原因结束；等待在发送旁边跑，不阻塞规划；没起任务的发送会把服务交还。
  - Lane B 01d6aac5（B4 发送状态跨进程保留；断链后 Unknown 永不自动重发）+ 1d15ef0c（B5 无树页面矩阵）。B6 已派：短信发送动作 + 给 C 用的审批/提交契约 + API 37 跑 msg01/msg02。
  - Lane C 9fd3526c（C1 MikaSystemActions 装饰器、C2 MikaFolderFiles）。冲突保留集成侧（SC OCR enrich、MSP openApp、V-28 systemAction）。
  - Lane D：D1 已合；D2 冷启动闹钟交接（主控接线 9aff1448：session 建好后 drain）；D3 记忆接口 + 排队附件持久化；D4 语音测试补齐。D5 已派。
- 主控待接线：
  - B4 `sendRecovery.pending()`：任务卡显示"可能已发、未确认"
  - C1 SystemActionScreenPort + 宿主 AlarmManager 回读（目前走 V-28 门禁直发，没有闹钟回读）
  - C2 sandbox 注入 MikaRun.Options
  - D1 DiagnosticSource 适配器
  - D3 记忆块进 Mika RunSpec
  - D2 冷进程里起 EngineSession（目前闹钟在无 Activity 时只记交接，下次开 app 才跑；超过 10 分钟标"需要你"）
- 未在设备上验证：A2 前台等待、D2 冷链、B4 进程被杀矩阵、C1 日历（宿主 AddEvent 走主屏，适配器会如实拒绝）。

## 11-29 00:55 集成第三批（六模块单测全绿，42ac3bc3）
- UI 3bedd926（按 Gemini UIREVIEW-1129）：
  - 输入框边界：清空后行数复位；grown 跨旋转保持；麦克风间距随它一起折叠
  - 隐形头像不再能被戳；三张底部卡片先折叠再移除；遮罩淡入淡出
  - 返回键能关闭 NamesCard 和 ShortcutEditor；hint 避让键盘
  - 滚轮改用 CLOCK_TICK，相机快门去掉双震
  - 未做：a1-3 槽位重建、a1-5 录音条交叉淡化（AnimatedContent 让 ComposerGateTest 挂掉，已撤回）、热区补齐剩余部分
  - Gemini 正在复审，结论会写到 UIREVIEW2-1129.md
- Lane C3 bf12cc60（浏览器路线和页面来源）。注意：不能走 SystemIntent.OpenLink / ShareText，它们只会去主屏。
- Lane D 拿到临时独占授权，正在做 D6：把 D1/D3/B4/C1/C2/C3 的共享文件接线一次接完。
- 在做：B6 短信发送和提交契约、C4 文档/OCR/附件。

## 11-29 01:25 集成第四批（六模块单测全绿）
- 合入：
  - C4 544cf568（附件、排队存储）
  - D6 部分接线 90eaeb47（D3 记忆进 RunSpec、C1 闹钟回读、C3 浏览器链、沙箱）
  - B6 8a43cf18（短信证据、PhoneApprovalContract）
  - B7 73c576ac（msg01 实为检查器误判；msg02 卡住是发送目标 Compose:Draft:Send 不在 byAlias；run-case 两个用例都 pm clear）
  - C4b/C5 bea8288b（PDF 用 PdfRenderer + OCR 提文字；常用任务录制回放；能力清单）
  - UI f3547f62 + d21269e0（UIREVIEW2 修复、录音条淡入、抽屉遮罩按绘制读进度、实时画面拖拽限幅）
- 进行中：D6b（eco 模型新会话，持 EngineSession/MikaRun/M0cService 临时授权），顺序为 D1 导出 → B4 待确认卡 → C3 浏览器在任务屏打开 → C4 附件 → B7 短信接线 → C5 路线。
- 模拟器分配：A3 用 emulator-5556，B 用 emulator-5560（D6b 落地后重跑 msg01/msg02 各 3 次）。
- Lane C 已全部完成，待命。
- Command Code 额度已用完，新 worker 一律用 eco 模型。


## 03:15 (11-29) — release walk + Grok reply style; vivo build ready

- Release walk (emulator-5558, unseeded release of vivo-int): home, composer one→two rows→one, drawer, a finished task conversation. Fixes on ui-1129:
  - Shortcut pills fade while a draft is typed (layout fixed, taps ignored), and the ready card steps aside on home while the keyboard is up (b85b6087).
  - "1 steps" is now a plural.
- tt 11-29 asked for the Grok look: no bubble on replies, a tight gap under the thinking line, a dynamic status. Done:
  - 77b89f94: replies are text on the page. The thinking row is one line: the dot matrix, a shimmering "Thinking · Ns", and its newest sentence; when done it reads "Thought for Ns ›" and opens the reasoning. No gap under it.
  - ca78d2ed: reading type is 16/26sp in soft black. Headings and strong are Bold, and the reply spans the full width. Your own message sits on a white bubble.
- Lane A A4 446f2391 merged. All six module suites green on vivo-int 888cc2ca (pushed).
- Seeded release APK for the morning vivo pass: scratchpad/vivo-1129/miodo-release-888cc2ca.apk (chmod 600, not shared).
- emulator-5558 is handed to Lane A for A4. Lane B's msg01/msg02 3x rerun is still pending.


## 07:58 (11-29) — UI P0 收尾 + 后端收尾合入 vivo-int f5ae90da

- 04:06 主控和 UI worker 一起撞到 Claude 额度上限，UI worker（task_0727a91f7589）断线；额度恢复后由主控接手做完：
  - batch 5 4437c5ea：IconSize/IconStroke 两套阶梯，所有可点按钮 48dp，RunProcess 箭头弹簧，LiveOverlay 跟随 App 主题（深色）
  - batch 6 a4a1f758：录音条发送键改墨色、波形中性墨色、按钮 48dp，输入框↔录音条高度不跳
  - batch 7 68ac2e5e：「关于」页「导出问题日志」→ ProblemLogs.shareIntent（diagnostics/ 专用 FileProvider）；没有记录时行内说「还没有记录」（ProblemLogEntryTest）
- 合入 backend-close c13b40de（短信 msg01/msg02 各 3/3、发送收据、FGS await、冷启动、首轮附件、日志分享）。
- 验证：b550f105 六模块 4736 tests / 0 fail / 1 skip（既有 ADB 设备测试）+ assembleDebug；f5ae90da appui 758/0 + assembleDebug。已 push。
- 进行中：
  - Codex（GPT，term_af1445ec）按 tt 直接指令做「功能完整性迭代」：跨 App 同一冻结引擎、重启后未知发送核对、微信会话身份、host 范围 ledger。在 backend-close 上，未交付。
  - Gemini UIREVIEW3：上真机前最后一轮整套 UI 只读审查 → .refs/gemini/UIREVIEW3-1129.md。
- 仍需真机：微信读发、DisplayAwake 保活、跨 App 发送、F4「检查一次」位置、release 包流畅度。


## 08:25 (11-29) — Gemini UIREVIEW3 → UI batch 8/9，vivo-int 86d5d2b9
- Gemini UIREVIEW3（.refs/gemini/UIREVIEW3-1129.md）：4 P0 + 11 P1。已修：
  - 6db467c3：每轮只一个转动点阵（状态行「正在做」，卡片当前步墨色呼吸圈）、审批按住允许墨色、连接与权限只一个实心按钮、外观预览完成态+主题色链接、表格°不换行、行内代码底色；去品牌蓝按钮、审批/交接卡去猫头和琥珀描边、工具名中文、抽屉头像 48dp、OwnerPill 退场禁点、无「备用 0 个」
  - fd158bbc：25 处图标尺寸走 IconSize/IconStroke、两个文字按钮 48dp、模型页/小窗可读字号
- 未做（改了会变外观，等真机手感）：首页快捷句 38dp、主题色圆点、LevelChip/Tabs/RepeatBar 等有底色胶囊的 48dp。
- appui 758/0 + assembleDebug，已 push。


## 08:43 (11-29) — release 包走查（emulator-5558 / miodo-37-b，vivo-int e5665e1e，seeded，planner = deepseek-v4.1-flash-eco）
- 17a4a8fd：撤回批次 8 的状态行「正在做」，执行中仍显示当前步骤（F1 / 规则 4）；只转一个点阵的效果由卡片墨色呼吸圈保留。
- 真任务「open settings and tell me which wifi is connected」：46 秒完成，回答 AndroidWifi 正确；运行中状态行、悬浮胶囊（Open Settings · Stop）、完成通知、完成态「Thought for 53s ›」+ 任务卡 + 回复操作行都正常。
- 关于 → 导出问题日志：release 包里弹出系统分享面板，文件 summary-m1-…json（没有发出去）。
- 深色模式：液态玻璃按钮/输入框、渐变背景、琥珀横幅正常。
- **给后端（Codex）**：运行中状态行出现模型原始思考「Title: "查看已连接的WiFi"」。这是思考流里的标题行被当成 live thought 显示了，应在后端产出 thought 时滤掉，UI 不做字符串过滤。
- 次要：完成态「Thought for 53s」比任务「Done in 0:46」还长（思考时间含计划阶段），先不改。


## 20:13 (11-29) — View process 闪退修复 + vivo 本轮就绪（vivo-int a1f54baa）
- tt 19:31：Gemini 用不了，停用；先测这一轮，微信并行补。
- 32e890b1：release 包点「View process」闪退（MissingFormatArgumentException '%2$s'，RunProcess 只传了工具名）→ 两处工具行共用 toolText；RunProcessToolLineGateTest 修前红、修后绿。
- 8f8a56e0：展开后工具行是原始 JSON（Mika summary = 参数/结果 JSON）+ Mika 的 phone_* 名字落到「A step」→ 行只写「工具名 · 结果」，phone_* 映射到已有词（点击/输入/滑动/返回/读取/按键，phone_app_after_task = 收尾）。
- 验证：appui 762/0（另有一次全套里 PairingPageGateTest 偶发 2 failed，单跑 8/8）；vivo-int 97bc7f34 全模块 `gradle test` EXIT=0；seeded release a1f54baa 在 emulator-5558（API 37）真任务 0:55 完成、答 AndroidWifi，View process 显示「Open app · done / Tap · done」，crash buffer 为空。
- **测试注意**：`uiautomator dump`（以及任何 UiAutomation 工具，包括 phonedriver 的 snapshot/tap）每跑一次都会把 M0cService 断开重连（svc-destroy/svc-connected），任务读屏读到 0 元素就会判 app_closed_by_system。vivo 上任务运行中不要用 dump/快照轮询，只用截图 + logcat（结束信号认 `M0C mika-end run=`，EngineSession run-ended 这次没抓到）。装包后先截图确认：模型页是 deepseek-v4.1-flash-eco（install -r 保留旧数据，可能盖住 seed）、无障碍已开。
- 微信：Codex（msg_c67ca297382a）只写 omp 用的方案 loop/specs/WECHAT-ID-1129.md + 今晚 vivo 证据采集清单；omp 实现，主控合并。
- 下一批（不挡本轮）：
  1. 失败卡片副标题和底部直接显示宿主规则码（app_closed_by_system 等），要换成人话（EngineSession 已有 TextKey.ReasonAppClosed，通知那里是对的）。
  2. 「engine not responding」通知在下一次任务成功后还挂着（重启后才消失）。
  3. 重启 app 后恢复的对话：任务卡只剩 1 步，工具行丢失（重启前 3 步）。
  4. 步骤标题在后端就被截成「Tap Network and…」，卡片明明还有空间。
  5. 任务 Done 后最后一步仍是「进行中」样式。
  6. 英文请求有时出中文步骤（规划语言跟随不稳定）。


## 20:50 (11-29) — 短信安全修复合入，vivo 候选换成 3e4caac1
- 合入 backend-close 7c0cfd0d（短信：分步审批绑定到预检过的草稿）+ 9beaf015/54943607（文档、FUNCTION-CLOSE 证据）。vivo-int 3e4caac1：:agent + :appui testDebugUnitTest EXIT=0，没有 FAILED；seeded release 已打好。
- emulator-5558 冒烟：第一次失败，原因是「连接模型服务失败，重试后仍然不通」（rule=model，前两步已完成）；之后 /models 返回 200（1.0s），重跑 0:35 完成、答 AndroidWifi。判断为模型服务瞬时不通，不是回归。vivo 上如果再出现，先测一下 endpoint 再说。
- Codex 收尾（msg_3c6669ba9e4c）：六模块 6347 项 0 失败；**主屏 Messages 在明确批准后仍在输入前失败，零新增短信**。今晚 vivo 测短信预计会碰到，跨 App 真执行、真实进程恢复也还没闭环。
- 微信 W1（omp，37chengshan/wechat-id 6ed19c96，agent 2520/0）：身份证明类型 + 版本化路由 wechat-id:v1。主控复审打回两条：SYNTHETIC_FIXTURE 在正式代码里能证明 strong；WeChatIdentityFrame.of() 拿不到窗口时默认填微信包名，两个未知窗口会互相匹配。正在修。
- 补充问题（下一批）：7. 英文界面下失败原因是中文（engineReason 没做本地化）。

## 22:00 (11-29) — 全量走查（emulator-5558 / release 3e4caac1，app 语言 zh-CN，seeded）
走过：首页 / 加号菜单 / 输入框；抽屉；设置全部子页（模型、看图、备用、思考深度、服务商、连接与权限、运行方式、无线调试、实时画面、任务进行时、语音输入、语音对话、快捷句、外观、发送前确认、授权的文件夹、定时任务、新建定时任务、关于）；深色模式；长按菜单；附件选择器；麦克风隐私确认；真任务：闹钟、短信（含审批 + PIN）、Chrome、停止、重启恢复、对话里建定时任务。
- **通过**：短信全链路 1/1（审批浮层 → 允许 → PIN → 发出 running late → 结果卡正确）。上面 20:50 那条「主屏 Messages 批准后失败」在这一版已不复现。Chrome 读标题 1/1；悬浮窗「停止」约 3 秒结束；页面、深色模式、长按菜单、附件、麦克风都正常。
- 测试工具更正：之前记的「无障碍树过期」是我的 dump 脚本没删旧文件、读到上次结果，不是 app 的问题。uiautomator dump 在有动画时会报 could not get idle state，脚本要先删文件再 dump。

**后端（Codex 定修法 → omp）**
- B1 同 App 弹窗卡死：Clock 的「Set a consistent bedtime」小提示是同包上层窗口 313（3 个元素，含 Dismiss），盖住 + 按钮。ActiveWindowChoice.chosenInFront 跨过同包窗口，所以观察里只有页面 312 的 26 个元素；HitTest 却按 occluded_by_window 拒绝点击。模型看不到 Dismiss，连续 5 次被拒，最后 guard 停掉（「连续 3 次没有读到新数据」）。vivo 上国内 App 引导浮层很多。
- B2 主人在喵办里回答问题被当成 App 被杀：短信任务问「要再次发送吗」，在喵办里点「再次发送」→ mika-guard ending=appclosed rule=app_closed_by_system，提示「信息 被系统关掉了」。信息 App 其实一直在。每个在 App 里回答的问题都会这样死掉。
- B3 审批超时和被拒混成同一个码：没人理的审批约 95 秒后过期，回给模型的是 not_approved，模型对主人说「确认被取消了」。过期和拒绝要分开（码和措辞）。
- B4 导出问题日志只在内存里：lastRunDiagnostic 是字段，app 重启后关于页显示「还没有记录」。vivo 后台杀进程很频繁，要在任务结束时落盘，导出时退到最新文件。
- 次要：engineReason 中文里用半角逗号（「连续 3 次没有读到新数据,任务已停止。」）。

**UI（主控）**
- U1 卡片底部和通知条显示原始规则码 app_closed_by_system（已知 #1，这次在短信卡上又出现）。
- U2 模型自己报的步骤画成已核实的绿勾：MikaRun 只要模型说推进到第 N 步，就把前面全标 Done。闹钟失败卡 4 步全绿；短信在等主人回答、什么都没发时显示「发送短信 ✓」。
- U3 等主人回答时状态行显示「正在思考 · 403 秒」。
- U4 对话里建定时任务后只有 6 秒的提示条，之后对话里只剩「思考了 7 秒」（任务其实建好了）。
- U5 时间日期用了系统语言：冷启动后抽屉时间从 21:46 变成 9:46 PM；新建定时任务滚轮里有「Tue, Dec 1」。vivo 系统是中文，优先级低。
- U6 重启后恢复的卡片：3 步变 1 步，思考 69 秒变 75 秒（已知 #3 补充）。
- 小：加号菜单的运行方式分段文字折成两行；设置头部「手机控制已连接」折行剩一个「接」；悬浮窗步骤一直停在「打开信息应用」。
- vivo 上要看：「后台不被清理 → 去开启」进的是应用信息页。vivo 自己的后台耗电开关不一定会改 isIgnoringBatteryOptimizations，就绪卡可能一直是琥珀色，真机上确认后再决定改不改。
- 不是 bug：「Text 5551234 saying…」被模型理解成收到的短信，是模型的理解问题；气泡里文字被截断是 adb 输入的问题。
