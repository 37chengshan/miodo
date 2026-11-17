# Progress（只追加，不改旧行）
- 2026-11-16 08:50 loop v1 建立。M0-D 第 1 块的评测已完成（见 m0/findings.md）；W1 和 W2 第一版都是 27/27，主控重跑过，变异测试 9/9 抓到；oracle 扩到 v2（31 个 case）；pocket-agent 已登记进 Orca。
- 2026-11-16 08:52 tt 授权在本地 loop/* 分支 commit，大提交推公开仓库；会话是 bypass 权限。检查点 a1ffa7c（loop/m0d）。启动 /loop。
- 2026-11-16 08:57 T1 done：oracle v2 共 31 个 case，SDK 31/31（主控重跑）；OkHttp 挂 3 个（null-finish、tls、deadline），留给 T3。T5 按 advisor 意见拆成 A / P / B / UI 四块；T5-A 已派给 worker A（ctx_32e1d95c03ad），oracle 是 loop/specs/T5-scenarios.json（19 个场景 + 变异矩阵）。
- 2026-11-16 09:04 T2 done：APK 大小 OkHttp +258 KB、SDK +15.4 MB → 倾向手写 OkHttp（findings 已写）。发现 E1（OCX 拒绝 10.0.2.2，要用 adb reverse）、E2（eco 返回 402）。T3 派给 W1，T5-P 派给 W2。
- 2026-11-16 10:02 tt 合盖导致 W1(T3)、W2(T5-P)、A(T5-A) 都断流报错；tt 已手动让它们继续，三个都是 live。LOOP.md 补了故障处理规则。
- 2026-11-16 10:21 验收 T3（OkHttp 31/31）、T5-A（39/39）、T5-P（Q1–Q5）；commit 4639275。启动 Codex 审 T4（ctx_0b564e3236bb，回执确认 gpt-6.1-sol xhigh）。T5-B 派给 A。真机：m0host 被银行 App 要求删除（R18），已用 install-existing 恢复；F2 复发一次后受控复测没复现；tt 打开了后台耗电和自启动；D3 的截图等 tt 回来再抓。
- 2026-11-16 10:36 D3 支付宝小号评测完成（tt 同意外发；eco 返回 402，换 commandcode）；R18 扩成「银行检测无障碍类 App 和 USB 调试」，写进 PLAN。Codex 第 1 轮审完：P1 × 7，全部接受，oracle v3 共 55 个 case，合同 KDoc 收紧；W2 改 runner，W1 改 OkHttp，已回复 Codex 说明处理结果。
- 2026-11-16 10:41 D3 done：微信分身是 0 个元素，只能靠图，树+图 13/24，y 坐标系统性偏移（D6）→ 新建 T8 定位对照实验。真机还剩 D1、D2、D4，等 T5-B 好了一起叫 tt。
- 2026-11-16 10:53 W2 完成 runner v3（含变异测试：路径改错 → 测试挂了）；OkHttp 快照 54/55，只剩 cancel 竞态没过，已通知 W1。T8 转给 W2 做（像素坐标、全分辨率、两段式放大）。
- 2026-11-16 11:05 T5-B done（E2E 11/11，主控重跑过）；commit d1c15a6、e5026a5（注意：d1c15a6 里带着 W1 改到一半的 OkHttp，算中间检查点）。Codex 开始第 2 轮审 M0-C。主控开始做 T5-UI。
- 2026-11-16 11:25 T4 OkHttp 55/55（主控连跑 2 遍 + 变异测试）、T4b 17/17、T8 像素坐标 23/24，commit ca20287。Codex 审 M0-C：P0 × 1、P1 × 4，存在 loop/specs/codex-review-M0C-r1.txt。tt 定 UI：悬浮球 + 核对清单。
- 2026-11-16 11:38 Codex 的 M0-C 意见（P0 × 1、P1 × 4、P2 × 3）全部接受 → oracle 加了 G20–G30、E12–E14，harness 规则改严，派给 A 修。T5-UI 组件完成（commit eebc0c7）：tt 定的「悬浮球 + 核对清单」，中英文全套，RTL 和伪语言都压测过，所有文字走资源文件（tt 要求「现在就考虑全部语言」）。
- 2026-11-16 11:52 T9 自动模式：tt 定了 3 件事（模型只能提议、主人认证后才降级 / 安静发送 / 微信要支持）。haiku 子代理在调研开源方案（OCR、头像哈希、审批策略、微信自动化）。
- 2026-11-16 12:20 T5-fix 完成（core 57/57，9 个变异开关全部抓到，E2E 14/14，主控重跑过，commit 04ae4e2）。正式 UI 已接上，E2E 14/14（接入时修了包可见性导致 App 被判「核实不了」的问题）。Codex 第 2 轮开审。
- 2026-11-16 12:30 Codex 第 2 轮：M0-C 不过（P0 纯图标按钮；P1 后端准备窗口、IME 路径没受保护的点击、整个响应 JSON 太宽松；P2 重启后代数、UI 坐标竞态）；M0-D 选 OkHttp 通过。oracle 加了 G31–G35、E15–E16、v4 × 5。A 修 #1 #2 #3 #5，W1 修 #4，主控修 #6（commit 999bc91 m0-c ui: bind coordinate publication to the active show (Codex r2 #6); minimal touch margin）。产品代价：认不出语义的图标按钮一律要审批（以后靠 T9 的规则放行）。
- 2026-11-16 12:36 T4c 完成：整个响应都做严格 JSON 校验，60/60（主控重跑过），Android R8 回放 22/22；变异测试（requireDocument 改成空操作）→ 60 个挂 4 个。OkHttp APK 286,469 B。
- 2026-11-16 13:00 T5-fix2 完成（26bebf3）：core 65/65，E2E 16/16（主控重跑过；run.sh 不带 --serial、没有现成模拟器时会全挂，这是环境问题）。已发 Codex 第 3 轮。
- 2026-11-16 13:50 Codex 第 3 轮：M0-C 不过（P0：「安全」动作在提交时不重新判定，图标叠在有文字的父容器上会被放行；P1：坐标在准备阶段就缓存了、在主线程上 Stop 会死锁、epoch 用的是捕获下来的旧值）；M0-D 通过 → M0-D 关闭。第 2 轮的 #3 #4 #5 已关；#6 只修了一部分（透明区域仍然拦截触摸，后果是可用性，不涉及安全）。oracle 加了 G31b、G36–G40，E2E 加了 E17–E19；派给 A 做 T5-fix3。
- 2026-11-17 13:00 T5-fix6 交付（A：R1 在 63192bd 红、HEAD 绿；K16–K18；3 OFF+3 ON+冷启动全绿）。主控核对：core 96/96；变异测试（K17 几何检查改成 true）→ 挂 1 个 ✓；生产代码确实用了 ObservationStability / GestureCompletionRegistry。主控在 5554 开动画重跑 E2E 中。
- 2026-11-17 13:00 **T10 返工（tt 否决原型 v1）**：原型按旧的「净室 + 自有风格」决定做的，没跟上 22:05 tt 撤销净室的决定 → 改为 1:1 移植 iOS 版的界面和动效（换成我们的角色和名字）。参考来源：X 演示视频（@openmys 2122278380578152459，3 段，帧放在 scratchpad）、poki-src 的 SwiftUI 源码、PR #257–#268 redesign 系列；稍后在 iOS 模拟器里编出原版截图（等 E2E 跑完再编，避免拖慢计时）。已问 tt 配色要不要连蓝色一起照搬（A 照搬蓝 / B 版式照搬、主色用粉）。
- 2026-11-17 13:20 主控在 5554 重跑 T5-fix6 E2E（动画开）：19/19 ✓。R5 安卓套件没跑成（run_e2e 结束时关了模拟器 → device not booted，环境问题），待补跑，补完再发 Codex 定向复核。
- 2026-11-17 13:20 T10 v2（t10/ui-proto，edbe6f1）：按 iOS 源码移植首页光（AGSL 网格）、顶栏玻璃按钮、头像飞入、问候、跑马灯快捷词条、输入框、气泡、任务卡；tt 中途要求任务卡改成液态玻璃 + 只在状态上用强调色 → 已改。截图：亮色 5 态 + 暗色 2 态（5560 自己的模拟器）。未验证：动效手感（只看了静帧）、玻璃折射在内容滚过时的样子、EN 布局、2 倍字号。
- '2026-11-17' 06:10 T10：composer 多行/+ 菜单/xiaopiao 相机移植 commit 40a98ce（t10/ui-proto）；iOS 模拟器构建通（arm64 only），深色玻璃诊断：iOS 玻璃≈透明，我们 dark film 压暗太多，待调。App 定名 MeowDo/喵办；T10-f 自定义名字入 backlog。
- 2026-11-17 06:20 T10-a：iOS 模拟器实测对照，对话页卡片/气泡改实心（dark #1C1C1E 取色一致），深色玻璃≈透明+0.5 发丝线；英文名改 Miodo。commit 见 t10/ui-proto。注意：构建检查要看 BUILD SUCCESSFUL，grep e: 会漏报。
- 2026-11-17 06:42 T10-f 自定义名字完成（首次卡片+点胶囊改名，问候带用户名，中英超长名压测过）；输入框加浅流光（tt 要求）。R5 安卓：#1 6/8、#2 7/8，A01/E16 稳定失败，记入 backlog 待派 A。
- 07:12 T10-d/e 完成 (307a746, t10/ui-proto)：ShortcutStore 本地记录发送、≥2 次且点名 App 的请求变胶囊、长按 编辑/不再显示、编辑卡；流光按 tt 要求改三态。模拟器上长按/编辑卡延迟大，记 T10-g 真机验。T5-fix6b 等 worker A 报告。
- 07:21 T5-fix6b 收到（harness 字段 bug，非产品竞态），主控 5554 复跑 R5 8/8；提交 da61a74；派 Codex 定向复核 R1–R6（ctx_12b7424e7c5f）。
- 07:35 loop tick：收件箱空、Codex r6 未回；勾掉 T10-a/b/c、T5-fix6；做 T10-h 2 倍字号 EN/中文压测，通过。剩 T10-g（真机，需 tt 在场）、配色 A/B（等 tt）、可选麦克风。
- 07:45 Codex r6 回：①–④ PASS，⑤⑥ 小收口未闭合；派 T5-fix6c 给 worker A（task_273f502c8d04）。
- 08:30 T10-i：按 tt 真机反馈缩尺寸、AI 首句问称呼、加图标、release 包 → /Users/cc/Downloads/Miodo-t10-a4de58f-release.apk
- 09:45 T5-fix6c 复核通过并提交 4c31fa4，派 Codex r6b 只看 ⑤⑥。worker A 旧 dispatch（T5-fix4）停在 idle，故意保留。
- 10:31 Codex r6b PASS（⑤⑥ 闭合，harness 未放松）；M0-C 定向复核收尾。今天转主攻 T10 UI，等 tt 定 A（UI 完整/假数据）还是 B（接真引擎）。

## 2026-11-17 晚
- T10-j 已提交（t10/ui-proto 184779c）：三色流光、名字菜单+聊天改名、加号去底座+展开动画、照片气泡、猫猫互动/彩蛋、震动。
- T10-cap 已提交（t10/capsule 89d9898，worktree pocket-agent-cap）：猫头悬浮球+三色转圈、审批琥珀呼吸+红点、完成/失败收尾气泡、步骤滑入+n/total、点球折叠、震动；5560 截图已验 4 态。待真机：手感、震动、拖动。
- M1-wire 交付（m1/wire 1ce82b1，worker A）：core 99/99、E2E 5556 通过。OCR 两路审查中（m0c 侧 / agent 侧），结果在 scratchpad ocr-m1-*.txt。
- 审查改用 OCR（tt 定），只在里程碑/高风险改动时审。
- 下一步：OCR 结论处理 → 合并 t10/ui-proto + t10/capsule + m1/wire，appui 换 EngineSession → 明天叫 tt 真机。
- OCR 结果：m0c 6 条、agent 21 条；核实 3 条最高危（approval 事件挂在未用的 CapsuleApprovalUi、hint==正文审批错配、AGENT_EVENT 接收器无发送方认证）。修复单 loop/specs/M1-wire-fix1.md 已发 worker A（11 条必修，T4 客户端 9 条记账）。
- worker A 交 M1-wire-fix1 部分（m1/wire 0d2adad）：11 条代码已改；缺 hint E2E、红灯测试、WAITING=Approve 截获 → 已发续单（目标：hint 正文审批显示且发送一致）。
- t10/integrate（worktree pocket-agent-int）= t10/ui-proto + t10/capsule，无冲突；appui/m0c 编译 + core 测试通过。等 m1/wire 收尾后再合入并把 appui 换成 EngineSession。
- m1/wire 2ac504b：hint 根因 = isShowingHintText 在程序写入正文==hint 时仍报 hint → 改为发送前拒绝（NOT_DISPATCHED, body_equals_hint），已接受。剩：签名权限双方声明（安装顺序）、reducer 单测、WAITING=Approve 截获 → 续2 已发。
- m1/wire 6338c78 收尾：签名权限双声明（两种安装顺序验证）、WAITING=Approve 在允许前截获、agent 8/8、core 99/99。OCR 复审修复区间在跑（ocr-m1-fix.txt）。
- T10-pages（t10/integrate 90b0450）：会话抽屉、设置（名字/连接与权限/模型与密钥/审批只读/关于）、首次欢迎 3 页 + 准备清单、实时就绪检测 + 对话顶部问题提示、名字菜单里的状态卡；中英。5560 截图验：欢迎、设置、首页提示、抽屉空态与有记录。未验：模型页点进（模拟器点击延迟）。
- t10/integrate 5047e8f = ui + capsule + pages + m1/wire，编译 + 测试全绿。下一步：appui 的 FakeSession 换成 AgentSession（EngineSession），装 m0c+appui 跑一次真任务。
- 2026-11-17 12:12 T10-polish 验收：亮/暗截图、模型页测试连接（无 key→提示）；commit cfe9a0d（integrate）。
- 2026-11-17 12:19 T10-perf：Chat 被盖住时 0 帧（gfxinfo 5s 设置页盖住：118→0）、flowingEdge 只在亮时跑、readiness 移出主线程、profileinstaller；release 构建过；commit fbdd120。
- 2026-11-17 12:27 OCR 复审 M1 fix（2 路：engine / agent）→ 9 条全成立 → spec M1-wire-fix2.md 派 A（msg_796f69152320）。
- 2026-11-17 12:38 T10-engine：appui 换 AgentSession（默认 Engine，--ez fake true 走 Fake），ViewModel 持有，PrefsPlanner；5560 验 fake step4 不变、engine 无 key→LLM not configured；修抽屉关闭回弹负圆角崩溃。
- 2026-11-17 12:46 T10-notify：进行中通知（运行/需要你/结束）5560 fake 验：运行=静默+计时、审批=需要你渠道提醒、前台完成即撤；后台完成的结果通知未验（留到真任务）。补 POST_NOTIFICATIONS 声明（原来清单里的通知权限申请会被系统直接拒）。
- 2026-11-17 12:54 advisor 整体审 → 处理：stop 保留 runId（派 A）、Engine 模式无附件 + 换会话清缩略图、审批通知静默、--ez fixedPlanner、mascot 素材拷入、release 23MB 构建通过；backlog 补 T10/M1 条目与真机清单。
- 2026-11-17 12:57 M1 E2E「引擎卡住」查清：(a) 脚本胶囊→审批只等 6s（改 30s 后每次都到审批）；(b) 目标 app 在前台时 agent 进程 CAC 被冻结（5556 dumpsys 实证），终态事件不处理 → 真 App 同样会卡。spec M1-fgs.md（任务期间前台服务，放 :agent）派 A（msg_ee12a09debda）。
- 2026-11-17 13:15 M1-fgs 主控复验：E2E 3/3 PASS，m0target 在前台时 agentdemo=FGS（32 次采样），测试 108/108。OCR 复审 fix2+fgs（2 路，带 -B 规格）5 条全成立 → M1-fix3.md 派 A。
- 2026-11-17 13:32 M1-real ✅：fix3 主控复验（E2E 3/3、108 测试）→ 合入 integrate 021f831。appui 真链路 5560：允许=FGS、恰发 1 次、服务退出、后台结果通知；拒绝=未发、服务退出。修：IDLE 终态不停服务；session 改进程级 + singleTask。
- 2026-11-17 13:28 动效审计（haiku）：28 行 M1 内 12 完成 / 10 部分 / 6 缺；最大缺口 MO12 按住允许、MO13 交回卡、MO4 助手消息入场、触感位置与规格不符、设置应底部升起、失败表情。
- 2026-11-17 13:41 MO13 交回卡 ✅（原来是空玻璃框）+ dismissHandoff + busy 不再含无卡的 NeedsYou + 交回停表 + 等待卡退场保留内容；5560 fake 截图验。MO12 延后记入 decisions。release 在 5560 冒烟过。
- 2026-11-17 13:44 MO4 回复整块落下（screenrecord 帧验）+ 触感对齐规格；下一步 MO19 设置底部升起 + 下滑关闭（LocalCovered 改按过渡结束）。
- 2026-11-17 13:48 MO19 设置底部升起 + 下拉关闭（RisingSheet，nested scroll，可中途抓住）；5560 录屏验：小拉回弹、大拉关闭。注意：adb input swipe 末速度=0（注入间隔>40ms），甩动关闭只能真机验。
- 2026-11-17 13:53 按压反馈：玻璃本身已有按压（光+膨胀+倾斜，审计误报）；在玻璃外再套 scale 层会丢 lens，已回退；改为调大 swell（圆按钮 1.1、快捷胶囊 1.05），5560 截图验。模拟器怪癖：冷启后第一下触摸会丢。
- 2026-11-17 14:48 全面排查（tt 真机反馈 + 模拟器 + 3 个审计子代理 + Muse 录屏）→ loop/specs/AUDIT-2026-11-17.md；先汇总、一次性修复打包。已提交 65528da（抽屉点击回归 + 问候逗号）。
- 2026-11-17 15:30 **loop v2**：模拟器换成 host GPU（swiftshader 28 帧、350ms → host 293 帧、25ms，5 秒窗口），加 emu.sh 和租约；发现 M1 合并后老的 19/8 安全 E2E 在 integrate 上跑不了（CommandReceiver 要求签名权限），写进 AUDIT-A。DeepSeek ASR 用 tt 给的 key 实测 2 次（中英文各一句、约 8 秒音频，都一字不差，约 1 秒返回）。派出：A=AUDIT-A，W1=AUDIT-F（新会话），W2=AUDIT-E（新会话）。VOICE spec 写好，等 F6。主控开始做 UI-GATE。
- 2026-11-17 16:01 UI-GATE 完成（1a91f7c）：L1 Robolectric 语义门（48dp 棘轮 + 抽屉回归，变异测试被抓到），L2 shots.sh（40 张 3.5 分钟 + 联系表；加了预热，避免切配置后第一张拍到半成品）。L2 发现 2 倍字号下气泡被提醒条盖住 → 记进 BCD。AUDIT-F 和 F-fix1 交付，主控复跑通过，OCR 两路在审；W1 开始 VOICE（/tmp/pa-v）。A 补跑 E2E 中；W2 在测性能。
- 2026-11-17 16:07 OCR F（密钥一路）13 条 → 主控核对 Providers 的 @ 改主机、私网判断、非法 scheme 换默认地址、apply 写入，全部成立 → F-fix2 共 11 项发给 W1（VOICE 停在检查点，修完 rebase 再继续）。协议一路的 OCR 还在跑（ocr-F-proto.txt），出来后发 F-fix3。
- 2026-11-17 16:12 OCR F（协议一路）24 条，去重后 11 条 → F-fix3 已排在 F-fix2 后面（key 回显脱敏、probe 不跟随重定向、规划器快照一致、Gemini/Anthropic 合同对齐、分页）。

- 16:42 W1 交 F-fix2+F-fix3（141bb53、d45b3cb）；我复跑 agent 180/core 99/assemble/oracle 全绿；定向 OCR 3ab321f..d45b3cb 进行中；W1 继续 VOICE。主控开 audit/f-ui（/Users/cc/code/pocket-agent-fui）做模型设置页。

- 16:58 OCR-F2（3ab321f..d45b3cb）23 条：18 条转 F-fix4 给 W1（先于 VOICE），1 条 F-UI 已修，主线程 commit 记债。收敛规则：F-fix4 后再一轮 OCR，只有可复现的高危泄漏继续拦合并。主控 audit/f-ui 80ade29 + gate（L1 7/7，两处变异均被抓）。

- 17:10 真实调用（主控）：DeepSeek chat 测试连接 1 次 + /models 1 次，模拟器 5560 F-UI 联调；测完 pm clear。

- 17:12 F-UI 完成（audit/f-ui b91c952）：L1 7/7 + 2 个变异被抓；L2 模型页 8 格 + 英文 2 倍超长地址/模型 + 服务商页；真实调用 DeepSeek 测试连接 1 次（1829 ms）+ /models 1 次（2 个模型），之后 pm clear。shots.sh 加白屏重拍。待 f-model 收完 F-fix4 后 rebase 合并。
- 17:12 A 交阶段状态 9a41e1b：构建绿，E2E 不稳；发现 PIN 输进目标 App 的竞态。已回复：先查根因，PIN 竞态优先，每个偶发都要有证据。

- 17:22 真实调用（主控）：DeepSeek chat 用无效 key "abc" 测试连接 1 次（得到密钥无效），5560，之后 pm clear。

- 17:33 W2 交 AUDIT-E（audit/e-perf）。复验：合并 integrate（verify/e，HomeBackdrop 冲突已解），L0/L1 绿；debug 静止对话页 p50 26→23ms p90 34→27ms；L2 矩阵对比基线：头像差异是 worktree 缺忽略的 mascot 素材（环境，非回归）；抽屉 2× 差异是过渡帧（重拍一致）；**真回归**：Composer 工作中流光铺满整个胶囊（innerPath 丢 fillType），退回 W2。

- 18:05 A 交 AUDIT-A 2a695d5（PIN 竞态根因=脚本在验证窗口获焦前输 PIN；证据按轮隔离；三套 2+1 全绿）。主控在 5554 复跑 gradle + run_e2e + r5 + m1，同时 OCR 安全闸门切片。W2 用 5560 拍回归修复对比（5556 被 W1 的语音自测占用）。

- 18:18 主控复验：A（2a695d5）gradle core 99/agent 11 绿；5554 一轮 run_e2e/r5/m1 全过（ru _e2e PASS=19 FAIL=0
r5 pass=8 fail=0）。W1 F-fix4（522b2e2，含合并 audit/f-ui-agent）agent 224/core 99/appui 4/oracle 绿，最后一轮 OCR-F3 在跑（只拦可复现高危）。VOICE（a2b3c42）voice 76/agent 224 绿。W2 回归修复 b8b01ff，对照图逐相位一致 → AUDIT-E 合入 t10/integrate。

- 18:23 OCR-A 8 条全部转 A-fix1（含 release 跨包广播带正文、debug 接收器无调用方限制、脚本清证据的 sh -c 无效）+ rebase 到 integrate。AUDIT-BCD 拆分：W2 BCD-D（D1–D9）、W1 BCD-B（B3 B8 B9 C7 C8），主控做布局与设计类。

- 18:30 真实调用（主控）：DeepSeek ASR 云端经 VOICE 链路（WavFileRecorder→VoiceInput→Router→CloudAsr）中英文各 1 次，5560，临时 worktree /tmp/pa-vt（不提交），之后 pm clear。

- 18:31 VOICE 云端实测通过：中文 1690 ms「打开微信，给妈妈发一条消息，说我今晚七点到家。」，英文 1396 ms「Open settings and turn on dark mode.」，engine=Cloud(deepseek-asr)，key 文件读后即删、logcat 无 key。

- 18:52 主控 BCD-C（audit/bcd-c）：C1 整颗胶囊可聚焦（L1 4 例 + 5560 实测上沿/下沿/空隙）；C2 底部至少 12+8dp；C9 键盘弹起时猫入顶栏、问候淡出、快捷句贴输入框（录屏逐帧，只给快捷句加键盘内边距避免问候跳动）；B2 抽屉底栏只有头像和齿轮可点；返回键标签；2 倍字号首页让出提醒条。appui 8/0。
