# vivo 真机结论（2026-11-23 下午，USB adb；手机无 Wi-Fi，无线调试开不了；装的是 11-23 07:43 版）
方法：app_process 探针（不装 app，临时 dex，跑完删）+ 被动抓日志/截图。虚拟屏只验证了系统层，**没有**跑喵办自己的虚拟屏任务（需要无线调试）。

## 虚拟屏探针（API 37）
| 标志 | 启动 | app | 空屏的画面 | app 落在哪 | 虚拟屏焦点 |
|---|---|---|---|---|---|
| 现在这套 | am | 设置（系统已有后台任务） | **主屏镜像**（拍到喵办自己） | 虚拟屏 | **null** |
| 现在这套 | atms | 设置（冷） | **主屏镜像** | 虚拟屏 | **null** |
| 现在这套 | am | 淘宝（冷） | **主屏镜像** | **主屏 d0** | null |
| 现在这套 | atms | 淘宝（后台已有任务，热） | 未单独看图 | 虚拟屏 | null |
| Mika 不可信（无 TRUSTED） | atms | 淘宝（冷） | 无帧 | **主屏 d0**，虚拟屏黑 | null |
| Mika 可信 | am / atms | 设置（冷） | 无帧（不镜像） | 虚拟屏 | 有；主屏焦点也保留 |
| Mika 可信 | am / atms | 淘宝（冷，各 1 次）+ atms 热 1 次 | 无帧（不镜像） | 虚拟屏 | 有；主屏焦点也保留 |
- 套娃根因：空屏镜像主屏，查看器再播这块屏。setWindowManagerMirroringEnabled(false) 在这台机上没拦住。
- 现在这套：app 已在虚拟屏时，探针拿到的帧数不再增长、仍是镜像那张（设置 am/atms、淘宝 am/atms 都如此）。原因未查。
- 现在这套上 setDisplayImePolicy 抛异常（产品里 hideImeOn 把它吞了）→ 键盘会弹在主屏。
- Android 17 上 WindowManagerGlobal.getWindowManagerService() 抛 ApplicationSharedMemory not initialized，要走 ServiceManager。
- 每格样本 1 次，淘宝的热/冷与用户操作有混杂（T3 期间用户在跑大众点评任务）。TRUSTED 是关键变量，启动方式不是：可信+am 也留得住。

## 前台任务（用户亲自跑「用大众点评找附近评分高的餐厅」）
时间线：16:43:01 左右等虚拟屏 → 09.409 `arm abandoned after 8000ms` → 09.419 直接主屏打开 → vivo AppJumpPrompt 弹窗 → 11.9 进大众点评 → 15.2 升级弹窗 → 19.36 最后一次读屏 → 等用户。
- F1 **悬浮球**：BallApprovalUi.showStep / OverlayHost.finish 没有任何调用者；LiveOverlay 又要求有虚拟屏画面。两套都不会在前台任务里出现。悬浮窗权限是 allow 的，不是权限问题。
- F2 **卡住**：不是在跑，是在等用户。DisplayAgentLoop.kt:979 的 NEEDS_OWNER/HANDOFF 分支 question 传 null，reasonFor 只认 captcha/payment/login/verification_code，其余原因丢成 null → 卡片只有「这一步要你来」。具体 engineReason 没进日志，**未知**。
- F3 点「我处理好了」后：弹窗还在，又被拒一次，回到同一张卡（16:44:53 gen=8/9，之后卡还在）。用户停在喵办里时，读屏 active=null 空转 8 秒。
- F4 无障碍配置没有 canTakeScreenshot（capabilities=33）；主屏任务 `ocr-fallback outcome=no_capture why=no_task_device`。前台模式没有任何画面，无文字的 × 认不出。Mika 有 canTakeScreenshot。
- F5 Auto 在聊天可见时 SayThenOpen：没问就上主屏；降级只是一条聊天消息，没原因。
- F6 无线调试端口都没有（no_adb_port）仍等满 8 秒。
- F7 通知一直是「正在用大众点评 · 第 1/4 步」（有一次读到；等用户时的通知文案没读到）。16:43:13–15 有 Skipped 41/196/59 frames；main-capture 约 30ms 一次轮询。两者是否相关未查。
- F8 静音 NoTransport（同 H2）。
干扰说明：主控的探针 16:43:19.77 把淘宝放到虚拟屏，与该任务最后一次读屏（19.36）只差 0.4 秒。拒绝更可能来自升级弹窗，但不能完全排除干扰，修完要无干扰重跑。

## 硬规则（tt 11-23）
- F9 助手消息只能是模型写的。停止会发一条消息：EngineSession.kt:3599 say(LoopStopped)。停止/报错/降级/提醒等全部改到任务卡结局、ScreenStatus、WaitingForOwner、SessionNotice；界面由主控做。
- 同类还有：开场白 agent_plan_ready_app（固定文案）、结束语、记忆指令回执；appui Chat.kt 216/224 起名、240/248/249 语音报错、275/287 彩蛋、336 起名回执（主控改）。

## 16:48–16:55 第二轮（tt 开无线调试；16:54 手机被拿走，WLAN 已关）
- F10 假「配对成功」。日志：16:48:13 旧密钥自动连上（transport-arm ok）；16:48:22.971 错码 ok=false AEADBadTagException；16:48:37 adbd 侧 host-21 连接被重置；16:49:12 重配 ok=true。代码确认：
  a) M0cService.armPairingTransport 开头 shellTransport!=null 就 return true，不探活，且全仓没有任何地方把它清掉 → 通道断了仍会被发布成 Ready；b) PairingWirelessDebugging.onDisconnected 零调用方；c) pair-key.pem 在握手前就落盘（resolvedIdentity），错码后 hasPairingKey() 仍为真，页面按「已配对」处理；d) classify 只认 auth/SPAKE/pairing 字样，AEADBadTagException 落到 OTHER，不报「配对码错」；e) finishPairing 成功先 announce(Paired) 再 arm，「配对成功，已经连上」可能早于真连上；f) forget 不清 shellTransport。错码当时页面实际走的是哪条路径，无法从日志还原（journal 读不到，推断为 a）。
- F11 虚拟屏这次真开了：16:51:26 display=19，设置落在 d19，主屏一直是喵办，没跳前台、没抢焦点；悬浮画面有图（还没点开看，重叠未复测）。设置是系统 app 温启动，不能代表淘宝冷启动。
- F12 同一任务两轮（d19 与主屏）都在第一步后约 4.5 s 以「手机不肯执行这一步」结束（LoopHandback.ENGINE），logcat 没有 reason，正式包读不到 journal → 必须把 action+reason 打进日志。
- F13 16:54 WLAN 已关 → create failed reason=DISCONNECTED → 没问就开到主屏；新契约里 NO_TRANSPORT 一律映射成 NOT_PAIRED，会把「断开」说成「没配对」。
- F14 16:51:29 frame-refused file_never_appeared polls=10；静音 OriginalUnknown/Unparsable 两次（H2 修复未在手机包里）。
- F15 人物不动（tt 报告；截图证实同一状态隔 2 s 完全相同）。原因未定：打开解码器失败会被静默吞掉、名额不够不重试、动画缩放为 0 都会表现成停在首帧。已排除：设置页盖住的开关（第二轮界面重建过）。
- F16 输入框流光也停了：Composer.kt flowingEdge 的 turn/clock 没有 remember，重组后协程写的是旧状态（代码确认，待实机看）。
- F15 更新：找到一个原因并已修——Done/Tripped 的一次性动作（success/fail）播完停在最后一帧不复位（模拟器 5560 复现：聊天页差值 0.0；修后继续播 idle）。真机「思考中/执行中」这类循环动作也是静止的，这个原因还没定：要在 vivo 上读动画缩放设置和新加的 MascotClip 日志。F16 已修（remember），实机待看。
