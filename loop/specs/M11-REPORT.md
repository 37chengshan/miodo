# M11 · 系统 Intent 收口与安全 —— 报告

分支 `wa/m11-sysintent`，基于已含 M03 的 integrate（`aac95ce`）。只做非 UI 部分，没碰任何 `@Composable` /
`appui/ui/*`；没读也没写 `local.properties` / `seed-model.properties` / `env.md`。

## 1. 改了什么

| 文件 | 改动 |
|---|---|
| `m0c-core/.../sysintent/SystemIntent.kt` | 新增 `SystemIntentResult`（`Started` / `NeedsOwner(reason)` / `Refused(code)`）、`OwnerReason`、`Refusal`（7 个 code，带 `wire` 稳定名）、`IntentHandler` / `IntentHandlerAnswer` / `IntentHandlerResolver`；`SystemIntents.check()`（校验 → handler → 审批需求）、`invalid()`（严格 extras）、`handlerRefusal()`（系统应用 / 工作资料）、`settingsRefusal()`（未知页 → NotSupported）；`SettingsPage.DATE`；删掉没人用的旧 `Failure` 枚举（词汇统一到 `Refusal`，`wire` 名与 `ActionResult.reason` 一致） |
| `m0c-core/.../sysintent/IntentCommand.kt` | `DATE` → `android.settings.DATE_SETTINGS` 的 shell 形式（`when` 编译期强制） |
| `m0c-core/.../engine/EngineConfig.kt` | 新增 `intentHandlers: IntentHandlerResolver`，默认 `UNKNOWN`（宿主答不了，不等于「没有 handler」） |
| `m0c-core/.../engine/ApprovalEngine.kt` | `submit()` 在 **任何 prepare / 审批 / 观察之前** 对 `ActionParams.System` 跑 `check()`：`Refused` → `reject(code.wire)`，`NeedsOwner`/`Started` 放行（审批仍由现有 `SensitivityRules` → `requestIntentApproval` 路径走，单一来源） |
| `m0c-core/.../engine/DispatchGate.kt` | `dispatch()` 在 **`inputBackend.prepare` 之前** 拒绝「需要主人确认但没有 approval」的 intent（`not_approved`），这是审批被绕过的最后一道闸；挪到 prepare 之后会被 oracle 测试抓住（变异②） |
| `m0c-lib/.../SystemIntentsAndroid.kt`（新） | 唯一的 `SystemIntent → android.content.Intent` 构造点（原来藏在 `DeviceBackends.buildIntent`），以及唯一的 handler 事实来源：`FLAG_SYSTEM / FLAG_UPDATED_SYSTEM_APP` → `system`；uid 的 per-user 段（`uid / 100000`）→ `currentProfile`；`PackageManagerIntentHandlers` 供引擎注入 |
| `m0c-lib/.../DeviceBackends.kt` | `prepare()` 对 `ActionParams.System` 再跑一次 `check()`（数值/handler/未审批 → 对应 code，什么都不准备）；`commitIntent`（主屏）与 `commitIntentOnDisplay`（VD，走 lease shell）在**构造并启动前**校验 handler 是系统应用且在当前资料；结果统一成 `SystemIntentResult.wire`（`no_handler` / `third_party_handler` / `work_profile` / `not_approved` / `invalid_extras` / `launch_failed` / `not_supported` / `intent`）；每次尝试一行 `intent` journal（outcome、display、action、cause 类名、掉掉的 text extras），不记屏幕内容 |
| `m0c-lib/.../M0cService.kt` | `EngineConfig` 注入 `PackageManagerIntentHandlers`；debug 的 `systemIntentFor("settings")` 不再把未知页悄悄换成 WIFI（改成不构造 → 不发送） |
| `agent/.../Texts.kt` / `ResourcesTexts.kt` / `FixedTexts.kt` | 新增 7 个 `TextKey`（`IntentNoHandler` … `IntentNotSupported`） |
| `agent/.../IntentCopy.kt`（新） | `Refusal → TextKey` 与 `wire → Refusal` 的往返（卡片拿到的 `ActionResult.reason` 就是 wire 名） |
| `agent/src/main/res/values(-en)/strings.xml` | 7 条中英文案 |
| `agent/.../display/ModelDisplayPlanner.kt` | `open_settings` 的工具枚举补 `date`（新页模型才点得到） |

### 行为对照 spec

1. **标准结果**：`Started` / `NeedsOwner(OwnerReason)` / `Refused(Refusal)`。`Started` 的含义写死了：审批前是
   「没有任何东西挡在它和系统之间，可以发送」，启动层在系统接受后回报同一个值——同一个词，从不覆盖拒绝。
   7 个 code：`NoHandler`、`ThirdPartyHandler`、`WorkProfile`、`NotApproved`、`InvalidExtras`、`LaunchFailed`、
   `NotSupported`，每个一个中英字符串（`IntentCopy`）。
2. **handler 校验**：`resolveActivity` → `ApplicationInfo` → `FLAG_SYSTEM|FLAG_UPDATED_SYSTEM_APP` 才放行；
   第三方 → `Refused(ThirdPartyHandler)`。引擎在**审批之前**问（宿主答不了时 `UNKNOWN` 不拒绝），输入层在
   **启动之前**用同一套判断再问一次——两处同源（`SystemIntents.handlerRefusal`），不是两套约定。
3. **顺序**：引擎 `submit` 里 resolve + 校验 → 现有审批（`requestIntentApproval`）→ `dispatchApproved` →
   闸门 `prepare`（这里才构造 preparation）→ commit（这里才 `startActivity` / lease shell）。未批准时
   `prepare` 与 `startActivity` 都不会跑——闸门在 `prepare` 之前就拒（测试见 §2，变异②证明这条位置的意义）。
4. **extras 严格**：小时 0–23、分钟 0–59、day ∈ 1..7 且最多 7 个、秒数 1..`MAX_TIMER_SECONDS`(24h)、
   `begin>0`、`end` 若存在必须 `> begin`、标题非空；不合法 → `Refused(InvalidExtras)`，**不再 coerce**
   （旧 `IntentCommand.forDisplay` 会把 25 点压成 23 点、0 秒压成 1 秒——那是在替主人改主意）。
5. **open_settings 白名单**：新增 `DATE`；未知页 `settingsRefusal()` → `Refused(NotSupported)`，debug 路径不再
   回落到 WIFI，模型工具枚举也只列白名单（模型点不到未知页）。
6. **审批悬浮层**：门禁的 `own_ui` 规则（own package 非白名单 activity、`ACCESSIBILITY_OVERLAY`、`SYSTEM`
   窗口）在绑定虚拟屏下同样生效；新测试证明注入点落到自家审批卡上时 `own_ui` 拒绝、不 prepare、不注入。

## 2. 测试

| 测试（oracle 名） | 文件 | 钉住的性质 |
|---|---|---|
| `SystemIntentApprovalTest.thirdPartyHandlerNeverReceivesPreparedIntent` | m0c-core | 解析到第三方 clock → `third_party_handler`，**主人不被问**、`prepare` 为空、不发送 |
| `SystemIntentTest.beforeApprovalDoesNotPrepareOrStart` | m0c-core | 直接调闸门（无 approval）→ `not_approved`、`prepare` 未跑、无注入；再走引擎：主人被问一次、`prepare` 为空、不发送 |
| `SystemIntentTest.invalidExtrasAreRefusedWithoutLaunch` | m0c-core | 每种工具各一例（alarm 25:00/60 分/第 8 天、timer 0/超上限、event end=begin/空标题）→ `invalid_extras`、不 prepare、不启动；边界值（23:59、1 秒、24h、end=begin+1）放行 |
| `SystemIntentTest.unknownSettingsPageIsNotSupported` | m0c-core | 未知页/null → `NotSupported`，`wifi`/`date` 放行；每一页都有 shell 形式（新增页忘映射会红） |
| `DisplayBindingTest.injectedActionCannotHitOwnApprovalOverlay` | m0c-core | 绑定屏幕 4 上，落在自家 overlay（Allow 按钮）的注入 → `own_ui`、不 prepare、不注入 |
| `SystemIntentTextsTest.everyRefusalHasChineseAndEnglish` | agent | 每个 code 中英都在、文案不含机制词、7 个 code 一一对应不同句子、wire 名互不相同 |
| 附加：`aHandlerInAnotherProfileIsRefusedRatherThanSentIntoIt` | m0c-core | `work_profile` 可产出（不是死代码） |
| 附加：`SystemIntentTextsTest.aRefusalNameCanBeReadBackFromTheDevicesAnswer` | agent | `wire → Refusal` 往返，未知名 → null |

### 退出码

| 运行 | 退出码 |
|---|---|
| `:m0c-core:test --tests "*SystemIntent*" --tests "*DisplayBindingTest*" :agent:testDebugUnitTest --tests "*SystemIntentTextsTest*" --tests "*ModelDisplayPlannerTest*"` | 0 |
| 四模块全量（`bash loop/tools/heavy.sh M11 … --rerun-tasks`） | **0**（agent 862 / appui 362 / m0c-core 615 / m0c-lib 192，共 2031 tests，0 failures，0 errors） |

## 3. 变异（要求的两条）

| 变异 | 结果 |
|---|---|
| ① `SystemIntents.handlerRefusal()` 去掉 `!system -> ThirdPartyHandler` 分支 | **exit=1**，`SystemIntentApprovalTest > thirdPartyHandlerNeverReceivesPreparedIntent` 红 |
| ② `DispatchGate.dispatch()` 把「无 approval 的 outward intent」检查从 `prepare` 之前挪到 `prepare` 之后 | **exit=1**，`SystemIntentTest > beforeApprovalDoesNotPrepareOrStart` 红 |
| 改回后同一命令 | **exit=0**（两条都重跑过） |

## 4. UI 该接的字段（主控来接）

- **失败原因**：`ActionResult.reason` 就是 `Refusal.wire`；用 `IntentCopy.refusalOf(reason)` 取回 code，
  再 `IntentCopy.key(code)` 得到 `TextKey`（中英资源已就位）。
- **没有新状态类**：intent 的审批沿用现有 `FlowResult(approval = …)` 与 `Approval.effectDigest`（卡片两行
  「标题 / 时间·地点」由 `SystemIntents.cardFacts` 提供），UI 不需要知道什么是 intent。
- **journal**：`intent` 事件新增 `result`（标准名）、`ok`、`action`、`cause`（仅类名）、`droppedText`；旧字段
  `actionId`/`display` 保留。

## 5. 没做 / 不确定

- **设备腿没跑**（本项只要 L0/L1，spec 不用模拟器/真机）。所以「`resolveActivity` 在真机上对
  `SET_ALARM` 返回的是否 `FLAG_SYSTEM`（vivo 换成自家时钟时会不会被误判成第三方）」只有 JVM 证据：
  判定本身是纯函数（`handlerRefusal`），输入是 `IntentHandler`，测试覆盖了三种 answer。
- **`WorkProfile` 的判定用 uid 的 per-user 段**（`uid / 100000`），没有用隐藏 API；若 OEM 对特殊 uid 用了别的
  编码，这条只在 `system=true` 时也不放行（当前逻辑是先判 profile 再判 system）——真机上值得用一条
  `mute`/`intent` journal 复核。当前 `resolveActivity` 默认只解析本资料，所以这条在真机上通常不会触发。
- **`Started` 的双重含义**（可发送 / 已被系统接受）是刻意的；如果主控更想要「预检返回
  `MaySend`」这样的第四值，改 `SystemIntents.check` 一处即可。
- **模型工具层**：未知 settings 页在规划器里仍是 `DisplayTool.Wait`（白名单枚举让模型点不到，`Wait` 只是
  不花钱的空转）；要把它变成一次可见的 `NotSupported` 步骤需要改 loop 的 `DisplayTool`/步骤语义（超出非 UI
  范围，未做）。
- **引擎只判 `ActionParams.System`**：`Launch`（打开 App）不走这条，仍是原有的 launch gate。
