# M1-I18N 报告（W1）

工作区 `/tmp/pa-i18n`，分支 `audit/m1-i18n`，基线 **`ecb502e`**（A 的 `a-merge` 尖端，按主控更正从它拉）。**未 push**、不碰真机、无真实网络。

> 注：最初按 spec 建在 `/tmp/pa-e`，那里已是别人的 `audit/e-perf` 工作区；主控更正后改用 `/tmp/pa-i18n`，`/tmp/pa-e` 一个字都没动。

## 0. 验收

| 命令（cwd `/tmp/pa-i18n`） | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**：**agent 263 / appui 54，0 失败** |
| 变异 | 2 跑，**2 红**（§4） |
| HEAD | `64b9aa6`（2 个提交：`bbcfede` 主体 + `64b9aa6` FixedPlanner 语言） |

新增测试：`agent/.../NoHardCodedCopyTest`（2 条：CJK 字面量扫描 + 每种语言的资源齐全）、`appui/.../i18n/AgentLocaleGateTest`（5 条：en 无中文 / zh 不是英文 / 不显示 key 名 / 真实 demo 跑一遍 / 终端文案两种语言都能解析且与 `FixedTexts` 一致）。

## 1. 设计：一个 `Texts` 门，模块不依赖 Context

| 件 | 位置 | 作用 |
|---|---|---|
| `interface Texts` + `enum TextKey` | `agent/src/main/java/dev/pocketagent/agent/Texts.kt` | 32 个 key。会话说的每一句都是其中之一 |
| `ResourcesTexts(context)` | `.../ResourcesTexts.kt` | 生产实现；`when (key)` **穷尽**（无 `else`），加一个 key 不配资源就是编译错误 |
| `FixedTexts` | `.../FixedTexts.kt` | 固定英文文案：没有 Android 的测试/预览用它，也是 `values-en` 的对照真值 |
| `DemoTexts` | `.../DemoTexts.kt` | 演示计划（标题/收件人/正文/步骤）按 `Texts` 的语言生成 |

纯逻辑（`AgentLogic`、`FakeAgentSession`、`FixedPlanner`）依旧可以 `new` 出来，不碰 `R`：

- `AgentLogic.terminalMessage(...)` 从「返回一句中文」改成返回 **`TerminalMessage`**（`LaunchBlocked` | `Key(TextKey)`）。`LaunchBlocked` 单独一类，因为它不是「任务结果」而「引擎没能打开目标 App」，混在一起就会说错话。
- `EngineSession(context, planner, clock, texts = ResourcesTexts(context))` —— 4 个参数全部有默认值，现有调用点零改动。

## 2. 逐条处置（spec 的 5 项）

| spec | 处置 |
|---|---|
| 1. 全部走资源 | **完成**。`EngineSession` 里 11 处 `context.getString` + 2 处中文字面量、`AgentLogic` 8 句、`FakeAgentSession` 4 句 + 脚本、`FixedPlanner` 的整段中文计划，全部改成 `TextKey`。审计后：`agent/src/main` 里 **`getString(R.string.` 0 处、CJK 字面量 0 处**。 |
| 2. 格式化参数，不拼字符串 | **完成**。`%1$s`/`%2$s`：`agent_rejected`（原因）、`agent_plan_ready`（App + 收件人）、`agent_demo_approved`（收件人）、`agent_unsupported_pkg`（包名）。复数：本模块没有「N 条消息」这类计数文案，因此**没有 plurals**（不为此造一个假的）。 |
| 3. 纯逻辑用注入的 `Texts` | **完成**，见 §1。`DemoTexts`/`FixedPlanner` 默认 `FixedTexts`；生产入口换成 `ResourcesTexts`。 |
| 4. locale gate | **完成**：`AgentLocaleGateTest` 五条（见 §0）。真实跑一遍 `FakeAgentSession` 的「打开→填写→确认→完成 / 拒绝」两条路径，断言 en 全程无 CJK、zh 全程有 CJK。 |
| 5. CJK 字面量扫描 | **完成**：`NoHardCodedCopyTest` 扫 `agent/src/main/java/**.kt`，只查**代码里的引号字面量**（`substringBefore("//")` 之后），跳过注释。它当场抓出 10 处真问题（§3）。 |

## 3. 扫描器抓出的、以及顺手清掉的

| 位置 | 是什么 | 处置 |
|---|---|---|
| `AgentTypes.kt:62` `PlanContext.defaultTo = "测试收件人"` | 全仓**无人读取**的默认值 | 改成 `""`，注释写明「生产代码不读它」 |
| `Providers.kt` 7 处 `note = "…"` | `ProviderSpec.note` 字段**全仓无人读取**（设置页用的是自己的 `noteOf(id)` 资源） | **删掉整个字段**与 7 处赋值（死代码） |
| `Providers.kt` `label = "自定义"` | `custom = true` 时设置页用 `mdl_custom`，这条 label 永远不显示 | 改成 `"custom"`，注释写明 |
| `Providers.kt` 3 处 `ProviderUrlException("中文…")` | 诊断文本（进日志/调试），不是给主人看的文案 | 改成 ASCII，并在类型上写明「这不是 copy 面」 |

## 4. 变异（2 跑，2 红）

| # | 变异 | 结果 |
|---|---|---|
| 1 | 删掉 `values-en` 的 `agent_not_sent` | **红** `AgentLocaleGateTest` 3 条（`englishCopyHasNoChinese`、`chineseCopyIsNotTheEnglishOne`、`theTerminalKeysResolveInBothLanguages`） |
| 2 | `EngineSession` 里把一句改回硬编码中文 | **红** `NoHardCodedCopyTest.everyUserFacingSentenceComesFromResources`，并**点名文件与行号** |

## 5. 顺带修掉的一条真缺陷

`FixedPlanner`（`--ez fixedPlanner` 与无模型回退）原来直接回答一句写死的中文计划。改成 `Texts` 之后默认是 `FixedTexts`（英文）—— 在中文手机上这会把「本来中文」变成「突然英文」。已在生产入口 `MainActivity` 显式传 `ResourcesTexts(applicationContext)`（`FixedPlanner(texts = …)`），无参构造保留给测试/预览。

## 6. 没做 / 说明

1. **`appui` 侧的文案不在本单范围**（它已经是全资源）。本单只改 `agent`。
2. `PrefsPlanner` / `LlmPlanner` 的系统提示词是**给模型的指令**，不是给主人看的文案，且是英文（模型侧），未动。
3. `ChatHistory` 的 `"…"` 是空标题占位，不是 CJK，未动。
4. `VoiceGateTest.saveWritesWhatTheEngineReads` 在全量并发下偶发失败（`whisper-large-v3` vs `-turbo`，语音设置页的 IO 时序），与本单无关：单独跑 3/3 过、基线 `ecb502e` 也偶发；串行全量通过。
5. 未 push；`/tmp/pa-e` 未触碰。
