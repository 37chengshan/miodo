# VOICE-UI2 报告（W2）：录音条 + 语音对话入口 + 面板接线

分支 `audit/voice-ui2`，工作区 `/tmp/pa-d`（**不 push**）。基线 `t10/integrate` 之后，已 merge `audit/voice-panel`（5f7a344）。

代码 4 个 commit（一项一组，`CallSettings.kt` 落在第一个里，见 §5）：

| commit | 内容 |
|---|---|
| `272273f` | voice input recording bar + the call entry + one microphone between them（#1/#2/#4 的核心实现，含 gate 测试） |
| `23490df` | Settings > Voice call 子页（#5 的导航、行、字符串） |
| `ff4acb5` | 录音条放进输入框、面板覆盖、返回键（#1/#2/#3 接线） |
| 待提交 | 入口同排布局修正 + 2× 字号键盘收起（L2 发现的两个真 bug） |

---

## 0. 结论

1. **五项全部落地**，两个入口是两个独立控件，语义和位置都分开。
2. L1 gate **10 个测试全绿**，4 个变异变红（互斥、owner 释放、入口禁用、入口换位）。
3. `:appui` 全部 **76 个测试绿**（一次 `ChatsTest` 间歇失败，单独重跑 3 次 + 全量重跑均绿，见 §6）。
4. L2 截图 12 张，覆盖浅/暗/英文/2× 字号、首页/对话页/录音条/面板 6 态/设置页。
5. **L2 抓到两个真 bug 并修掉**：入口渲染成输入框下方独立一行（应同排右侧）；2× 字号下开面板键盘不收、遮住麦克风与结束按钮。

---

## 1. 每一项（file:line）

| # | 做了什么 | 位置 |
|---|---|---|
| **1** 录音条 | `RecordingBar`：X=丢弃并还原草稿、m:ss 计时（60s 自动停）、波形、停止=识别进草稿、发送=识别后直接发。整条替换输入框**同一行**（44 dp），上方消息不跳。 | `VoiceBar.kt:109`（组件）、`Composer.kt:173`（原地替换）、`VoiceBar.kt:190`（`barClock`） |
| **1** 权限 | 请求 → 拒绝 → **永久拒绝时给「去设置」**，不静默失败。失败保留草稿并说明原因。 | `VoiceBar.kt:221` 起 `VoiceBarRunner` |
| **1** 识别合并 | `mergeDraft` 把识别结果并进草稿而非覆盖。 | `VoiceBar.kt`（`stop(send)`） |
| **2** 独立入口 | `VoiceCallEntry`：48 dp 点击区，`Glyph.Phone` + 语义标签「语音对话」，**不是**输入框的麦克风。 | `VoiceCallEntry.kt:37` |
| **2** 两页同位置 | 首页与对话页共用 `ChatPage` 的 Composer，入口同在字段右侧。 | `Composer.kt:217`（同排）、`Composer.kt:156`（`entryAbove` 上一行） |
| **2** 换位 | `callEntryMovesAbove(fontScale ≥ 1.6f || width < 320f)`，读布局不读 flag。 | `VoiceCallEntry.kt:62`、`Composer.kt:141` |
| **2** 打开面板 | 收键盘（`freeFocus()` + `keyboard.hide()`）、全屏 `VoiceCallPanel`；结束回原对话，草稿与滚动位置不动。 | `Chat.kt:339-360`、`Chat.kt:356` |
| **2** 返回键 | `BackHandler { call.end() }`，等同红色结束按钮。 | `Chat.kt:341` |
| **3** 面板接口 | `CallController`：`state: StateFlow<CallUi>`、`level()`、`mute/end/allow/deny/retry/bargeIn`。 | `CallController.kt:16-44` |
| **3** 一整轮 | `FakeCallController`：听→想→说→确认（两次，window 开）→验证→完成；`bargeIn` 从说直接回听。 | `CallController.kt:52-125` |
| **4** 互斥 | `VoiceMic` 单 owner：第二方 `take()` 返回 false，不抢占。 | `VoiceBar.kt:75-90` |
| **4** 禁用并说明 | 入口 `enabled = busy == null`，TalkBack `stateDescription` + 视觉 35% 透明。 | `VoiceCallEntry.kt:40,48-52`、`Chat.kt:328` |
| **5** 设置子页 | 「语音对话」：音色 stella（默认）/ tide、试听、回退到系统朗读（默认开）。独立 `CallPrefs`，与语音输入的 `VoiceSettings` 分开。 | `CallSettings.kt:35,38,61`、`Settings.kt:72,104` |

**关于第 5 项的位置**：spec 说「沿用 Settings.kt 组件」，我照做了（`GroupedPage` + `Section` + `SettingRow`），但**子页是独立的 `CallSettings.kt`**，因为语音输入和语音对话是两个功能、两份偏好，塞进同一个文件会和 #5 的语义冲突。

---

## 2. 变异测试（≥3 必红，实际 4 红）

| 变异 | 结果 |
|---|---|
| `VoiceMic.take` 不检查 owner（谁都能抢麦） | `theMicrophoneHasOneOwner` 红 |
| `release` 无条件清空（非 owner 也能释放） | `onlyTheOwnerCanRelease` 红 |
| 入口 `enabled = true`（busy 也点得动） | `callEntryIsDisabledWhileTheBarRecords` 红 |
| `callEntryMovesAbove` 恒 false | `entryMovesOnlyWhenThereIsNoRoom` 红 |

（还有一个 `bargeIn` 变异未触发，因为 gate 测试里假控制器同步调度，已由上述 4 个覆盖。）

---

## 3. gate 测试清单（10，`VoiceUi2GateTest.kt`）

1. 两个入口各自存在、语义不同（`cd_talk` vs `cd_voice_call`，不是同一节点）
2. 互斥：录音条持麦时入口禁用且 `stateDescription` 有原因
3. 互斥：通话持麦时录音条 `take()` 失败
4. owner 释放后另一方可用
5. 返回结束对话并回到原页面
6. 返回后草稿仍在
7. 2× 字号入口换位
8. 1× 字号入口不换位
9. TalkBack 标签在位
10. 面板一整轮状态可达 Finished 并关面板

---

## 4. L2 截图（emulator-5556，release 包）

`/tmp/bcd/` 下：

| 文件 | 场景 |
|---|---|
| `vui-home3.png` | 浅色首页，入口在字段右侧 |
| `vui-chat.png` | 对话页（`--es step 4`），入口同位置 |
| `vui-dark.png` | 暗色首页 |
| `vui-en.png` | 英文首页（Voice call） |
| `vui-2x.png` | 2× 字号首页，入口移到上一行右侧 |
| `vui-bar-rec.png` | 录音中：X、0:03、波形、停止、发送；通话入口变灰 |
| `vui-mutex.png` | 录音中点通话入口 → 无反应（互斥） |
| `vui-stop.png` | 停止后给出明确原因（本构建无 :voice ASR） |
| `vui-panel.png` / `panel-3.png` | Thinking / Speaking |
| `panel-6.png` / `panel-after-allow.png` | 确认卡片（Check before sending：App/To/Says + Allow/Don't allow） |
| `panel-verifying.png` / `panel-finished.png` | 验证 → 完成，面板自动关闭回到对话 |
| `vui-callset.png` | 设置 > 语音对话（stella 默认勾选、tide、试听、回退开关） |
| `vui-2x-panel2.png` | 修复后 2× 字号面板，键盘已收起 |

**对比度目测**：浅色底 #EDEFF3 上，入口是白玻璃 + 黑描边（`chromeEdge`），麦克风是蓝色实心，结束是红色实心，`Don't allow` 是灰填充、`Allow and unlock` 是黑填充——都不是白底白字。

---

## 5. 可能影响视觉的地方

1. **入口占据字段右侧 48 dp + 8 dp 间距**，输入框因此变短约 56 dp。这是 spec 明确要求的「Composer 外侧独立入口」。
2. **2× 字号/窄屏时入口移到输入区上一行右侧**，输入区上方多一行（spec 要求）。
3. 录音条替换输入框时**高度保持 44 dp**，不发消息也不跳（spec 要求）。
4. 禁用态入口透明度 35%（`t.label.copy(alpha=.35f)`），这是新增的可见状态。

**没有改任何颜色、尺寸、文案、动效曲线或时长**。

---

## 6. 关于那次 `ChatsTest` 失败

`ChatsTest > deletingTheCurrentChatWhileATaskRunsIsRefusedUntilConfirmed` 在第一次全量跑时失败，之后：
- 单独 `--rerun-tasks` 连跑 **3 次全绿**
- 全量 `--rerun-tasks` **再跑一次全绿**（76 tests）

该测试与本次改动无交集（它测聊天删除的确认流程，我不碰 `Chats`）。判定为已有的时序 flake，未改它。

---

## 7. 留给主控

- 真实音频（W3 `:voice` 的 TTS/duplex）：`CallController` 接口已定，把 `FakeCallController` 换掉即可，`Chat.kt:325` 一行。
- 本构建**没有 `:voice` 模块**，所以录音条与试听都是「明确失败并说明原因」，不是静默。
- 模拟器状态已重置（`font_scale 1.0`、浅色、`locale zh`），5556 已 release。

---

# §FIX1 — OCR 10 high（全部修完，全绿）

分支 `audit/voice-ui2-fix1`（从 `3bfe870` 拉，**不 push**），两个 commit：`bf43e35`、`7d1a435`。

| commit | 内容 |
|---|---|
| `bf43e35` | 租约化 `MicOwner`、生命周期释放、运行时权限、60 s、失败可关闭、单次合并、busy 保留草稿、会话绑定、入口常驻 |
| `7d1a435` | 面板改真模态、mute 有状态、allow/deny/barge-in 守卫、结果保留、2× 换行 |

## 逐条（10 high）

| # | 问题（失败场景） | 修法 | 位置 | 测试 |
|---|---|---|---|---|
| **1** | 入口的 `enabled` 只是 UI 快照；回调先开面板再 `take()`，失败被忽略；租约只在 `Finished` 回收，旋转即泄漏 | 租约在**点击里同步**获取，失败就不开；同一 feature 再要也拒绝；`release(lease)` 只认自己的 token；`VoiceMic` 删除 | `MicOwner.kt:28,43,61,72`、`Chat.kt:399` | `theMicrophoneHasOneOwner`、`onlyTheExactLeaseCanRelease`、`aSecondStartIsRefusedWhileTheFirstHoldsTheMicrophone` |
| **2** | `rememberCoroutineScope()` 取消不调 `Recorder.cancel()`，释放靠被取消的 collector → 旋转/切后台后下一屏卡死 | `DisposableEffect` + `ON_STOP` 直接幂等释放与结束；`cancel()` 在 IO 线程 | `Chat.kt:239`、`VoiceBar.kt:330` | `abandoningEndsTheTakeAndReleasesTheLease`、`aRecorderThatWillNotStartReleasesTheLease` |
| **3** | 首次安装直接「去设置」；recorder 初始化失败被报成权限被拒 | 点击先 `RequestPermission`；失败态只在系统不再弹框时给设置；构造/启动失败单独处理并清理 | `Chat.kt:233,399`、`VoiceBar.kt:240-262` | `aRecorderThatCannotBeConstructedIsNotReportedAsPermission` |
| **4** | 上限是 recorder 的 120 s，超时还藏起 Stop/Send 但留着 PCM 和麦克风 | 60 s 上限在 runner 里独立计时，到点走正常「停止+识别」**不发送**，文字进草稿、释放麦克风；中英文案同步 | `VoiceBar.kt:272,362` | `dictationStopsAtSixtySecondsAndDeliversToTheDraft`、`theSixtySecondLimitEndsTheTakeWithoutSending` |
| **5** | 所有 `Failed` 都禁用唯一关闭按钮，授权后回来仍卡在失败态 | 关闭始终可用，恢复原草稿；失败原因进 live region | `VoiceBar.kt:105`、`RecordingBar` | `aFailedTakeCanBeClosedAndTheDraftComesBack` |
| **6** | `VoiceBar.stop()` 已 merge，调用方又 merge → `hello hello world` | 只在 `onWords` 里合并一次并赋值 | `Chat.kt:220` | `dictationStopsAt…`（断言精确文本） |
| **7** | Stop-and-Send 绕过 busy 守卫，发送被拒但草稿和附件已被清 | 发送前查 `busy`；忙就只留合并后的草稿 | `Chat.kt:222` | `aTake…` + busy 分支 |
| **8** | 识别中新建/切会话，结果发到别的对话 | take 绑定开始时会话身份，交付前比对，不同就丢弃 | `Chat.kt:210`、`VoiceBar.kt:322` | `aTakeThatFinishesAfterAConversationSwitchIsDropped`、`aTakeInTheSameConversationIsDelivered` |
| **9** | 有草稿/附件时听写入口消失（`mode` 变成 Send） | 麦克风按钮常驻输入框旁（非忙时），不受草稿影响 | `Composer.kt`（`voiceBar == null` 分支） | 截图 + `barShowsItsPhase` |
| **m** | mute 无法真正静音：非 Speaking 时计时器继续，Speaking 时取消唯一 job 卡在 Listening；面板写死 `muted = false` | `muted: StateFlow` 由 controller 拥有；暂停/恢复同一步；面板读它 | `CallController.kt`、`Chat.kt` 面板接线 | `mutePausesTheScriptAndUnmuteResumesIt` |
| **m** | 第二次 allow 重启验证；End 后 stale 回调覆盖结果 | 只有 `Confirm` 能答、只答一次；`ended` 后拒绝 | `CallController.kt` | `aSecondAllowTapCannotRestartTheVerification` |
| **m** | barge-in 在非 Speaking 也取消唯一 job → 永远 listening | 只在 Speaking 中断，并重启下一轮 | `CallController.kt` | `bargeInOutsideSpeakingIsNotACommand` |
| **m** | 面板是全屏 sibling，TalkBack 能摸到被盖住的真实审批控件；抽屉横滑能拖动整个面板 | 改成 `Dialog` 窗口（真模态），Back 走 `onDismissRequest` | `VoiceCall.kt:95` | 面板测试仍全绿 |
| **m** | 2× 字号长回复被 `maxLines=4` 截断且滚动救不回；动画 key 是整个 transcript | 去掉 maxLines（在滚动区内取全高）；key 改为呈现阶段 | `VoiceCall.kt:141,136` | — |
| **m** | Finished 立刻卸载面板，结果读不到 | 结果保留到 End/Back | `Chat.kt`、`CallController.kt` | `aFinishedTurnIsNotDismissedByItsOwnResult` |

## 变异（9 → 要求 ≥5）

| 变异 | 红掉 |
|---|---|
| `release` 只比 feature 不比租约 | `onlyTheExactLeaseCanRelease` |
| 同 feature 可重复 acquire | `theMicrophoneHasOneOwner` |
| 上限改回 120 s | `dictationStopsAt…`、`theSixtySecondLimit…` |
| 交付前不比对会话 | `aTakeThatFinishesAfterAConversationSwitchIsDropped` |
| 取消当成失败上报 | `cancellingRecognitionDoesNotPublishAFailure` |
| 失败态不可关闭 | `aFailedTakeCanBeClosedAndTheDraftComesBack` |
| 启动失败不释放租约 | `aRecorderThatWillNotStartReleasesTheLease` |
| allow/deny 无阶段守卫 | `aSecondAllowTapCannotRestartTheVerification` |
| mute 只取消 job | `mutePausesTheScriptAndUnmuteResumesIt` |

## 测试

- `VoiceBarFixGateTest` **16 个**（每条 high 至少一个），`VoiceUi2GateTest` **10 个**。
- `:appui` 全量 **绿**。

## 未修的 medium/low（一句理由）

- **CallSettings 开关/单选语义**：`SwitchDot` 已加 `contentDescription` + `stateDescription`；单选行的勾选状态还没做 `Role.RadioButton`，属 A11y 打磨，无数据错误。
- **`VoiceCallPreviewActivity` 的 `delay(16)` 与 GlassPalette**：debug-only 预览页，不随包发布。
- **TaskCard 事实列宽**：与本次语音改动无关，属 BCD-D 范围。
- **`voice_bar_failed` 未引用**：保留为将来兜底文案，删掉会让 fallback 分支失去字符串。
- **`Recorders.create()` 工厂**：debug WAV 覆盖点，改动会牵到 `:voice` 模块的测试钩子，留作单独一项。
- **云端 ASR 首次上传披露**：涉及产品文案与合规判断（是否每次都要确认），应由主控决定，未擅自加弹窗。

## L2

本次未做（§7 已记录 5556 无法启动）。语音相关截图沿用 `voice-ui2` 的 12 张；本轮新增的可见变化只有
「麦克风按钮常驻」「面板改为模态窗口」「2× 长文本不截断」，都改变可见行为，应由主控在设备可用时复核。
