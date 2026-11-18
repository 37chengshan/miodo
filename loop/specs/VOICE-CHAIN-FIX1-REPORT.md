# VOICE-CHAIN-FIX1 报告（7 组 high）

分支 `audit/voice-fgs`（`b0240fb` 之上），工作区 `/tmp/pa-t`。
范围：语音链自己的文件（`:voice`、`appui/voice/*`、`RealCallController`、`CallController` 的控制逻辑）。
**未碰**：抽屉（另派）、面板接线（P2）、`Chat.kt` / `Composer.kt` / `MainActivity.kt` / `Home.kt` / `Setup.kt` / `Sheet.kt` / `ShortcutEditor.kt` / `Motion.kt` / `Thinking.kt` / debug 预览。

## 0. 验收

| 命令 | 结果 |
|---|---|
| `./gradlew :voice:testDebugUnitTest --offline` | **251 测试 0 失败** |
| `… :appui:testDebugUnitTest --offline` | **159 测试 0 失败**（新增 10） |
| `… :appui:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| 变异 | **7 组各自变红**（§9） |
| 真机 / 真实网络 | 0 |

## 1–7. 每组：问题 → 改法 → 测试

### 1. 确认卡按钮绑定它显示的那个审批

**问题**：A 的提示还在播时引擎把待批换成 B，控制器仍显示 A，但按下后调的是当前的 `session.allow()`，也就是批准了 B。

**改法**：
- `Waiting.Approve` 增加 `requestId`（进程内唯一，默认自增）。**身份不是内容**：同一个人、同一句正文的两次发送仍是两个决定。
- `answer()` 在派发前核对"屏幕上这张卡的 id 仍是待批的那一个"，不是就什么都不做。
- `ConfirmGate` 以 `requestId` 为键，A 的回答不可能落到 B 上。

**测试**：`aTapOnAReplacedApprovalSendsNothing`（换卡后按旧卡 → `allows == 0`）、`aTapOnTheStillPendingRequestSends`。

### 2. 确认窗口独立于识别状态

**问题**：两半。①窗口开启期间录到的话，识别结果回来时 `_state` 已被置为 `Recognizing`，`onConfirmHeard` 读状态判定"窗口不在"→ 丢掉合法回答。②窗口外录到的话（ASR 慢），回来时窗口刚好打开 → 被当成同意。

**改法**：
- `ConvState.AwaitingConfirm` 带 `id`；`confirmWindow()` 暴露当前 id。
- 帧管线在**录音那一刻**把 id 记下（`recognizeStep` 的 `atCapture`），ASR 回来后只接受"仍是同一个窗口"的回答。
- `onConfirmHeard(heard, windowId)` 判的是 **id**，不是 `_state`。

**测试**：`aPhraseCapturedInTheWindowStillCountsWhileRecognizing`（先用真帧把状态推进到 `Recognizing`，再投递 → 仍是 `CONFIRMED`）、`aPhraseCapturedBeforeTheWindowOpenedApprovesNothing`、`aStaleWindowIdCannotAnswerTheNextWindow`。

### 3. 静音 = 真停

**问题**：旧 `mute()` 只是让 `pumpFrames` 不再读帧，`AudioRecord` 一直开着：系统麦克风指示灯亮着，进行中的识别回来后还能进 `onHeard`。

**改法**：
- `mute()` 真的 `frames.stop()`，`unmute()` 重新 `start()`（`FrameSourceDriver.start()` 为此加入接口）。
- 每次 mute/end 都 `generation.incrementAndGet()`；`recognizeStep` 在 ASR 返回后比对 generation 与 `muted`，变了就丢弃。
- mute 同时 `closeConfirmWindow()`——让用户对着已关闭的麦克风念口令是个陷阱。
- **契约写明**：mute 不停扬声器。用户要的是"别听我"，不是"打断你"——打断是停止按钮。

**测试**：`mutingStopsTheSourceAndInvalidatesInFlightRecognition`（断言 driver 真的关了、`level()==0`）、`mutingClosesAnOpenConsultationWindow`。

### 4. End 与启动竞态

**问题**：`conversation.start()` 里打开 `AudioRecord` 有耗时；`end()` 在这窗口里跑就停了个"还没打开"的源，之后启动完成、录音设备留着没人读。

**改法**：`beginCapture()` 在开设备前记 generation，开完再比；输了就立刻 `frames.stop()` + `conversation.end()`。

**测试**：`endingWhileTheSourceIsOpeningClosesItImmediately`（一个 `start()` 阻塞在 latch 上的源；end 先跑，放行后断言源被关、driver 未留开）。

### 5. End 与播放句柄竞态

**问题**：`end()` 在 `tts.speak()` 进行中跑，teardown 看不到 `speaking`；`speak()` 返回后仍登记句柄，音频在面板关闭后继续。

**改法**：登记句柄与检查 `ended` 在同一把锁内完成；被拒绝的句柄立刻 `stop()`；`awaitTerminal` 被取消时也 `stop()` + 清引用 + `session.released()`。

**测试**：`aPlaybackMadeAfterEndIsStoppedImmediately`（`FakeTts` 在 `speak()` 内部挂住，测试等到它真的在里面才 `end()`，再放行断言句柄已 stop 且会话停在 `Ended`）。

### 6. `ConfirmGate.consume()` 原子化

**问题**：check-then-write。口令由帧泵线程处理，按钮在 UI 线程，两边都可能看到"未封口"并各自派发。

**改法**：`synchronized(lock)` 内一次完成读-判-写，整个 gate 的读写共用一把锁。

**测试**：`aSpokenYesAndATappedNoProduceExactlyOneDecision`（三个线程用 `CountDownLatch` 同时抢同一张卡：断言 `allowed + denied == 1`）。

### 7. 认证期间保持 verifying

**问题**：`NeedsYou` 的 task 更新在 `allow()` 之后、系统提示还在时到达，`publishTerminal` 把它当终态清掉 `verifying` → 面板跳回 Confirm、麦克风重新开。

**改法**：`publishTerminal` 在 `verifying && waiting is Approve` 时直接返回，不清 latch。

**测试**：`aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone`（断言状态仍是 `Verifying` 且 `CallMapping.listens` 为 false）。

## 8. medium / low 逐条判断

| 条目 | 判定 | 理由 |
|---|---|---|
| `VoiceCall.kt` 静音时仍显示「说确认口令」 | **本轮已修**（控制逻辑侧） | mute 现在关闭窗口，面板自然不会显示可说的口令 |
| `VoiceCall.kt` 窗口超时后仍显示"我会念给你听" | 未修 | 面板文案属 UI；控制逻辑已区分 `windowOpen=false`，文案需 W2 侧改 |
| 长播报 4 行截断 / 波形空转 / 语义标签 | 未修 | 本任务不碰 UI |
| debug 预览 6 条（导出、Home 后仍跑、深色玻璃、Verifying 里 End 变"已发送"、旋转重置、英文回退） | 未修 | `appui/src/debug/**`，不在语音链 |
| `Chat.kt` / `Home.kt` / `Setup.kt` / `Sheet.kt` / `ShortcutEditor.kt` / `Motion.kt` / `Thinking.kt` / `Composer.kt` / `Drawer.kt` | 未修 | 主控另派或属 UI 队友 |
| `RealCallController.start()` 的 `conversation.state.collect` 未持有 Job | **本轮已修** | 与组 4/5 同根：`end()` 现在也取消它 |
| `FakeCallController` 在首个 Listening/Thinking 期间 mute 不取消定时器 | **本轮已修** | 一行：`mute()` 无条件 `job?.cancel()` |
| `en-US` 提示语 `send it` 不被匹配 | **本轮已修** | 加入 `ConfirmPhrases` 的肯定表 + 测试 |
| 「面板没有生产调用者」 | **跳过** | 主控接线（P2） |

## 9. 变异表（每组一个，全部变红）

| # | 变异 | 变红的测试 |
|---|---|---|
| G1 | 按钮作用于"当前待批"而非它显示的卡 | `aTapOnAReplacedApprovalSendsNothing` |
| G2 | `onConfirmHeard` 读 `_state` 而非窗口 id | `aPhraseCapturedInTheWindowStillCountsWhileRecognizing` |
| G3 | mute 只过滤帧、不停源 | `mutingStopsTheSourceAndInvalidatesInFlightRecognition`、`mutingClosesAnOpenConsultationWindow` |
| G4 | 启动竞态后不关设备 | `endingWhileTheSourceIsOpeningClosesItImmediately` |
| G5 | 删掉句柄登记的两道防线**之一** → 存活；两道全删 → 红 | `aPlaybackMadeAfterEndIsStoppedImmediately` |
| G6 | `consume()` 改回 check-then-write | `aSpokenYesAndATappedNoProduceExactlyOneDecision` |
| G7 | `NeedsYou` 清掉 verifying | `aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone` |

**G5 的两道防线**：`speak()` 里既在登记时检查 `_ended`，又在 `awaitTerminal` 之后检查。删任一道另一道仍能止损——这是**冗余防御**，不是缺陷。变异证据是"两道全删立刻红"，以及句柄在被拒时确实 `stop()`。

## 10. 一个契约变化

`Waiting.Approve` 增了 `requestId`。它是 `:agent` 的公共类型，但对既有调用**完全兼容**（默认自增）。唯一的行为变化：内容相同的两个 `Approve` 不再相等——这正是组 1 要的。

## 11. 未验证

- 真机上系统认证弹窗期间的实际麦克风状态（P0）。
- 面板文案（"我会念给你听" vs 只能点按）——控制逻辑已就绪，等 W2。
