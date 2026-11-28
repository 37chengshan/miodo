# SMC-T · 思考档位的一个键：快照的 ModelRef + ReasoningRole

任务：证明并修掉「页面写一个键、请求读另一个键」的接线缺陷，只做数据层，不碰 Compose 布局。

## 事实

### 缺陷的形状（之前）

| 写入方 | 键 |
|---|---|
| `AppSettingsPort.reasoningRef()` | `ModelRef(settings.provider, settings.model)` — **legacy 单服务商** |
| `EngineSession.reasoningLevelInForce()` | 同上 |
| 请求（两个引擎） | `ModelRunSnapshot` 的 `RoleBinding.Ready`，即 `ModelRef(accountId, modelId)` |

两边不是同一个键，所以页面选中的档位永远不会到 wire 上，而且没有任何报错：chip 是选中的，请求里没有字段。
更糟的是 `ModelSnapshots.settingsOf()` 从来没有设置 `ModelSettings.reasoningLevel`，所以**任何**走快照的请求都带不了档位。

### 现在：一条规则

**档位按「快照的 `ModelRef` + `ReasoningRole`」存**，页面写、settings 句子写、两个引擎（含 failover 的每一环）读。

新增 `agent/.../model/ReasoningSettings.kt`：

| 入口 | 作用 |
|---|---|
| `ReasoningSettings.forApp(context)` | 应用内的那一份（`ReasoningStore.forApp` + `ModelSnapshots.forApp`） |
| `.identity(role)` / `.forRole(role)` | 该角色此刻解析到的 `ReasoningForModel`（account 的 ref） |
| `ReasoningForModel.options(role)` | `detect` + 该 account 的模型列表 hints + 用户手填档位 |
| `.level(role)` / `.writeLevel(role, wire)` | 读 / 写该角色那一格 |
| `.custom()` / `.setCustom(levels)` / `.clearCustom()` | 手填档位表 |
| `.wireFor(role)` | 按协议翻译成真正会发的值 |
| `.levelOf()` | `(ModelRef, ReasoningRole) -> String?`，正是 `ModelRunSnapshotFactory` 的入参 |

接缝三处：

1. `ModelSnapshots` 多了一个 `reasoningLevelOf` lambda（`forApp` 里接到 `ReasoningStore.forApp`），
   `resolve` 和 `resolveLegacy` 都传下去 → `RoleBinding.Ready.reasoningLevel` 每个角色各一格。
2. `ModelSnapshots.settingsOf(binding)` 把 `binding.reasoningLevel` 放进 `ModelSettings` —— 两个引擎造 client 都从这里走。
3. `LlmPlanner.activeFor(profile)`（failover 第 2..n 环的构造点）按 `profile.resolvedId()` 读 `Fallback` 那格。

`identity()` 刻意**不要求**可调用：档位是关于模型的偏好，不是「key 此刻能解密」。没有账号 / 没有 key 的新装机
也要能先选档位（`legacySettings()` 的空态用 `ModelSettings.default()`，和首个请求会发的模型一致）。
写入路径（`AppSettingsPort`、`EngineSession`）因此都用 `identity`，读取路径在角色可调用后按同一对读。

### 一个 UsageBook

`UsageBook.forApp(context)` + `UsageBook.shared(file)`：进程内**一个文件一个实例**。
之前 `AppSettingsPort.usageLine()` 和 `EngineSession` 各造一个，各自持有自己的列表并整份回写，
第二次 flush 会静默抹掉另一个记的账——症状只是总数在缩水。

### 顺手修的两处（否则整个 appui 编不过）

`ui-model` 的 `appui/.../ui/ModelSettings.kt` 引用的还是旧的 `ModelProbe.testConnection(...): TestResult`，
而 SMC-M 已经改成 `ModelProbeResult`；`ProbeFailure.Stale` 也没处理。只改了 17 行：类型、`Stale` 分支、
一个新字符串 `ma_fail_stale`。**没有改布局**。

## 测试

`./gradlew --offline -Pmiodo.unseeded <module>:testDebugUnitTest`

新增 `agent` `ReasoningWiringTest`（11 例），每例都对着上面那条规则：

| 用例 | 断言 |
|---|---|
| `aLevelThePageWritesReachesTheEncodedBodyForTheMainRole` | 页面写 → **实际编码出来的 body** 里有 `reasoning_effort` |
| `aFallbackCarriesItsOwnLevelIntoTheEncodedBody` | 备用模型那一环也带自己的档位（failover 以前直接丢） |
| `thePageAndTheRunResolveTheSameRef` | accountId ≠ providerId 时，只有 account 那个键被写 |
| `theLegacySingleProviderFormStillReachesTheWire` | 没账号的表单按 `LEGACY_ACCOUNT` 那一对工作 |
| `aRoleWithNoModelIsRefusedRatherThanWrittenUnderAnInventedKey` | 不猜键 |
| `writingALevelTheProtocolCannotCarryIsRefused` | effort 协议拒 budget；空值 = 恢复默认（不是拒绝） |
| `optionsAreDetectedFromTheAccountsCachedHintsAndTheOwnersLadder` | API 列表 → 手填覆盖 → 清掉回 API；非法表被拒 |
| `theVisionRoleHasItsOwnLevel` / `theVisionRoleFallsBackToMainOnlyWhenItNamesMain` | 视觉独立一格；`SameAsMain` 时按 Main 问 |
| `theAppsOneUsageBookIsOneInstancePerFile` | 同一文件同一实例，不同文件不同实例 |
| `anEmptyReadingIsNotEmptyByAccident` | 反向对照：没写就没有字段 |

| 套件 | 用例 | 失败 |
|---|---|---|
| `agent` | 2082 | 0 |
| `appui` | 730 | **9**（与本次改动无关，见「不确定」） |
| `mika-loop-core` | 1576 | 0 |

### 红-先（变异确认，都变红）

| 变异 | 变红 |
|---|---|
| `settingsOf` 不传 `reasoningLevel`、factory 不给 lambda（回到改前） | 5 例，含两个「到 body」的 |
| 页面按 `providerId` 建 ref（即原缺陷） | 5 例，含 `thePageAndTheRunResolveTheSameRef` |
| `ReasoningHints.of` 把 thinking **模式**当档位 | `aModelListEntryReachesTheCatalogueThroughOneBridge` |

## 推断（未在设备上验证）

- 真实设备上跑一遍「模型页选档 → 跑一个任务 → trace 里看到该字段」还没做；这是主控的 UI 验收项。
- 视觉 / 备用模型的档位目前只在数据层接通；UI 上还没有各自的 chip 行（不在本任务范围）。

## 不确定

- `activeFor()` 的「非派生 profile」分支（手写 `ProviderProfile`，id 不是 `account:model`）用主模型的档位兜底。
  手写列表是本仓库之前的逃生口，没有测试覆盖它现在的档位语义。
- `ui-model` 上 `ModelPageGateTest` + `DirectionGateShotsTest` 的 9 个失败与本次改动无关：
  `page=model` 现在挂的是 `ModelSettingsPage`（A 版），而这两个测试类断言的是旧单服务商表单的文案与控件。
  证据：`ModelPage()` 在 `540128fd` 上已无调用方，且这五个文件我的 diff 为空。
  但 `ui-model` 本身在 `540128fd` **编译不过**（`ModelSettings.kt` 的 `ModelProbeResult`），所以这些 gate
  在我改之前也跑不起来——它们不是被我弄红的，也不是从绿变红。
