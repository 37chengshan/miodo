# 后端收尾交接说明（2026-12-02）

## 1. 分支与提交总览

- **工作区**：`/Users/cc/orca/workspaces/miodo/squirrelfish`
- **基线分支**：`37chengshan/vivo-int` (`4f61675d`)
- **当前分支**：`37chengshan/miodo-vivo-perf-skill-launch`（**未 `git push`**）
- **已完成代码提交**：`8e25f0e4` — `vivo: adaptive vision + eco speed, WeChat fast empty-tree OCR, JD tapXY fallback, main pullback, AppSkill logs & live tool/thought stream`（26 files changed, +1277 / -108）
- **未动工项（留给 codex）**：刚追加的 **P1-M1**（跨 App 场景下 `anyAppInteractionSucceeded` 豁免导致 `lastUnresolvedNotInstalledPkg` 误判 `Succeeded/Done`），以及全量真机回归验收。

> 说明：收到收尾交接指令时，原计划第 1～5 批（全部 6 项 vivo 实机问题）均已提前编码并提交在 `8e25f0e4`，因此本文同步交接：**已落地全部 6 项改动的源码清单与证据 + 远端验证结果 + 唯一未开工项 P1-M1 的精准修法**。

---

## 2. 已完成修复清单与根因证据（Commit `8e25f0e4`）

### 问题 1：大众点评每步慢 18–28s / 截图累积 / `eco` 思考档位漂移
- **现场证据**：
  - 大众点评日志：`/Users/cc/.gemini/antigravity-cli/brain/e1ee86fd-97cb-4ade-bc7f-d8493b39cbf9/scratch/vivo_pid_log.txt`（单步 `llmMs` 18–28s，17 步中从 9.6s 飙到 28s→34.5s；每步 `mika-step` 后必现 `frame-inline-ok bytes=626011 dims=1260x2800` + `vendor.vivo.imageencoder.dump` + 28–85MB LOS GC）。
  - 京东日志：`/Users/cc/.gemini/antigravity-cli/brain/e1ee86fd-97cb-4ade-bc7f-d8493b39cbf9/scratch/vivo_jd_log.txt`（L2788–2818：17:00:20 打开输入栏 `+` 菜单切思考档位后，京东单步立刻降到 4.6–6.2s；L3634：`phone_find_visually` 单图 75KB + `effort=none` 仅 3.72s）。
- **已查明根因**：
  1. **每步无条件截全屏图 + 历史图片无限堆叠**：
     - `EngineSession.kt` 原构造 `SpeedFlags(inlineScreen = true, ...)` 未开 `adaptiveVision`（默认 `false`），且 `MikaRun.kt` 调 `toolDispatcher(...)` 漏传 `adaptiveVision`（始终写死 `false`）。因此即使大众点评/京东无障碍树极其完整（80–124 个元素），`ScreenSession.kt:331` 每步仍强制抓 1260x2800 图 + JPEG 编码发给主模型。
     - `MIKA_CAPABILITIES`（`MikaRun.kt`）未设 `maxImages`（继承默认 `Int.MAX_VALUE`），`HistoryPruner.limitImages` 从不触发，历史 6–10 张大图堆在同一条请求体里反复发给 `eco`。
  2. **`eco` 思考档位漂移**：
     - `FailoverChatModel.kt:109` 缺省 depth 为 `ThinkingDepth.Deep`（`"high"`）。
     - `MainActivity.kt:238-245` 一次性迁移 `seed_main_reasoning_none` 只在 `level == null` 时写入 `"none"`，旧安装残留 `"high"`/`"medium"` 覆盖安装不会重置。
     - `Composer.kt:680-700` 对空 `levels`（custom `eco`）把 `Fast` 映射成 `"low"` 而非 `"none"`、`Standard` 映射成 `"medium"`。
  3. **缺少诊断日志**：原链路无日志输出发出的 `reasoning_effort`、请求图片张数、首包耗时和 `reasoningTokens`。
- **已完成修改**：
  - `agent/src/main/java/dev/pocketagent/agent/mika/MikaRun.kt`：`toolDispatcher(...)` 补传 `adaptiveVision = options.flags.adaptiveVision`；`MIKA_CAPABILITIES` 设 `maxImages = 2`；`MIKA_BASE_PROMPT` 增加简短思考语言跟随用户语言指引。
  - `agent/src/main/java/dev/pocketagent/agent/EngineSession.kt`：`SpeedFlags` 开启 `adaptiveVision = true`；`MikaModelChain.build` 的 `onEvent` 增加一行结构化日志 `mika-llm run=... step=... model=... effort=... images=... firstMs=... ms=... in=... out=... reasonTok=... calls=... err=...`（不输出 key 或正文）。
  - `agent/src/main/java/dev/pocketagent/agent/mika/MikaTraceEvent.kt` & `MikaChatModel.kt`：增加 `imageCount: Int = 0` 统计本次消息图片张数。
  - `agent/src/main/java/dev/pocketagent/agent/mika/FailoverChatModel.kt`：缺省 depth 改为 `ThinkingDepth.Fast`。
  - `appui/src/main/java/dev/pocketagent/appui/MainActivity.kt`：新增一次性迁移 `seed_main_reasoning_eco_v2`，若种子模型含 `eco` 且残留 `null`/`high`/`medium` 则重置为 `"none"`（后续用户显式切换保留）。
  - `appui/src/main/java/dev/pocketagent/appui/ui/Composer.kt`：`levels.isEmpty()`（custom `eco`）时 `Fast -> "none"`, `Standard -> "low"`, `Deep -> "high"`；保留 `levels = ["low", "medium", "high"]` 既有映射兼容 `F1ComposerAndThinkingTest`。

---

### 问题 2：微信虚拟屏每步卡 34 秒（空无障碍树重复死等 8s + `peek()` 双重观察 + stale 帧）
- **现场证据**：
  - 微信日志：`/Users/cc/.gemini/antigravity-cli/brain/e1ee86fd-97cb-4ade-bc7f-d8493b39cbf9/scratch/vivo_wechat_log.txt`（`run=m1-ae02c9c4`，`display=4`）：
    - L885 `17:07:23.425` `vd-observe elements=0`（8s）
    - L1086–1183 `openApp` 8.68s（8s `vd-observe` + 首次 MLKit OCR）
    - L1191–1233 `peek` 16.86s（两次 8s `vd-observe` + 两次 OCR！）
    - L1248–1266 `snapshot` 8.44s（第四次 8s `vd-observe` + 第三次 OCR），单步 `actionWaitMs=34297`，且 L1273 `frame-inline-stale ageMs=73551 seq=15`。
- **已查明根因**：
  1. `m0c-lib/.../DisplayObservationBackendImpl.kt:192-200`：微信在虚拟屏返回的是**合法窗口 `com.tencent.mm/102` 但 `elements=0`**（并非 `root == null` rootless），绕过了 L146 rootless 短路，每次 `observe()` 都掉进 `while ((captured.isEmpty() || captured.lastOrNull()?.elements.isNullOrEmpty()) && now < deadline)` 死等整整 `timeoutMillis = 8_000L`。
  2. `agent/.../GateScreenPort.kt:408-422`：`peek()` 在 `current == null` 时先 `observe()`（等 8s）+ `enrich()`（OCR），紧接着执行 `val read = current ?: return snapshot()`，把刚做完的 OCR 结果直接扔掉又重跑一遍 `snapshot()`（再等 8s + 再 OCR）。
  3. 同一 `generation` 内 `snapshot()` 刚抓完帧做完 OCR，370ms 后 `ScreenSession` 调 `screenshotPng()` 又重复抓同一帧触发 53MB LOS GC；且 `Main.java` `frameb64` 仅读 `ImageReader` 缓存的 `latest[0]`，动作后立刻抓帧有拿到动作前旧帧的风险。
- **已完成修改**：
  - `m0c-lib/src/main/java/dev/pocketagent/m0c/display/DisplayReads.kt`：新增 `EMPTY_TREE_FIRST_WAIT_MS = 700L`、`EMPTY_TREE_KNOWN_WAIT_MS = 100L` 及 `emptyTreeCeilingMs(knownEmptyPkg, fullCeilingMs)`（冷启动真无窗口仍保完整 8s 上限）。
  - `m0c-lib/src/main/java/dev/pocketagent/m0c/DisplayObservationBackendImpl.kt`：维护 `knownEmptyTreePackages`，窗口已存在但 0 节点时首次 700ms、已知空树包 ≤100ms 立即短路（记日志 `empty_tree_short_circuit`）交 OCR；一旦某包出现非空节点自动移出集合。
  - `agent/src/main/java/dev/pocketagent/agent/mika/GateScreenPort.kt`：修复 `peek()` 在 `current == null` 时直接复用本次 `obs` 创建 `Issued` 并设为 `current`，不再二次调用 `snapshot()`；动作提交和 `openApp` 时主动 `media.invalidateFrameCache()`。
  - `agent/src/main/java/dev/pocketagent/agent/mika/ScreenObservationMedia.kt`：同 `displayId` + 同 `generation` 在 500ms 内 `screenshotPng()` 复用刚做过 OCR 的帧。
  - `m0c-lib/src/main/java/dev/pocketagent/m0c/display/LeaseVirtualDisplayDevice.kt`：记录 `lastCaptureCapturedAtMs`，`captureBestStillPng` 新增可选 `minCapturedAtMs: Long = 0L`（支持最多 3×100ms 等待动作后新帧）。
- **给 codex 的补充提醒**：`M0cService.kt` 调 `device.captureBestStillPng(identity)`（约 L2108）目前还未传入 `minCapturedAtMs`（上次虚拟屏注入时间戳），若真机测试微信连续点击/发消息仍出现点击后 OCR 读到动作前老帧，可在 `M0cService` 虚拟屏物理注入点记录 `lastVirtualInputAtMs` 并传入 `minCapturedAtMs = lastVirtualInputAtMs`。

---

### 问题 3（P0）：京东搜索 14 步完全不动（`accessibility_click` 谎报成功未降级 `tap_xy`）
- **现场证据**：
  - 京东日志 `vivo_jd_log.txt`（`run=m1-ccd859de`，L3376 / L3434 / L3510 / L3562 / L3646 / L3744）及现场截图 `vivo_jd_now.png`：14 步跑了 1 分 52 秒，右下角虚拟屏始终停在京东首页（搜索框仍是默认词「乌龙茶饮料」），6 次点击全部只有 `kind=accessibility_click`，0 次触发 `:fallback kind=tap_xy`。
- **已查明根因**：
  1. **最致命（`GateScreenPort.kt:524-535`）**：`tapXY(x, y)` 对非 OCR 控件竟传 `ActionParams.Tap`（走无障碍 `ACTION_CLICK`），**根本不是 `ActionParams.TapAt(x, y)`，且没有任何 `:fallback` 逻辑**！京东 6 次点击里 5 次（含 `phone_find_visually` 找到精确坐标的 Step 11）都走 `tapXY` 被吃掉。
  2. **次致命（`GateScreenPort.kt:481-510`）**：`tapRef` 仅凭 `ObservationFacts.screenSignature(afterObs) != resolved.beforeSig` 判断是否已生效，京东首页轮播/动态推荐微变就会触发 `changed = true` 跳过 `:fallback`，哪怕窗口未切、搜索框元素纹丝不动、也没出现聚焦 `EDIT_TEXT`。
- **已完成修改**：
  - `agent/src/main/java/dev/pocketagent/agent/mika/GateScreenPort.kt`：
    - 抽出 `maybeFallbackTapAt(...)` 与 `hasMeaningfulTapEffect(...)`，`tapRef` 与 `tapXY` 共用。
    - 严守安全红线：`flow?.approval != null`（敏感按钮）**绝不**降级坐标。
    - 非敏感 `tapXY(x, y)` 若 `accessibility_click` 后无实质效果，自动以 `(x, y)` 发起 `:fallback` `ActionParams.TapAt(x, y)`。
    - `hasMeaningfulTapEffect` 综合判断：① 前台 pkg/windowId 切换；② 出现新聚焦 `EDIT_TEXT`；③ 目标元素消失/移动/聚焦/状态变化（`sameElementUnchanged` 补了 `focused` 比较）；④ 同窗元素重叠率 < 60%（排除首页轮播/广告局部微变假阳性）。

---

### 问题 4：vivo 首次弹窗跳主屏 `result=main` → `in_use_on_main` 干等 18 秒 + `pollLanding` 8 秒空等
- **现场证据**：
  - 大众点评日志 `vivo_pid_log.txt`：`16:52:16.966` `app_options` 触发 vivo `com.vivo.appfilter.activity.AppJumpPromptActivity` 后大众点评落到主屏 → `result=main` → 降级 `shell_am_start` 误判 `in_use_on_main` → 干等 18 秒直到 `16:52:36.359` `vd-escape` 仅花 27ms 拉回。
  - 微信日志 `vivo_wechat_log.txt` L840–878：`17:07:07.271` `am start` 发出、1 秒内已有 `fg-event pkg=com.tencent.mm`，但 `pollLanding` 白白等到 `17:07:15.422`（满 8,000ms）。
- **已查明根因**：
  1. `M0cService.kt:3039-3043` (`waitForTaskOnDisplay`)：看到 `pkg` 落到主屏直接置 `landed_on_main` 返回 `false`，未调用 `pullBackEscapedTask(display, pkg)`。
  2. `M0cService.kt:3113-3120` (`launchOnTaskDisplayShell`)：降级走 shell 启动时调 `MainScreenUse.judge(ownerFront, pkg)`，把 1 秒前由 `appOptions` 自己弹到主屏的 App 误判为用户正在使用，报 `in_use_on_main`。
  3. `M0cService.kt:2828-2846` (`pollLanding`)：仅靠 `MainScreenUse.frontOnMain(dumpsys, display)` 轮询，认不出 vivo 虚拟屏 dump 格式，导致每次 `shell_am_start` 白等 8 秒。
- **已完成修改**：
  - `agent/src/main/java/dev/pocketagent/agent/AgentTypes.kt`：新增 `MainDisplayFallbackPolicy`（`PullBackToVirtual` 默认 / `ContinueInForeground`）。
  - `m0c-lib/src/main/java/dev/pocketagent/m0c/M0cService.kt`：
    - `pollLanding` 优先检查 `listRootTasks()` 和 `frontPackageOnDisplay(display)`，虚拟屏出现目标任务毫秒级返回 `Landing.Visible`。
    - 新增 `isPackageFrontOnMain(pkg)`（启动前采样）与 `bringOwnAppToMainForeground()`（拉回后把喵办切回主屏前台）。
    - `waitForTaskOnDisplay` 支持识别 vivo 权限/跳转弹窗（`com.vivo.appfilter` 等，自动延长等待 +10s）并在 `pullBackIfLandedOnMain = true` 时自动 `pullBackEscapedTask`（3×120ms 重试）+ 拉回喵办前台。
    - `launchOnTaskDisplay` / `launchOnTaskDisplayShell` 支持 `skipInUseOnMainCheck` 与 `pullBackIfLandedOnMain`，杜绝误报 `in_use_on_main`。
  - `agent/src/main/java/dev/pocketagent/agent/EngineSession.kt`：`launchOnLeaseDisplayMika` 启动前采样 `wasOnMainBeforeLaunch`，读取 `main_display_fallback_policy` 策略；当策略为 `ContinueInForeground` 且 `refusal == "landed_on_main"`（非 `VirtualOnly`）时自动无缝切 `MAIN_DISPLAY_ID` 前台继续。
  - `appui/src/main/java/dev/pocketagent/appui/ui/VdPages.kt` & `strings_vd.xml`（中/英）：新增 `MainDisplayFallbackPref` 并在 `设置 → 运行方式`（`RunModePage`）增加「被系统拦到主屏时」两项单选。

---

### 问题 5：AppSkill 加载核查、可观测性与 12306 统一查询
- **实测证据**：
  - 检查 Windows `appui-release.apk` 与 `mapping.txt`：`knowledge/index.json`（71 条：`app=36, site=29, skill=6`）、`knowledge/apps/{dianping,wechat,pinduoduo,jd}/APP.md`、`mika_extra_knowledge/railway_12306.md` 均已打进包内；R8 `mapping.txt` 确认 `IndexEntry` / `IndexEntry$$serializer` / `SiteCommandDecl` / `SiteCommandDecl$$serializer` 均保留。
  - 隐患：① `EngineSession.kt:4165` 用 `runCatching { ... }.getOrNull()` 静默吞错且无加载/命中日志；② 开局仅按任务文本 `matchTask`，未对已解析 `options.pkg` 兜底 `byPackage(pkg)`；③ 12306 仅在 `KnowledgeStore`，不在 `GuideCatalog`（`knowledge_search`/`knowledge_read` 查不到）。
- **已完成修改**：
  - `agent/src/main/java/dev/pocketagent/agent/EngineSession.kt`：打印 `appskill-loaded` 与 `appskill-load-error` 日志。
  - `mika-loop-core/.../AgentLoop.kt`：增加可选参数 `extraKnowledgePackages: List<String> = emptyList()`，开局合并 `byPackage` 去重注入。
  - `agent/src/main/java/dev/pocketagent/agent/mika/MikaRun.kt`：打印 `appskill-match` 日志并向 `AgentLoop` 传 `extraKnowledgePackages`。
  - `mika-loop-core/.../GuideCatalog.kt` & `MikaExtraKnowledge.kt` & `MikaCapabilityAdapters.kt`：新增 `GuideCatalog.withExtraEntries`，将 `railway-12306` 一并并入 `defaultBundledCatalog()`。

---

### 问题 6：思考过程实时流式推送 + 每步工具调用完整透传
- **已查明根因**：
  1. **最深隐藏断点（`AgentLoop.kt:613, 999`）**：`AgentLoop` 将 `RunEvent.ModelReply` 推迟到工具执行**全部完成之后**才发，紧接着 0.1ms 后就发 `RunEvent.ToolResult`。导致整个工具执行期间 `MikaRun` 从未发过 `ToolOutcome.Running`，且思考计时器不会在模型交棒时停止！
  2. **UI 断点（`RunProcess.kt:162-176`）**：运行中（`running && !over`）只把瞬时的 `latestTool.takeIf { it.running }` 挂在 `StepRail` 当前步下，根本不渲染 `view.log`（写死 `if (over)`）；遇到上面 0.1ms 窗口 + 无 plan 情况，运行中界面上 0 个工具可见！
  3. **多调用/漏 Running 丢失（`TaskRunProjection.kt:296`）**：`ToolResult` 若无前置 `Running` 会被静默丢弃。
- **已完成修改**：
  - `agent/src/main/java/dev/pocketagent/agent/mika/MikaRun.kt` & `EngineSession.kt`：新增 `MikaRun.onModelTurnCompleted(event)`，在 `MikaModelChain.build` 的 `onEvent`（模型刚返回、工具执行之前）立即关闭本轮 `Thought` 并对每个 `toolCall` 发出 `RunUiEvent.ToolCall(..., ToolOutcome.Running)`（通过 `announcedToolCalls` 去重，且在 `ToolResult` 到来时若未预宣告则补发 `Running` 再落终态）。
  - `appui/src/main/java/dev/pocketagent/appui/ui/RunProcess.kt`：在 `running && !over` 时于 `StepRail` 下方实时渲染 `ProcessLog.Tool` 列表（不渲染 `Thought` 且不泄 JSON，兼容 `RunProcessGateTest` 与 `RunProcessToolLineGateTest`）。

---

## 3. 新增未开工项：P1-M1（请 codex 接手）

- **来源**：codex 审查 `37chengshan/vivo-int` (`4f61675d`) 发现的 P1。
- **精确位置（在当前分支 `8e25f0e4` 中的行号）**：
  - `agent/src/main/java/dev/pocketagent/agent/mika/MikaRun.kt:884-893`
  - `agent/src/main/java/dev/pocketagent/agent/mika/GateScreenPort.kt:232-238`、`272-274`、`956-970`、`1220-1226`（原主线对应 `:848`、`:855`、`:1123`）
- **根因**：
  - `MikaRun.kt:884-887` 归一化缺失应用为 `Failed` 时，条件写了 `&& !port.anyAppInteractionSucceeded`。
  - 但 `GateScreenPort.anyAppInteractionSucceeded` 是全局布尔量：只要本次 run 先成功操作过任意一个已安装 App A（例如先打开微信/设置读了点东西，再尝试 `openApp("com.xunmeng.pinduoduo")` 命中 `app_not_installed`），`anyAppInteractionSucceeded` 就永久为 `true`；随后模型用纯文本答“没装拼多多”，`lastUnresolvedNotInstalledPkg` 仍为 `"com.xunmeng.pinduoduo"`，却因为 `!port.anyAppInteractionSucceeded == false` 被豁免，最终错误收为 `Succeeded`（卡片显示 Done）。
- **建议修法**：
  1. 在 `GateScreenPort` 中把单值 `lastUnresolvedNotInstalledPkg` + 全局 `anyAppInteractionSucceeded` 拆清，按**包维度**跟踪未解决的缺失目标包（例如 `unresolvedNotInstalledPkgs: MutableSet<String>`，或 `lastUnresolvedNotInstalledPkg` 只有在**该同名缺失包**或显式替代成功解决时才清除，不再被“操作过别的应用 A”清空或豁免）。
  2. 在 `MikaRun.kt:884` 判断：
     - 若 `port.lastUnresolvedNotInstalledPkg != null`（运行时实测调用了未安装 App B 且到结束前从未被解决）：**直接归一化为 `MikaTaskState.Failed(..., FailKind.GaveUp)`**，不受之前操作过 App A 的影响；
     - 若仅是开局静态推断的 `missingTarget != null`（未在运行时调过 `openApp(missingTarget.first)`）：只有当任务没有与 `missingTarget.first` 交互过（且如果没走替代 App 完成目标——或明确区分开局单目标缺失与跨 App 场景）才归一化，避免误杀合法多步任务，同时彻底修掉「成功 A → 请求缺失 B → 纯文本结尾仍 Done」的漏洞。
  3. 补充单测（建议加到 `agent/src/test/java/dev/pocketagent/agent/mika/T4EndingAndLaunchGuardTest.kt`）：
     - 场景：已安装列表含 A（如 `com.android.settings`）不含 B（`com.xunmeng.pinduoduo`）；Turn 1 模型成功打开并操作 A，Turn 2 模型调 `phone_launch_app("com.xunmeng.pinduoduo")` 收到 `app_not_installed`，Turn 3 模型用纯文本说明“拼多多未安装”未调 `end_not_done` → 断言 `finished.status is TaskState.Failed`、`FailKind.GaveUp`、卡片 `RunResult.Failed` 且 `reason` 保留中文原因。

---

## 4. 远端编译与单测验证状态

- **远端仓库状态**：`F:\dev\miodo-build\agy1\miodo` 与 WSL2 `/home/tt/miodo-build/agy1/miodo` 均已同步到 `8e25f0e4`。
- **第一轮定向单测（已完整结束，见 `97dcbaab`）**：
  - 全部 5 个模块主代码（`mika-loop-core` / `m0c-lib` / `agent` / `voice` / `appui`）编译 0 错误通过；
  - `:m0c-lib` 全部定向单测 PASS（含新增 `DisplayReadsTest#emptyTreeWindowShortCircuitsFastAndKnownEmptyPackageEvenFaster`）；
  - `:appui` 全部定向单测 PASS（`F1ComposerAndThinkingTest` 含 custom/eco 空 ladder 映射、`RunProcessGateTest`、`RunProcessToolLineGateTest` 含运行中工具列表、`LiveLineLanguageTest`、`TaskRunProjectionTest`）；
  - `:agent` 37/38 PASS（含 `NoHardCodedCopyTest`、`MikaTapAndBackFallbackTest`、`SingleEntryAndB5RecoveryTest`、`T4EndingAndLaunchGuardTest`、`PlusMenuSettingsTest` 及 `VivoPerfAndFixesTest` 5/6）；唯一 1 处测试参数传错 `catalog.view("app", "railway-12306")` 已在 `8e25f0e4` 修正为 `catalog.view("app:railway-12306")`。
- **第二轮完整回归单测（Commit `8e25f0e4`，WSL2 job `80a0df3c`，已释放 `miodo-wsl-full` 锁）**：
  - **PASS — `BUILD SUCCESSFUL in 4m 48s`（`exit_code = 0`）**
  - 覆盖：
    - `:mika-loop-core:test`（全模块）
    - `:m0c-lib:testDebugUnitTest`（全模块，含 `DisplayReadsTest` 新增空树短超时单测）
    - `:agent:testDebugUnitTest`（`dev.pocketagent.agent.mika.*`、`dev.pocketagent.agent.display.*`、`PlusMenuSettingsTest`、`NoHardCodedCopyTest`、`LaunchWaysTest` — 含 `VivoPerfAndFixesTest` 全 6 项 PASS）
    - `:appui:testDebugUnitTest`（`dev.pocketagent.appui.f1.*`、`RunProcessGateTest`、`RunProcessToolLineGateTest`、`LiveLineLanguageTest`、`TaskRunProjectionTest`、`EndedStatusLineTest`）
- **Windows 原生双 APK 构建（Commit `8e25f0e4`，pwsh job `4527f31e`）**：
  - **PASS — `BUILD SUCCESSFUL in 7m 6s`（`exit_code = 0`）**
  - 覆盖：`:appui:assembleDebug`、`:appui:assembleRelease`、`minifyReleaseWithR8`、`lintVitalRelease`、`verifyReleaseReflectionNames`（PASS）、`verifyReleaseHasNoSeedKey`（PASS）。
  - 产物位置（Windows 构建机）：`F:\dev\miodo-build\agy1\miodo\appui\build\outputs\apk\{debug,release}\`。

## 5. 给 codex 的真机回归关注点

1. 先按第 3 节方案补齐 **P1-M1**（跨 App `anyAppInteractionSucceeded` 豁免修复 + `T4EndingAndLaunchGuardTest` 单测）并过一遍 `:agent:testDebugUnitTest`。
2. 真机合入后重点验收 logcat 关键词：
   - `mika-llm`：核对 `effort=none`、`images=0`（树可读页）与单步 `ms` 降至 2–5s；
   - `appskill-loaded` & `appskill-match`：核对大众点评/微信/拼多多/京东/12306 加载条数与命中；
   - `empty_tree_short_circuit` & `mika-ocr`：核对微信每步不再等 8s，且无重复 OCR；
   - `:fallback` `kind=tap_xy`：核对京东首页点击搜索框一次拉起搜索页；
   - `result=pulled_back_from_main` & `bring-own-to-main`：核对 vivo 首次跳转弹窗允许后自动拉回虚拟屏并切回喵办，无 `in_use_on_main`。

