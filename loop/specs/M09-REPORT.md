# M09 · 语音、提醒、记忆收口（非 UI）—— 报告

分支 `wa/m09-closeout`，基于 `73aa093`（已含 M11）。只做非 UI 部分：没碰任何 `@Composable` / `appui/ui/*`；
没读没写 `local.properties` / `seed-model.properties` / `env.md`；没有用模拟器/真机，没有调用真实模型。

## 1. 语音：key 槽在类型上分开 + 三种输入模式的错误分支

### 改了什么

| 文件 | 改动 |
|---|---|
| `agent/.../secrets/CredentialSlots.kt`（新） | `PlannerCredential`（构造器 `internal`，只有 agent 模块内能造）、`SpeechCredential`、`ModelKeys.planner(secrets)`（只读 `llm` 槽）。两者 `toString` 都是掩码（`PlannerCredential(***)`），日志打印不出 key。 |
| `agent/.../model/ModelPair.kt` | `ModelPair.key` 由 `String` 变成 `PlannerCredential`：读 `SecretStore.LLM` 的 `Readable.value` 之后才包一层。 |
| `agent/.../llm/ProviderClients.kt` | `create(settings, apiKey: PlannerCredential, …)`、`requestSpec(spec, apiKey: PlannerCredential, …)`；`create` 多一个可选 `wire: OkHttpClient?`（只为测试注入 spy，生产不传）。 |
| `agent/.../llm/probe/ModelProbe.kt` | 公开入口仍是 `String`（设置页是 Compose，不能改），但唯一一次 `String → PlannerCredential` 转换在探针内部，wire 规格只接受规划凭据。 |
| `agent/.../agent/LlmPlanner.kt` | `createClient` 的类型改为 `(ModelSettings, PlannerCredential) -> ChatClient`；profile 轮换的 key 也包成同一类型。 |
| `agent/.../llm/okhttp/OkHttpChatClient.kt` | `defaultHttpClient()` 暴露共享传输；构造函数默认值改用它。 |
| `voice/.../VoiceKeys.kt` | `forProvider(...)` 返回 `SpeechCredential?`：先 `asr` 槽，DeepSeek 时按设置页文档复用 `llm` 槽（包成 `SpeechCredential`，不是规划凭据）。 |
| `voice/.../CloudAsr.kt`、`DeepSeekTts.kt` | `key: () -> SpeechCredential?`，内部才取 `.value`。 |
| `voice/.../TtsInput.kt` | `TtsCredentials.forTts(...)` 返回 `SpeechCredential?`（专用 `tts` 槽 / DeepSeek 借用 asr、llm 槽）。 |
| `voice/.../VoiceInput.kt` | 新增 `VoicePlan(mode, cloudConfigured, modelInstalled, online)`：**OnDevice 根本不构造 cloud 引擎**（「音频不出手机」是构造期的承诺）；没有本机模型就不构造 offline 引擎；online 一次读定。 |

### 测试

| 测试 | 钉住的性质 |
|---|---|
| `VoiceRouteIsolationTest.voiceSecretNeverLeavesViaPlannerClient`（agent） | 两个槽都存（`sk-PLAN…` / `sk-SPEECH…`），走生产路径 `ModelPair.state → ProviderClients.create`，用 OkHttp `Interceptor` spy 记录**整个请求**（URL、头、正文），**再**发一个带图片 part 的请求（看图同一个 client）。断言：Authorization 恰为 `Bearer <llm key>`；头/正文/URL 都不含语音 key；探针（`requestSpec`）同样只用 llm key、正文不含语音 key。 |
| 同上 `aSpeechCredentialIsItsOwnTypeAndPrintsNothing` | 两种凭据 `toString` 都不含值（日志里也漏不出去）。 |
| `VoiceInputModeTest.cloudOnlyUnreachableReportsInsteadOfFallingBack` | Cloud 模式云端不可达 → 报 `AsrError.Network`，本机引擎一次都不调 |
| `VoiceInputModeTest.autoFallsBackToLocal` | Auto + 瞬时失败（Timeout）→ 本机兜底，结果 engine=Offline |
| `VoiceInputModeTest.missingLocalModelSaysSo` | OnDevice 无模型 → `VoicePlan` 不造 cloud/offline，router 报 `ModelMissing`（不是空串） |
| `VoiceInputModeTest.autoWithNoModelAndNoCloudIsNotConfigured` | 什么都没配 → `NotConfigured`（与 ModelMissing 区分） |

## 2. 通话 / 麦克风释放

### 现状核对

- 释放的**执行**在 `VoiceCallService.stopEverything()`：`signals.unregister → MicOwner.release(lease) → stopForeground →
  listener.onStopped() → stopSelf()`，`onDestroy` 再兜一次（幂等）。
- `MicPolicy`：`PhoneCall → End`、`PermissionRevoked → End`、`Ended → End`、`Verify/ScreenLocked/路由切换 → Pause`。
- 既有 `VoiceCallServiceTest.aPhoneCallEndsCapture` / `aRevokedPermissionEndsCapture` 已经断言
  `Phase.Ended` + `MicOwner.current == null`（即 lease 真的还回去了）。

### 新增测试（`RealCallControllerTest`）

| 测试 | 钉住的性质 |
|---|---|
| `hangUpNeverResurrects` | `end()` 之后迟到的 `Row.Assistant("已发送…")` 不被朗读、面板停在 `Finished("对话已结束。")`（500 ms 负向观察窗口），再次 `start()` 不复活 |
| `backgroundAndPermissionLossReleaseMic` | `MicPolicy` 对 `PermissionRevoked`/`PhoneCall` 是 End（停采 + 服务停止），lease 一次性释放且 stale lease 不能释放新持有者；**并且**明确断言 `AppLeft` 不是 End 也不是 Pause |

### ⚠ 与 spec 字面不一致的一处（需要主控确认）

spec 第 2 条把「**App 退后台**」列进「MicOwner 与通话 FGS 都释放」。这与既有决定直接冲突，且既有决定有测试与
文档支撑：

- `VoiceCallService` 头注：*"A call is only a call if it survives leaving this app."*
- `MicPolicy.AppLeft → Listen` 的注释：「The whole reason the call is a foreground service」;
- 既有测试 `VoiceCallServiceTest.leavingTheAppDoesNotStopCapture` / `theBackgroundIsWhereTheCallBelongsTo` 钉住它。

因此本轮**没有**把背景改成 End：背景里停下整个通话会让「把手机装兜里继续语音对话」这个产品能力消失，而这
正是通话 FGS 存在的理由。`backgroundAndPermissionLossReleaseMic` 里的断言写成「背景不是结束」并注明翻转方法
（`MicPolicy(AppLeft)` 改 `End`，那条断言与既有两条测试一起改）。若主控要按 spec 字面执行，请回复，我改一行
枚举 + 三处断言后重跑。

## 3. 定时：重启、时区、重复触发、权限回执

### 现状核对

`TriggerEngine.rearm/rezone/fire` + `FileTriggerStore`（原子写、claim 先落盘）+ `MemoryTriggerStore` 已有；
本轮补的是**证明**与通知权限回执。

### 新测试（`TriggerRestoreTest`，m0c-core）

| 测试 | 钉住的性质 |
|---|---|
| `cancelledRuleStaysCancelledAcrossRestart` | 取消（`enabled=false`）后换一个 `FileTriggerStore` 读同一个文件 + `rearm` + `fire` → 不触发、仍是 cancelled、账本空 |
| `dailyRuleFollowsTimezoneChange` | 「每天 19:00」在 Shanghai → America/New_York：`calendarZone` 跟新时区、`nextAtMs` 落在新时区 19:00、与旧 instant 不同、仍 enabled |
| `restartDoesNotRefireSameWindow` | 同一 due 时刻 `fire` 两次（中间「重启」新 store 读同一文件）只 dispatch 一次；claimed 未确认的窗口 rearm 后变 `Unknown`，不重试 |
| `anIdleOnlyPlanIsNotClaimedWhileThePhoneIsBusy` | `idleOnly` 在忙时不 claim（不丢计划），idle 后照常执行 |
| `aOneShotWithATakenSlotIsNotArmedAgain` | 窗口已跑的一次性计划，重启后 `rearm` 不设闹钟（否则会在过期时刻立刻响、空转） |

### 通知/精确闹钟回执

`Scheduled` 增 `notificationsOff: Boolean`（`TriggerRuntime.schedule` 读 `areNotificationsEnabled()`）；精确闹钟
仍是既有 `Scheduled.onTime=false` + `TriggerAlarmBody`。新增文案 key `TextKey.TriggerNotificationsOff`
（中英 values，`NoHardCodedCopyTest` 覆盖）：
「通知权限关着，到点可能看不到提醒（任务仍会按时执行）」/ "Notifications are off, so the reminder may not
appear at the due time — the task still runs."

## 4. 记忆：忘记 / 撤销 / 敏感拒记

| 测试（`MemoryFromChatTest`，agent） | 钉住的性质 |
|---|---|
| `forgottenFactNotInNextRequest` | 「记住我的工位在 12 楼 B 区」→ 下一次规划请求的 memory block（`MemoryContext.build(all, goal="我的工位在哪里")`）里有它；「忘掉工位」之后**没有** |
| `undoRestoresForgottenFact` | `forget` 拿到的 `undo` token 放回后，block 里又出现 |
| `secretLookingSentenceIsNotRemembered` | 「记住我的密码是 hunter2-blue」→ `MemoryEdit.RefusedSensitive(PASSWORD)`（不是泛泛的 no），block 为空 |
| `aCardNumberAndACodeAreRefusedToo` | 卡号 / 验证码两句同样被拒 |

（现成实现已具备 `SensitiveGate`、undo 窗口、`MemoryContext` 相关性排序；本轮是把它们钉住。）

## 5. 退出码

| 运行 | 退出码 |
|---|---|
| 定向（`VoiceInputModeTest`、`MemoryFromChatTest`、`VoiceRouteIsolationTest`、`TriggerRestoreTest`、`RealCallControllerTest`） | **0** |
| 四模块全量（`bash loop/tools/heavy.sh M09 … --rerun-tasks`） | **0**（agent 886 / appui 382 / m0c-core 620 / m0c-lib 192 = 2080 tests，0 failures，0 errors；第一次跑出一次 `AgentLocaleGateTest` 中英不一致，已把 FixedTexts 与 values-en 对齐后复跑） |
| `:voice:testDebugUnitTest --rerun-tasks`（本项改动所在的第五个模块，单独补跑） | **0**（255 tests，0 failures；第一次发现 `VoiceKeysTest` 两处把 `SpeechCredential` 与字符串比较，已改 `.value`） |

## 6. 变异

| 变异 | 结果 |
|---|---|
| ① `ModelPair.state` 从 `LLM` 槽改读 `ASR` 槽（规划客户端误用语音 key） | **exit=1**，`VoiceRouteIsolationTest.voiceSecretNeverLeavesViaPlannerClient` 红 |
| ② `TriggerCodec.decode` 把 `enabled` 硬写成 `true`（重启恢复时漏掉取消标记） | **exit=1**，`TriggerRestoreTest.cancelledRuleStaysCancelledAcrossRestart` 红 |
| 改回后同一命令 | **exit=0** |

## 7. UI 该接的字段（主控来接）

- **定时回执**：`Scheduled.notificationsOff`（新字段）→ 显示 `TextKey.TriggerNotificationsOff`；`Scheduled.onTime=false`
  仍表示精确闹钟未授权（既有 `TriggerAlarmTitle/Body`）。保存后规则一律照存。
- **语音模式错误**：`AsrError.ModelMissing` / `NotConfigured` / `BadKey` / `Network` / `Timeout` / `TooLong` 已可区分；
  文案 key 用现成语音面板那套，`ModelMissing` 需要一句「需要下载本机模型」（既有 key 若无则需补）。
- **记忆拒记**：`MemoryEdit.RefusedSensitive.sensitivity.kind` → 既有 `MemoryRefusedPassword/Payment/ApiKey` 文案。
- **通话**：`CallUi.Finished("对话已结束。")` 即挂断后的终态；`MicOwner.shared.current == null` 可显示「麦克风已释放」。

## 8. 没做 / 不确定

- **背景释放 FGS**：见 §2 的偏差（等主控裁决）。
- **设备腿**：本项只要 L0/L1，没跑模拟器；语音的 WAV/假 provider、提醒响铃、时间跳变、后台确认都留给 L2/L4。
- **`VoicePlan.online` 只读一次**：按下麦克风时的网络状态决定是否尝试云端；中途断网由 router 兜底。若想每
  次尝试都重读网络，改成 lambda 即可（一行）。
- **通知权限回执只到 `Scheduled` 字段**：设置页/任务卡还没显示它（UI 是主控的）。
- **`ModelProbe` 的 String 入口**：设置页（Compose）传的是它自己读的 key，唯一转换点在探针内部；若要连这个
  入口也类型化，需要改 `appui/ui/ModelPage.kt`（禁改）。
