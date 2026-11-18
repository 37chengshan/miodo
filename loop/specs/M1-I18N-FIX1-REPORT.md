# M1-I18N-FIX1 报告（W1）

工作区 `/tmp/pa-i18n2`，分支 `audit/i18n-fix1`，基线 **`d25bdc4`**（`t10/integrate`，M1-I18N 已合入）。**未 push**，不需要模拟器。

## 0. 问题

M1-I18N 的 `NoHardCodedCopyTest` 在 integrate 上报红，指向 `LlmPlanner.kt:54-62`：

```
"Write all of your reasoning in Simplified Chinese (简体中文), because the user reads it."
"你只能规划这些 App 里的任务：M0 Inbox（包名 dev.pocketagent.m0target，收件人「测试收件人」）…"
```

**判断：主控正确，这些不是给用户看的文案。** 它们是发给模型的系统提示，翻译它改变的是**模型行为**而不是应用语言；其中那句中文是实测出来的（2026-11-18：不写这句、只写「用用户的语言思考」，推理仍是英文）。

## 1. 做法

| 改动 | 位置 |
|---|---|
| 提示词集中到一个 object：`ModelPrompts.reasoningLanguage(locale)` / `ModelPrompts.plannerSystem(language)` | `agent/src/main/java/dev/pocketagent/agent/ModelPrompts.kt`（新） |
| `LlmPlanner` 的两个成员改为**委托**，调用点（`plan()`、`EngineSession`）零改动 | `LlmPlanner.kt:40-45` |
| 扫描器按**文件**豁免，理由写在测试的 KDoc 里 | `NoHardCodedCopyTest.kt:18-27`、`:33` |
| 豁免不能变成庇护所：新增测试钉住这些词 | `agent/src/test/java/dev/pocketagent/agent/ModelPromptsTest.kt`（5 条） |

豁免的注释原文（不藏私）：

> `ModelPrompts` is the only one: its sentences are *arguments to the model*, not copy. Translating them would change what the model does rather than which language the app speaks — the Chinese line there is the measured instruction that makes a reasoning model answer in Chinese, and it is chosen by the phone's locale on purpose. Keeping them out of `res/values` is the point of this exemption, not a shortcut around it: everything else in the module is still scanned.

## 2. `ModelPromptsTest` 钉住什么

1. **中文提示**要求简体中文推理、点名 `dev.pocketagent.m0target`、要求别的 App 保持真实包名。
2. **英文提示**同理，且除收件人名外不含任何汉字。
3. **JSON 契约**两种语言都在（`title/app/pkg/to/body/steps`），首句一致——契约丢了会静默破坏规划。
4. **只有一份真值**：`LlmPlanner.plannerSystemPrompt(x) == ModelPrompts.plannerSystem(x)`，两个语言的等价成员不能各自漂移。
5. **默认值在映射里，不在提示里**：`reasoningLanguage("fr-CA")=="zh"`（法语手机渲染中文资源），而 `plannerSystem` 只认 `zh`/其它。

「测试收件人」保留在提示里——它是**模型必须原样回填的收件人名**，不是待翻译文案（与 `PlanContext.defaultTo` 已改为 `""` 不冲突：那个字段是无人读取的默认值）。

## 3. 验收

| 命令（cwd `/tmp/pa-i18n2`） | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**：**agent 303 / appui 100，0 失败** |
| 变异 | 2 跑，**2 红** |

## 4. 变异

| # | 变异 | 结果 |
|---|---|---|
| A | `exemptFiles` 清空（提示文件不再豁免） | **红** `NoHardCodedCopyTest`，并**逐个点出** `ModelPrompts.kt:28/33/34/36` —— 证明豁免确实只覆盖这一个文件 |
| B | 把一句中文文案塞回 `EngineSession`（未被豁免的文件） | **红** `NoHardCodedCopyTest.everyUserFacingSentenceComesFromResources` |

两者合起来说明：豁免是「按文件的、只对模型参数生效的」，而不是「扫描器变松了」。

## 5. 提交

`cb27377`（单个提交）：`ModelPrompts.kt` 新增、`LlmPlanner` 委托、扫描器豁免 + 理由、`ModelPromptsTest` 5 条。

## 6. 没做 / 说明

1. 未改动任何 `res/values`：提示词**不**进资源，这是本单的结论。
2. `appui` 侧零改动（它的文案本来就是全资源）；appui 的 100 个用例只是回归验证。
3. 未碰模拟器、未 push。
