# M04B · 一句话改设置 · 第二批

工作区 `/tmp/pa-m04b`，分支 `wa/m04b-settings2`，基线 `d79214e`。没有 push，没有切分支。
本单只做非 Compose、非设备部分：按 §5 设置表补齐第二批 id 的注册/读写/风险规则/回执，提示词词表与评测用例。

## 0. 结论

1. 第二批 10 个 id 全部接进现有 settings 注册表与现有 store：`asr.mode`、`tts.voice`、`tts.systemFallback`、
   `approval.mode`、`approval.sendPreview`、`device.runMode`、`live.overlay`、`device.keepAwake`、
   `device.muteTaskApp`、`device.accessibilityRepair`。值域/默认值/归一化都在 `SettingId`，读写都接现有 Prefs，
   写后读回，回执中英资源。
2. 危险项**不走一句话直接生效**：
   - `approval.mode=hands_off`（放宽）→ `NeedsOwner(page=approval)`，不写；`every`（收紧）直接生效。
   - `approval.sendPreview=false` → `Failed(PolicyLocked)`（§5：屏幕来源正文的发送前核对恒开，页面上也不能关）。
   - `device.runMode` 改成 `virtual_only` 直接生效；改成会占主屏的 `auto`/`foreground` → `NeedsOwner(page=runmode)`。
   - `device.accessibilityRepair=ask_first`（收紧）直接生效；`allowed`（持续修复）→ `NeedsOwner(page=care)`。
   - `live.overlay=true` 且没有悬浮窗权限 → `NeedsOwner(systemPage=overlay)` 并打开系统授权页（`ACTION_MANAGE_OVERLAY_PERMISSION`），
     不写偏好、不假装成功。
3. 提示词 `PLANNER_PROMPT_VERSION → planner-v4`：新 id/值/页面进固定前缀（字节稳定测试仍绿），时刻/名字/候选仍只在上下文消息。
4. 评测 `cases.jsonl` +23 条（zh 11 / en 12），覆盖每个新 id 的 set（zh）与 get（en）、放宽审批、「把语音改成本机识别」
   口语说法、sendPreview 的锁定值等；`PlannerEvalCasesTest` 绿。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/.../settings/Settings.kt` | 10 个新 `SettingId` + `normalize`（布尔 true/false；asr auto/offline/cloud；tts stella/tide；approval every/hands_off；run auto/virtual_only/foreground；repair ask_first/allowed；连字符别名归一）；`SettingsPage` 新增 `care`、`runmode`；新增 `SystemPage`（overlay）与 `SettingWriteResult.NeedsOwner(page?, systemPage?)`、`SettingProblem.PolicyLocked`、`SettingsPort.openSystem` |
| `agent/.../ModelPrompts.kt` | settings 段补 10 个 id、值域与 `care`/`runmode` 页；说明放宽审批/占主屏/持续修复/悬浮窗需要主人确认或系统页；版本 v4 |
| `agent/.../EngineSession.kt` | `applySettings`：`NeedsOwner` → 打开对应页/系统页并回「要你亲手确认」或「没有悬浮窗权限」；`PolicyLocked` → 专用回执；新 id 的写/读回执用通用模板 + 资源标签/值词，其中 asr cloud、tts voice、runMode virtual、keepAwake on、mute on、repair ask_first 用专门回执（说明后果/目的地） |
| `agent/.../{Texts,FixedTexts,ResourcesTexts}.kt` + 中英 strings | 通用 get/set 模板、NeedsOwner/Overlay/PolicyLocked、10 个标签、12 个值词、6 条专用回执 |
| `appui/.../settings/AppSettingsPort.kt` | 新 id 的读写：VoiceSettings（mode）、TtsInput/TtsSettings（voice/fallback）、HandsOffPref、`SendPreviewPref`、RunModePref、LiveOverlay、CareSettings（keepAwake/mute）、AccessibilityConsentPrefs；`canDrawOverlays` 可注入 seam；`openSystemPage` 回调或默认 Intent；所有写后读回 |
| `m0c-lib/.../HandsOffPref.kt` | 新增 `SendPreviewPref`（同一 `app` prefs 的 `approval_send_preview`，默认 true；M11 在派发时读它） |
| 测试 | `appui/.../settings/SettingsBatch2Test.kt`（新 6 例）、`SettingToolTest` 的 fake port 实现 `openSystem`、`ModelPromptsTest` 版本/词表更新 |
| 用例 | `agent/src/test/resources/planner-eval/cases.jsonl` 113 → 136（+23） |

**没碰**：任何 Compose 代码 / layout / `@Composable`。

## 2. 新 id 一览

| wire id | 值 | 默认 | 现有 store | 写入规则与回执 |
|---|---|---|---|---|
| `asr.mode` | auto / offline / cloud | auto | `pocket_agent_voice`（VoiceSettings.mode，Auto/OnDevice/Cloud 映射） | 直接写；cloud 回执说明「语音会发到语音服务商」，offline/auto 用通用回执 |
| `tts.voice` | stella / tide | stella | 同 prefs（TtsSettings.voice） | 直接写；「已换为 Tide。可以试听。」 |
| `tts.systemFallback` | true / false | true | 同 prefs（TtsSettings.systemFallback） | 直接写；通用回执（系统语音回退：开/关） |
| `approval.mode` | every / hands_off | every | `app`（HandsOffPref，布尔映射） | hands_off → NeedsOwner(approval)，不写；every 直接写 |
| `approval.sendPreview` | true / false | true | `app`（`SendPreviewPref`，新增 key） | false → Failed(PolicyLocked)；true 直接写 |
| `device.runMode` | auto / virtual_only / foreground | auto | `app`（RunModePref，枚举名称映射） | virtual_only 直接写（「下一个任务会在后台虚拟屏运行」）；auto/foreground → NeedsOwner(runmode) |
| `live.overlay` | true / false | true | `app`（LiveOverlay.enabled） | true 无悬浮窗权限 → NeedsOwner(系统 overlay 页)，不写；有权限或关闭 → 直接写 |
| `device.keepAwake` | true / false | true | `app`（CareSettings.keepAwakeEnabled） | 直接写；打开时回执说明「屏幕会尽量保持常亮」 |
| `device.muteTaskApp` | true / false | true | `app`（CareSettings.muteEnabled） | 直接写；打开时回执说明「会尝试把目标应用静音」 |
| `device.accessibilityRepair` | ask_first / allowed | ask_first | `app`（AccessibilityConsentPrefs，布尔映射） | ask_first 直接写（「以后修复连接前会先问你」）；allowed → NeedsOwner(care) |

`tts.preview` 没有注册：它是播放一个安全样例的动作，不是可读写/可导航的偏好；本单只登记偏好类 id（报告 §7 注明）。

## 3. 测试

### 3.1 新增/修改测试

| 测试 | 覆盖 |
|---|---|
| `SettingsBatch2Test.eachNewIdRoundTrips`（新） | 10 个新 id 各写一个可写值，`Written` + 读回一致，并核对真实 store（VoiceMode/TtsSettings/HandsOff/RunMode/LiveOverlay/CareSettings） |
| `SettingsBatch2Test.looseningApprovalNeedsOwner`（新） | hands_off 不写、`HandsOffPref` 仍 false、打开 approval 页、回执为 NeedsOwner 文案 |
| `SettingsBatch2Test.tighteningApprovalApplies`（新） | 先把 hands_off 打开，再说「每次都问」→ 直接写回 every，不导航 |
| `SettingsBatch2Test.overlayWithoutPermissionOpensGrantPage`（新） | 无权限 → `openSystem(OverlayPermission)`、偏好保持 false、回执为权限文案 |
| `SettingsBatch2Test.nonOwnerTurnCannotWrite`（新） | 队列回放的同一句 → 0 写入、无设置变化、回执 NotOwnTurn |
| `SettingsBatch2Test.aLockedSendPreviewCannotBeTurnedOff`（新） | sendPreview=false → `Failed(PolicyLocked)`，标志仍 true |
| `SettingsBatch2Test` 之外的既有 settings/prompt 测试 | `SettingToolTest`（fake port 补 `openSystem`）、`AppSettingsPortTest`、`ModelPromptsTest`（v4 + 新 id/页面 token）全绿 |

### 3.2 定向命令与退出码

| 命令 | 结果 |
|---|---|
| `:agent:testDebugUnitTest --offline --tests settings.* --tests ModelPromptsTest --tests PlannerJsonTest --tests eval.* --tests NoHardCodedCopyTest` + `:appui:testDebugUnitTest --offline --tests dev.pocketagent.appui.settings.* --tests i18n.AgentLocaleGateTest --tests think.EngineReplyTest` | EXIT=0 |
| `:appui:testDebugUnitTest --offline --tests SettingsBatch2Test` | EXIT=0（6 例） |

### 3.3 变异

| 变异 | 结果 |
|---|---|
| ① `AppSettingsPort` 把 `approval.mode=hands_off` 直接写入（不返回 NeedsOwner） | `SettingsBatch2Test.looseningApprovalNeedsOwner` FAILED，EXIT=1 |
| ② `EngineSession` 去掉 `origin != Owner` 闸门（任何来源都写） | `SettingsBatch2Test.nonOwnerTurnCannotWrite` FAILED，EXIT=1 |
| 两次改回后 | `SettingsBatch2Test` EXIT=0（6 例全绿） |

### 3.4 四模块全量（heavy.sh 锁内，`--offline --rerun-tasks`）

同一棵冻结树（代码文件 shasum 汇总 `a23a046c`，跑前跑后一致；报告文件除外）：

| 模块 | 退出码 | 用例数 | failures |
|---|---|---|---|
| `:m0c-core:test` | 0 | 620 | 0 |
| `:m0c-lib:testDebugUnitTest` | 0 | 197 | 0 |
| `:agent:testDebugUnitTest` | 0 | 908 | 0 |
| `:appui:testDebugUnitTest` | 0 | 396 | 0 |
| **合计** | 0 | **2121** | **0** |

## 4. 提示词与评测

- `planner-v4` 的 settings 段新增：10 个 id、各自值域、`care`/`runmode` 两个页面，以及「放宽审批/会占主屏的运行模式/持续连接修复/悬浮窗权限可能由程序要求主人亲手确认，你只提议，不要声称已改好」。
- 固定前缀仍然字节稳定；`prefixStaysByteIdenticalWithTimeAndNames` 与 `settingsSectionIsByteStable`（新 id/页面 token）全绿。
- 用例新增 23 条：zh 一侧每个新 id 至少一条 set；en 一侧每个新 id 至少一条 get；另有 zh/en 的放宽审批说法、「把语音改成本机识别」、sendPreview=false、on-device 英文说法。
- 在线评测仍由主控合并后跑（本单没有 key，不运行）。

## 5. 主控要接的 UI（没有写 Compose）

1. `AppSettings.port?.openPage`：新页面 wire 为 `care`、`runmode`（现有 `SettingsScreen` 的私有枚举已有 `Care`/`RunMode`，需要一个公开入口把 wire 映射进去；`approval` 已有页面）。
   `openSystem`：默认实现已用系统 Intent 打开「显示在其他应用上层」；若要自定义，可设置 `AppSettings.port?.openSystemPage`。
2. 设置页不需要新增控件：Voice/Call/Approval/RunMode/Live/Care 页面读的就是这些 store；改动由监听/重进页面刷新。
   `approval.sendPreview` 是 §5 的「新增策略页」，页面还没有；开关存储已就绪（`SendPreviewPref`），页面由主控按 §5 建。
3. 无其他 UI 字段：回执是普通 `Row.Assistant`，`NeedsOwner` 只调用已有的 open 回调。

## 6. 没做完 / 不确定

- **`approval.sendPreview` 的派发期执行尚未接**（M11 的审批矩阵）。本单只注册值与 PolicyLocked 规则；在 M11 前，把它设成 false 会被拒绝，但「读它来决定是否弹核对卡」的逻辑还没有调用方。
- `approval.mode=hands_off` 与 `device.runMode=auto/foreground` **即使当前值一样也会要求页面确认**：这是最保守的理解（每次这类请求都交给主人），没有做「已相同 → 直接回执」的优化。
- 悬浮窗权限的 `openSystem` 在生产上会启动系统页；Robolectric 测试用回调替代。若系统页不存在（极老 ROM），Intent 仍会由系统处理/失败，引擎已 `runCatching`，但回执仍说「去系统里允许」。
- 持续修复 `allowed` 只导航，不写；页面开关会写 `AccessibilityConsentPrefs.consent=Allowed` 并置 `asked=true`。这两条路径的结果一致。
- `tts.preview` 未登记（动作，不是偏好）；若主控希望一句话触发试听，需要一个动作变体（M10c/M04c），不是 SettingId。
- 新页 `care`/`runmode` 的导航字符串依赖 UI 侧映射；主控若改页面枚举名，只需改映射表。

## 7. 证据

- 全量日志：`/tmp/m04b-heavy/*.log`
- 测试 XML：`agent/build/test-results/testDebugUnitTest/`、`appui/build/test-results/testDebugUnitTest/`
- 代码 shasum 汇总：见 §3.4
