# 交接文档

## 2026-11-21 07:45 PST（最新）
- tt：「把 app 做完整：功能、agent 框架、提示词、彩蛋、细节、性能、动画」。流程：Codex（Orca 终端 term_d04cbfce-23fe-469b-9caa-cf578b256744，msg_7b6bf6f52e9a）写详细方案 → 主控审（核 file:line、license、DAG）→ 拆 loop/specs 派 omp（UI 行主控自做）。简报 /Users/cc/code/esp32/android-app-plan/MIODO-COMPLETE-BRIEF.md，方案 /Users/cc/code/esp32/android-app-plan/MIODO-COMPLETE-PLAN.md。同时主控跑交接第 1 项（LiveStream WIP）。
- 07:48 integrate **5bfd51d** = LiveStream 修复提交（LiveStreamTest 2/2，keep→throw 变异 1 红；四模块 609/185/858/362 全绿）。待：模拟器/vivo 验 frame/stream/fps + 悬浮窗。
- 08:05 Codex 方案完成 → int loop/specs/COMPLETE-PLAN.md（M01–M15）；主控审查 COMPLETE-PLAN-REVIEW.md（M06 不另设出站授权、M15 不扫测试包 key、M04 用 JSON 变体、UI 归主控）。波次 A 派发：M02 → ctx_fef624d7915e（term_bcb21e4e，/tmp/pa-m02 wa/m02-progress）；M04 → ctx_2eefd0106a5e（term_03e7c4b5，/tmp/pa-m04 wa/m04-settings）；M03 → ctx_afa0b843c64e（term_862d700a，/tmp/pa-m03 wa/m03-mute，之后接 M11）。主控接着做：M01 模拟器截帧/视频腿、M05（设置图标齿轮兜底 + 粗体渲染），然后接 M02/M04 的 UI、删 Chat.kt renameReply。
- 08:28 M03 验收（主控重跑 AudioTest/MuteTextsTest exit=0；worker 四模块 2023 绿、两条变异红）→ integrate FF **aac95ce**。采纳 worker 取舍：静音写 deny（spec 写 ignore 是主控笔误）。M11 派同一 worker → ctx_ff71c3343679（/tmp/pa-m11 wa/m11-sysintent，基于 aac95ce）。vivo 待验：静音失败到底是 NoTransport/Refused/Unverified（看 `mute outcome=` 日志行）。
- 08:50 合 M04（3d52d37）+ M02（c9df877，strings.xml 两边追加冲突手解）；M02+M03+M04 四模块绿 609/192/874/376。主控 UI ui/wave-a **b42a468**（主题实时跟随、open(page) 导航到 8 个设置页、删 Chat.kt renameReply、任务卡运行行前置等待原因、M05 设置齿轮兜底 + <queries> Settings intent + 气泡 **粗体**）。修 **da35426**：引擎回复/规划语言用 app 自己的语言（模拟器系统 en + app zh-CN 时回执是英文）。
- 5560 真模型（eco）验证 4 句：「你的名字就是澄闪了」→ names.agent=澄闪、标题/输入框即时变；「以后叫我小雨」→「好，以后叫你小雨。」；「打开模型设置」→ 直达模型与密钥页；「切换成深色模式」→ 实时变深色。截图 scratchpad rn*.png / dark.png。注意：5560 现在是深色 + 名字澄闪/小雨，拍 L2 前先复原。
- 在跑：M10a（ctx_ddafaa9dbba0）、M12a（ctx_1fcbedef69c6）。
- 09:02 M11 验收（主控重跑定向 exit=0；worker 四模块 2031 绿、两变异红）→ integrate **73aa093**。M09 派同 worker（/tmp/pa-m09 wa/m09-closeout）。vivo 待验：BBK 时钟是否被判系统 handler（看 intent journal）。四模块 08:59 那轮开跑早于 M11 合并，只算 da35426；73aa093 需再跑一轮。
- 09:05 **73aa093 四模块 EXIT=0**（全量 --rerun-tasks）。前一轮（da35426）appui 1 红 = ChainFix1Test.aPhraseCapturedInTheWindowStillCountsWhileRecognizing（conversation stayed Speaking），单跑 3/3 绿 → 负载下时序 flake，记待办（语音测试去抖，可与 M09 一起看）。
- 09:14 M12a 验收合入 **d433290**（帧缓存类 + live latest-only + 计数；Mascot.kt 接缓存、onTrimMemory 归主控）。**主控发现大缺口**：H.264 实时画面生产路径完全没接（EngineSession 不 override liveStream、DeviceLiveStream 无人用、无 MediaCodec 解码器、无人连 helper 视频 socket）→ 小窗只有每步一张静图；另 helper `startsWith("stream")` 吃掉 `streamstop` → 视频永远停不下来。新项 **M01b** 派 ctx_1fcbedef69c6（/tmp/pa-m01b wa/m01b-live-video）。设备腿主控 5560 做。
- 09:18 主控接 M12a UI 线：Mascot 走 MascotFrames（按绘制尺寸分档 + 预取下一帧 + 失败回退旧解码）、MainActivity.onTrimMemory → **fa63377**（ui/wave-a ff 进 integrate）。5560：抽屉头像正常、首页猫 4 连拍 4 帧不同（在动）、无崩溃。注意：integrate 工作区实际分支是 **ui/walk-1120**（t10/integrate 引用停在 dcf5269，别再用它当基线），worker 基线一律写 commit 号。
- 09:31 fa63377 四模块 EXIT=0。M10a 合入 **edf0241**；主控在线评测 planner-v2：79/88=0.898（settings 24/24；失败：相对时间缺当前时刻、无限定「打开设置」直接开系统设置、天气问 clarify、名字不在上下文、2 条用例过严）。M10b 派 ctx_ddafaa9dbba0（/tmp/pa-m10b wa/m10b-prompts）。M10b 回来后主控再跑在线评测；之后 M04b 给同 worker。
- 18:35 **edf0241 四模块 EXIT=0**。注意：09:34 Mac 电量 1% 进入 Low Power Sleep/Hibernate 32254s，18:31 插电唤醒——这一轮里 LeaseVirtualDisplayDeviceTest.aPreviewIsOnly… 显示 32294s 是睡眠时间，不是代码问题（等待循环有 320 次上限）。唤醒后 M09/M01b/M10b 三个 worker 均 live、在干活。
- 19:05 M10b 合入 **4250614**；主控在线评测 planner-v3：**113/113 全对**，forbidden 0，p50 3.5s p95 6.0s，key 0 泄漏。M01b（真 H.264 流接线 + helper streamstop 修复）、M09（凭据槽类型化、定时重启/时区、记忆忘记/撤销；worker 反驳「退后台释放麦克风」正确——通话要能活过离开 App，保持现状）合入 → **d79214e**（LlmPlanner 构造参数冲突手解：保留 M10b now/names/candidates + M09 PlannerCredential；评测工具改用 PlannerCredential(key)）。d79214e 五模块（含 voice）EXIT=0。
- 主控 UI **2a9be85**：小窗/悬浮窗显示条件从「有 liveFrame」改为「有帧或有流」——publishFrame 从 VD S2 起从未被生产调用，所以以前小窗**根本不会出现**（tt「悬浮窗看不到操作」的根因）。派 M01c（每步截图→publishFrame）给 ctx_27421e71c23e；M04b（设置第二批）给 ctx_dca7ee1493d8；M13a（彩蛋策略层）给 ctx_a7d875ee95f8，基线都是 d79214e。
- 19:13 **5560 事故**：为做 VD 设备腿，我 adb root + setprop persist.adb.tls_server.enable 1 + ctl.restart adbd + **settings put global adb_wifi_enabled 1**（多加的）+ 从 App「开始配对」走进系统「无线调试」页 → 5560 adb 永久 offline（冷启动、adb kill-server 都无效，5554 正常）。处理：**-wipe-data 重建 5560**。下次配对照 vd-a-accept.sh 原样走，**不要写 adb_wifi_enabled**；debug `pair` 命令要 signature 权限，adb broadcast 进不去，配对只能走 App 内通知输码。VD 设备腿等 M01c 合并后一次做（流 + 静图一起验）。
- 19:25 5560 wipe 后恢复：开发者选项开、无障碍开、装 2a9be85 包、首页正常（浅色、系统语言回到 en-US——中文截图前要切 locale）。尚未配对。

- 19:40–20:05 合入 **bd75e5b**（M13a 彩蛋策略层）→ 主控 UI **5d4f72b**（彩蛋接线：喵/猫猫吗/击掌/晚安走 DelightPrefs 冷却，头像连点/长按；+ **语音 ANR 修复**：RealCallController.pumpFrames 的 mic read 在 Main.immediate 上，移到 Dispatchers.IO，新测 micReadNeverRunsOnTheCallersThread，变异红→绿）→ **b76feb6**（M04b 设置第二批，与 M13a 冲突手解；加 delight.enabled 词表 → **planner-v5**）→ M07a（跨 App 状态机）→ **e38dbd8**（M01c 每步帧进小窗）。UW 资产错放在 assets/ 根导致 UW 包猫是空白，已移到 assets/mascot/。
- 20:00 **e38dbd8 五模块 EXIT=0**。在线评测 **planner-v5：127/138=0.92**，forbidden 0，p95 8.2s，key 泄漏 0（报告 int loop/specs/eval/planner-v5-report.json）。失败集中在中文否定式设置句被判 clarify（「别再让我核对」「关掉实时小窗」「任务时别把应用静音」等 7 条）+ 「你以后叫小助手」误写 ownerName + 2 条 PlannerUnavailable。→ 待派 M10c 调提示词/用例。
- 20:00 派三单（基线 e38dbd8）：**M06a** 视觉兜底核心 → ctx_2a3ae082541e（/tmp/pa-m06a）；**M08a** 发送证据 → ctx_065473205cca（/tmp/pa-m08a）；**M12b** 两条语音 flake 去抖 + userRow 先于知识 IO → ctx_a293964b541f（/tmp/pa-m12b）。
- 20:00 5560 配对跑通（App 内通知输码；**注意**：开发者选项被 wipe 关了，要点 7 次版本号；脚本 root 后 arm 会报 not_shell，**配完要 adb unroot**）。
- 20:16 **悬浮窗黑屏根因**：helper 的 encoder 建了 inputSurface 却从没接到虚拟屏（VD 唯一 surface 是静图 ImageReader）→ 流里 0 帧（日志 offered=0）。修 **28402e2**：ImageReader 每帧同时画到 encoder surface（按 fps 节流）、开流/要关键帧时重画最新图（静止画面也出帧）、缓存 SPS 给晚连上的客户端；流结束日志带 stats。5560 实证：设置→网络→Internet 全程在小窗实时显示，offered=72 decoded=72 dropped=0，任务答出 AndroidWifi。
- 20:21 主控 UI **60c4f39**：小窗首次定位直接 snap（以前从 Offset.Zero 弹簧飞入，所以总在左上角先闪）、定位前不可见；视频首帧前透出最新静图/等待文案（TextureView 透明），不再黑块。5560 实证。Stop 腿：点停止 → 卡片「已停止」、流 end=Stopped、小窗消失、VD 释放 ✅（engine-ended 比 UI 晚约 8s，待查）。
- 20:28 M12b 验收合入 **5fd64be**（只改测试：FakeTts 先 start 再发布、确认窗口等机制不等投影；EngineDisplayOrderTest.userRowIsPublishedBeforeKnowledgeIo；worker 负载下 10/10+10/10，四模块 2156 绿；主控定向重跑 exit=0）。**M03b 已派** → ctx_8c85fb1c9b37（/tmp/pa-m03b）。
- 20:32 M06a 核心合入 **40a3796**（BoundFrame/locate/VisionAccess，14 oracle + 2 变异；worker 诚实标 failed：未接线）。主控定 M06b（VisionOnly 只给 locate/ask_user/done、label=expectedLabel、1024px/1.5MB、无 vision 能力→NO_VIEW）→ 派 ctx_601e2d732b63 的 follow-up（/tmp/pa-m06b，基于 63b8092）。
- 20:35 M08a 合入 **c8b8d0f**（SendEvidence/DraftSendGuard/SendLedger；DispatchGate 在 consume 前核对；EngineConfig.sendGuard 默认 NONE = **App 里还没生效**）。M08b（接线）派 ctx_cf01d2df900e 的 follow-up（/tmp/pa-m08b，基于 44b6366）。五模块全量 on 44b6366 在跑（/private/tmp/claude-501/-Users-cc-code-esp32/873c2639-f80f-417a-8272-6bc4a3c23e6e/scratchpad/five-44b6366.log）。
- 20:40 **44b6366 五模块 EXIT=0**（含 M12b+M06a+M08a 合并）。主控 UI：**4a4b9d8** 外观页「小彩蛋」开关（DelightPrefs.enabled，5560 实测写 true/false）；**0f2f354** 定时确认句在通知关闭时追加 TriggerNotificationsOff（5560 撤通知权限实测，1 次 eco 调用）。integrate ff → 0f2f354。M09 的 AsrError.ModelMissing 早已在 VoiceBar 映射，无需改。
- 已写好待派 spec：**loop/specs/M03B.md**（静音 OriginalUnknown 间歇，先加 FailKind 日志再修）、**loop/specs/M10C.md**（planner-v6 否定式设置句）。下一个空闲 worker 依次接。
- 待办：①（已修 60c4f39）②「Couldn't mute Settings」间歇：mute outcome=OriginalUnknown（读原值失败，日志不带 FailKind）——给 worker 加 FailKind 日志并查读失败原因 ③M10c 提示词 ④HANDOFF 里 M13 余下触发点、设置页彩蛋开关、M09/M11 文案、M14 动画仍归主控。

## 2026-11-20 20:25 PST（最新，先读这里）
- 10:31 主控合 port/routines → integrate **0c0ce65**（D 的 W4b：保存路线 录制/过闸回放/过期账本）。之后机器休眠到 20:17（hibernate），handoff 当时没写。0c0ce65 的四模块绿**未确认**，要复跑。
- 醒来时状态：
  - A（ctx_b893c2ca6a10，/tmp/pa-prod-a，vd/ocr-fallback）：正在合 integrate 8a21aa5（冲突已解、已 stage 未 commit），全量 --rerun-tasks（pid 36508，log /tmp/final-run.log）被休眠打断后恢复中。合完还要再合 0c0ce65。
  - B（ctx_63e45c1cc80b，/tmp/pa-prod-b，port/system-intents）：交 W5b FIX2 4770d39（日历编辑页显式放主屏、闹钟/设置留任务屏、未批准不 prepare）。**待主控审+合**。
  - C（ctx_bd44166d5d0b，/tmp/pa-deflake，test/appui-deflake）：appui 去抖未提交，10 次串行 8 次红；worker 因 provider 429 重试耗尽停了。
  - D：routines 已合，空闲。
  - 5560 模拟器在跑、无租约。机器负载很高（load 138），gradle 别同时开超过 2 个。
- tt 11-20 要求的「UI 动画 + 逻辑功能全面走查」仍排在 worker 合完之后。
- **21:13 integrate 5342f8a**：0c0ce65 四模块 exit=0 → FF 合 vd/ocr-fallback 1170ca6（A：Mika 树质量 + ML Kit OCR + tap_text + FrameSample；修 helper 截图 4 个真机缺陷）→ 合 port/system-intents 4900fb4（B FIX3：VD intent 走 lease shell、只传数字/布尔 extras、label 丢弃并记 journal；not_supported 可达；5556 设备腿 3/3 + 注入实证）。3 处冲突两边保留（主控手解）。四模块 exit=0。
- 5560 旧实例卡死（adb install 挂 38 分钟），已 emu kill + emu.sh up 冷启，lease=main，走查矩阵 /private/tmp/claude-501/-Users-cc-code-esp32/e3204f8b-ab18-4bef-8780-caf07ac92e18/scratchpad/walk1。
- **21:32 主控走查（未提交，在 int 工作区）**：①SettingRow 标题/值改自定义 Layout（2x 英文「Appearanc/e」断词）②聊天列表顶部 DstIn 渐隐（2x 头像压气泡、提示条硬切）③语音对话页：CallPrefs 原来存在 pocket_agent_call、真通话读 TtsSettings → 选音色/关回退无效；改为委托 TtsInput.settings，试听接真 TTS（播放中/失败文案），CallPrefsLinkTest ④首条不是名字时，再问改到任务答完后、换「对了，我该怎么称呼你？」⑤ReadyCard 只在没说过话时显示 ⑥键盘弹起时列表底部算 IME 并贴底 ⑦定时提醒通知改独立高优先级渠道 agent_reminder（原来静默）。均已在 5560 实拍验证。待：C 验收完后跑 appui 全量 + 四模块再提交。
- 走查发现转给 A：纯提醒规划第二次被判「看不懂」（W1a 追加）；计划步骤太长（W1a 追加 2）。

## ▶ 交接（2026-11-21 23:40，tt 要 clear）——下一个会话从这里开始

### 现状
- integrate = **dcf5269**（ui/walk-1120 同步），四模块全绿。vivo（V2405A，Android 17，adb 序列号 10AF3N0RRS003MT）装的就是它的 release 包。
- **未提交 WIP（int worktree）**：M m0c-lib/src/main/java/dev/pocketagent/m0c/display/pairing/AdbShell.kt；?? loop/specs/VOICE.md；?? m0c-lib/src/test/java/dev/pocketagent/m0c/display/LiveStreamTest.kt；dcf5269 fix(appui): a test build's model is fixed, and the voice key has its own slot；m0c-lib/src/test/java/dev/pocketagent/m0c/display/LiveStreamTest.kt
  - AdbShell.kt：把 LiveShell 抽成 `AdbShell.LiveStream`（收件箱 + 读写一把锁）。根因：helper 吐输出（WRTE）时正好写命令，`write` 把它当成「写被拒」——日志 `write refused: 0x45545257`（=WRTE）。这导致 vivo 上 **frame / stream / fps / stop 全部失效** → 悬浮窗无画面、截图兜底 no_capture、读不到元素的页面（微信）卡死。
  - LiveStreamTest.kt：两条测试（写等 OKAY 时先来 WRTE 要保留；超长包保留余量），**还没跑过**。下一步：跑测试 → 变异（把 keep 改回 throw）→ 四模块 → release → vivo 验悬浮窗 + 微信。

### 今晚 vivo 已验证 ✅
1. 主屏回落真任务（设置读 WLAN，10 s）。2. App 内无线调试配对（1b765fc targetSdk 36，避开 Android 17 NsdPicker 本地网络弹窗）。3. 隐藏屏任务（2883ae4，WindowSources.pick 对虚拟屏返回了主屏窗口；修后 5 s 答出 Wi-Fi）。4. 删除 UI 老闸门「『微信』还没接上，只能操作 M0 Inbox」（bb15689）。5. 测试包强制 eco 规划模型 + DeepSeek key 只进 ASR 槽（dcf5269；tt 很生气：之前手机一直用 deepseek-reasoner 花 DeepSeek 额度）。

### tt 提出、待做（按优先级）
1. **画面通道**（上面 WIP）→ 悬浮窗看得到操作 + 截图兜底能用 + 微信不卡。
2. **卡住时可见**：任务卡要写清「在等什么/卡在哪」（微信 vd-observe elements=0、planning-view NOTHING_ACTIONABLE 时卡片毫无提示）。
3. **静音**：「我没能把它静音（设置），它可能还会出声」——vivo 上 appops PLAY_AUDIO 失败（多半也是同一个 shell 通道问题，先修 1 再看），文案改成人话。
4. **Agent-native 设置（tt 原话「这个 app 的很多细节功能都应该 agent native」）**：「你的名字就是澄闪了」被当成打开名为澄闪的 App（not_installed）。改名现在靠 Chat.kt 里的正则 `Rename`/`callName`。要做：先**盘点所有设置面**（名字、主人称呼、模型、语音输入/音色、快捷句、定时任务、外观、发送前确认、虚拟屏运行方式/实时画面帧率…），整套做成规划器工具（ModelDisplayPlanner 的 ToolSpec 旁 / 意图层），不是只补改名。
5. 小问题：任务卡设置图标在 vivo 是灰色占位；回答里 `**HBNU**` 的 markdown 没渲染。
6. 待合：B 的 W1e 看图兜底 port/vision-fallback（17b6596/d4752da，2.7k 行、默认开）——等 1 修好再 review（它依赖截帧）。
7. 微信给小号发一句（真机清单最后一项）。

### tt 的批评（要记住）
「别人那三个 agent app 应该都实现得非常清楚了，为什么会出现这种功能缺失的低级错误」——我们很多底层（adb 客户端、配对、虚拟屏通道、设置意图）是自己拼的，没有先对照参考 app 的成熟实现逐项核对。**下一步动手前**：先对照参考实现（PhoneGo 已移植的 AdbShell 来源、Mika/sumika、Poki iOS）把「配对 / 虚拟屏画面 / 悬浮窗 / 设置意图」四块的做法列清单，能直接搬的直接搬（守 license），见 memory reuse-open-source-directly、align-full-scope-first。

### 坑
- vivo：`adb install -r` 后必须把无障碍**关掉再开**（settings put enabled_accessibility_services '""' 再写回），否则 instance=null →「引擎没有响应」。等 logcat 出现 `svc-connected` 再发任务。
- tt 在用手机时别截屏/抢操作（今晚两次被打断）。
- 真机只在 tt 在场时动；key 永不打印/进提交/给 worker；seed 文件 appui/seed-model.properties（git 忽略，600，含 eco key + asrKey）。
- worker：Open Design eco + --effort max（memory omp-worker-model-and-sessions）。A/D 仍是旧 commandcode 会话，B（ctx_26a09d431c5a）待命，C（ctx_30e44a309dfd）perf 已合。

- **07:32 vivo 续**：✅ 隐藏屏跑通（2883ae4：WindowSources.pick 对 VD 返回了主屏 windows → 0 元素；修后 display=5 读 92/106 元素，5 s 答出 HBNU）。✅ 删 UI 老闸门「『微信』还没接上，只能操作 M0 Inbox」（bb15689）。C 的 perf 已合（cdc20b1）。⚠️ tt 发现手机规划模型是旧的 deepseek-reasoner（DeepSeek key，仅限语音）→ dcf5269：测试包每次启动强制 eco 模型 + DeepSeek key 只进 ASR 槽；tt 很生气（真金白银），已记 memory check-device-model-config。vivo 坑：install -r 后要把无障碍关再开才会 svc-connected。integrate → dcf5269。下一步：tt 确认设置页模型 + 试听 → 微信任务。
- **07:02 vivo 首轮（tt 在场，V2405A，Android 17 / SDK 37）**：
  - ✅ 主屏回落真任务：读到 vivo 设置 87 元素，10 s 正确答出「WLAN 已关闭、没连 Wi-Fi」。vivo 后台启动拦截未出现。
  - ❌→✅ 配对：targetSdk 37 时每次开始配对都弹 Android 17 的 NsdPickerActivity（本地网络），端口找不到 → 通知只有「取消」无输入框（tt：「全是 bug」，对比 sumika 不弹）。改 targetSdk 36（c14 1b765fc fix(appui): target SDK 36 so pairing does not raise Android 17's local-network picker），重装后通知输入配对码 → 配对成功 → transport-arm ok。
  - ❌ 隐藏屏：VD display=4 建好、设置在 VD 上启动、主人屏不动 ✓；但 vd-observe 8 s 全空：known 4:[w93=com.android.settings/1] capture=ok 却 0 元素；OCR 兜底 no_capture。待查（先在模拟器用 App 内配对复现）。
  - 小问题：任务卡设置图标在 vivo 上是灰色占位；「我没能把它静音（设置），它可能还会出声」文案含糊。
  - C 交 perf/main-thread（3829eae/db13cdd/2d69e98：send() UI 线程 244→5 ms，ChatsTest:139 修）未合；B 的 W1e 待 review。
- **06:33**：worker 换 Open Design eco + effort max（tt 11-21）；C=ctx_30e44a309dfd（perf/main-thread，/tmp/pa-perf），B=ctx_26a09d431c5a（W1e）。release 包（f9b1a27，70 MB，带 seed）在 5560 冒烟：31 s 答对 Wi-Fi，0 崩溃 → 已告诉 tt 可以上 vivo（清单：装包→权限→设置查 Wi-Fi→App 内无线调试配对→微信给小号发一句）。B 交 W1e 接线 17b6596（2079 测试，默认开启，2.7k 行）→ **vivo 首轮后再 review 合入**。
- **05:17**：A 的 fix/p0-loop-refresh 合入（Refresh 不计 STRANDED、maxRefreshes=4、step-refresh 诊断行；2005 测试），integrate FF → f9b1a27。5560 真模型复测：从设置根页起跑，19 s 完成，答出 AndroidWifi ✓。401 已恢复（A 正常交付）。
- **04:44**：🎯 **主屏回落第一个真实任务端到端跑通（5560）**：ced6f2b 声明 isAccessibilityTool → Settings › Internet 不再 no_root（Android 14+ 对非 tool 服务隐藏数据敏感视图；对照实验：不加则 8 s 全空，加则 48 元素）；任务 16 s 答出「AndroidWifi」。「借 active root」兜底实验未被触发，已撤。四模块全绿，integrate FF → ced6f2b。**风险待 tt**：isAccessibilityTool 在 Play 上只允许真正的辅助工具，上架前要定。worker：commandcode 401；C、B 及旧 hands-off/voice 终端已被关（Orca lost），未重启，等 tt。B 的 W1e 纯逻辑层（VisionGate 等 29 测试）在其分支未合。
- **03:30**：019c1a4（我做，A/C 被 401 卡住）：主屏后端改实现 DisplayObservationBackend → currentStamp 不再为 null → 模型终于被调。5560 实测：打开设置 → 点 Network & internet → 点 Internet ✓（页面上已显示 AndroidWifi Connected）。**下一层**：进入 Internet 页后新窗口 w241 的 window.root 持续 null（main-capture note=w241=no_root，与 windows= 空交替，8 s 到时 → 读不到 设置），uiautomator 读同页正常。试过「原地动画放行」的推测，证据不支持（不是版本号跳），已撤。C 的竞态修复已合（3c4c9c5）。integrate FF。**阻塞**：commandcode 401 invalid_api_key，A（ctx_fec088b54d5f）和 C（ctx_7df434ca47f5）消息已送达但不动 → 已报 tt。
- **03:10**：A 第三轮（无障碍连上时 serviceInfo 为 null → ?.apply 把 null 永久写回 → 自愈）合入，integrate FF → 14e0ba7，四模块全绿。5560：observation elements=58 ✓，但 0.4 s 后 STRANDED，模型未被调：主屏每 ~100 ms 发新 generation（内容相同）→ DisplayAgentStep:453 Refresh → 同签名累计 → STRANDED。已派 A 第四层，5560 借 A。C 合了 RealCallController 竞态（test/appui-deflake3，待我合）后开 perf/main-thread，中途一次 commandcode 401，重发后恢复。
- **02:24**：t10/integrate FF → 1f9cbc5 = A 的 P0 第二轮（admission 只认 inbox 包 → 按内容放行，越权仍由 DispatchGate/AppBlocklist 管）+ D 的 lastEnding + 配对页显示到期/失败原因（门测 + 变异红）。**P0 仍未通**：f870a31 起 5560 上 main-capture flags=-1 source=none（serviceInfo 为空，全新进程、无 dump 也如此），而 01:40 第一轮版本是 flags=83 读到 58 元素 → 5560 已借给 A 二分（用 fixed planner，不碰 seed 文件）。教训：跑任务前用 uiautomator 核对草稿也会压掉无障碍服务。
- **01:53**：tt：测试 app 直接内置模型 → 1bf5e43：构建读 git 忽略的 appui/seed-model.properties（只在 pocket-agent-int 主控 worktree，600 权限）进 BuildConfig，空配置时 MainActivity 写入；清数据/重装后无需再填模型。**带这个文件打出的 APK 里有 key，不外发。** A 的 P0 捕获层已合（main-capture 读到设置 58 元素），但 observation 仍 elements=0 → A 续查下一层。配对 FGS 设备腿 ✓（222 s 无 ANR，300 s 干净到期回未配对 + 通知文案）；页面不显示到期原因 → D 暴露 lastEnding，页面我接。ChatsTest.openingAChatRestoresItsRows 负载下偶发一次（5/5 单跑过）→ C 排队。
- **01:17 (11-21)**：staging ui/walk-1120 → **t10/integrate FF bd251e9**（四模块全绿）= 首页起飞问候语不跳（2675c05，录屏 24 fps 定位：准备卡换提醒条把问候语/头像起点顶上去一张卡高，门测 464 px→37 px）+ 回到应用键盘不再自己弹（587ad83，真机验 mInputShown=false）+ D 的 PAIR-FGS（shortService→connectedDevice，等人窗口 300 s，「两分钟换码」无出处已删；5560 实测 FGS 以类型 16 启动；3.5 分钟挂机腿因模拟器掉线未完成）。**今晚 5560 三次镜像损坏的根因**：emu.sh up 无条件删 AVD 锁，A 的 5556 也用了 xiaopiao-phone-4，两台 qemu 写同一 userdata → 已修（emu.sh 拒绝重复 AVD；固定映射 5560=phone-4/5556=phone-3/5554=phone-2，整机≤2 台）。另加 loop/tools/heavy.sh：全量四模块测试和压测脚本全机一次一件（负载 30+ 时模拟器全掉线，含 C 的 spin.py 9 进程）。宿主数据盘 97%→93%（删了已合并且空闲的 /tmp/pa-* 的 build/，约 11 GB；**需要 tt 决定是否清更多**）。在跑：A P0 主屏回落读不到元素（根因到 AccessibilityService.windows 返回空列表 + active 选取，已抽 ActiveWindowChoice），B W1e 接线，C 竞态修复（排队：主线程卡顿，冷启动 Skipped 198 frames）。注意：别用 am start -S（force-stop 会把无障碍从启用列表删掉）；跑任务时别 uiautomator dump（会压掉无障碍服务）；dump() 失败时会读到旧 u.xml。
- **23:52**：**t10/integrate FF → 9b255c4**（四模块全绿）= 走查修复 + A W1a(含提醒真发出、effect settle 后判) + B wire-trust(+文案) + C deflake + D auto-stall(arm 124 s→8 s，先说明再换屏，reconnect 开关关立刻返回) + W5a 设计/PR1 + 配对页两处（重新连接行在无线调试关时去打开、开发者选项没开时先加一步去「关于手机」）。5560 因强杀后 ART 启动镜像损坏 zygote 循环 → 已 -wipe-data 冷启（配对/测试数据清空；无障碍已重开）。C 找到产品竞态 RealCallController.answer() verifying 锁存非原子（说「确认」后面板可能永久卡 Confirm）→ 已批准加锁修。在跑：B W1e，C 竞态修复。A/D 待命（W5a PR2–4 等 W1e）。
- **23:13**：staging a25c239（+B 文案修复）四模块：m0c-core/m0c-lib/agent exit=0，appui 351 红 1 = RealCallControllerTest.aSpokenConfirmAllowsExactlyOnce（20.05 s=预算，确认窗口墙钟过期，高负载）→ C（test/appui-deflake2）。W5a 设计审完（顾问）：PR1 批准给 A；PR2–4 等 D+W1e 进 integrate；**主控决定：正文含屏幕来源槽位内容的发送，任何审批模式都必须过发送前确认卡**（tt 可在真机验收时推翻）。D 已收到两条接口约定（归属看 display+lease；计划内切 App 事件）。优先级（顾问）：合 D → 补完走查（应用内配对、抽屉/卡片 L3）→ 写 vivo 清单叫 tt。
- **22:47**：C 交付 10/10（合进 staging d57858c），C 保留待命。staging 四模块：m0c-core/m0c-lib/appui exit=0，agent 815 里 1 红 = B 的 RunObserver 硬编码中文（NoHardCodedCopyTest）→ B 插队在 wire-trust 上修。修好 + A 的两处修复合进来后再全量，绿了 FF 进 t10/integrate。
- **22:43**：staging ui/walk-1120 已合 A（351d492，ModelDisplayPlanner 冲突手解：A 的 turnToTool + B 的 failover），编译过。退回 A 两处：ReplyFallback 提醒从未送到模型（TalkOnly→Wait 空转）、ActionEffect 在 settle 前判定。B 在做 W1e（port/vision-fallback）。四模块全量仍等 C。
- **22:05 状态**：staging 分支 ui/walk-1120（int worktree）= 488d220 走查修复 + 抽屉空对话 + 交还不重复响 + 合 port/wire-trust（63a0302）+ recordStore 修正；定向测试全绿，**等 C 结束后跑四模块，绿了再 FF 进 t10/integrate**。覆盖清单 loop/specs/WALKTHROUGH-1120.md。A 在改 W1a review 三处（popup 文案 TextKey、ActionEffect、第 1 条已取消因 B 的 StopSummary 覆盖）。D 在查 auto-stall（证据 /tmp/pa-stall-evidence）。
- 走查：队列托盘 ✓、定时任务页（空/有数据/现在运行一次）✓、设置子页 ✓。**自动模式 VD 不可用时卡死约 2 分钟、无提示后把 Settings 拉到主屏前台** → 新 worker D（ctx_ce454fbab6d0，fix/auto-stall，/tmp/pa-stall）。注意：uiautomator dump 会挤掉无障碍服务，任务中用固定坐标点。
- 派发：A（ctx_b893c2ca6a10）W1a 循环鲁棒 + PopupDismiss/effect/wait_until/scroll_to 接线，port/loop-robust；B（ctx_63e45c1cc80b）故障转移 + Grounding + RunRecord 接线，port/wire-trust；C（follow-up ctx_77fbbbb619a1）去抖 commit + 合 5342f8a + appui 10 次串行验收。C 跑完前 A/B 只跑定向测试。D 空闲（候选 W5a 跨 App、W1e 看图兜底）。

## 2026-11-19 16:35 PST（最新，先读这里）
- DeepSeek 余额仍 -0.68（16:30 查），真模型腿继续等 tt 充值。
- **主控发现主线大缺口（比余额更要紧）**：生产路径根本没有虚拟屏。
  1. `VdLink.port` 全仓无人赋值，唯一 WirelessDebugging 实现是 FakeWirelessDebugging → 设置「无线调试」页显示 pair_not_wired、配对按钮永远灰。真配对只在 debug CommandReceiver「pair」里。
  2. 配对页让用户在**我们 App 里**输码+端口：离开系统「配对码」弹窗即销毁配对服务（PhoneGo PairingService 注释原话）→ 这个流程在真机上必败。PhoneGo 用 watch 模式：无障碍从弹窗读码+端口、后台服务配对、全程不切走。
  3. `LeaseVirtualDisplayDevice` 生产代码无人构造；`currentTaskDisplay()` 只有 debug「vd-register」才非 0 → 真机上任务一律跑主屏（d0）。模拟器四腿全是 debug 宿主 adb 通道 + 手动 vd-register 证的。
  4. 无人在启动/配对后调用 `armPairingTransport()`（只在 debug vd-register 里）。
- **16:45 模拟器实证（5560，debug pair 命令 + 系统配对弹窗开着）**：① SPAKE2 配对 4/4 次 ok（`pair ok=true`）。② 配对后 arm：`SSLHandshakeException: peer certificate is not the pinned …(peer 6ff21bb5216a, pinned 57dad01c43a7)` → 配对服务证书 ≠ adbd 连接证书。③ 关开无线调试后连接证书又变（83d5803662a1）→ **pin adbd 叶证书不可行**。④ 重装/重启后 `no paired adbd certificate is pinned`（pin 只在内存）。⑤ debug transport-arm 在主线程 → NetworkOnMainThreadException（已改成线程）。⑥ 关开后端口会变（32887→34241），扫描能找到。未提交的诊断改动在 int 工作区：M0cService arm 记录 cause、LocalAdbEndpoints 不匹配时带两个 hash 前 12 位。
- **16:50 tt：「配对应该跟 Shizuku 一样」**→ 看了 refs/shizuku（Apache-2.0 b844bc4）：通知 RemoteInput 输码 + mDNS 找端口；连接时 trust-all。我们照它的配对 UX，信任改为「shell 证明」（DUMP 广播 nonce）替代 pin。spec loop/specs/VD-PROD.md。
- 派发：A = ctx_db45d8153da2（新 omp 会话 term_862d700a，旧 S12 会话卡住已 stop），/tmp/pa-prod-a vd/prod-a；B = ctx_63e45c1cc80b（term_574e1d6c），/tmp/pa-prod-b vd/prod-b。都从 31895a7 拉。5560 已 release，worker 要用先问主控（A 先）。
- 主控 integrate：31895a7（arm 离开主线程 + 记录原因）、6bb5bf8（任务卡步骤名按词截到 18 字）。
- 主控接下来：B 交付后改配对页（照 Shizuku 教程页：开通知权限 → 打开开发者选项 → 点「使用配对码配对」→ 在通知里输码；去掉页面里的码/端口输入框）。被隐藏页面文案（Capability PROTECTED）排在后面。
- **18:33** B 交 ea7ff9b（4 commit；主控 --rerun-tasks 四模块全绿）。主控审出：pair() 首配用的钥匙不落盘、之后 credentials() 生成另一把 → 必连不上 → B-FIX1 已派。A 交 0600b78（shell 证明 + TaskDisplay 建屏），主控审出 2 条（finally 里 release 要 NonCancellable；proof 参数不该默认 null）已发，A 在 5560 跑设备腿。
- 主控 UI：ui/pairing（/tmp/pa-pair-ui，基于 ea7ff9b）fc66459 = 配对页 Shizuku 化（无码/端口框；先要通知；一键开始监听+打开开发者选项；等待时可取消）+ 修 VdLink.paired() 把 Pairing 当已配对 + fake 模式装 Fake 链接；PairingPageGateTest 3/3。**L2 截图未拍**（等 5560）。
- 合并顺序：B(+FIX1) → ui/pairing → A(+修正) → 主控用 App 内配对跑一腿（不用 host 通道）。
- **18:46 integrate ba35e7c** = 合 vd/prod-b（含 B-FIX1 5532c8c 统一身份解析）+ ui/pairing（fc66459）+ 主控 ba35e7c（公钥按编码字节比较，跨 provider 安全）。四模块 --rerun-tasks 全绿。已告诉 A 交付前先合 integrate（Pairing.kt/M0cService 预计冲突）。配对页 L2 截图仍未拍（5560 在 A 手里）。
- **20:12 integrate 9c3185d** = 合 vd/prod-a（shell 证明信任、arm 离主线程 3×2s、分块 push、生产 TaskDisplay、NonCancellable 释放、设备腿抓到 3 个流/helper bug）。四模块 --rerun-tasks 全绿。A 设备证据：arm ok（扫描与 mDNS 都过，uid 2000）、vd-selftest display=12、Replay 任务 display=13 结束后 virtual=0 helper=0、中途停止同样清干净。
- 后续派给 A（ctx_89f2a7d6820c）：App 被杀时 helper 不能孤儿化（心跳/启动清残留），force-stop 后 5s 内 virtual=0。
- **配对腿在模拟器上的路**：AVD 的开发者选项没有「无线调试」入口，但 IAdbManager 可用（service call adb 12/13 = 1，ro.adb.secure=0）。计划用 `service call adb 9 s16 <名> s16 <码>`（QR 配对，等价于系统弹窗开配对服务）模拟「系统那一步」，其余全走 App：开始配对 → 通知里输码 → Ready → arm → 生产 VD 跑任务。adb.secure=0 所以授权要看 adb_keys 里有没有我们的公钥；真授权只能在 vivo 上验。5560 现由 prodA 租着。
- **21:17 主控 App 内配对一腿 ✅（模拟器）**：integrate cca8bc2（+vd/helper-reap ff8de83）。开始配对→FGS mDNS 找到 _adb-tls-pairing（系统一步用 `service call adb 9` 模拟）→通知 RemoteInput 输码→pair ok，adb_keys 出现 phoneagent→杀进程/冷启动后用持久身份 arm ok（uid 2000）→helper-reap→task-display display=2→Settings 在 d2 启动、tap Network→released，virtual=0 helper=0。不用 host 通道。
  - 模拟器坑：adb_wifi_enabled 在此 AVD 会被系统立刻复位为 0；改用 root 下 `setprop persist.adb.tls_server.enable 1` + `setprop ctl.restart adbd` 再 `adb unroot`（root 时 arm 会判 not_shell，正确）。别用 "stop adbd; start adbd"（shell 随 adbd 死，adbd 起不来）。
  - **产品 bug → A（ctx_93ac7b788e33）**：release 后 VD 上的 Settings 被迁到 display 0 盖住用户前台。要求 DESTROY_CONTENT_ON_REMOVAL 或 release 前 removeTask。
  - **配对三处 → B（msg_bb545b1950c7，分支 vd/pair-polish）**：成功后又报超时；新配对不清旧结果通知；取消 action 用了「已取消」结果文案 + Forgotten title=text。
- **21:45 integrate 1aa9dae** = 合 B FIX2 d86c13a（arm 失败不再标成「码过期」→ LINK_FAILED；新配对清旧结果通知；取消按钮独立字符串）+ 主控文案（pair_why_link 改成「已配对。打开无线调试后会自动连上」，Forgotten 标题/正文分开）。四模块 --rerun-tasks 全绿。B 的旧 dispatch ctx_63e45c1cc80b（HANDS-OFF）仍开着，闲置无害。等 A（ctx_93ac7b788e33）修 VD 内容迁主屏。
- **22:23 integrate 4b1ea7d** = 合 vd/destroy-content 939def5（DESTROY_CONTENT_ON_REMOVAL + release 前 cmd activity stack remove，拒绝动 display 0）。四模块全绿。
- **主控复跑整腿（pm clear 起步）✅**：开始配对→通知输码→pair ok→**配完自动 arm ok**（无需重连）→杀进程→arm ok→reap→display=10→Settings 启动、tap→display-tasks-release removed=1→released；Display #0 始终 Miodo，任务卡「Done in 0:03」，virtual=0 helper=0。截图 scratchpad leg2-end.png。
- **配对页 L2 截图 ✅**：中浅/中深/英/2x 四张（scratchpad pair-sheet.png）。可留的小瑕疵：2x 时步骤序号圆底不明显（序号跟字号放大、圆底未跟），下轮修。
- 主线剩余：①tt 给 DeepSeek 充值 → 真模型腿（PrefsPlanner，不用 replay）；②叫 tt 上 vivo：先验 OriginOS 通知 RemoteInput 能否输码、无线调试开关路径、真授权（ro.adb.secure=1）。
- **22:46 integrate 71c6c49**：+ 3284b17（状态行原因整行宽、序号圆底按 sp、fake --es pairState 截全状态）+ 693bd7c 合 B auto-rearm 585bee7（adb_wifi_enabled 0→1 / Wi-Fi onAvailable 自动 re-arm，单飞，变 0 报 DEBUGGING_DISABLED）+ 71c6c49（重新配对先确认）。四模块 --rerun-tasks 全绿（以真实退出码为准，**别再用 | tail 判绿**）。证据 loop/specs/vd-prod/shots/。
  - 已验：App 内开通知权限全流程（先允许通知→系统弹窗→允许→按钮变开始配对）；配对后自动 arm；真模型路径接通（假 key：VD 建屏→ModelDisplayPlanner→HTTP 401→清理，主屏不动）。
  - 发现：401 被说成「手机没执行这一步」→ 派 A（ctx_aca585e9ccab，vd/llm-errors）按原因分类 handback。
  - 已知不稳：appui 语音测试偶发失败（VoiceBarFixGateTest / RealCallControllerTest，全量跑时约 1/3 概率，单跑不复现），与 VD 无关，待派。
  - 事故：误复制 local.properties 到临时 worktree，已删（见 progress.md）。
  - 叫 tt 前剩：A 的错误分类合入 → tt 充值 DeepSeek → 真模型腿 → vivo（清单：OriginOS 通知 RemoteInput、无线调试开关路径、真授权、后台被杀是否关无障碍、下拉通知栏时系统配对弹窗是否还在）。
- **23:19 integrate 99b3c60**：合 A vd/llm-errors（ModelFailure 一张表：401/403 密钥、402 余额、429 限流、5xx、连不上、回复不可用；规划与 VD 循环共用；卡片带「打开模型与密钥」）+ 主控 99b3c60（卡片改短标签「密钥被拒 / Key rejected」等，聊天行保留整句）。模拟器验证：假 key → 卡片「密钥被拒」+ 按钮 → 点进 Model & key 页 ✅。四模块全绿（真实退出码）。
  - A 现在做语音测试 flake（ctx_a6de6266ada3，test/voice-flake）。
  - **剩下唯一的硬门槛：tt 给 DeepSeek 充值**（余额 -0.68）→ 真模型腿 → vivo。
- **00:06 integrate 9b1a914**：合 test/voice-flake（RealCallController 先发卡片后念题的真实序 bug + 测试改等状态）。四模块连跑 2 次 exit=0。A 接 ChatScroll 偶发（低优先级，test/scroll-flake）。
- **01:29 integrate 1d35316**：合 test/scroll-flake（ChatScrollGateTest 改为推帧直到行可见；VoiceBarRunner.track 先登记 LAZY job 再 start，修 awaitIdle 漏看竞态；aSpokenConfirm 等会话自己的 openWindowId）。四模块 --rerun-tasks 连跑 2 次 exit=0（注意 int worktree 无 local.properties，跑 gradle 需 ANDROID_HOME=~/Library/Android/sdk）。主线仍卡 DeepSeek 充值（tt）。
- **02:19 真模型腿**：tt 定 DeepSeek key 只做语音；规划模型改用 env.md 的 Open Design 线上端点 + deepseek-v4.1-flash-eco（模拟器 App：Custom / 服务器 / 模型已配，测试连接 OK）。腿 #1 失败是我脚本的锅（uiautomator dump 轮询会挤掉无障碍服务 → 别在任务中用 nodes() 轮询，改看 logcat）。腿 #2：规划 OK、VD 18 拉起设置，但冷启动 2.3s 内 NO_VIEW 交回；另计划播报误用发消息模板（模型给 App 任务填了 to）。已派 A：ctx_2190ec1543c7，分支 vd/real-model-fixes。合入后复跑腿 → vivo。
- **03:05 integrate（合 vd/real-model-fixes a4dcf61）**：四模块 exit=0。腿 #4（eco）：播报正确「Opening Settings and working through…」，VD 19 上真模型自己点了 Network & internet → Internet，随后新窗口只读到 3 元素 → 中途 3s 盲读到期 NO_VIEW；释放干净、主屏不动。已派 A ctx_9e1d34122334（vd/midrun-noview），5560 已 release 给 A（只准 replay）。腿 #3 失败是 force-stop 后无障碍没重连（要先置 null/0 再写回）。
- **05:16 integrate（合 vd/midrun-noview）**：四模块 exit=0。根因定位：Internet/Wi-Fi 页 no_root = Android 14 accessibilityDataSensitive（filterTouchesWhenObscured 的 View 只给 isAccessibilityTool 服务看）。证据：本地构建临时 isAccessibilityTool=true（未提交）→ eco 真模型 19s 完成「当前连接 AndroidWifi」。待 tt 定：isAccessibilityTool=true（简单，但等于自称无障碍工具，上架 Play 有政策风险）vs 学 Mika 做 treeQuality + 截图/OCR 兜底（refs/mika，Apache-2.0）。模拟器 5560 上装的是实验构建。
- **05:28 tt 定**：走 Mika 路线（不声明 isAccessibilityTool），好的开源实现直接搬（守 Apache-2.0：文件头注明来源+commit，NOTICE）。已派 A ctx_b893c2ca6a10 分支 vd/ocr-fallback：TreeQuality + VisibleText + ScreenMap + ML Kit 中文 OCR，复用 helper ImageReader 帧；FLAG_SECURE 黑屏 → 交还用户。5560 已 release 给 A。之后候选搬运：Mika 的 App 知识库（core/src/main/resources/knowledge/apps/wechat 等）。
- **05:31 tt：知识库、排队、定时、UI 优点都搬**。B（ctx_63e45c1cc80b，消息 msg_aad37d1aec1f）port/app-knowledge：36 个 App + sites 知识库、按包名注入规划/逐步提示；C（新 omp worker ctx_848912c0c974）port/queue-triggers：FollowUpQueue + 定时/条件触发，暴露 StateFlow 给 UI；UI 由主控：先派 Explore 子代理盘点 Mika 全部界面 vs 我们（HAVE/PARTIAL/MISSING + Top10）。
- **05:33 tt：三个参照（Mika Apache-2.0 / PhoneGo MIT / Poki AGPL）能搬的都搬**。我们仓库 AGPL-3.0，三者都可合法并入。refs/poki-latest→1d27f306、refs/phonego→fd08dc8 已拉新。派 3 个只读盘点代理（PhoneGo、Poki、Mika 非 UI）+ 已有 Mika UI 盘点 → 汇总成 loop/specs/PORT-BACKLOG.md 再派活。
- **05:46 搬运清单**：pocket-agent-int/loop/specs/port/PORT-BACKLOG.md（+ 4 份 INV-*.md）。W0 A/B/C 在跑；W1d 设备保活派新 worker D（port/keepalive）。W1a 等 A 做完 OCR 接；W1c 等 B；W2a 等 C。待 tt：截图是否可发给看图模型（S2 现禁止）。
- **05:50 tt 定：截图可以发给模型**（敏感页除外）。VD-INTEGRATION S2 已加修订；backlog 加 W1e 看图兜底（Mika Locator），A 做完 OCR 后接。
- **05:59 integrate 7501297**：合 port/app-knowledge（B：36 App + 29 站知识库，assets，规划按用户原话匹配、逐步按 plan.pkg 注入，前缀稳定）。四模块 exit=0。B 接 W1c（port/launch-popups，msg_f4aba118f565）。
- **06:43 integrate efd7b79**：合 port/launch-popups（B，W1c + FIX1：前台只看 lease 的 display 段、所有按键带 -d、mayUnwind 拒 own UI/systemui/认证页）+ 我加 MAX_LOOKS 10→48（12s 冷启动）。四模块 exit=0（第一次跑 appui DeleteRaceGateTest 偶发失败，重跑与单跑均过）。B 接：DeleteRace flake + W1b（port/action-effect）。PopupDismiss 待 A 合入后接进 DisplayAgentLoop。
- **07:01 integrate 4eb3b57**：合 port/queue-triggers（C：FollowUpQueue + 定时/条件触发 + KeepAwake；UI 合约 AgentSession.queued/cancelQueued/clearQueue、scheduled）。NOTICE 冲突手合。四模块 exit=0。C 接 W2a（port/takeover）；告诉 D 复用 KeepAwake。主控 UI：队列托盘 + 定时任务页。
- **07:14 integrate 82d4e93**（主控 UI）：QueueTray（输入栏上方「接下来做 · N」，单条撤回/全部撤回；任务中有字时主按钮=发送入队，清空回到停止；画廊 FakeSession 保持旧行为）+ SchedulesPage（设置→定时任务：进行中/已停用、重复+下次+上次结果、开关、展开看接下来三次/最近记录/现在运行一次/删除确认；准点闹钟未授权提示，回前台重读）。RealCallControllerTest 等卡片+朗读两者（竞态修）。四模块 exit=0。**未目测**（5560 在 A 手里）——A 交付后截图验收：托盘、定时页空态/有数据、英文长度。缺：手动新建/改时间编辑器（D 的 W1f 从聊天建好后再看要不要）。
- **07:42 integrate ab9a48b**：合 port/action-effect（B，W1b：ActionEffect/ClickFallback/TextLanded/ScreenSearch + scroll_to/wait_until 工具）。我改：mayFallback 无标签一律不兜底；HistoryGate/DeleteRace 两处 flake 改等条件。四模块 ×3 exit=0。待 A 合入后接：effect.* 进下一轮、wait_until 真等待、scroll_to 跨轮账本。B 接 W3（port/grounding）。
- **07:46 integrate ae21192**：合 port/keepalive（D，W1d：解锁门、无障碍自愈（默认关、需同意）、静音账本、单一唤醒锁复用 KeepAwake）。四模块 ×2 exit=0。D 接 W1f（port/schedule-from-chat）。主控 UI 待做：静音/亮屏/自愈同意三个开关。真机待验见 PORT-KEEPALIVE-REPORT.md。
- **07:48 integrate 8139346**（主控 UI）：设置 → 虚拟屏 → 「任务进行时」：保持亮屏 / 静音正在操作的 App（默认开）+ 无障碍被关时自动重开（同意开关，默认关）。appui 测试 + assembleDebug exit=0。未目测。
- **08:07 integrate d09942e**：合 port/grounding（B，W3：EvidenceLedger/Grounding/RunRecord+usage/StopSummary，纯 JVM 未接线）。四模块 exit=0。待接：循环里记录 + 完成时核对 + 时间线 UI（A/C 合完后）。B 接 W5c（port/providers）。
- **08:22 integrate 49e51a5**：合 port/schedule-from-chat（D，W1f：规划 JSON 带 schedule → SchedulePlanner → TriggerRuntime，确认语由已存计划生成；无时间拒绝并反问；排程分支先于启动 App）。四模块 exit=0。待测：真模型「每周一三五」。D 接 W4a（port/memory）。
- **08:29 integrate 745a420**：合 port/providers（B，W5c：ProviderProfile 不含 key、ProviderList、Failover.decide、KeyHints、预设、迁移）。合并时改：Open Design 预设要 key（keyless=false/needsKey=true）、vision=true。未接线：LlmPlanner 故障转移（A 合后）。UI 待做：服务商列表/编辑/排序/测试连接。B 接 W5e（port/selfcheck）。
- **08:30**：C 交 W2a（port/takeover eacfd14，基于旧的 4eb3b57）→ 试合 10 文件冲突（DisplayAgentLoop 与 D 的 DeviceGate 等），已 abort，退回 C 自己 rebase 到 745a420：等待用户与锁屏挂起合成一种暂停机制，RealCallControllerTest 保留 integrate 版。
- **08:48 integrate 806b7e3**：合 port/selfcheck（B，W5e：SelfCheck 运行器 + Redactor + Diagnostics，纯 JVM）。修 EngineThoughtTest（等第二片写完再 stop）、RealCallControllerTest（等待里同时等朗读）。全量第二次 RealCallControllerTest.aSpokenConfirm 偶发 → 交 C 整体去抖。
- **08:56 integrate b687e53**：合 C 的 W2a rebase（c8df247；port/takeover 分支指针未更新）：等待用户 + DeviceGate 合一个暂停、接管 move-stack（可失败）、验证码冷却、检查点续做。
- **08:59 integrate 56275c5**：合 port/memory（D，W4a：明确记住/忘掉、AES-GCM、确定性注入 ≤10 条/1200 字）。文案冲突两边保留。四模块 ×2 exit=0。派：C→appui 测试整体去抖；B→W5b 系统 Intent；D→自检接真设备层。主控 UI 待做：接管卡片/胶囊、记忆页、服务商列表（等接线）、自检页、时间线。
- **09:06 integrate 8a21aa5**（主控）：OwnerCard（输入栏上方，按 WaitingForOwner.actions 只给对应按钮；接管/处理好了在 IO 线程，含实时窗口里的接管按钮；挪屏失败引导实时画面）+ EngineSession：等待提问时输入的下一句直接作为回答（之前会被排进队列，问题永远等不到）。四模块 exit=0。**未目测、未端到端**：等待+回答路径没有会话级测试，走查时在模拟器上实测。待做：接管后用户在别的 App 里，回到喵办才能点「处理好了」→ W2b 通知栏按钮。
- **09:12**：A 报 OCR 在 5560 跑通（no_root Internet 页读出 15 行，3 次复现），修 4 个截图路径真机缺陷（helper stdout 启动后失效→从文件读帧等）；分支基于 3dc4c2d → 已让 A 合 integrate 8a21aa5 自己解冲突后再 worker_done。5560 已 release。
- **09:17**：B 交 W5b（port/system-intents 55a55dd）→ 未合，退回：加日历在 VD 下系统编辑页用户看不见、模型可自点「保存」→ 必须过我们的确认卡。
- **09:54 integrate 686fb00**：合 port/selfcheck-device（D：SelfCheck 端口真设备实现、全部过闸、新增 LONG_PRESS 动作（敏感目标拒绝）、诊断事实）。四模块 exit=0。真机待跑见 PORT-SELFCHECK-DEVICE-REPORT §8。D 接 W4b（port/routines）。
- **09:59 integrate 501b240**（主控 W2b）：通知栏按钮：运行中「停止」；等用户时「我处理好了 / 跳过（支付不给）/ 回答（RemoteInput）」+ 停止，带 waitKey 防过期；批准页无按钮；等用户响铃一次。NotificationActions 接收器（不导出）。TaskNotifierActionsTest 5 条。四模块 + assembleDebug exit=0。未真机。
- **tt 11-20 要求**：「最后把 UI 动画和逻辑功能都再全面过一遍」→ 本轮 worker 合完、5560 空出后做一次整体走查（全部页面截图中英、动效手感、排队/定时/接管/保活流程端到端），问题列表 + 修完再叫 tt。
- 结论：叫 tt 上 vivo 之前必须先做 VD-PROD（真 WirelessDebugging + 弹窗读码配对 + 任务开始时建屏/注册/结束释放 + 启动时 arm transport），并在模拟器用**App 内配对**（不用 transport-arm-host）跑通一腿。

## 2026-11-19 11:25 PST（最新，先读这里）
- integrate d996a89 = 合 vd/wire（93a22ce）+ 主控三笔：3dc3aa9（VD 真正被驱动 + 任务卡显示做了什么）、6eb79ae（主人停止 = stopped、保留步骤、不报成拒绝）、d996a89（402 = 余额不足）。agent / appui / m0c-lib 单测绿（appui 全量偶发 RealCallController + VoiceBarFixGate，单跑 3/3 过）。
- **模拟器四腿全过（5560，display 4）**：A 设置 → 点 Network → Done；B 收件箱 输入 → 审批卡只在聊天里 → 允许 + PIN → sent.jsonl +1「我今晚七点到家」、卡片 Done、0 ANR；B 拒绝 → stopped +「你没有允许…」、0 发送；C 工商银行 → 拒绝、什么都没开；审批中停止 → 「已停止，这条消息没有发出去」、dispatchesAfterStop=0。
- **真模型腿被挡**：DeepSeek 账户余额 -0.68 CNY（/user/balance is_available=false），测试连接 402。充值 = 花钱 → 等 tt。key 未保存到模拟器 App。
- 平台发现：Android 14 Wi-Fi 详情页对非 isAccessibilityTool 服务 root==null（任何 display）→ 「查 Wi-Fi」类读不到；isAccessibilityTool 属策略大决定，未改。
- 模拟器跑腿须知：`su 0 setenforce 0`（桥接读 app 目录）、helper stdin 用 `tail -f /dev/null |`、换包后 a11y 置 null 再开、`locksettings set-pin 1234`、凭据页是 secure 窗口截图为空（盲输 PIN）、uiautomator 读的是焦点 VD，主屏要 `input -d 0` + 截图坐标 ÷0.375。
- 下一步：tt 充值（或换 key）→ 主控真模型跑「打开设置看看连的是哪个 Wi-Fi」+ 收件箱发送 → 叫 tt 上 vivo（第一项无线调试配对，然后微信给小号发一句）。

## 2026-11-19 08:41 PST
- integrate 089fe2c（+ 主控 UI c044c90/089fe2c：去标签、live 小窗审批时淡出、默认右下、2x 默认胶囊）。
- vd/wire（/tmp/pa-wire）f454192 = WIRE 第一版，**未合**；FIX1（loop/specs/VD-MC-WIRE-FIX1.md，P0 主线程）在 S3 手里。交付后：主控复跑 + 读 diff + 4GB 模拟器三腿 + 主控真模型跑「设置查 Wi-Fi」→ 合 integrate → 叫 tt 上 vivo（第一项配对）。

## 2026-11-19 07:30 PST 快照（新会话先 `orca orchestration run-use --id run_b96916f5d8d4`）
- integrate 659ecab = 合入 S3 4bf11be（ScriptedPlan 在任务 display 上启动 + 前台检查跟 display）+ ui/vd 101dc0d（长按发送选「仅这一次」运行模式）。全绿 m0c-core 216 / m0c-lib 9 / agent 414 / appui 300，debug 构建过。
- **主线缺口**：DisplayAgentLoop（S4）没有调用者，EngineSession:254 对非 Inbox 一律「I cannot drive X yet」。→ VD-MC-WIRE（loop/specs/VD-MC-WIRE.md）派给 S3 会话（term_072cea1b，dispatch ctx_00038d674470，msg_e27bd2affd12），工作区 /tmp/pa-wire（vd/wire）。advisor 已审方向。
- WIRE 交付后：主控亲自复跑测试 + 模拟器三条腿 + 自己用真模型跑「设置查 Wi-Fi」，再叫 tt 上 vivo。**真机清单第一项 = 无线调试配对**（从未在真机跑过），然后才是微信给小号发一句。
- 4bf11be 修的两个 bug 当时没加测试 → 已写进 WIRE spec 第 3 条（红测试 + 变异）。

## 2026-11-19 18:20 快照（新会话先 `orca orchestration run-use --id run_b96916f5d8d4`）
- integrate 0e31dc1 = 合入 vd/s12（设备层 + liveFrame + debug-only host adb）+ audit/vd-s3 r2（绑定在认证后/commit 前重核）。全绿：m0c-core 211 / agent 369 / appui 287，debug+release 构建过。
- 已知 flaky：appui RealCallControllerTest.aWaitingApprovalIsReadOut…（单跑 3/3 过，全量偶发 List is empty）——待查时序。
- S4 已合（integrate a9d05ff，S4 r2 修好内置 inbox 回归，模拟器两腿证据 loop/specs/vd-s4/；send 需 owner 解锁所以只证「一次审批、未派发」）。合后全绿 m0c-core 211 / agent 400 / appui 296。S4 worker 空闲保留。
- 13:38 integrate 8de9c88 = 合入 audit/hands-off（9a8f396，设备两腿过：真任务 0 审批卡、只发一次、journal approval_auto；批准后改字 → 0 发送）。全绿 216/414/300/9。S4 空闲保留。S3 正在 5560 跑第 4 条两腿。
- **完全放手**（tt 11-19 要）：HandsOffPref efe0e56 + 审批页 UI（已合，5560 截图验过：勾选切换、footer、确认方式行隐藏、主页 value）。引擎/agent 接线派给 S4（ctx_63e45c1cc80b，分支 audit/hands-off）：auto 只省人不省查。
- 13:07 integrate 7d1574f = 合入 vd/s12-fix（含 S3 e977ffa）；EngineSession 冲突主控手合。全绿 213/407/296/9。S3 待 S4 释放 5560 后跑第 4 条两腿。
- S3 e977ffa：A（PairingShellTransport + armPairingTransport）+ B（HostAdbShellTransport，debug-only）都做了。新阻断：①pair() 用 pinned trust → 首次配对必败（已定：pair 不 pin，SPAKE2 认证，成功后 pin）；②connect 无超时；③helper 退出后 VD 上 task 迁回 d0。三条派 S12（ctx_0726ecd4021c，分支 vd/s12-fix）。S3 待命。
- S3 决定 A 必做（pairing→AdbShellTransport 接 M0cService），B（debug-only 宿主通道）仅作模拟器后备。
- S3（ctx_a5ac2f313299）：cd086e5（三条接缝）+ e62bf8d（launch 拒绝不再被吞），未合。A/B 证明无障碍正常（判据是 Bound services，不是 Binding）。真阻断：app 无权跨 display 启动（SecurityException），app 内 sh 也不是 shell uid。**已定**（tt 11-19 推翻了「shell 只用于…」的限制：功能优先，shell/无障碍按好用选）：VD 启动经该 lease 的 S12 ShellTransport（am start --display N --activity-clear-task，组件白名单），无 transport 则 fail-closed、绝不回落主屏；之后跑第 4 条两腿。
- S12 worker 空闲保留（未 release）。5554 租约挂 A 01:01，adb 无设备，疑似陈旧，未动。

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

- 2026-11-23 04:05 PST：最新进展看 pocket-agent-int（ui/walk-1120）的 loop/progress.md 11-23 03:55 / 04:05 两条（四个角色视频 1f272f4、修复 318d16f）；vivo 清单 loop/specs/VIVO-CHECKLIST-1123.md。
