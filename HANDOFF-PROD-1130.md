# Miodo-Prod-1130 集成交付与晚间真机实测指南

> **交付分支 / 工作区**：`/Users/cc/code/miodo/.wt/int2`（基于 `37chengshan/vivo-int` @ `58ebb458`，并合入 `37chengshan/wechat-id` @ `4b581b10`）
> **目标设备**：`vivo X200 Pro`（`V2405A`，OriginOS 7 / Android 17 SDK 37，ADB 序列号 `10AF3N0RRS003MT`）
> **安全红线**：全程保留原数据与配对，**严禁执行 `pm clear`**、**严禁向真实联系人发消息或拨打电话**、**严禁在任务运行期调用 `uiautomator dump` / `phonedriver snapshot`**。

---

## 1. 改造总览与痛点解决对照（M1–M6）

| 需求域 | 原始痛点 | 本次改造核心方案 | 主要落盘模块 / 文件 |
|---|---|---|---|
| **R1 任务提速与防卡死** | 拼多多等跨应用任务耗时高达 `405s`、单步流式卡在 `282s`；代理（如 `127.0.0.1:7890`）半开连接静默死等 | 1. 收敛 `EngineChoice.DEFAULT = Mika`，跳过 `LlmPlanner.plan` / 旧引擎构造阻塞与固定 `Thread.sleep(600)`（改为 40ms 条件轮询）。<br>2. `OkHttpChatClient` / `WireClient` 补齐 `connectTimeout(15s)`、`writeTimeout(30s)`、TTFB (`20s`) + Chunk 间歇 (`18s`) 双 `stallTimeout` 看门狗；隔离 `: keep-alive` 不无限续命；超时清理半开连接池 `evictAll()` 并按 `STREAM_STALL_RETRIES = 1` 幂等重连。<br>3. 前端 `TaskStatusLine` 实时消费 `AgentSession.stallState` 显示「响应较慢（已等 Ns）」/「重连中（已等 Ns）」，日志输出 `mika-start`/`mika-step`/`mika-end` 耗时拆解。 | `:agent` (`EngineSession.kt`, `EngineChoice.kt`, `OkHttpChatClient.kt`, `WireClient.kt`, `ProviderClients.kt`, `DiagnosticExport.kt`), `:appui` (`ConversationList.kt`) |
| **R2 视觉、遮层与可读性** | 屏幕最顶部/最底部存在白色遮挡条（63px）；浅色模式下输入框与顶栏按钮融进背景；`+` 菜单阴影直角裁切；Markdown 字号行高偏密；思考深度与实时思考流脱节 | 1. `MainActivity.kt` 关闭 `isNavigationBarContrastEnforced` / `isStatusBarContrastEnforced`（API 29+），`themes.xml` 对齐 `#EDEFF3`，支持 `onNewIntent` 深链跳页与 `allowShortcutExecution` 锁屏守卫。<br>2. `LiquidGlass.kt` 归零浅色补偿并增强白膜（0.82f）+ 0.5dp 描边 + 12dp halo；`Composer.kt` 外层 `18dp` padding 消灰框、`barOpen` 消首帧闪白、单行垂直居中。<br>3. `Markdown.kt` / `MessageBubble.kt` 提升字号与行高比（正文 `16sp/25sp`，标题 `20/18/17sp`），原生支持 GFM 任务清单 `- [ ]` / `- [x]`、表格与代码块对比度，`ConversationList.kt` 修复 `jumpToQuote` 索引与流式自动跟滚。<br>4. `+` 菜单思考深度真写回 `ReasoningSettings` (`ReasoningRole.Main`)，`Thinking.kt` 恢复运行中单行实时流 + 点击展开 + `ReasoningDisplayMode` 切换，消除双扫光/双计时。 | `:appui` (`MainActivity.kt`, `themes.xml`, `LiquidGlass.kt`, `Composer.kt`, `ChatTopBar.kt`, `Markdown*.kt`, `MessageBubble.kt`, `ConversationList.kt`, `Thinking.kt`, `HoldToAllow.kt`) |
| **R3.1 后端引擎与安全闭环** | `MikaRun` 9 项能力端口未接线；无输入框页面误判 `effect_unobservable` 拒绝；`SendLedger` 空 `bodyKey` 死锁；国行金融/短信/微信 8.0.80 识别不稳 | 1. 一次接通 `PopupDismiss`、`VisionFallback`、`GuideCatalog` + `SkillDrafter`、`MikaFolderFiles`、`MikaMemoryForRun`、`AlarmReadback`、`Grounding`（修复自检 bug）、`RunRecordStore` 脱敏持久化，禁用空壳 `spawn_agent`。<br>2. `ApprovalEngine` 拆分 `Send` 与 `GenericSensitiveAction` 契约，扩充 `AppBlocklist` 19 家国内银行/券商/厂商钱包；`SendEvidence` 解锁并优先 `matchesSendRoot`。<br>3. `SmsObservationEvidence` / `SmsEvidence` 动态读取 `Telephony.Sms.getDefaultSmsPackage` 适配 vivo 默认短信与 `com.android.mms`。<br>4. 完成微信 8.0.80 右对齐多行气泡聚类、生物认证主屏放行 `approvedPixelSend`、W1/W2/W3 强身份绑定与防漂移失效。 | `:m0c-core`, `:mika-loop-core`, `:agent` (`MikaRun.kt`, `GateScreenPort.kt`, `MikaCapabilityAdapters.kt`, `MikaEvidenceBridge.kt`, `DispatchGate.kt`, `SendEvidence.kt`, `WeChat*.kt`, `Sms*.kt`) |
| **R3.2 设备层、虚拟屏与语音** | 无线调试重启易掉；敏感页 `root==null` 阻断 OCR；vivo 分身/单实例逃逸；通话无硬件 AEC 且自误挂断；SenseVoice 半截文件崩溃/JNI UAF | 1. 声明 `WRITE_SECURE_SETTINGS`、`DeviceCare` + `WirelessDebuggingRepair`（3s 回读）与 `PairingCodeReader` 无障碍安全读码（绝不打印配对码）。<br>2. `DisplayObservationBackendImpl` / `M0cService` 对 `root==null` 保留真实 `Window.bounds` 放行 OCR，同时 `DispatchGate` 对无边界 IME 严格 fail-closed。<br>3. `Launch.java` (`ILauncherApps` + `userId` 兼容分身 999)、`Main.java` (`movetask`/`list-tasks`/3MB JPEG 兜底)、`DisplayAwake` Android 17、`AdbPortScanner` 纯 NIO、`OrphanReaper` SIGKILL。<br>4. `TtsInput(forCall)` + `CallAudioRouter` 开启 `USAGE_VOICE_COMMUNICATION` / `MODE_IN_COMMUNICATION` / 蓝牙 SCO + 音频焦点防自杀；`BargeIn` 200ms Hangover；`ModelDownloader` 互斥 + `.extracting` 原子移入；`OfflineAsr.close()` 持 `calls` Mutex 防 UAF。 | `:m0c-lib` (`M0cService.kt`, `DeviceCare.kt`, `PairingCodeReader.kt`, `Launch.java`, `Main.java`, `DisplayAwake.java`, `AdbPortScanner.kt`), `:voice` (`TtsInput.kt`, `AudioTrackSink.kt`, `ModelDownloader.kt`, `OfflineAsr.kt`, `BargeIn.kt`), `:appui/voice` (`CallAudioRoute.kt`, `VoiceCallService.kt`, `SystemSignals.kt`, `VoiceHoldRecorder.kt`) |
| **R3.3 前端全量页面、胶囊、120Hz 与瘦身合规** | 悬浮窗需 `SYSTEM_ALERT_WINDOW` 权限且主/虚屏割裂；缺少续做/时间线/插话/手势录音/记忆/路线/备份全页；`MascotClip` 掉帧且包体 66 MB | 1. **废除 `SYSTEM_ALERT_WINDOW`**，统一使用 `:m0c-lib` `OverlayHost` / `CapsuleContent`（`TYPE_ACCESSIBILITY_OVERLAY`）并经 `CapsuleHostCoordinator` 协调主/虚屏状态。<br>2. 补全 `VoiceHold` 长按右滑发送/左滑取消/留输入框、`VoiceCallMinimizedBar` 通话最小化顶条、`TaskCard` 缩略图核验与续做、`Steer` 插话、`{槽位}` 填参、`MemoryPage`、`RoutinesPage`、`BackupPage`（排除 ADB 密钥并重加密凭据）、`RunTimelineSheet`、`SharedIn` 图/PDF 分享、`CapsuleTileService` QS 磁贴、App Shortcuts。<br>3. `MascotSurfaceClip` 接入专用单线程 `glDispatcher` + `SurfaceTexture` 零拷贝渲染；`ElapsedClock` 局部下沉；删除冗余 `kitsu`/`kuma`/`usagi` 资产仅保留 `miodo/`（`3.5M`），包体从 `66 MB` 降至 `58.12 MB`（`55.43 MiB`）；补全 `NOTICE`。 | `:m0c-lib/ui`, `:appui` (`LiveOverlay.kt`, `VoiceHold.kt`, `VoiceCall.kt`, `MemoryPage.kt`, `RoutinesPage.kt`, `BackupPage.kt`, `RunTimelineSheet.kt`, `MascotClip.kt`, `Mascot.kt`, `SharedIn.kt`, `CapsuleTileService.kt`), `NOTICE` |

---

## 2. 最新构建产物与离线验证统计

### 2.1 Release APK 产物核验
- **精确路径**：`/Users/cc/code/miodo/.wt/int2/appui/build/outputs/apk/release/appui-release.apk`
- **构建体积**：**`58,121,170` 字节**（`55.43 MiB` / `58.12 MB`，较基线 ~66 MB 缩减约 8 MB）
- **包名与版本**（`aapt2 dump badging` 实测）：
  - `package: name='dev.pocketagent.appui.proto' versionCode='1' versionName='0.0.1-t10'`
  - `compileSdkVersion='37'`、`targetSdkVersion='36'`、`native-code: 'arm64-v8a'`
- **签名证书**（`apksigner verify --verbose --print-certs` 实测）：
  - `Verified using v2 scheme (APK Signature Scheme v2): true`
  - `Signer #1 certificate DN: C=US, O=Android, CN=Android Debug`
  - `Signer #1 certificate SHA-256 digest: 46acce13f4ce2ba74785219a734bc0d6681651a51e33f8be413ef34b38347c8b`
  - （保持与真机原包完全一致的 `applicationId` 与 Debug 签名，今晚 `adb install -r` 可直接无损覆盖安装。）
- **权限合规核查**：
  - `:m0c-lib` 已合并声明 `android.permission.WRITE_SECURE_SETTINGS`；
  - 最终 APK **不含** `android.permission.SYSTEM_ALERT_WINDOW`；
  - 仓库未包含 `ThreadsDrawer.swift`、Poki 品牌素材或受禁密钥文件追踪。

### 2.2 离线编译与单元测试实测统计
全部命令均在 `/Users/cc/code/miodo/.wt/int2` 下以 `ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew ... --offline` 实测完成：

| 验证目标 | 执行命令 / 范围 | 实测结果（XML 统计） |
|---|---|---|
| **Helper Dex & Release APK** | `:m0c-lib:buildHelperDex` & `:appui:assembleRelease` | **BUILD SUCCESSFUL**（`helper dex: 21620 bytes`；Release R8/lintVital/package 全过） |
| **`:m0c-core:test`** | 全量单元测试 | **85 suites, 829 tests, 0 failures, 0 errors, 0 skipped** |
| **`:m0c-lib:testDebugUnitTest`** | 全量单元测试（含 M2 新增 6 组测试） | **54 suites, 455 tests, 0 failures, 0 errors, 0 skipped** |
| **`:voice:testDebugUnitTest`** | 全量单元测试（含 F14/F15 新增测试） | **24 suites, 272 tests, 0 failures, 0 errors, 0 skipped** |
| **`:mika-loop-core:test`** | 全量单元测试 | **155 suites, 1579 tests, 0 failures, 0 errors, 0 skipped** |
| **`:agent:testDebugUnitTest`（关键过滤）** | `EngineChoiceFrozenTest`、`MikaPathWiringTest`、`SmsWiringTest`、`ScreenObservationMediaTest`、`*WeChat*`、`*SendEvidence*`、`dev.pocketagent.llm.*` | **18 suites, 195 tests, 0 failures, 0 errors, 0 skipped** |
| **`:appui:testDebugUnitTest`（关键过滤）** | `f1.*`、`f2.*`、`PlusMenuUiTest`、`ThinkingGateTest`、`CallAudioAndSignalsTest` | **11 suites, 50 tests, 0 failures, 0 errors, 0 skipped** |

> **注（`motion-audit.sh` 实测说明）**：运行 `bash loop/tools/motion-audit.sh appui/src/main/java` 时，M5/M6 本次全部新增与修改文件均已通过；仅余仓库基线原有 3 行历史代码未带 `// clock:` / `// ambient:` 注释（`RunProcess.kt:251`, `RunProcess.kt:252`, `ScreenCards.kt:211`）。因此今晚若直接运行 `vivo-e2e-suite.sh`，建议按第 3 节携带 `--skip-static` 参数或仅作提示忽略该 3 处历史行。

---

## 3. 晚间 `vivo X200 Pro`（`10AF3N0RRS003MT`）一键无损安装与实测命令清单

请在连接手机并确认**屏幕已解锁亮屏**后执行以下命令（**全程严禁 `pm clear`**）：

### 3.1 无损覆盖安装与权限初始化
```bash
# 1. 确认设备在线且已解锁
adb -s 10AF3N0RRS003MT get-state

# 2. 无损覆盖安装最新 Release APK（保留原配置、无线调试配对钥匙与历史对话）
adb -s 10AF3N0RRS003MT install -r /Users/cc/code/miodo/.wt/int2/appui/build/outputs/apk/release/appui-release.apk

# 3. 首次授予 WRITE_SECURE_SETTINGS（用于设置页开关打开后的无线调试/无障碍自愈）
adb -s 10AF3N0RRS003MT shell pm grant dev.pocketagent.appui.proto android.permission.WRITE_SECURE_SETTINGS

# 4. OriginOS 无障碍安全重绑（覆盖安装后必跑，保留系统已有其他无障碍服务）
CUR=$(adb -s 10AF3N0RRS003MT shell settings get secure enabled_accessibility_services | tr -d '\r')
SVC="dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService"
REST=$(printf '%s' "$CUR" | tr ':' '\n' | grep -vx "$SVC" | grep -vx 'null' | paste -sd: - || true)
MERGED="${REST:+${REST}:}${SVC}"
adb -s 10AF3N0RRS003MT shell settings put secure enabled_accessibility_services "''"
sleep 0.5
adb -s 10AF3N0RRS003MT shell settings put secure enabled_accessibility_services "'$MERGED'"
adb -s 10AF3N0RRS003MT shell settings put secure accessibility_enabled 1

# 5. 核验重绑结果（输出中应包含 M0cService 且 accessibility_enabled=1）
adb -s 10AF3N0RRS003MT shell settings get secure enabled_accessibility_services
adb -s 10AF3N0RRS003MT shell settings get secure accessibility_enabled
```

### 3.2 自动化录屏与真机套件一键运行
所有自动化脚本均严格遵守零 `UiAutomation` / 零 `uiautomator dump` / 零 `pm clear` / 零真实发送红线：

```bash
cd /Users/cc/code/miodo/.wt/int2

# 方式 A：运行单场景自动化录屏 + 抽帧 + gfxinfo 帧率统计（示例：首页/浅色玻璃/+菜单/120Hz 滚动）
bash loop/tools/vivo-auto-record.sh \
  --serial 10AF3N0RRS003MT \
  --case prod-ui-120hz \
  --rebind-a11y \
  --page home \
  --tap 115,2560 \
  --swipe 630,2200,630,700,250 \
  --swipe 630,2200,630,700,250 \
  --duration 25

# 方式 B：运行只读跨应用任务耗时与防卡死录屏实测（示例：查看系统设置版本号，等待 mika-end）
bash loop/tools/vivo-auto-record.sh \
  --serial 10AF3N0RRS003MT \
  --case prod-readonly-speed \
  --rebind-a11y \
  --prompt "打开系统设置看看当前 Android 版本号（仅查看，不要修改任何设置）" \
  --tap-send 1120,2560 \
  --wait-end \
  --duration 120

# 方式 C：运行 Prod-1130 全套真机回归场景（S1–S6，自动无损安装、抽帧、logcat 与 gfxinfo 评分）
# 注：加 --skip-static 可跳过基线 3 行历史 motion-audit 拦截；如已先行手动 install -r 可省略 --apk
bash loop/e2e-prod-1130/device/vivo-e2e-suite.sh \
  --serial 10AF3N0RRS003MT \
  --apk /Users/cc/code/miodo/.wt/int2/appui/build/outputs/apk/release/appui-release.apk \
  --skip-static
```

---

## 4. 晚间真机重点体验 Checklist 与 `logcat` 排障速查表

### 4.1 人工重点体验 Checklist
- [ ] **无损升级与自愈**：安装后无需重新配对无线调试、原模型配置与历史对话完整保留；重启或关开无线调试开关可自动恢复（若已在设置开启自愈开关）。
- [ ] **顶/底遮层与浅色液态玻璃**：浅色模式下屏幕最顶部状态栏区与最底部导航条区**无白色遮挡条**；输入栏与顶栏按钮轮廓清晰、不融进 `#EDEFF3` 背景；点击 `+` 菜单四周投影圆润、**无直角灰框**；切换深色模式同样正常。
- [ ] **消息可读性与实时思考流**：长文、加粗、清单、代码块、表格排版宽松清晰（16sp/25sp）；`+` 菜单切换思考深度后有效；任务思考期间单行显示最新思考句且支持直接点击展开全文；外观设置页可切换 `SingleLineTicker` / `Expanded` / `Compact`。
- [ ] **任务提速与断流防卡死**：打开系统设置等只读任务无 282s/405s 卡死；在弱网/代理波动时触发 12s 慢提示（「响应较慢」/「重连中」）并在 18s–20s 超时熔断重连，不再无限挂死。
- [ ] **虚拟屏、统一悬浮胶囊与分身**：切出 App 后屏幕边缘出现单一**免权限无障碍悬浮胶囊**（无系统悬浮窗索权弹窗）；支持展开查看步骤/截图、点击「我处理好了」交还、`Steer` 插话、双开应用不逃逸回主屏。
- [ ] **语音全链路与 `VoiceHold`**：长按输入栏麦克风弹出半屏语音层，右滑/上滑直接发送、左滑取消、松手留在输入框；语音通话切换听筒/免提/蓝牙 SCO 正常且不会因 `MODE_IN_COMMUNICATION` 自我挂断。
- [ ] **新页面与快捷入口**：设置内可进入「记忆分组」「常用路线」「备份与恢复（支持导入重加密且排除 ADB 密钥）」；任务卡可点击缩略图放大核验、查看时间线回放及点击续做；系统桌面长按图标 shortcuts 与控制中心 QS 磁贴可用。
- [ ] **120Hz 流畅度**：首页与长对话滚动及 Mascot 动画顺滑不卡顿。

### 4.2 120Hz 帧率检查与 `logcat` 排障速查表

```bash
# 实时过滤 Miodo 核心日志（推荐测试时单开一个终端运行）
bash /Users/cc/code/miodo/.wt/int2/loop/tools/vivo-watch.sh 10AF3N0RRS003MT

# 手动抓取关键 Tag（任务耗时 / SSE 停滞重连 / 胶囊 / 语音 / 无障碍）
adb -s 10AF3N0RRS003MT logcat -v time | grep -E "mika-start|mika-step|mika-end|NetworkStall|OkHttpChatClient|M0cService|CapsuleHost|VoiceCallService|OfflineAsr|CallAudioRouter|MiodoAwake"

# 120Hz 帧率与掉帧实测（滑动长列表后执行，关注 Janky frames 与 95th percentile <= 8.33ms~12ms）
adb -s 10AF3N0RRS003MT shell dumpsys gfxinfo dev.pocketagent.appui.proto
```

| 关注维度 | 关键日志 Tag / 关键字 | 正常预期与排查线索 |
|---|---|---|
| **任务提速与耗时拆解** | `EngineSession` / `mika-start` / `mika-step` / `mika-end` | 观察 `totalMs`、`llmTotalMs`、`actionWaitTotalMs`、`safeFrames`；不再出现双规划串行调用或 600ms 固定空等 |
| **SSE 断流/半开重连** | `OkHttpChatClient` / `WireClient` / `NetworkStall` | 超时 12s 报 `WaitingFirstByte`/`Stalled`，18–20s 触发 `evictAll()` + `Reconnecting`，不出现数百秒死等 |
| **无障碍与自愈** | `M0cService` / `PairingCodeReader` / `DeviceCare` / `AccessibilityManager` | 无 `svc-destroy` / `Unbind`；`PairingCodeReader` 仅打印 `hasCode=`/`port=` 摘要，不打印 6 位配对码 |
| **虚拟屏与悬浮胶囊** | `LeaseVirtualDisplayDevice` / `CapsuleHost` / `MiodoLaunch` / `MiodoAwake` | `frame-inline-ok` 正常出帧；`launchOnTaskDisplay` 拉回逃逸任务；无 `SYSTEM_ALERT_WINDOW` 报错 |
| **语音通话与本地识别** | `VoiceCallService` / `CallAudioRouter` / `AndroidSystemSignals` / `OfflineAsr` | 进入 `MODE_IN_COMMUNICATION` 后不触发 `MicEvent.PhoneCall` 自杀；`ModelDownloader` 无截断文件崩溃 |
