# 交接文档

## 2026-11-18 晚：tt 对齐后的新方向（最高优先，先读这里）
- **主线 = 真机主干**：其余支线全部冻结（语音对话/TTS 打磨、危险词、i18n 扩展、银行 App 黑名单等）。银行黑名单已合入，不再投入。
- 原因：核心承诺「一句话→操作别的 App」从没在真机跑通；规划器 prompt 只允许 M0 Inbox；vivo 唯一一次真跑卡在「打开目标 App」（后台启动被拦，0 次操作交回）。
- **tt 2026-11-18 改定：PhoneGo 模式就是要的，直接接进来**（虚拟屏执行 + 聊天里 live frame 实时画面 + hands-off 主屏模式做后备）。搬它的 Kotlin/Java 设备层（pairing/、AdbShell、MdnsAdbFinder、AdbPortScanner、android-helper/Main.java，MIT，NOTICE 写两行版权，helper 从源码构建）；agent 循环用 Kotlin 自写，以 phoneagent/core/agent.py 为设计参考；maps/macros 以后。硬规则：shell 只用于建虚拟屏/启动 App/截图/非敏感手势，敏感动作仍走无障碍节点 + 审批；hit-test 要按 display 分。第一步：模拟器 spike（app_process helper → 虚拟屏 → am start --display → screencap -d → 无障碍能否看见并 ACTION_CLICK 虚拟屏节点），结果决定 spec。参考 clone：/Users/cc/code/esp32/refs/phonego（c46fc0b）。
- 语音入口照 iOS：输入框右侧按钮 = 停止（运行中）/ 发送（有字）/ 波形（空 = 实时语音对话）；输入框里的麦克风只做听写（设置开关）。**删掉单独的电话按钮**。
- UI：功能完整接入后由 tt 评；如果还不行，以后 UI 一律先 Figma 设计再写。
- 计划：
  - R0-a（worker，非 UI）：在用户点发送时由前台 MainActivity 启动目标 App，不再从后台无障碍服务启动。
  - R0-b（worker + 主控接 UI）：通用 agent 循环 = 读屏（T6 序列化）→ 模型选一个动作（open_app / tap / type / scroll / back / done / ask）→ 经 m0c 闸门执行（敏感动作走审批卡）→ 循环，步数上限；每步在任务卡上显示一行。规划器不再限 M0 Inbox。先 advisor 审架构。
  - R0-c（模拟器）：设置 App 只读任务 + M0 Inbox 发送。
  - R1（真机，tt 在场）：先试 i管家「后台弹出界面 / 关联启动」；然后微信给 tt 小号发「我今晚七点到家」，审批，只发一次。
  - R2：tt 评 UI → 不行就 Figma。
- 已通知在跑的 worker：提交后待命（msg_42f5d4bf95d6、msg_5d5f8836c267）。W3 报 OWNUI-HITTEST-FIX2 完成（13f1bf4，根因 windowId=0），待主控验收——属于主线，保留。


## 最新（15:30，loop v2）：先读这里
- 正在做 AUDIT 包（loop/specs/AUDIT-2026-11-17.md，tt 定一次性打包）。三个 worker 在跑：A=AUDIT-A（/tmp/pa-a），W1=AUDIT-F（/tmp/pa-f），W2=AUDIT-E（/tmp/pa-e）。每个都在自己的 git worktree 上，从 t10/integrate 3a7d9a6 拉的分支。
- 主控在做 UI-GATE（L1 语义门 + L2 截图矩阵），之后做 AUDIT-BCD（UI）。语音见 loop/specs/VOICE.md（等 F6）。
- 新会话：先 `orca orchestration run-use --id run_b96916f5d8d4`，再 `orca orchestration check --run run_b96916f5d8d4`。
- 模拟器都已换成 host GPU，用 loop/tools/emu.sh（在 int 工作区）。tt 给的 DeepSeek key 在仓库外（路径见主控记忆，不写进仓库）。


tt 2026-11-17 授权：**这个项目全权由主控开发和规划**，要求全面完成；大决定也自己定，记录理由即可。真机测试只在 tt 在场时做（明天）。

## 当前分支 / worktree
| 用途 | 路径 | 分支 | 状态 |
|---|---|---|---|
| 集成（主战场） | /Users/cc/code/pocket-agent-int | t10/integrate | 5047e8f = UI + 悬浮窗 + 页面 + m1/wire；之后有未提交的打磨（见下） |
| 引擎 worker A | /tmp/pa-m1 | m1/wire | 6338c78 完成（OCR fix1 全修，agent 8/8，core 99/99，E2E 5556 绿），worker 空闲保留 |
| 旧 UI | /Users/cc/code/pocket-agent-t10 | t10/ui-proto | 已并入 integrate |
| 旧悬浮窗 | /Users/cc/code/pocket-agent-cap | t10/capsule | 已并入 integrate |
主 repo /Users/cc/code/pocket-agent（loop/ 文件在这里：LOOP.md、backlog.md、progress.md、specs/）。

## 构建 / 验证
- 新 worktree 没有 local.properties：用 `ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew ... --offline`（**不要读/复制 local.properties**，里面有 key）。
- appui debug 包名 **dev.pocketagent.appui.proto**，启动：`adb -s emulator-5560 shell am start -S -n dev.pocketagent.appui.proto/dev.pocketagent.appui.MainActivity [--ez fake true] [--ez skipWelcome true] [--es page settings|drawer] [--es step N]`。
- 我的截图模拟器只用 **emulator-5560**；5554/5556 归 worker/E2E。模拟器很慢：截图前等 10–14s，点击后等 ≥5s。
- REPL 坑：变量 `S` 曾被覆盖成文案对象，设备序列号用 `DEV='emulator-5560'`。
- 测试：`:m0c-core:test`（99）`:agent:testDebugUnitTest`（8）。

## 正在做（打磨轮，未提交，在 integrate）
已写完待编译验证：IssueNotice 动画 + 修好变绿 + 断网提示（Need.Network，checklist 不含它）；SettingRow 按压底色；MainButton 确认震动；欢迎页翻页震动；抽屉行 animateItem + 删除震动；气泡长按复制（Popup + 震动）；聊天往上翻时不强制滚到底 + JumpToBottom「新消息」按钮；manifest 加 INTERNET/ACCESS_NETWORK_STATE。
还需：文案 need_network / issue_network / issue_fixed / copy / jump_bottom / jump_new（中英）；Chat.kt 补 import（combinedClickable、rememberCoroutineScope、derivedStateOf、kotlinx.coroutines.launch、animateFloatAsState 如缺）；模型页「测试连接」（GET {base}/models，Bearer key，不打日志）。

## 接下来（按顺序）
1. ~~编译打磨轮 → 截图 → commit~~ ✅ cfe9a0d（亮/暗、模型页「测试连接」无 key 提示已验）。
2. ✅ 部分完成 fbdd120：Chat 被设置/欢迎页盖住 400ms 后 LocalCovered=true，所有自动动画停（gfxinfo 5s：118→0 帧）；flowingEdge 循环只在亮时跑；readiness 检查移出主线程；profileinstaller 1.4.0，release 包构建通过。**未做**：猫猫逐帧解码每帧新 Bitmap（可考虑 inBitmap 双缓冲，有渲染线程撕裂风险，留到真机看 GC 再定）；真机帧率。原文：加 androidx.profileinstaller；审 flowingEdge / HomeBackdrop / Marquee(withFrameNanos) / 猫猫逐帧解码 是否只在 draw 阶段读动画值、不触发重组；离屏时停动画；release 包验证。
3. ✅ OCR 复审 M1 修复（2 路）→ 9 条全成立 → loop/specs/M1-wire-fix2.md 已派 A（msg_796f69152320，dispatch ctx_0726ecd4021c）。**等 A 交付 → 亲自重跑测试 → OCR 复审时带 `-B loop/specs/M1-wire-fix2.md`** → 合进 integrate。
4. ✅ 前半（只改 appui）完成，见 git log "T10-engine"：默认 EngineSession，`--ez fake true` 用 FakeSession（截图/gallery 必须加！`--es step N` 只在 fake 下有效）；ViewModel 持有 session；PrefsPlanner 每次规划读 ModelPrefs；无 key 时真链路回「LLM not configured」已验。**后半（等 fix2 合入后才能改 agent/）**：AgentSession/EngineSession 加 restore(rows)（非 busy 才允许），抽屉 open 去掉 FakeSession 限制；EngineSession 文案 i18n（现在全中文）；装 post-fix2 的 m0c + appui 到 **5560** 跑 FixedPlanner 真任务。原文：（EngineSession；保留 FakeSession 做 gallery/截图模式）；ModelPrefs("llm") 与 EngineSession 读 key 的位置统一；装 m0c + appui 跑一次真任务（FixedPlanner 或真 key 由 tt 提供）。
5. ✅ 进行中通知（T10-notify，见 git log；决策记在 T10-decisions.md）。未验：后台结束的结果通知 → 真任务时验。
6. 让 advisor() 审一遍整体（UI + 交互 + 漏项 + 性能），处理意见。
7. 明天叫 tt 真机：T10-g 手感、震动、悬浮窗拖动、模型页点进、帧率。
   **构建搭配（13:36 验）**：真任务 = **debug appui + debug m0c**（m0c 的 CommandReceiver 只在 debug；fixedPlanner 只在 debug）；手感/帧率 = **release appui**（R8 已在 5560 冒烟：页面、通知、设置无崩溃）。**appui_real_*.py / run_e2e 只能对 emulator-*（Adb 已拒非模拟器）——真机只照清单手动做**，它们会改锁屏 PIN、清无障碍列表。
   **真机清单补充（advisor 12:48）**：装 **release** 包（23 MB，mascot 素材已拷进 int 工作区但 git-ignore，别提交）；跑一次真任务时看 appui 在后台的 procstate（cached 就做 M1-fgs）；通知：运行中静默+计时、审批不弹横幅、后台结束有结果；vivo 是否延迟动态广播。
6d. **M1-fix3 在 A 手里**（loop/specs/M1-fix3.md，OCR 5 条）。M1-fgs 已主控复验（E2E 3/3，FGS 实证）。交付后：复跑 m1_e2e.sh + 测试 → 若干净则合进 integrate（不再 OCR，除非改动面变大）。
6c. （旧）M1-fgs（spec loop/specs/M1-fgs.md）：agent 进程在任务中被冻结（CAC）已实证 → 前台服务。A 交付后：我亲自跑 `sh m0c/e2e/m1_e2e.sh emulator-5556`（/tmp/pa-m1）两次 + 测试 → OCR 复审（-B M1-wire-fix2.md + M1-fgs.md）→ 合进 integrate → appui 的 TaskNotifier 接 AgentRunService.notificationFactory（同一个通知 id）。
6b. ✅ advisor 整体审已做（12:48），已处理：stop 保留 runId（发给 A）、Engine 模式隐藏附件/清缩略图、审批通知不再提醒、fixedPlanner 调试开关、mascot 素材、release 构建。

## 规则提醒
- 审查用 OCR，只在里程碑/高风险改动（tt）；小 UI 改动不审。
- 不 push、不发布、不花钱；推送前做 P0-push 隐私扫描。exam/ 永不碰；m0/out 不进 commit；角色素材 git-ignore 未定版权。
- commit 结尾：Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>

## 2026-11-18 15:30 快照（压缩后接手先看这里）
- integrate（/Users/cc/code/pocket-agent-int，t10/integrate）已含：A 单 APK + own-UI 白名单、chats-fix1、think-engine、m1-i18n + i18n-fix1、h-muse（VOICE-UI2/AUDIT-G/AUDIT-H + 交接修复 S1-S3）。:agent/:voice/:appui 全绿。
- 主控 UI 分支 ui/call-wire（/tmp/pa-ui）= integrate + audit/voice-wire + 接线 6ba38c0；等 W3 VOICE-WIRE-FIX1 合进来后再合 integrate，并在模拟器实测（通知、后台、结束、租约释放）。
- 模拟器：同一时间最多一台（tt 用电池）。当前轮到 W2 跑 M1-REAL；A 已经 run_e2e 20/20，正在待命。
- 下一步 UI（主控亲做）：按 /Users/cc/code/esp32/vibedesign-prompts/ 的 015（连续性）、012（气泡材质与动效）、004（圆角 r=R-p）改造聊天页；S4/S5 在 2× 截图里没有复现，等模拟器复核；S6（问候时不显示快捷句）判为按设计。
- 新调研：DIYgod/pinky（Apache-2.0）= 最接近的开源项目，报告见 loop/specs/PINKY-RESEARCH.md，读完挑 top 项排进 backlog（Words.kt 多语言危险按钮、VirtualDisplay 第二屏、银行/密码 app 屏蔽、触摸即接管）。
