# Miodo-Prod-1130 全量 E2E 测试矩阵 (`TEST_MATRIX.md`)

> **用途**：供阶段 B 门禁校验与 `TEST_READY.md` 核对使用。  
> **规范来源**：`specs_matrix.md`、`TEST_INFRA.md`、`PROJECT.md`（F1–F17 & Interface Contracts）、`ORIGINAL_REQUEST.md`（R1–R4 & Acceptance Criteria）。  
> **合规声明**：本文档未读取、未引用 `appui/seed-model.properties`、`local.properties`、`env.md`、`m0/out/`、`exam/` 或任何真实密钥/Token。

---

## 1. 规模与覆盖率统计总览

| 层级 | 方法论要求 (`N = 17`) | 实际落盘条数 | 主要验证载体 |
| :--- | :---: | :---: | :--- |
| **Tier 1 (Feature Coverage)** | `>= 5 × N = 85` | **86** (`T1-F01-01` ~ `T1-F17-05` + `T1-F14-06`) | 9 份 `stage-b-tests/**/*.kt.pending` + `motion-audit.sh` + `device/S1` |
| **Tier 2 (Boundary & Corner)** | `>= 5 × N = 85` | **87** (`T2-F01-01` ~ `T2-F17-05` + `T2-F04-06`, `T2-F09-06`) | 9 份 `stage-b-tests/**/*.kt.pending` + `motion-audit.sh` + `device/S1` |
| **Tier 3 (Cross-Feature)** | `>= N = 17` | **18** (`T3-01` ~ `T3-18`) | `agent/` & `appui/` `.kt.pending` + `device/S4/S6` |
| **Tier 4 (Real-World Scenarios)** | `>= max(5, N ÷ 2) = 9` | **11** (`T4-01` ~ `T4-11`) | `device/vivo-e2e-suite.sh` (`S1`–`S6`) + `./gradlew` + `motion-audit.sh` + `MockWebServer` |
| **合计** | **`>= 196`** | **202** | **100% 覆盖 F1–F17 与 R1–R4（含 Iteration 2 新增 3 条高价值边界用例）** |

### 载体缩写索引

> 说明：全仓 `.kt.pending` 文件名前缀、头部 `DEPENDS_ON_MILESTONE` 单标签与 `Milestone` 已 **100% 统一为 `PROJECT.md` `M1..M6`** 唯一权威实施泳道编号；遵循“单标签 + 最高前置里程碑”原则，`PT-UI`（`M5M6UiAndSettingsE2eTest.kt.pending`）统一标为 `M6`。

| 缩写 | 目标载体路径（相对 `/Users/cc/code/miodo/.wt/int2/loop/e2e-prod-1130/`） | 激活标签 (`PROJECT.md`) | 测试框架 / 工具 |
| :--- | :--- | :---: | :--- |
| `PT-CORE` | `stage-b-tests/m0c-core/dev/pocketagent/core/e2e/M1CoreSecurityE2eTest.kt.pending` | `M1` | JUnit 5 (`kotlin.test`) |
| `PT-LEDGER` | `stage-b-tests/agent/dev/pocketagent/agent/e2e/M1SendLedgerAndIdentityE2eTest.kt.pending` | `M1` | JUnit 4 (`MemoryKeyValueStore`) |
| `PT-WC` | `stage-b-tests/agent/dev/pocketagent/agent/e2e/M1WeChatAndSmsE2eTest.kt.pending` | `M1` | JUnit 4 + Robolectric |
| `PT-LIB` | `stage-b-tests/m0c-lib/dev/pocketagent/m0c/e2e/M2DeviceAndCapsuleE2eTest.kt.pending` | `M2` | JUnit 4 |
| `PT-PORT` | `stage-b-tests/agent/dev/pocketagent/agent/e2e/M2PortScannerE2eTest.kt.pending` | `M2` | JUnit 4 |
| `PT-NET` | `stage-b-tests/agent/dev/pocketagent/agent/e2e/M3NetworkStallAndTimingE2eTest.kt.pending` | `M3` | JUnit 4 + `MockWebServer` |
| `PT-MIKA` | `stage-b-tests/agent/dev/pocketagent/agent/e2e/M3MikaWiringAndGroundingE2eTest.kt.pending` | `M3` | JUnit 4 + `MockWebServer` |
| `PT-VOICE` | `stage-b-tests/voice/dev/pocketagent/voice/e2e/M4VoiceAcousticsAndAsrE2eTest.kt.pending` | `M4` | JUnit 4 + `MockWebServer` |
| `PT-UI` | `stage-b-tests/appui/dev/pocketagent/appui/e2e/M5M6UiAndSettingsE2eTest.kt.pending` | `M6` | JUnit 4 + Robolectric + Compose UI Test |
| `DEV-S1..S6` | `device/vivo-e2e-suite.sh` + `device/scenarios.json` + `device/checkers/*.py` | 真机 | `../tools/vivo-auto-record.sh` (`10AF3N0RRS003MT`) |
| `GATE-OFF` | `./gradlew test assembleRelease -Pmiodo.unseeded --offline` + `../tools/motion-audit.sh` | 离线门禁 | Gradle 9.5.0 + Shell |

---

## 2. F1–F17 不透明盒功能契约全表

| # | Category | Milestone (`PROJECT.md`) | Feature | Inputs | Outputs | Error Behavior | 主测载体 |
| :---: | :--- | :---: | :--- | :--- | :--- | :--- | :--- |
| **F1** | 安全与跨App | `M1` | 合入 `.wt/wechat-id` W1 `WeChatIdentityProof` | `Observation`、`leaseId`、`frameId`、`navigationId`、`WeChatAccountScope`、`WeChatConversationKey`、`WeChatIdentitySource`、`candidates`、`titlePresent` | `WeChatIdentityStrength`（`STRONG`/`WEAK`/`AMBIGUOUS`/`REFUSE`）、`strongRoute()`（`wechat-id:v1:<6B>:<kind>:<6B>` 或 `null`）、`redactedLog()` | `titlePresent=false`/未知窗/跨屏/非微信 → `REFUSE`；`candidates>1` → `AMBIGUOUS`；非导航/树来源或空字段 → `WEAK`；日志零明文泄露 | `PT-LEDGER` / `PT-WC` |
| **F2** | 安全闸门 | `M1` | `ApprovalEngine` 拆分与 `SendLedger` 解锁及金融黑名单 | `ActionRequest`、`Observation`（含/不含 `EDIT_TEXT`）、`ApprovedSend`、`SendLedger`、`pkg` | 聊天走 `Send`；无输入框敏感点击走 `GenericSensitiveAction` 校验迁移；`AppBlocklist.blocked(pkg)` 拦新增银行/券商/钱包 | `SENSITIVE_FIELD` 直接 `reject("sensitive_field")`；黑名单 `blocked_app`；单条 `bodyKey.isEmpty()` 不锁死全局；Keystore 失效需生物认证解锁 | `PT-CORE` / `PT-LEDGER` |
| **F3** | 国行设备适配 | `M1` | vivo 国行短信动态识别 (`SmsObservationEvidence`) | `defaultSmsPackage`（`com.android.mms`/`com.vivo.message`/`com.google.android.apps.messaging`）、短信树 `Observation` | `forPackage(pkg)`；`withEvidence` 合成 `sms:recipient`、`conv:sms:<normalized>`、正文框置首、右侧气泡标 outgoing | 非目标包名原样返回；发送后正文框消失降级收件人框为 `TEXT`；联系人匹配行 `isRecipientChoice=true` 不误阻断 | `PT-CORE` / `PT-WC` |
| **F4** | 微信闭环 | `M1` | 微信 8.0.80 闭环与 W2/W3 强身份生产者 | 微信 `Observation` + OCR 行块、生物认证 `Approval`、`displayId`、资料页导航帧 | 主屏生物认证+无遮挡放行 `approvedPixelSend`；右对齐多行气泡聚类与空白归一化；W2 产出 proof；W3 强绑定区分同名 | 遮挡或未认证拒止；无强证据退回 `WEAK`/`AMBIGUOUS`/`REFUSE`；`clearText` 不用空粘贴欺骗 | `PT-WC` |
| **F5** | 设备自愈 | `M2` | `WRITE_SECURE_SETTINGS` 声明与无障碍自动读码自愈 | 用户同意开关（默认关）、5 分钟配对窗口、`DEFAULT_DISPLAY` 弹窗文本、授权状态 | `:m0c-lib` 声明权限；`PairingCodeReader` `delay(300)` 提码秒配；`BuiltinShellRecovery` / `WirelessDebuggingAutoOn` 写回并 3s 回读 | 无障碍未开降级通知栏 `RemoteInput`；未同意严禁静默授权；3s 回读掉回 `0` 停重试；6 位码零日志泄露 | `PT-LIB` / `DEV-S1` |
| **F6** | 观测与网络底座 | `M2` | 敏感页无树 OCR 放行 & NIO 端口扫描 & Wi-Fi 复核 | `root==null` 窗口、`service.adb.tls.port`、`NetworkCallback.onLost`、`OrphanReaper` | 保留 `ObservedWindow` 边界放行 OCR（阈值 `elements<=2 && textElements==0`）；单线程 NIO 端口扫描；Wi-Fi 漫游不断 `shellTransport` | `FLAG_SECURE`/黑名单严格禁截图 OCR；`OrphanReaper` `pkill -9` 等 `100ms` 清理旧 jar；无 Wi-Fi 准确断连 | `PT-LIB` / `PT-PORT` |
| **F7** | 虚拟屏闭环 | `M2` | 虚拟屏 `ILauncherApps` + 分身 + 防逃逸/接管闭环 | `pkg`、`userId`（`0`/`999`）、`displayId`、`taskId`、截屏大小、`takeOver`/`handBack` | `ILauncherApps.startActivityAsUser` 支持分身；`movetask`/`list-tasks`；超 3MB 帧切 JPEG q=85；逃逸拉回；接管放音/交还静音 | `DisplayAwake` 异常发 `NOTE awake_failed`；用户前台浏览严禁强拉；子栈自关迁回不死锁；`exitCode==null` 回读 `readMode` | `PT-LIB` / `DEV-S4` |
| **F8** | 无障碍胶囊宿主 | `M2` | 统一免权限无障碍悬浮胶囊宿主 (`OverlayHost`) | `CapsuleState`、拖拽/点击/双击截屏/插话/交还手势、全屏状态 | `TYPE_ACCESSIBILITY_OVERLAY` 零悬浮窗权限弹窗显示；纯回调接口回传 `:appui`；展开左侧画面+右侧操作 | `:m0c-lib` 严禁依赖 `:agent`/`:appui`；`DispatchGate.isOwnUi` 防自点；敏感窗禁双击截屏；全屏自动避让 | `PT-LIB` / `DEV-S4` |
| **F9** | 网络防卡死 | `M3` | 流式 SSE `stallTimeout`、半开清理与重连提示 | HTTP/SSE 流（正常/`: keep-alive`/TTFB>25s/Chunk>18s/429/302/400） | `12s` 发射 `WaitReason.ModelSlow`；`18s` chunk / `25s` TTFB 熔断并 `connectionPool.evictAll()` 幂等重连 | 重试耗尽抛 `LlmError.Timeout`；**严禁跟随 302 重定向**；日志脱敏无 Key；首字节后防盲目重放 | `PT-NET` / `DEV-S3` |
| **F10** | 引擎单入口与提速 | `M3` | `EngineSession` 单入口收敛与步骤提速 | 用户指令、`EngineChoice`、并发工具调用、`ApprovalEngine` 重建 | 默认 `EngineChoice.Mika`；`AgentLoop` + `IntentGate` 1 轮直出闲聊；废除盲猜与 `sleep(600)`；`mika-start`~`mika-end` 耗时拆解 | 跳过 `Old` 冗余构造；`phone_launch_app` 拦截黑名单；`UsageBook` 按 `PlanContext.runId` 归因 Token；保留跨 App 诊断 | `PT-NET` / `DEV-S3` |
| **F11** | 引擎 9 端口 & W3 & 思考流 | `M3` | `MikaRun` 9 项未接线端口、W3 接线与实时思考流 | `MikaFolderFiles`/`MikaMemoryForRun`/`GuideCatalog+SkillDrafter`/`VisionFallback`/`PopupDismiss`/`steer`/`AlarmReadback`/`Grounding`/`RunRecordStore`、W2 proof | 9 端口按需生效；`streamReplies=true` 实时推 `Thought`；W3 强守卫；`RunRecordStore` 落盘；`Grounding` 忠于屏幕 | 敏感窗禁传视觉图；`steer` 避开 `DispatchGate` 临界区；`PopupDismiss` 上限 2 次；禁用 `spawn_agent` | `PT-MIKA` / `DEV-S3/S4` |
| **F12** | 语音声学与 ASR | `M4` | 通话硬件 AEC、音频焦点、蓝牙 SCO 与离线 ASR 加固 | `TtsInput(forCall)`、音频焦点事件、SCO/BLE、模型包、`OfflineAsr` 并发 | `USAGE_VOICE_COMMUNICATION` + `MODE_IN_COMMUNICATION`；`AudioFocusRequest` 区分真来电；SCO 路由；`Mutex`+`.extracting`+`MODEL_BYTES`；`calls.withLock` | 尺寸不符 `239,233,841` 或 `../` 抛异常不覆盖；空模型返 `ModelMissing`；系统 TTS 免提禁能量打断 | `PT-VOICE` / `DEV-S5` |
| **F13** | 前端视觉基础 | `M5` | 消除顶/底白色遮层与浅色玻璃对比度修复 | 浅色/深色主题、手势导航区、顶栏/输入栏、`AppearancePrefs` | 关闭 `isNavigationBarContrastEnforced`/`isStatusBarContrastEnforced`；`#EDEFF3`/`#05070D`；浅色玻璃 0.5dp 描边+halo；`ChatTopBar` 单行 `<=52dp` | 切深色保留 `0xFF2C2C2E@0.58f`；切换主题不重建丢失对话 | `PT-UI` / `DEV-S2` |
| **F14** | 对话排版与交互 | `M5` | 消息排版可读性与对话列表交互修复 | Markdown（H1–H3/TaskList/表格/代码块）、带思考行列表、气泡长按、`TaskRunCard` | GFM 全节点渲染、表格匹配背景色；`jumpToQuote` 查 `shown`；节流自动贴底（手滑让位）；本地化 `BubbleMenu`；去双流光与谎报绿勾 | 无障碍文本本地化；冷启动保留完整步骤；长按实时采样 `LayoutCoordinates`；无裸英文错误码 | `PT-UI` / `DEV-S2` |
| **F15** | 输入栏/思考流/快捷填参 | `M5` | `+` 菜单阴影、思考深度、`Thinking.kt` 流、`Steer`、续做、`Shortcuts` | `+` 菜单、思考深度、3 档显示开关、运行中输入、失败卡、快捷胶囊、`HoldToAllow`、抽屉、`--es page` | `padding(16.dp)` 消灰框；连通 `ReasoningSettings`；思考流运行中可点开；默认 `Steer`；失败续做 `resumeRun`；`{槽位}` 填参/`DstIn` 渐隐；热启动切页 | `HoldToAllow` 抢焦点 `snapTo(0f)`；5s 可撤销；运行中删会话弹 `ConfirmCard`；`RisingSheet` 退场拦截触点 | `PT-UI` / `DEV-S2/S4/S6` |
| **F16** | 高级前端与系统入口 | `M6` | `VoiceHold` 手势、通话最小化、设置全子页与全局系统入口 | 语音长按上滑、通话返回、跨时区定时、`MemoryPage`/`RoutinesPage`/`BackupPage`/`RunTimelineSheet`、`ACTION_SEND`、QS Tile、Shortcut | `VoiceHold` 右发/左消/填框；通话最小化条；`VoicePage` 读 `ModelHub` Key；`draft.zone` 时区；记忆锁定；路线 2 次失败 Stale；无权限胶囊；全局入口 | 锁屏拒收 Shortcut 外发；高危操作弹 `ConfirmCard`；敏感窗禁存帧；导出 `ExportRedactor` 脱敏 | `PT-UI` / `DEV-S5/S6` |
| **F17** | 性能、瘦身与发布 | `M6` | 120Hz `MascotClip` 渲染、资源瘦身、包名兼容与 `NOTICE` | 长对话滚动、`ElapsedClock`、`motion-audit.sh`、`assembleRelease -Pmiodo.unseeded`、`assets/mascot/`、`NOTICE`、`adb install -r` | `SurfaceTexture` 零拷贝、`HomeBackdrop` 跳过静止绘制、`ElapsedClock` 叶子重组、`EdgeLight.Off` 停帧；APK 瘦身；`NOTICE` 完整；无损保留配置与 `M0cService` | 严禁 `ThreadsDrawer.swift` 与 Poki 品牌素材；`motion-audit` 0 违规；严禁未脱敏密钥 | `PT-UI` + `GATE-OFF` + `DEV-S1/S2` |

---

## 3. 核心边界场景摘要（E1–E17）

| ID | Feature | 边界条件 | 预期行为 |
| :---: | :---: | :--- | :--- |
| **E1** | F1 | `titlePresent=false` + 合法 `HOST_NAVIGATION` proof & Frame | `assess()` 返回 `REFUSE`，`strongRoute()` 返回 `null` |
| **E2** | F1 | `binding` 与 `currentFrame` 均为 `windowId=-1, pkg=""` | `assess()` 返回 `REFUSE`（两个未知帧不可互相匹配） |
| **E3** | F1 | `candidates.size >= 2` 或含明文账号/手机号 | `assess()` 返回 `AMBIGUOUS`；`redactedLog()` 仅含 SHA-256 前 6 字节摘要 |
| **E4** | F2 | `SendLedger` 存在历史残留 `bodyKey.isEmpty()` 记录 | 仅精确冲突同特征有效记录，不锁死全手机新发送 |
| **E5** | F2 | 无 `EDIT_TEXT` 的结算页/清理页点击敏感按钮 | 路由至 `GenericSensitiveAction` 弹审批并校验迁移，不报 `effect_unobservable` |
| **E6** | F3 | vivo `com.android.mms` 发送后正文框消失仅剩号码框 | 号码框降级为 `TEXT`，`body(obs)` 返回 `null` |
| **E7** | F4 | 微信 8.0.80 0 节点 5 行右对齐长消息 | 聚类为单条发出气泡并空白归一化匹配通过 |
| **E8** | F5 | 未开 Consent 或未信任 Wi-Fi 写 `adb_wifi_enabled=1` | 未同意不授权；3s 回读为 `0` 停止循环写回；6 位码日志 0 命中 |
| **E9** | F6 | 敏感页 `root==null` 且同时发生双频 Wi-Fi `onLost` | 保留边界放行 OCR；`cm.allNetworks` 仍有 Wi-Fi 时不断 `shellTransport` |
| **E10** | F7 | 截屏 >3MB、用户前台浏览逃逸 App、子页 `finish()` | 切 JPEG q=85；用户前台不强拉；子栈自关自动迁回不报 `MoveBackFailed` |
| **E11** | F8 | 无 `SYSTEM_ALERT_WINDOW`；点击坐标命中悬浮胶囊 | 无权限弹窗正常挂载；`DispatchGate.isOwnUi` 硬拒自点 |
| **E12** | F9 | TTFB >25s、`: keep-alive` 空心包后静默 >18s、302 重定向 | 心跳不续命；超时熔断并 `evictAll()`；302 严禁跟随 |
| **E13** | F10/F11 | `steer` 撞 `DispatchGate` 临界区；`childHost==null` 调 `spawn_agent`；空白 Prompt | `steer` 排队不撕裂原子点击；`spawn_agent` 不在工具集；空白拦截 |
| **E14** | F12 | `transcribe` 与 `close` 并发；模型差 1 字节；系统 TTS 免提 | `calls.withLock` 零 UAF；校验失败不覆盖；免提禁能量打断 |
| **E15** | F13/F14 | 2x 字号 + 浅色 + 空白思考行 + 20 列宽表格 | 底部无白条；`jumpToQuote` 查 `shown` 不偏位；宽表格横滚匹配背景色 |
| **E16** | F15 | `HoldToAllow` 0.7s 抢焦点；快点两次隐藏；运行中输入 | `snapTo(0f)` 归零；5s 可撤销与 `reset()` 清空；默认 `Steer` |
| **E17** | F16/F17 | `VoiceHold` 左滑；跨设备导入；120Hz 长列表滚动；静态合规 | 左滑丢弃；新 KeyStore 重加密排除无线私钥；Janky <0.5%；禁项 0 命中 |

---

## 4. Tier 1：Feature Coverage（全量 86 条：`T1-F01-01` ~ `T1-F17-05` + `T1-F14-06`）

| Case ID | Feature | 通道 | 前置条件 / 输入 | 不透明盒预期输出与观测判据 | 落盘载体 |
| :--- | :---: | :---: | :--- | :--- | :--- |
| **T1-F01-01** | F1 | CH-JVM | `HOST_NAVIGATION` 来源联系人 proof + 匹配 `WeChatIdentityFrame` + `titlePresent=true` | `assess()` 返回 `STRONG`，`strongRoute()` 返回 `wechat-id:v1:<6B>:<contact>:<6B>` | `PT-LEDGER` |
| **T1-F01-02** | F1 | CH-JVM | 同标题 `"张三"` 但不同 `keyRef` 的两组 `HOST_TREE` proof | `strongRoute()` 产出两条完全不同的版本化路由字符串 | `PT-LEDGER` |
| **T1-F01-03** | F1 | CH-JVM | 同 `keyRef` 但 `WeChatConversationKind.CONTACT` vs `GROUP` | `strongRoute()` 中间 `<kind>` 段分别产出 `contact` 与 `group`，互不碰撞 | `PT-LEDGER` |
| **T1-F01-04** | F1 | CH-JVM | `WeChatConversation.readWeakTitle(obs)` 仅提供标题 | 维持传统 `wechat-title:<title>` 弱路由，不生成 `wechat-id:v1:` | `PT-LEDGER` / `PT-WC` |
| **T1-F01-05** | F1 | CH-JVM | 传入合成账号 `acct-raw` 与 `key-raw` 调用 `redactedLog()` | 返回串含 `source=`、`kind=`、`strength=`，且不包含任何明文账号/Key/标题 | `PT-LEDGER` |
| **T1-F02-01** | F2 | CH-JVM | 聊天界面（收件人+正文 `EDIT_TEXT`+发送按钮）发起发送 `ActionRequest` | 走 `Send` 契约，`JournalEvent` 含 `APPROVAL_REQUESTED` 与 `effectDigest` | `PT-CORE` |
| **T1-F02-02** | F2 | CH-JVM | 购物结算页（无 `EDIT_TEXT`、有“提交订单”按钮）发起敏感点击 | 走 `GenericSensitiveAction` 契约弹出审批卡，授权后校验页面迁移并返回 `ActionResult` | `PT-CORE` |
| **T1-F02-03** | F2 | CH-JVM | 正常确认发送完成后 `SendLedger.settle` 记录 `DeliveryResult.Delivered` | 同 `ledgerKey` 再次 `beginDispatch` 被阻断，其他不同消息正常放行 | `PT-LEDGER` |
| **T1-F02-04** | F2 | CH-JVM | 用 `AppBlocklist.blocked()` 查询新增国行银行（微众/网商/北京银行等）及 `com.vivo.wallet` | 全部返回 `true`，`categoryOf` 返回 `Bank` 或 `Payment` | `PT-CORE` |
| **T1-F02-05** | F2 | CH-JVM | 普通安全图标按钮在 `HandsOff` 模式下点击 | 无需人工阻断审批，正常经 `DispatchGate` 执行完毕 | `PT-CORE` |
| **T1-F03-01** | F3 | CH-JVM | `SmsObservationEvidence.forPackage("com.android.mms")` 传入 vivo 短信编辑页树 | `isSms(obs)` 为 `true`，`withEvidence` 将正文框置首、`body(obs)` 返回正文文本 | `PT-CORE` |
| **T1-F03-02** | F3 | CH-JVM | `com.android.mms` 含号码 `"13800138000"` 收件人头与对话内容 | 合成 `sms:recipient` 元素，`chatEvidence` 为 `conv:sms:13800138000` | `PT-CORE` |
| **T1-F03-03** | F3 | CH-JVM | `com.android.mms` 发送后右侧气泡元素（右边界贴右侧） | `chatEvidence` 标为本方发出气泡（outgoing），`SendEvidence` 核验 `Sent` | `PT-CORE` / `PT-WC` |
| **T1-F03-04** | F3 | CH-JVM | `com.vivo.message` 与 `com.google.android.apps.messaging` 包名切换 | 动态 `forPackage` 对对应包名返回 `true`，非对应包名返回 `false` | `PT-CORE` |
| **T1-F03-05** | F3 | CH-JVM | `com.android.mms` 搜索联系人的中英文匹配候选行点击 | `isRecipientChoice` 为 `true`，`SensitivityRules` 判 `NONE` 不误触发发送审批 | `PT-CORE` |
| **T1-F04-01** | F4 | CH-JVM | 主屏模式（`displayId=0`）且已生物认证 + 无遮挡窗口下微信像素发送 | `DispatchGate` 放行 `approvedPixelSend`，不再因 `displayId==0` 硬拒 | `PT-WC` |
| **T1-F04-02** | F4 | CH-JVM | 微信 8.0.80 右对齐多行气泡（`right >= 0.78 * width`、行距紧凑 3 行） | `OcrObservation` 聚类为 1 条完整气泡，与草稿空白归一化后匹配通过 | `PT-WC` |
| **T1-F04-03** | F4 | CH-JVM | 微信 0 节点输入框存在旧文本时执行 `clearText` | 触发长按全选剪切/退格序列动作指令，不发送无效空粘贴 | `PT-WC` |
| **T1-F04-04** | F4 | CH-JVM | W2 宿主生产者从受控资料页导航构造 `WeChatIdentityProof` | 产出含合法 `HOST_NAVIGATION`、非空 `accountScope` 与 `conversationKey` 的 proof | `PT-WC` |
| **T1-F04-05** | F4 | CH-JVM | W3 `WeChatConversation.read(obs, requireInput=true, proof, frame)` 强绑定消费 | 返回带 `wechat-id:v1:` 路由的 `ConversationRead`，且区分 `contact` 与 `group` | `PT-WC` |
| **T1-F05-01** | F5 | CH-JVM/ADB | 检查 `:m0c-lib/AndroidManifest.xml` 权限清单 | 包含 `<uses-permission android:name="android.permission.WRITE_SECURE_SETTINGS" ... />` | `PT-LIB` |
| **T1-F05-02** | F5 | CH-JVM | 开启 5 分钟配对窗口 + 无障碍已启用，模拟 `DEFAULT_DISPLAY` 弹窗含 `IP:Port` 与 6 位码 | `PairingCodeReader` 在 `delay(300)` 后提取正确 `IP:Port` 与 6 位码触发 `submitCode()` | `PT-LIB` |
| **T1-F05-03** | F5 | CH-JVM | 用户开启 `RepairConsent` 后首次 shell 连通 | 执行一次 `pm grant ... WRITE_SECURE_SETTINGS` 与 `cmd deviceidle whitelist +...` | `PT-LIB` |
| **T1-F05-04** | F5 | CH-JVM | 已授 `WRITE_SECURE_SETTINGS` 且无障碍被系统清理 | `BuiltinShellRecovery` 进程内通过 `Settings.Secure` 写回服务并恢复激活 | `PT-LIB` |
| **T1-F05-05** | F5 | CH-JVM | 用户开启 `WirelessDebuggingConsent` 后 `adb_wifi_enabled` 变为 0 | `WirelessDebuggingAutoOn` 写 `1` 并在 3s `SETTLE_MS` 后回读确认为 `1` | `PT-LIB` |
| **T1-F06-01** | F6 | CH-JVM | 虚拟屏/主屏页面 `window.root == null` 但 `AccessibilityWindowInfo` 边界非空 | `DisplayReads.onEmptyCapture` / `DisplayObservationBackend` 保留含该 `ObservedWindow` 的 `Observation`，放行 OCR | `PT-LIB` |
| **T1-F06-02** | F6 | CH-JVM | 局部敏感页面仅含 1 个返回图标（`elements.size == 1 && textElements == 0`） | 放行 OCR 富化流程，不触发 `app_closed_by_system` 误杀 | `PT-LIB` |
| **T1-F06-03** | F6 | CH-JVM | `SystemProperties("service.adb.tls.port")` 返回 `"37123"` | `AdbPortScanner` 直接返回 `37123`，不启动端口扫描 | `PT-LIB` |
| **T1-F06-04** | F6 | CH-JVM | `service.adb.tls.port` 为空，本地回环 NIO 端口监听开放 | 单选择器协程 `NioPortScanner` 在有界单并发槽位内发现开放 TLS ADB 端口，端口发现准确且无并发泄洪 | `PT-PORT` |
| **T1-F06-05** | F6 | CH-JVM | `NetworkCallback.onLost(oldWifi)` 触发时 `cm.allNetworks` 仍有活跃 `TRANSPORT_WIFI` | `AndroidPairingEnvironment` 保留 `shellTransport` 不断线，支持无外网纯局域网 Wi-Fi | `PT-LIB` |
| **T1-F07-01** | F7 | CH-JVM | `Launch.java` 使用 `ILauncherApps` 传入 `userId=999`（分身应用） | 正确构造分身启动调用，目标任务在指定 `displayId` 与 `userId=999` 拉起 | `PT-LIB` |
| **T1-F07-02** | F7 | CH-JVM | 目标 App 标记 `singleTask` 逃逸到 `Landing.OnMain`，用户未在前台看该 App | 宿主调用 `movetask <taskId> <displayId>` 拉回虚拟屏并记录 `vd-escape` 日志 | `PT-LIB` |
| **T1-F07-03** | F7 | CH-JVM | 虚拟屏 `Main.java` 内联截屏编码，原始 PNG 大小 `2.0MB`（<3MB） | 正常返回 PNG 格式 `frameb64`，且不触发 `/data/local/tmp` `stat` 轮询 | `PT-LIB` |
| **T1-F07-04** | F7 | CH-JVM | `takeOver` 切主屏人工操作，随后点击「处理好了」交还 | 接管期恢复目标 App 音频外放，交还时重新静音并重读虚拟屏最新帧 | `PT-LIB` |
| **T1-F07-05** | F7 | CH-JVM | `Audio.kt` 收到 `adbd CLSE` `exitCode=0` 或空 `stderr` | 执行 `readMode` 回读并以真实静音状态返回，绑定 `AppAudioKey(pkg, userId)` | `PT-LIB` |
| **T1-F08-01** | F8 | CH-JVM/UI | 开启无障碍 `M0cService`（未授 `SYSTEM_ALERT_WINDOW`），启动任务 | `OverlayHost` 挂载 `TYPE_ACCESSIBILITY_OVERLAY` 胶囊，无任何权限弹窗阻断 | `PT-LIB` |
| **T1-F08-02** | F8 | CH-UI | 点击悬浮胶囊触发 `CapsuleCardContent` 展开态 | 展示左侧实时画面槽 + 右侧步骤/状态与操作按钮 | `PT-LIB` |
| **T1-F08-03** | F8 | CH-JVM | 在展开卡片中依次触发「我处理好了」、「选第 1 项」、「插话文本」、「停止」 | 分别精准触发宿主回调 `onTakeoverDone()`、`onSelectOption(0)`、`onSteer(text)`、`onStop()` | `PT-LIB` |
| **T1-F08-04** | F8 | CH-JVM | 检查 `:m0c-lib` 依赖配置与代码导入 | `:m0c-lib` 不存在任何 `dev.pocketagent.agent` 或 `dev.pocketagent.appui` 导入 | `PT-LIB` |
| **T1-F08-05** | F8 | CH-JVM | 目标位于普通应用页时双击悬浮胶囊 | 触发截屏回调并将当前非敏感画面发往会话 | `PT-LIB` |
| **T1-F09-01** | F9 | CH-HTTP | `MockWebServer` 正常分 3 个 SSE chunk 输出推理与正文并带 `finish_reason` + `usage` | `OkHttpChatClient` 实时回调 `TurnListener` 增量并返回完整 `Turn` 与 `Usage` | `PT-NET` |
| **T1-F09-02** | F9 | CH-HTTP | `MockWebServer` 延迟 `13s`（短超时缩放等价）无字节返回后正常流式输出 | `stallState` 发射慢速等待提示 (`WaitReason.ModelSlow`)，收到首字节后恢复并完成 | `PT-NET` |
| **T1-F09-03** | F9 | CH-HTTP | `MockWebServer` 首次建连成功但 Chunk 间歇静默超阈值后关闭再重试返回 200 SSE | 客户端主动取消、清理 `connectionPool.evictAll()`、幂等重连第 2 次并最终成功 | `PT-NET` |
| **T1-F09-04** | F9 | CH-HTTP | `MockWebServer` 响应 `429 Retry-After: 0` 后第 2 次返回 200 | 严格按 `RetryPolicy` 重试一次成功，不重复加倍等待 | `PT-NET` |
| **T1-F09-05** | F9 | CH-HTTP | `WireClient` 对 Anthropic / Gemini 非流请求配置 `connect/write/read` 超时 | 正常请求完整解析 `Turn`；超时时抛出映射后的 `LlmError.Timeout` | `PT-NET` |
| **T1-F10-01** | F10 | CH-JVM | 检查新会话默认 `EngineChoice`（`EngineChoice` / `EngineHost` / `EngineSession`） | 默认值为 `EngineChoice.Mika`，`startEngine` 不构造 `Old` 引擎冗余组件 | `PT-NET` |
| **T1-F10-02** | F10 | CH-HTTP/JVM | 发送纯闲聊 `"你好，今天几号？"`（无需操作手机） | 单入口 `AgentLoop` 1 次 LLM 请求直出回复，不走 `LlmPlanner` 盲猜、无 `sleep(600)` | `PT-NET` |
| **T1-F10-03** | F10 | CH-HTTP/JVM | 发送操作指令 `"打开设置"` | 单入口 `AgentLoop` 调用 `phone_launch_app` 过 `AppBlocklist` 并启动目标，输出 `mika-start`~`mika-end` | `PT-NET` |
| **T1-F10-04** | F10 | CH-JVM | 并发或连续两轮 `LlmPlanner`/`AgentLoop` 调用触发 Token 统计 | `UsageBook` 按 `PlanContext.runId` 精确归因每轮 Token，无跨任务串账 | `PT-NET` |
| **T1-F10-05** | F10 | CH-JVM | 跨 App 切换重建 `ApprovalEngine` 前采集诊断导出 | 旧 `ApprovalEngine` 的 `journalEvents` 被累加保留，导出诊断完整含前后两段记录 | `PT-NET` |
| **T1-F11-01** | F11 | CH-JVM | `MikaRun` 启动传入 `MikaFolderFiles`、`MikaMemoryForRun`、`GuideCatalog`+`SkillDrafter` | 模型可检索已授权 SAF 文件、读入记忆并调用 `memory_save`、提示词含知识指南 | `PT-MIKA` |
| **T1-F11-02** | F11 | CH-JVM | 独立配置 `snapshot.vision` 视觉模型 + 非视觉主模型；屏幕含 0.7s 静止广告按钮 `"跳过"` | `VisionFallback.locate` 介入视觉定位；`PopupDismiss` 过 `DispatchGate` 自动点 `"跳过"` | `PT-MIKA` |
| **T1-F11-03** | F11 | CH-JVM | 模型调用 `phone_set_alarm` / `phone_share_text` 并随后 `AlarmReadbackPort` 回读 | 闹钟设置成功并回读下一次闹钟时间验证生效；`spawn_agent` 不在暴露的工具列表内 | `PT-MIKA` |
| **T1-F11-04** | F11 | CH-JVM | `MikaRun` 开启 `streamReplies=true` 跑带 `reasoning_content` 模型 | `RunUiEvent.Thought` / `ThoughtBuffer` 实时收到增量推理流，剥离顶层 `Title:` 噪声 | `PT-MIKA` |
| **T1-F11-05** | F11 | CH-JVM | `MikaRun` 正常结束，屏幕含文本 `"订单已签收"`，模型回复引用 `"订单已签收"` | `Grounding.check` 校验通过（不自检）；`RunRecordStore` 完整落盘时间线与截图帧 | `PT-MIKA` |
| **T1-F12-01** | F12 | CH-JVM | `TtsInput("你好", forCall = true)` 播放音频 | 底层 AudioAttributes 为 `USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH`，模式 `MODE_IN_COMMUNICATION` | `PT-VOICE` |
| **T1-F12-02** | F12 | CH-JVM | 通话启动后收到 `MODE_IN_COMMUNICATION` 自身状态变化与 `AUDIOFOCUS_GAIN_TRANSIENT` | `SystemSignals` 不误判为外部来电挂断；外部真来电抢占焦点时正确触发来电回调 | `PT-VOICE` |
| **T1-F12-03** | F12 | CH-JVM | 蓝牙 SCO/BLE 耳机接入通话路由切换 | `CallAudioRoute` 自动切至蓝牙设备并支持在听筒/免提/蓝牙间切换 | `PT-VOICE` |
| **T1-F12-04** | F12 | CH-JVM | `ModelDownloader` 下载并解压合法 `.tar.bz2` 模型（`239,233,841` 字节且 SHA-256 匹配） | 经 `.extracting` 临时目录校验通过后原子重命名为正式模型，进度终态为可用 | `PT-VOICE` |
| **T1-F12-05** | F12 | CH-JVM | `OfflineAsr` 传入 16kHz 有效 `ShortArray` PCM 调用 `transcribe()` 后正常 `close()` | 返回非空转写 `AsrResult` 与耗时毫秒数，`close()` 干净释放句柄 | `PT-VOICE` |
| **T1-F13-01** | F13 | CH-UI | 浅色模式下渲染 `MainActivity` 首页与对话页 | `isNavigationBarContrastEnforced == false` 且 `isStatusBarContrastEnforced == false`，底色 `#EDEFF3` | `PT-UI` |
| **T1-F13-02** | F13 | CH-UI | 浅色模式下采样 `LiquidGlass` 输入框与顶栏圆形导航钮样式 | `Chrome.film`、`Chrome.innerRim`（`0.5.dp` 描边）与 `Chrome.haloRadius`（`12.dp` 柔影）公开属性及浅色 fallback 边框生效 | `PT-UI` |
| **T1-F13-03** | F13 | CH-UI | 检查对话态 `ChatTopBar` 高度与布局 | 折叠为单行紧凑中置胶囊（`28.dp` 头像+名字），总高 `<= 52.dp`，不遮挡列表首屏 | `PT-UI` |
| **T1-F13-04** | F13 | CH-UI | 通过 `NameMenu` 切换形象并在 `AppearancePage` 修改首页头像大小 (`64`/`80`/`96`) | `LookPrefs.look` 即时响应式更新，首页头像尺寸随配置值真实变化 | `PT-UI` |
| **T1-F13-05** | F13 | CH-UI | 系统由浅色切为深色模式 (`ThemeMode.Dark`) | 背景切至 `#05070D`、玻璃膜切至 `0xFF2C2C2E@0.58f` 且不重建 Activity 丢失对话状态 | `PT-UI` |
| **T1-F14-01** | F14 | CH-UI | 渲染含 H1–H3、粗体、无序/有序列表、`- [x]` TaskList、引用块、代码块与 GFM 表格的回复 | `Markdown.kt` 完整渲染所有 GFM 节点（含勾选框），无内容裁切或层级错乱 | `PT-UI` |
| **T1-F14-02** | F14 | CH-UI | 对话流前有 3 条折叠思考行，点击末尾引用气泡跳转 | `jumpToQuote` 在 `shown` 列表精确命中目标气泡下标，无偏位 | `PT-UI` |
| **T1-F14-03** | F14 | CH-UI | 助手流式输出长文本（长度持续增加）且用户未上滑 | `ConversationList` 节流自动平滑贴底跟随新文本 | `PT-UI` |
| **T1-F14-04** | F14 | CH-UI | 长按用户气泡与助手气泡弹出 `BubbleMenu` | 无障碍动作使用本地化资源；用户气泡支持「编辑重发」，助手气泡支持「朗读/存为常用任务」 | `PT-UI` |
| **T1-F14-05** | F14 | CH-UI | `TaskCard` 展开执行第 2 步（第 1 步未核实），随后任务结束或冷启动恢复 | 第 1 步不谎报绿勾；冷启动后完整恢复步骤列表、起止耗时与人话原因（无裸 `no_view`） | `PT-UI` |
| **T1-F14-06** | F14 | CH-UI | R2 正文排版指标（`IosType.body` 与行高）及 `Composer` `+` 菜单外留白/阴影安全区 | `IosType.body >= 16.sp` 且正文行高比例 `>= 1.4f`（`>= 22.4.sp`）；`+` 菜单外留白与阴影边界完全在根节点安全区内，不被裁切为直角灰框 | `PT-UI` |
| **T1-F15-01** | F15 | CH-UI | 在 `Composer` 点击 `+` 打开菜单并切换「思考深度：深度」 | 菜单周围无直角裁切灰框；`ReasoningSettings` 主模型深度同步更新为 `High`/深度 | `PT-UI` |
| **T1-F15-02** | F15 | CH-UI | 运行中开启思考流（单行滚动 / 默认展开 / 精简）并点击思考行 | 单行流实时展示最新推理摘要，运行中随时可点击展开/收起全文；切换 3 档模式 UI 立即匹配 | `PT-UI` |
| **T1-F15-03** | F15 | CH-UI/JVM | 任务运行中在 `Composer` 输入文字，分别选默认「插话 (`Steer`)」与「排到下一件 (`Queue`)」 | 默认 `Steer` 调 `MikaRun.steer` 注入不进重复气泡；选 `Queue` 进 `QueueTray` 不提前渲染气泡流 | `PT-UI` |
| **T1-F15-04** | F15 | CH-UI | 首页点击含 `{收件人}` 槽位胶囊 vs 无槽位胶囊；长按隐藏后点撤销 | 含 `{槽位}` 弹 `TaskFillDialog` 聚焦空槽位；无槽位填 `draft` 弹键盘；隐藏弹 5s 撤销条，`reset()` 全清 | `PT-UI` |
| **T1-F15-05** | F15 | CH-UI | 侧边抽屉搜索关键词、查看运行中会话角标、左滑归档后 5s 内点撤销 | 搜索即时过滤高亮会话；运行中带状态点；归档 5s 内点 `ArchiveUndoBar` 恢复原会话 | `PT-UI` |
| **T1-F16-01** | F16 | CH-UI/JVM | 长按麦克风触发 `VoiceHold` 并上滑至右侧发送区松手 | 浮层实时展示流式转写字，松手后直接发送消息 | `PT-UI` |
| **T1-F16-02** | F16 | CH-UI | 全双工语音通话中点击「收起」/返回键；一轮播报结束 | 通话不被挂断，最小化为顶部动态通话条（可点回展开）；播报结束自动回切 `Listening` | `PT-UI` |
| **T1-F16-03** | F16 | CH-UI/JVM | 打开设置 `MemoryPage`、`RoutinesPage`、`BackupPage`、`VoicePage`、`PlanEditorPage` | 记忆按 App 分组可锁定；路线支持开关；`VoicePage` 读 `ModelHub` Key；`PlanEditorPage` 用 `draft.zone` | `PT-UI` |
| **T1-F16-04** | F16 | CH-UI/JVM | 打开 `RunTimelineSheet` 并执行对话导出 | 按步骤展示对应非涉密缩略图与状态时间线；导出经 `ExportRedactor` 脱敏 | `PT-UI` |
| **T1-F16-05** | F16 | CH-ADB/UI | 系统 `ACTION_SEND` 分享图片/PDF、点击 QS 磁贴、点击 App Shortcuts | `MainActivity` 正确接收附件预填输入区并按路由直达目标页面 | `PT-UI` / `DEV-S6` |
| **T1-F17-01** | F17 | CH-UI/JVM | 检查 `MascotClip` 渲染通道与 `HomeBackdrop` 对话态图元绘制 | `MascotClip` 走 `SurfaceTexture`/`AndroidExternalSurface`；对话态 settled 后跳过绘制 `LightMesh.home` | `PT-UI` |
| **T1-F17-02** | F17 | CH-JVM/UI | 运行中观察 `TaskCard` / `VdPages` 秒表刷新范围 | 仅 `ElapsedClock` 叶子组件每秒重组，父卡片步骤列表不发生每秒全量重组 | `PT-UI` |
| **T1-F17-03** | F17 | CH-ADB/Shell | 对 `appui/src/main/java` 执行 `bash loop/tools/motion-audit.sh` | 退出码为 `0`（`motion-audit: passed`），零未标注 `// ambient` / `// clock` 的手写时长 | `GATE-OFF` |
| **T1-F17-04** | F17 | CH-ADB/Shell | 检查 `appui/build.gradle.kts`、`assets/mascot/` 体积与 `NOTICE` 文件 | Release APK 瘦身（无冗余 `.mp4`）；`NOTICE` 含 Mika/PhoneGo/Poki 声明；保留 `dev.pocketagent.appui.proto` | `GATE-OFF` / `PT-UI` |
| **T1-F17-05** | F17 | CH-ADB | 执行 `adb install -r` 覆盖安装并验证数据保留与 `M0cService` | 安装成功（无签名冲突），原配对/配置/历史会话保留，重绑 `M0cService` 成功 | `DEV-S1` |

---

## 5. Tier 2：Boundary & Corner Cases（全量 87 条：`T2-F01-01` ~ `T2-F17-05` + `T2-F04-06`, `T2-F09-06`）

| Case ID | Feature | 通道 | 边界 / 极端 / 异常输入 | 不透明盒预期优雅行为 | 落盘载体 |
| :--- | :---: | :---: | :--- | :--- | :--- |
| **T2-F01-01** | F1 | CH-JVM | `titlePresent=false` + 完整合法 `HOST_NAVIGATION` proof + 匹配 Frame | `assess()` 必须返回 `REFUSE`，`strongRoute()` 返回 `null` | `PT-LEDGER` |
| **T2-F01-02** | F1 | CH-JVM | `binding` 与 `currentFrame` 均为 `windowId=-1, pkg=""`（无前景窗） | `assess()` 返回 `REFUSE`，严禁“两个未知等于匹配” | `PT-LEDGER` |
| **T2-F01-03** | F1 | CH-JVM | `WeChatIdentitySource.OCR` / `MODEL_TEXT` / `TITLE_ONLY` 携带非空账号与 Key | `assess()` 最多返回 `WEAK`，`strongRoute()` 返回 `null` | `PT-LEDGER` |
| **T2-F01-04** | F1 | CH-JVM | `candidates = setOf("k1", "k2")`（同名联系人/同名群碰撞） | `assess()` 返回 `AMBIGUOUS`，禁止选择任一候选发送 | `PT-LEDGER` |
| **T2-F01-05** | F1 | CH-JVM | 跨屏 (`displayId 0 vs 3`)、跨租赁 (`leaseId` 不同)、跨包名 (`com.example`) 复用同一 proof | `assess()` 全部返回 `REFUSE`，历史 `wechat-title:` 记录不自动升级 | `PT-LEDGER` |
| **T2-F02-01** | F2 | CH-JVM | `SendLedger` 存在损坏记录 `bodyKey = ""` 且处于阻塞态，尝试发送新消息 `body="你好"` | 不发生全局死锁，新消息 `beginDispatch` 返回 `Recorded` | `PT-LEDGER` |
| **T2-F02-02** | F2 | CH-JVM | Keystore 失效导致 `recoverySnapshot()` 返回 `null` 时解锁未确认发送 | 未通过主人生物认证前拒绝解锁；认证通过后允许强制归档解除旧锁 | `PT-LEDGER` |
| **T2-F02-03** | F2 | CH-JVM | `label = null` 非敏感图标按钮 / `EDIT_TEXT` 密码框 (`SENSITIVE_FIELD`) 点击或输入 | 非敏感按钮不再一律 `effect_unobservable`；`SENSITIVE_FIELD` 绝对拒绝 `reject("sensitive_field")` | `PT-CORE` |
| **T2-F02-04** | F2 | CH-JVM | 账本包含超过 30 天（31 天前）的已确认历史记录 | 触发滚动归档清理，不无限膨胀也不影响近期未确认拦截 | `PT-LEDGER` |
| **T2-F02-05** | F2 | CH-JVM | 审批生效期间目标窗口突变为黑名单 App（如支付宝 `com.eg.android.AlipayGphone`） | 在执行前复核阶段立即 `DENIED` (`blocked_app`)，绝不物理注入点击 | `PT-CORE` |
| **T2-F03-01** | F3 | CH-JVM | `com.android.mms` 发送后正文框消失，界面仅剩顶部号码 `EDIT_TEXT` | `withEvidence` 将收件人框转 `TEXT`，`body(obs)` 返回 `null`，防误将号码当作空正文 | `PT-CORE` |
| **T2-F03-02** | F3 | CH-JVM | 对已调用过 `withEvidence`（含 `sms:recipient`）的 `Observation` 幂等重复调用 | 直接原样返回不重复追加元素 | `PT-CORE` |
| **T2-F03-03** | F3 | CH-JVM | 收件人号码包含空格/括号/横杠/国际前缀 `"+86 138-0013-8000"` | `recipientRoute` 正确归一化提取手机号构造 `conv:sms:` 路由 | `PT-CORE` |
| **T2-F03-04** | F3 | CH-JVM | 默认短信为空字符串 `""` 或未知包名 `"com.unknown.app"` | `isSms()` 返回 `false`，不误注短信证据 | `PT-CORE` |
| **T2-F03-05** | F3 | CH-JVM | 收件人无数字号码（纯联系人中文名 `"张三"`） | 回退为折叠/归一化联系人名称路由，不崩溃不返回空路由 | `PT-CORE` |
| **T2-F04-01** | F4 | CH-JVM | 主屏微信像素发送时屏幕出现悬浮遮挡窗口或未完成生物认证 | `DispatchGate` 严禁放行 `approvedPixelSend`，直接拒绝 | `PT-WC` |
| **T2-F04-02** | F4 | CH-JVM | 微信 0 节点右侧长气泡与左侧对方回复气泡在 Y 轴交错，且含全半角空格差异 | 仅聚类 `right >= 0.78 * width` 紧凑行，不混入左气泡；空白归一化后比对准确 | `PT-WC` |
| **T2-F04-03** | F4 | CH-JVM | 微信聊天框出现包含 `"微信号：wxid_fake"` 的聊天文本气泡 | W2/W3 仅认 `HOST_NAVIGATION`/`HOST_TREE`，气泡文本严格判 `WEAK` 不升级强身份 | `PT-WC` |
| **T2-F04-04** | F4 | CH-JVM | `clearText` 面对超长 500 字草稿的 0 节点输入框 | 退格/全选剪切序列完整清空且不触发死循环 | `PT-WC` |
| **T2-F04-05** | F4 | CH-JVM | W3 `WeChatConversation.read` 传入错帧 `frame`（窗口刚切换） | 返回 `Unreadable` / `REFUSE` 绝不在旧帧身份下执行发送 | `PT-WC` |
| **T2-F04-06** | F4 | CH-JVM | 微信 8.0.80 深色模式（`#191919` 背景 vs `#242424` 输入框）且弹出软键盘（`imeTop = 1650`） | `WeChatComposerBox.detect` 在 `bgLuma < 128` 仍精确命中亮度差 `>= 5` 的输入框，且位置严格位于 `imeTop` 上方不越界 | `PT-WC` |
| **T2-F05-01** | F5 | CH-JVM | 配对弹窗出现但无障碍服务未启用 | 自动读码不运行，平滑降级至通知栏 `RemoteInput` 输码路径 | `PT-LIB` |
| **T2-F05-02** | F5 | CH-JVM | 配对窗口超过 5 分钟有效期后，系统设置弹出无关 6 位数字验证码弹窗 | 过期后停止监听读码，不误抓取其他 App/系统 6 位数字 | `PT-LIB` |
| **T2-F05-03** | F5 | CH-JVM | 用户拒绝 `RepairConsent` / `WirelessDebuggingConsent` | 即使有 shell 也不执行 `pm grant` 或自动开 `adb_wifi_enabled` | `PT-LIB` |
| **T2-F05-04** | F5 | CH-JVM | 在未信任 Wi-Fi 下开启 `adb_wifi_enabled=1`，3s `SETTLE_MS` 回读发现被系统重置为 `0` | 停止继续尝试自启，防止无限弹出系统授权框 | `PT-LIB` |
| **T2-F05-05** | F5 | CH-JVM | 提取配对码 `"482910"` 全过程抓取所有日志输出接口 | 任何日志/崩溃/诊断文本中检索 `"482910"` 结果为 0 命中 | `PT-LIB` |
| **T2-F06-01** | F6 | CH-JVM | `window.root == null` 且无 `AccessibilityWindowInfo` 边界（显示器彻底无窗口） | 经过冷启动等待上限后返回合法空观察并标记不可观测，不伪造窗口 | `PT-LIB` |
| **T2-F06-02** | F6 | CH-JVM | 敏感窗本身属于 `AppBlocklist`（如银行 App）且 `root == null` | 保留阻断判定，严禁对黑名单应用放行截图与 OCR | `PT-LIB` |
| **T2-F06-03** | F6 | CH-JVM | `wlan0` 无可用 IPv4 或所有端口关闭时执行 `NioPortScanner` | 快速安全超时结束返回 `null`，不泄漏 Selector/SocketChannel 句柄 | `PT-PORT` |
| **T2-F06-04** | F6 | CH-JVM | 双频 Wi-Fi 断开且 `cm.allNetworks` 中无任何活跃 `TRANSPORT_WIFI` | `onLost` 正常清理 `shellTransport` 并更新连接状态为未连接 | `PT-LIB` |
| **T2-F06-05** | F6 | CH-JVM | `OrphanReaper` 清理顽固进程且 `/data/local/tmp` 存在多个历史 `pa-launch-*.jar` | `pkill -9` 后等 `100ms` 校验存活；旧版 jar 被清理仅留当前 hash 版本 | `PT-LIB` |
| **T2-F07-01** | F7 | CH-JVM | 截屏 PNG 尺寸恰好 `3.1MB`（超过 3MB 内联阈值） | 自动切 JPEG (q=85) 压缩返回有效 `frameb64`（<3MB），零 `below_floor` `stat` 超时 | `PT-LIB` |
| **T2-F07-02** | F7 | CH-JVM | 目标 App 逃逸到主屏，但检测到用户正在前台亲自操作该 App | 尊重用户前台占用，放弃 `movetask` 强拉，转为通知/交还提示 | `PT-LIB` |
| **T2-F07-03** | F7 | CH-JVM | 人工接管期间打开的支付/登录子页面自动 `finish()` 销毁 | 不抛出 `MoveBackFailed` 死锁卡片，自动迁回原主应用栈继续任务 | `PT-LIB` |
| **T2-F07-04** | F7 | CH-JVM | Android 17 `DisplayAwake` 反射 `displayGroupId` 抛出 `NoSuchFieldException` | 回退 `getDeclaredField` 与签名遍历；若仍失败发 `NOTE awake_failed` 诊断不崩溃进程 | `PT-LIB` |
| **T2-F07-05** | F7 | CH-JVM | `Audio.kt` 收到 `adbd CLSE` `exitCode == null` 且 `stderr` 为空 | 不判静音失败，触发 `readMode` 回读以实际音量模式为准 | `PT-LIB` |
| **T2-F08-01** | F8 | CH-JVM | 目标坐标恰好落在悬浮胶囊自身矩形区域内 | `DispatchGate.isOwnUi` 强制拒止点击注入，防自点循环 | `PT-LIB` |
| **T2-F08-02** | F8 | CH-JVM | 在银行黑名单 App 或 `FLAG_SECURE` 页面双击悬浮胶囊请求截屏 | 触发敏感窗保护拒止发图并提示原因，不写入黑名单截图 | `PT-LIB` |
| **T2-F08-03** | F8 | CH-UI | 全屏视频/横屏游戏场景下胶囊位置边界检测 | 自动贴边半隐避让，不遮挡中心交互区域 | `PT-LIB` |
| **T2-F08-04** | F8 | CH-UI | 运行态进入 `needsYou` 时观察悬浮胶囊/`FloatingLive` 表现 | 不瞬间消失，平滑切为琥珀色等待/接管主按钮态 | `PT-LIB` |
| **T2-F08-05** | F8 | CH-JVM | 快速连续两次点击胶囊「处理好了」/「停止」 | 回调幂等去重，不重复触发会话状态跃迁 | `PT-LIB` |
| **T2-F09-01** | F9 | CH-HTTP | `MockWebServer` 建连后超 TTFB 阈值不发任何响应体字节 | 超时中断释放连接池并触发重连/报错，不挂起 282s | `PT-NET` |
| **T2-F09-02** | F9 | CH-HTTP | `MockWebServer` 周期发 `: keep-alive\n\n`（或空 `choices:[]`）无实质文本 | 心跳包不被计入有效首包或重置 stall watchdog，到阈值照常熔断重连 | `PT-NET` |
| **T2-F09-03** | F9 | CH-HTTP | 收到首字节内容后连接半开静音断开超 chunk stall 阈值 | 触发 chunk stall 熔断、`connectionPool.evictAll()`，避免盲目重放已扣费流 | `PT-NET` |
| **T2-F09-04** | F9 | CH-HTTP | `MockWebServer` 返回 `302 Found` 指向第三方或 `400` 不支持 `reasoning_effort` | 302 严禁跟随重定向（防泄露 `Authorization`）；400 自动无 `reasoning_effort` 重试并记住 | `PT-NET` |
| **T2-F09-05** | F9 | CH-HTTP | 调用中用户触发 `cancel()` 恰逢半开阻塞读 | `PendingTurn.cancel()` 立即取消 OkHttp `Call` 并中断工作线程，`await()` 抛 `LlmError.Cancelled` | `PT-NET` |
| **T2-F09-06** | F9 | CH-HTTP | `EngineSession`（`EngineChoice.Mika`）在代理弱网下首响应发半开心跳后静默挂起，**全程不调用 `steer`** | `OkHttpChatClient` 在配置 `idleTimeoutMs` 触发熔断并自动重连第 2 次，`stallStates` 发射慢速/重连状态且最终落盘完整回复 | `PT-NET` |
| **T2-F10-01** | F10 | CH-JVM | 用户发送空白字符串 `"   \n "` | 输入网关拒止或静默忽略，不启动 `MikaRun` 也不发起无效 LLM 请求 | `PT-NET` |
| **T2-F10-02** | F10 | CH-JVM | 用户发送请求直接要求打开黑名单 App（如 `"打开工商银行"`） | `AgentLoop` 调用 `phone_launch_app` 被 `AppBlocklist` 拦截拒止，不建虚拟屏不绕过 | `PT-NET` |
| **T2-F10-03** | F10 | CH-JVM | 正在运行任务时并发调用 `restore(oldRows)` 切换历史会话 | `AgentSession.restore` 返回 `false`，保持当前运行任务不被覆盖 | `PT-NET` |
| **T2-F10-04** | F10 | CH-JVM | 无无线调试且无障碍异常条件下触发 `EngineSession` 启动并取消 | `releaseDisplayRegardlessOfCancellation` 在 `NonCancellable` + `3s` 超时内安全退出 | `PT-NET` |
| **T2-F10-05** | F10 | CH-JVM | 超长多轮（>20 步）工具调用 + 超长观察文本 | 在预算 `MikaTaskBudget` 内收敛结束并输出完整 `mika-start`~`mika-end` 耗时拆解 | `PT-NET` |
| **T2-F11-01** | F11 | CH-JVM | 仅配置纯文本主模型（`vision=false`）且 `snapshot.vision=null` 时遇看图弹窗 | 优雅降级或不崩溃，提示缺少视觉能力，不向纯文本接口硬塞 `Part.Image` 报 400 | `PT-MIKA` |
| **T2-F11-02** | F11 | CH-JVM | 屏幕持续出现 3 个以上广告关闭按钮（超过单次运行上限 2 次） | `PopupDismiss` 最多自动执行 2 次即停止自动关窗，防止误循环点击 | `PT-MIKA` |
| **T2-F11-03** | F11 | CH-JVM | `steer(id, "停下别点")` 恰在 `DispatchGate` 已进物理提交临界区时到达 | 不打断正在提交的原子动作，待该物理事件落定后下一轮观察注入纠偏 | `PT-MIKA` |
| **T2-F11-04** | F11 | CH-JVM | 模型试图访问未授权目录的 SAF 文件，或调用已禁用的 `spawn_agent` | 未授权 SAF 路径读写直接拒止/弹授权审批；`spawn_agent` 不在可用工具集内被拒 | `PT-MIKA` |
| **T2-F11-05** | F11 | CH-JVM | `Grounding` 校验时模型编造屏幕上不存在的金额 `"实付 1.00 元"` | `Grounding.check` 标出未在 `observedScreenTexts` 出现的声明，不放行虚假已核实态 | `PT-MIKA` |
| **T2-F12-01** | F12 | CH-JVM | 并发多协程同时调用 `OfflineAsr.transcribe(pcm)` 与 `OfflineAsr.close()` | `calls.withLock` 保证当前 `recognize` 完成后释放，零 UAF 崩溃；后续抛 `ModelMissing` 或取消 | `PT-VOICE` |
| **T2-F12-02** | F12 | CH-JVM | 模型文件长度少 1 字节 (`239,233,840`)，或压缩包含 `../evil` 路径穿越 | `ModelDownloader` 校验失败删除 `.extracting` 并抛 `ModelDownloadException`，不污染正式目录 | `PT-VOICE` |
| **T2-F12-03** | F12 | CH-JVM | 两路协程并发触发 `ModelDownloader` 下载同一目标目录 | 进程级 `Mutex` 串行化/去重保护 `.part` 文件不互相踩坏 | `PT-VOICE` |
| **T2-F12-04** | F12 | CH-JVM | 降级至无电平输出 `SystemTts` 且处于免提外放状态 | `BargeIn` 自动停用能量打断（防止 0 电平或回声自我打断），保留按钮/耳机打断 | `PT-VOICE` |
| **T2-F12-05** | F12 | CH-JVM | `OfflineAsr.transcribe(ShortArray(0))` 空音频输入 | 立即返回空文本 `AsrResult("", Offline, 0)`，不触发 JNI 异常 | `PT-VOICE` |
| **T2-F13-01** | F13 | CH-UI | 系统字体缩放调至 `2.0x` + 浅色模式检测 `LiquidGlass` 顶栏与输入栏 | 控件描边与背景分离清晰，文字与图标无溢出/裁切 | `PT-UI` |
| **T2-F13-02** | F13 | CH-UI | 快速连续切换 `ThemeMode.Light -> Dark -> System` | 底色、玻璃膜与系统栏图标样式实时同步，无 Activity 重建闪烁 | `PT-UI` |
| **T2-F13-03** | F13 | CH-UI | 全面屏手势导航条区域（`y = 2737..2800`）像素采样 | 在浅色/深色模式下均保持透明贯通（无 63px 纯白遮挡条） | `PT-UI` / `DEV-S2` |
| **T2-F13-04** | F13 | CH-UI | 横屏或小屏（窄宽）下观察紧凑中置胶囊 `ChatTopBar` | 名字过长时单行省略号截断，不挤压左右圆形导航按钮 | `PT-UI` |
| **T2-F13-05** | F13 | CH-UI | 无障碍语义扫描顶栏按钮与名称胶囊 | 均具备合法可访问标签与 `>= 48dp` 触控边界 | `PT-UI` |
| **T2-F14-01** | F14 | CH-UI | 超长单段 Markdown（10,000 字符 + 20 列超宽表格 + 嵌套代码块） | 宽表格支持水平滚动、渐变边缘色与气泡背景一致不露方色块、不 OOM/ANR | `PT-UI` |
| **T2-F14-02** | F14 | CH-UI | 流式吐字期间用户手动向上滑动列表查看历史 | 自动跟滚立即让位停止抢滚，不把用户强行拉回底部 | `PT-UI` |
| **T2-F14-03** | F14 | CH-UI | 引用的原消息已被删除或不在 `shown` 中 | `jumpToQuote` 安全返回不越界崩溃 | `PT-UI` |
| **T2-F14-04** | F14 | CH-UI | 列表正在惯性滚动时触发长按弹出 `BubbleMenu` | `MenuScrim` 挖孔实时读取 `LayoutCoordinates` 坐标，挖孔与气泡零错位 | `PT-UI` |
| **T2-F14-05** | F14 | CH-UI | 空对话列表或仅含纯思考占位行 | `shown` 正确过滤空思考占位，不出现空白死区或点击索引错误 | `PT-UI` |
| **T2-F15-01** | F15 | CH-UI | `HoldToAllowButton` 按住到 `0.7s` 触发指纹弹窗抢走窗口焦点（不发 `ACTION_UP`） | `fill.snapTo(0f)` 立即归零，弹窗关闭后按钮恢复可重新按压，不卡死满格态 | `PT-UI` |
| **T2-F15-02** | F15 | CH-UI | 2x 大字号下快捷词条列表与单行 `Composer` | 胶囊高度自适应不压字、保持 48dp 触控区；`Composer` 单行左右按钮垂直居中 | `PT-UI` |
| **T2-F15-03** | F15 | CH-UI | `RisingSheet` 正在下滑退场（`!visible && p.value > 0f`）时点击底层对话气泡位置 | `PointerEventPass.Initial` 拦截退场期触摸，防止误触底层对话 | `PT-UI` |
| **T2-F15-04** | F15 | CH-UI | `TaskFillDialog` 含 3 个 `{槽位}` 留空 1 个点确认；或队列条目撤回 | 未填满槽位阻止提交并聚焦空槽位；队列撤回后彻底移除且未在气泡流残留 | `PT-UI` |
| **T2-F15-05** | F15 | CH-UI | `Drawer` 搜索不存在关键词；尝试删除正在运行中的会话 | 搜索显示空态引导不崩溃；删除运行中会话必须弹 `ConfirmCard` 强确认 | `PT-UI` |
| **T2-F16-01** | F16 | CH-UI/JVM | `VoiceHold` 长按后上滑至左侧取消区松手；或超短按（<150ms）即松手 | 左滑丢弃音频不发送不填框；极短按不触发无效录音报错弹窗 | `PT-UI` |
| **T2-F16-02** | F16 | CH-JVM | `PlanEditorPage` 设备时区 `UTC-8` 而任务 `draft.zone` 为 `Asia/Shanghai` 跨日时间 | 严格按 `draft.zone` 解析日程，不出现日期偏移 1 天 | `PT-UI` |
| **T2-F16-03** | F16 | CH-JVM | `MemoryPage` 用户锁定记忆后，模型在后续任务调用 `memory_edit` / `memory_delete` | 后端 `MemoryStore` 硬拒绝改写/删除，保持用户锁定内容不变 | `PT-UI` / `PT-MIKA` |
| **T2-F16-04** | F16 | CH-JVM | `RoutinesPage` 路线回放连续失败 2 次；锁屏下收到 App Shortcut 敏感外发 | 路线自动标记 Stale 并停用自动回放；锁屏下拒收 Shortcut 直接外发 | `PT-UI` |
| **T2-F16-05** | F16 | CH-JVM | `BackupPage` 跨设备导入含加密凭据的备份文件 | 要求强确认，用目标设备新 KeyStore 重加密，且强制排除无线调试私钥 | `PT-UI` |
| **T2-F17-01** | F17 | CH-UI/JVM | `Composer` `flowingEdge` 处于 `EdgeLight.Off` 时检查帧回调 | 彻底销毁 `ShaderBrush` `withFrameNanos` 监听，空闲态 0 帧回调耗电 | `PT-UI` |
| **T2-F17-02** | F17 | CH-UI | 高频刷新计时器 (`1s`) 下对比复杂 10 步任务卡的重组次数 | 仅 `ElapsedClock` 重组计数递增，步骤子项重组次数保持为 0 | `PT-UI` |
| **T2-F17-03** | F17 | CH-ADB/Shell | 存在未标注 `// ambient` / `// clock` 的 `tween(300)` 时执行 `motion-audit.sh` | 脚本返回非 0 退出码并精确报错行号（验证门禁有效） | `GATE-OFF` |
| **T2-F17-04** | F17 | CH-ADB/Shell | 使用 `-Pmiodo.unseeded` 编译 Release APK 并扫描 APK 内容与字符串 | 不含预置账号密码字符串、无 `ThreadsDrawer.swift` 与 Poki 品牌资源 | `GATE-OFF` |
| **T2-F17-05** | F17 | CH-ADB | `adb install -r` 安装后检查 `enabled_accessibility_services` 并执行重绑 | 重绑脚本通过 `"" -> target` 刷新后回读确认 `M0cService` 与 `accessibility_enabled=1` | `DEV-S1` |

---

## 6. Tier 3：Cross-Feature Combinations（全量 18 条：`T3-01` ~ `T3-18`）

| Case ID | 组合特性 | 通道 | 场景与交互描述 | 不透明盒组合判据 | 落盘载体 |
| :--- | :--- | :---: | :--- | :--- | :--- |
| **T3-01** | F9 + F11 + F15 | CH-HTTP + CH-UI | **深度思考 + SSE 断流重连 + `Steer`**：`+` 菜单选「深度」，MockWebServer 输出 2 条 `reasoning_content` 后挂起超阈值，用户发 `Steer` 插话 | `ReasoningSettings` 带 `high`；`Thinking` 滚显前 2 条；熔断清连接池重连；下一轮携带 `Steer` 指令 | `PT-NET` / `PT-UI` |
| **T3-02** | F2 + F3 + F4 | CH-JVM | **vivo 短信 + 通用敏感审批 + W3 微信身份隔离**：同会话处理 `com.android.mms` 短信草拟与微信同名联系人/群发送 | 短信通过 `forPackage("com.android.mms")` 解析；微信 W2/W3 区分同名联系人与群、碰撞拒发；通用按钮不误报 `effect_unobservable` | `PT-WC` / `PT-CORE` |
| **T3-03** | F7 + F8 + F16 | CH-JVM + CH-UI | **虚拟屏分身 + 接管放音/交还静音 + 统一无障碍胶囊**：虚拟屏拉起分身 (`userId=999`)，接管后点无障碍胶囊「我处理好了」交还 | `ILauncherApps` 拉起 `userId=999`；接管恢复声音，通过 `OverlayHost` 原地交还后恢复静音并重读屏幕 | `PT-LIB` / `PT-UI` / `DEV-S4` |
| **T3-04** | F10 + F11 + F14 | CH-HTTP + CH-UI | **单入口提速 + 9 端口 + 长回复 Markdown/TaskList 渲染**：闲聊与查知识混合流式返回带表格/TaskList 的结果 | 闲聊 1 轮直出不走 `LlmPlanner`；开屏广告关 1 次；`Grounding` 通过；流式跟滚渲染完整表格与 `- [x]` 且无双流光 | `PT-NET` / `PT-UI` |
| **T3-05** | F5 + F6 + F16 | CH-JVM + CH-UI | **无障碍读码自愈 + Wi-Fi 漫游 + `VdPages`/`CarePage` 联动**：在 `CarePage` 开启自愈授权进 `VdPages` 配对，期间 Wi-Fi 切换 | `PairingCodeReader` 自动读 6 位码秒配且日志零泄露；`onLost` 保活 `shellTransport`；进程内写回 `WRITE_SECURE_SETTINGS` | `PT-LIB` / `PT-UI` |
| **T3-06** | F6 + F7 + F2 | CH-JVM | **敏感页 `root==null` OCR + 黑名单保护 + 虚拟屏**：虚拟屏依次进入系统设置 Wi-Fi 页（`root==null`）与支付宝 (`AlipayGphone`) | Wi-Fi 页保留边界放行 OCR 不误杀；进入支付宝瞬间触发 `blocked_app` 拒止与禁截屏 | `PT-MIKA` / `PT-LIB` / `PT-CORE` |
| **T3-07** | F12 + F15 + F16 | CH-UI + CH-JVM | **全双工通话最小化 + 蓝牙 SCO + `VoiceHold` 长按插话**：通话最小化为顶条，期间按住麦克风上滑 `Steer` 或切蓝牙路由 | 遵循 `MicOwner` 互斥不冲突；通话切至 `MODE_IN_COMMUNICATION` + SCO；最小化条保持可点开恢复 | `PT-VOICE` / `PT-UI` |
| **T3-08** | F11 + F14 + F15 | CH-UI + CH-JVM | **失败中断 + `HoldToAllow` 焦点保护 + `TaskCard` 续做 + 时间线回放**：生物认证抢焦点，后续步骤失败后点「从检查点继续」 | `HoldToAllow` 归零不卡态；失败卡片保留非敏感截屏并可打开 `RunTimelineSheet`；点击续做调用 `resumeRun` | `PT-MIKA` / `PT-UI` |
| **T3-09** | F13 + F14 + F17 | CH-UI | **去白条/浅色玻璃 + 长对话 Markdown + 120Hz `ElapsedClock`/`MascotClip`**：浅色模式下含长代码块与计时刷新的任务卡滚动 | 顶/底无白条，输入框/导航钮描边清晰；仅 `ElapsedClock` 每秒重组，长对话滚动帧耗时达标 | `PT-UI` / `DEV-S2` |
| **T3-10** | F1 + F4 + F11 | CH-JVM | **W1–W3 全链路与 `Grounding` + `SendLedger`**：微信强身份发送后核对 `SendEvidence` 多行气泡聚类与 `SendLedger` 落盘 | 强路由 `wechat-id:v1:` 写入账本；右对齐多行气泡匹配 `Sent` 后清理 recovery snapshot；`bodyKey.isEmpty()` 保护生效 | `PT-WC` / `PT-MIKA` |
| **T3-11** | F11 + F16 + F2 | CH-JVM + CH-UI | **系统分享 PDF + `MikaFolderFiles` SAF 写入审批 + `FoldersPage` 撤销授权**：分享文字版 PDF 并保存到授权文件夹 | 原生 PDF 走快速文本流提取；写文件经 `ApprovalEngine` 弹 `ConfirmCard`；撤销授权走 `ConfirmCard` 防误删 | `PT-MIKA` / `PT-UI` |
| **T3-12** | F11 + F16 + F10 | CH-JVM + CH-UI | **用户锁定记忆 + 模型尝试覆盖**：在 `MemoryPage` 锁定偏好后发起任务触发 `memory_edit` | 模型读取正常生效，但写回被 `MemoryStore` 硬拒，保留用户锁定原值 | `PT-MIKA` / `PT-UI` |
| **T3-13** | F11 + F16 + F15 | CH-JVM + CH-UI | **快捷词条 `{槽位}` 填参启动 + 常用路线回放 + 连续失败 Stale 停用**：通过槽位词条触发路线回放并模拟 2 次失败 | 第 1 次失败记录计数，第 2 次失败自动标 Stale 并停用自动回放，UI 同步反映状态 | `PT-MIKA` / `PT-UI` |
| **T3-14** | F7 + F8 + F16 | CH-JVM + CH-UI | **超 3MB 电商长图文虚拟屏截图 -> 胶囊小画面展示 -> 时间线落盘核验** | `Main.java` 转 JPEG q=85 内联返回，`OverlayHost` 缩略图与 `RunTimelineSheet` 均正常解码渲染 | `PT-LIB` / `PT-UI` |
| **T3-15** | F12 + F16 | CH-JVM + CH-UI | **配置 DeepSeek Key 后 `VoicePage` 切换云端/离线 ASR + 原子下载 SenseVoice** | `VoicePage` 从 `ModelHub` 读取有效 DeepSeek Key；离线下载原子校验 `MODEL_BYTES` 后切换 `OfflineAsr` 成功 | `PT-VOICE` / `PT-UI` |
| **T3-16** | F13 + F15 + F16 | CH-UI + CH-ADB | **App 已在后台时通过 `am start --es page` / QS 磁贴 / Shortcut 热启动直达子页** | `onNewIntent` 精准路由目标页面（`settings`/`model`/`folders`/`drawer`）并展示三级 `Readiness` | `PT-UI` / `DEV-S6` |
| **T3-17** | F10 + F2 + F16 | CH-JVM | **跨 App 引擎重建后日志导出 + 全量加密备份导入** | 诊断导出保留引擎切换前后全量 `JournalEvent` 且经 `ExportRedactor` 脱敏；备份导入强确认并排除无线私钥 | `PT-NET` / `PT-UI` |
| **T3-18** | F15 + F14 + F11 | CH-UI + CH-JVM | **长按气泡存为快捷句 + 抽屉搜索命中高亮 + 导出 MD/JSON 对话** | 气泡快捷存句同步首页推荐；抽屉搜索命中该会话；导出文档含完整步骤摘要且无敏感凭据泄露 | `PT-UI` / `PT-MIKA` |

---

## 7. Tier 4：Real-World Application Scenarios（全量 11 条：`T4-01` ~ `T4-11`）

> 真机目标设备：`vivo X200 Pro`（`10AF3N0RRS003MT`，`1260x2800` @ `560dpi` / `120Hz`），全部真机场景严格执行零 `pm clear`、零 `uiautomator dump`、零真实外发消息/拨号。

| Case ID | 覆盖主题 | 覆盖特性 | 执行模式与命令/通道 | 端到端剧本流程 | 验收判据（Artifact & Metrics） | 落盘载体 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **T4-01** | **离线全量构建、单测与静态合规/瘦身门禁** | F1–F17, R4 | `./gradlew test assembleRelease -Pmiodo.unseeded --offline` + `motion-audit.sh` + 静态扫描 | 1. 激活全部 E2E 后跑全量离线单测与 Release 构建；<br>2. 跑 `motion-audit.sh`；<br>3. 检查 APK 体积、`assets/mascot/`、`NOTICE` 及禁项扫描 | 六模块单测全部 PASS；APK 体积明显瘦身；`motion-audit` 返回 0；禁项（`ThreadsDrawer.swift`/Poki 素材/受禁密钥）0 命中 | `GATE-OFF` + 全部 `PT-*` |
| **T4-02** | **真机无损 `adb install -r`、`M0cService` 重绑与状态保留** | F5, F16, F17, R4 | `DEV-S1` (`S1-install-selfheal`, `vivo-auto-record.sh --install ... --page settings`) | 1. 安装前记录配对与会话数；<br>2. `--install` 执行 `adb install -r` 并 `rebind_a11y`；<br>3. 打开 `settings` 截屏核验 | `install.log` 显示 `Success`；`chk_install.py` 确认 `M0cService` 在 `Bound services` 且 `Crashed services:{}`；原配对/模型配置/会话保留 | `DEV-S1` |
| **T4-03** | **首页/抽屉/设置走查与顶/底白条消除 + 浅色玻璃对比度核验** | F13, F15, R2 | `DEV-S2` (`S2-ui-visual-120hz`, `--page home` + 抽屉/设置/+ 菜单点按) | 1. 浅色模式走查首页、抽屉、设置页与 `+` 菜单；<br>2. 采集 `before/after.png` 与 `contact-sheet.jpg` | 屏幕顶部无多余白层、底部 `y=2737..2800` 无 63px 白条；浅色玻璃输入框/圆钮边界清晰；快捷胶囊柔顺渐隐 | `DEV-S2` |
| **T4-04** | **120Hz `dumpsys gfxinfo` 高频滚动流畅度实测** | F17, R2 | `DEV-S2` (`S2-ui-visual-120hz`, `--swipe 630,2200,630,700,250` ×3) | 1. 在首页/长对话/设置长列表执行高频滑动；<br>2. 运行 `chk_gfx.py` 解析 `gfxinfo.txt` | `totalFrames >= 100`；`Janky frames < 0.5%`；`p95 <= 12ms` | `DEV-S2` |
| **T4-05** | **长文 / Markdown / 代码块 / 表格 / TaskList 渲染与引用跳转** | F10, F14, R2 | `PT-UI` (`CH-UI`) + `DEV-S2` / 只读纯文本对话 | 1. 触发含 H1–H3/粗体/列表/`- [x]`/引用/长代码块/宽表格纯文本回答；<br>2. 验证跟滚、引用跳转与 `BubbleMenu` | `contact-sheet.jpg` 字号行高层次清晰、无裁切重叠、宽表格无边缘色块；单入口 1 轮直出 | `PT-UI` + `DEV-S2` |
| **T4-06** | **`+` 菜单阴影、真实思考深度联动与实时思考流核验** | F11, F15, R2 | `PT-UI` + `DEV-S2` / `+` 菜单与思考流走查 | 1. 点击 `+` 展开菜单截屏；<br>2. 切思考深度为「深度」发送推理问题；<br>3. 运行中点击思考行展开全文 | `contact-sheet.jpg` 确认 `+` 菜单无直角灰框；单行思考流运行中可点开；`ReasoningSettings` 参数真实生效 | `PT-UI` + `DEV-S2` |
| **T4-07** | **只读跨应用任务耗时拆解与防卡死验证** | F6, F9, F10, F11, R1 | `DEV-S3` (`S3-readonly-task-speed`, `--prompt "打开系统设置看看当前 Android 版本号" --tap-send X Y --wait-end --duration 120`) | 1. 只读跨应用指令热填并两参 `--tap-send` 发送；<br>2. 采集 `vivo-watch.sh` 日志直至 `mika-end` | 远低于 405s 基线，无 282s 挂起；`chk_diag.py` 核验 `mika-start`~`mika-end` 分段耗时、`finalState == "Done"` 与 `Grounding` | `DEV-S3` |
| **T4-08** | **虚拟屏启动、防逃逸与人工接管/交还声音闭环** | F7, F16, R3 | `DEV-S4` (`S4-vd-capsule-takeover`, `--prompt "在虚拟屏打开设置并停留" --tap-send X Y --wait-end --duration 90`) + `PT-LIB` | 1. 虚拟屏启动只读目标 App 核验 `Display #N`；<br>2. 触发主屏接管后点胶囊「处理好了」交还 | `logcat` 含 `LAUNCH`/`FRAME`/`OBS` 且无 `awake_failed` 崩溃；`MUTE` 确认接管放音与交还重静音；离线补齐分身/逃逸验证 | `DEV-S4` + `PT-LIB` |
| **T4-09** | **统一免权限悬浮胶囊 (`TYPE_ACCESSIBILITY_OVERLAY`)、`Steer` 插话与续做** | F8, F11, F15, R3 | `DEV-S4` + `PT-MIKA` + `PT-UI` | 1. 不授 `SYSTEM_ALERT_WINDOW` 验证无障碍胶囊出现；<br>2. 输入 `Steer` 插话；<br>3. 失败后点任务卡「从检查点继续」 | 无悬浮窗权限弹窗；插话注入上下文不生双份气泡；失败卡支持缩略图核验与检查点续做 | `DEV-S4` + `PT-MIKA` + `PT-UI` |
| **T4-10** | **语音链路状态检查（`VoiceHold`、通话最小化、AEC/Focus/SCO、离线 ASR）** | F12, F16, R3 | `DEV-S5` (`S5-voice-safety-check`, `--page settings`) + `PT-VOICE` + `PT-UI` | 1. 真机检查 `VoicePage` 凭证与音频配置、验证 `VoiceHold` 左滑取消不发出；<br>2. 离线全套语音并发/AEC/校验测试 | 无 `FATAL EXCEPTION`/`SIGSEGV`（`chk_logcat.py`）；`VoicePage` 识别 `ModelHub` Key；离线声学与 ASR 测试 100% PASS | `DEV-S5` + `PT-VOICE` + `PT-UI` |
| **T4-11** | **代理弱网 SSE 半开挂起熔断重连与热启动深链路由** | F9, F13, F15, F16, R1 | `PT-NET` (`MockWebServer` 端到端) + `DEV-S6` (`S6-hotstart-deeplink`, 后台热切 `--page settings/model/home`) | 1. `MockWebServer` 注入首包后半开挂起 + 429 重连；<br>2. 真机后台连续热切 `--page` 路由 | 离线端到端在 `stallTimeout` 内触发 `ModelSlow` + `evictAll()` 重连成功；真机 `contact-sheet.jpg` 验证 `onNewIntent` 真实切页 | `PT-NET` + `DEV-S6` |

---

## 8. 阶段 B 门禁核对清单（供 `TEST_READY.md` 引用）

- [ ] `bash loop/e2e-prod-1130/activate-stage-b.sh --all`（或增量 `--milestone M1..M6` / `--upto M1..M6`）成功释放全部 9 份 `.kt.pending` 至对应 `src/test/{kotlin,java}/.../e2e/` 目录（且 `--clean` 与激活数量严格对称；其中 `--milestone M2` 会同步释放 `:m0c-lib` + `:agent` 的 `M2PortScannerE2eTest`，`--milestone M5` 为兼容合并提示并返回 `exit 0`，M5+M6 统一在 `--milestone M6` 激活运行）。
- [ ] `ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew test --tests "*.e2e.*" --offline` 100% PASS（覆盖全部离线 Tier 1–3 与 `T4-11`）。
- [ ] `ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew test assembleRelease -Pmiodo.unseeded --offline` 与 `bash loop/tools/motion-audit.sh` 100% PASS（`T4-01`）。
- [ ] `bash loop/e2e-prod-1130/device/test-suite-offline.sh` 离线自检 PASS。
- [ ] `bash loop/e2e-prod-1130/device/vivo-e2e-suite.sh --serial 10AF3N0RRS003MT` 完成 `S1`–`S6` 采集，`e2e-report.py` 与人工 `contact-sheet.jpg` 核验后无 `FAIL`/`BLOCKED`/`UNVERIFIED` 项（`T4-02`–`T4-11`）。
