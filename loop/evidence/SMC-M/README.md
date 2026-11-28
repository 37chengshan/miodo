# SMC-M · 模型设置的数据层（M1–M4、M8 + P0 快照契约）

分支 `37chengshan/smc-m`，基线 `37chengshan/mika-port` `2365d20f`（已吸收 F5C-B3 对 `MikaChatModel` 与
`OkHttpChatClient` 的改动）。未 push。

| commit | 内容 |
| --- | --- |
| `bed2cba7` | P0 契约类型 + M1 统一服务商目录 |
| `879b40b1` | M2/M3/M4/M8 数据层 + 控制器 + agent-native 设置键 |
| `aa1625d7` | 控制器死锁修复（`Mutex` 不可重入）+ 每个用例 60s 超时 |
| `fdb29e38` | 合入 `37chengshan/ui-smc` `8b5c58b3`（仅 NOTICE 冲突，取并集） |
| `e6145c1c` | 修附件回归 + 空读清空迁移的 P0 + Open Design 端点 |
| `bacbaca2` | 探测结果写明测的是谁；迟到的列表/探测按 configVersion 丢弃 |
| `3d0d3890` | 两个引擎从快照取主模型；视觉读角色；老配置独立解析 |
| `e4b06ec8` | 删除账户明确报告它带走了哪些角色（P0 item 6） |

## 交付面

| 需求 | 文件 |
| --- | --- |
| P0 模型运行快照 | `agent/.../model/ModelRunSnapshot.kt`（`ModelRef`、`RoleBinding`、`RoleUnavailable`、`ModelRunSnapshot`、`ModelRunSnapshotFactory`） |
| M1 服务商目录（合并两份表） | `agent/.../model/ProviderCatalog.kt`（`ProviderEntry`、`ProviderCategory`）；`Providers.all` 由它派生；旧 `ProviderPresets` 表删除 |
| M2 多服务商 + 模型列表 | `agent/.../model/ProviderAccount.kt`（`ProviderAccount`、`CachedModel`、`ModelFetch`、`ProbeFailure`）、`ProviderSettingsStore.kt`、`ModelSettingsController.kt` |
| M3 模型角色 / 视觉 | `ProviderAccount.kt`（`RoleChoice`、`RoleChoices`）、`ModelRunSnapshot.kt`、`agent/.../vision/VisionAccess.kt`（`VisionRoleAccess`）、`agent/.../llm/ProviderClients.kt`（`supportsImages`） |
| M4 备用模型 + 两引擎接线 | `agent/.../model/ProviderListBridge.kt`、`agent/.../agent/LlmPlanner.kt`、`agent/.../agent/mika/FailoverChatModel.kt`、`agent/.../agent/mika/MikaFailover.kt` |
| M8 本地服务免 key | `ModelPair.kt`（`stateOf`）、`ProviderCatalog`（`needsKey`）、`ModelSettingsController.addAccount` |
| 列表能力提示 | `agent/.../llm/probe/ModelProbe.kt`（`listModelDetails`、`geminiModel`、`openAiModel`） |
| agent-native 设置键 | `agent/.../agent/settings/Settings.kt`（`ModelMain`、`ModelVision`、`ModelFallback1/2`、`ModelAutoRefresh`、`ModelRefShape`、`RoleChoiceShape`）、`EngineSession.kt`、`Texts.kt`、`ResourcesTexts.kt`、`FixedTexts.kt`、`res/values*/strings.xml`、`appui/.../settings/AppSettingsPort.kt` |
| 参考出处登记 | `NOTICE`（Mika `settings/ProviderStore.kt`、`ProviderPresets.kt`；`core/model/ModelError.kt`） |

## 测试

命令（全部 offline、`-Pmiodo.unseeded`）：

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :mika-loop-core:test :agent:testDebugUnitTest \
  :appui:testDebugUnitTest -Pmiodo.unseeded --offline
```

| 测试类 | 项数 | 锁住的行为 |
| --- | --- | --- |
| `ModelRunSnapshotTest` | 9 | 三角色解析到各自的地址与 key 槽；快照里不含任何 key；`SameAsMain` 跟随主模型而不是拷贝；`Off` 不是错误；五种「不可用原因」各自独立；本地端无 key 是 Ready；key 不可读 ≠ 没有 key；`version()` 单调；重启后三个角色按 id 复原 |
| `ProviderCatalogTest` | 15 | 每个条目可被画出来（id/中英名/logo/品牌色/五类之一）；五个分类都有条目；自足条目地址可 normalize；无地址的条目明确「不能一键添加」；搜索可按中英名 / id / 分类 / 主机名；三家订阅服务商在册；未确认地址标 `needsVerification`；本地服务一律 `needsKey=false`；完全自定义的五个字段；主机匹配取更具体的路径；key 前缀都能指回存在的服务商 |
| `ProviderListTest`（改） | — | 预设相关三条改成断言 `ProviderCatalog`；`open-design` 无地址但仍需 key；所有本地服务免 key |
| `ModelSettingsControllerTest` | 19 | 添加后立刻拉列表；拉取状态是「发生了什么」；失败保留旧列表与旧时间戳；列表带上下文/工具/思考提示；手填模型刷新不丢；角色在用的模型保留并标 `missingFromList`；每日检查按账户按新鲜度（关闭开关后 `refreshIfStale` 不拉，显式刷新照拉）；改地址或 key 会作废旧列表并重拉；本地账户无 key 也能拉且不发 `Authorization`；有 key 的账户没 key 时零请求报 `BadKey`；旧配置的迟到回答不能覆盖新状态（删除账户后不复活）；三角色各自地址；备用链 ≤2 且不含主模型；删除账户带走 key、角色退回默认；删主账户后视觉角色不再跟随；粘贴 key 只建议不改动；探测记录回答过的模型 |
| `VisionRoleAccessTest` | 9 | 声明能看图的 custom 端点变 Ready（M3 的正题）；声明不能看则拒绝；目录说不能看的即使被角色选中也拒绝；关掉角色 ≠ 没配置；视觉角色可指向另一个账户并用它自己的 key；指向已删账户 → `AccountGone`；`SameAsMain` 用主账户的槽；无 key 的本地看图端也 Ready；**每个服务商 × 声明三态**下 `supportsImages` 与 `VisionAccess` 结论一致 |
| `FailoverChatModelTest` | 8 | 429 切到备用并记下 `a:m-a -> b:m-b rate_limited`（不含 URL）；401 只报告不遍历；402 不重试；5xx 遍历后交出真实失败；全链失败交**第一个**原因；成员无 key 是配置问题、不试别人；每角色思考档位来自快照；工具定义不被重建 |

## 集成回归（ui-smc `8b5c58b3` 合入后）

| 现象 | 根因 | 修法 |
| --- | --- | --- |
| `appui AttachmentEngineWiringTest`：发一张图给引擎，`attachments` 变成 `[]`，图片静默消失 | `Providers.CUSTOM` 的目录条目 `vision = false`，而 `ProviderClients.supportsImages` 以前对 custom 恒为 `true`；`EngineSession.attachmentsForModel` 因此把图过滤掉 | custom 条目的默认改回「能看图」（一个由 owner 自己配置的兼容端点应假设接受图片）；每账户仍可用 `visionDeclared` 覆盖为「不能」。新增 `VisionRoleAccessTest.anOwnerSelectedCompatibilityEndpointAcceptsAPictureByDefault` 固定这条规则，并断言显式 `false` 与文本模型仍然拒绝 |
| 同一提交暴露的 P0：`ProviderSettingsStore.read(legacy=null)` 会把**空状态**写盘，之后任何读者都看不到老配置 | 升级后的 owner（含带 seed 模型的测试 APK）打开模型页或设置工具先于第一个 plan 时，那次「空迁移」永久挡住真正的迁移 | 空结果不再写盘；新增 `readOrMigrate`，并给 `ProviderSettingsStore.forApp(context)` / `ModelSettingsController.forApp(context)` 一个把老配置一起带上的入口；控制器与设置端口的所有 `read` 都传 legacy。新增 `ProviderSettingsStoreMigrationTest`（5 项） |

变异：把 `read` 改回「空也写盘」→ `ProviderSettingsStoreMigrationTest` 2 项变红（已还原）。

## Open Design 预设

tt 11-28 确认端点 `https://amr-link.open-design.ai/v1`（OpenAI 兼容），已填入目录的 订阅 分组；
`defaultModel` 仍留空（由其模型列表决定）。Command Code 的地址仍无可靠来源，保留 `needsVerification = true`。

## Mutation（把改动去掉，测试必须变红）

| # | 改动 | 结果 |
| --- | --- | --- |
| 1 | `ModelRunSnapshotFactory` 里 `SameAsMain` 不再解析主模型（返回 `NotChosen`） | `ModelRunSnapshotTest.sameAsMainFollowsMainRatherThanACopyOfIt` 红 → 已还原 |
| 2 | （追加于下一提交） | |

复现方式：`cp` 原文件 → 改一处 → `./gradlew :agent:testDebugUnitTest --tests <类> -Pmiodo.unseeded --offline` → 还原。

## P0 收口（第三提交）

| 审查 P0 条目 | 做法 | 测试 |
| --- | --- | --- |
| 3 测试连接：结果写明实际测的是谁 | `ModelProbeResult(accountId, modelId, baseUrl, result)`；`testConnection` 只能更新**发起时那个 configVersion** 的成功标记 | `aProbeRecordsTheModelThatAnswered`、`aProbeThatFinishesAfterTheKeyChangedProvesNothingAboutTheNewOne` |
| 4 拉取列表：旧回答不能覆盖新状态 | `fetchOnce(account, startedAt)` 在同一把锁里比较 `store.version()`，不同则返回 `ProbeFailure.Stale` 且不写盘 | 同上（变异 #13） |

## 引擎接线（第四提交）

| 位置 | 变化 |
| --- | --- |
| `ModelSnapshots`（新） | 一个读口：`snapshot()` 解析账户/角色/凭据；`pairOf(binding)` 把一条绑定配成 `ModelPair`；`credentialOf` 只在真正调用时读槽。`forApp(context)` 同 `model_providers` + `ModelStorage.secrets` + 老配置。 |
| `LlmPlanner.plan` | 不再直接读 `ModelPair.state`，改读快照；不能用的角色按 `RoleUnavailable` 给出具体原因（未选 / 已关闭 / 账户已删 / 无地址 / 无 key / key 不可读）。备用链由 `ProviderListBridge` 从**页面同一份**角色派生。 |
| `EngineSession.mikaRunFactory` / `ModelDisplayPlanner.from` | 主模型取自快照，客户端与凭据成对。 |
| `EngineSession.visionFor` | 改读视觉角色（`VisionRoleAccess`），所以自定义服务商只要自己声明能看图就能用。 |
| `ModelRunSnapshotFactory.resolveLegacy` | 老配置走**独立**分支：直接用 `SecretStore.LLM`，不经过「迁移出来的 per-account 槽」。测试发现迁移会复制 key，于是删掉的 key 仍能被规划器读到；老配置只认一个槽。`settings.invalid` 也在这里检查。 |

`LlmPlannerTest` 的两条旧用例（轮换后的 key、不可用地址）正是上面两个缺陷的判据，接线后重新变绿。

## 三套件（最后一次，在 `37chengshan/ui-smc` 的 merge 上）

```
agent         tests=2030 failures=0 errors=0 skipped=1   （skipped 是既有的设备用例）
appui         tests=717  failures=0 errors=0 skipped=0
mika-loop-core tests=1576 failures=0 errors=0 skipped=0
```

## 事实

- `ModelRef.model` 改名 `modelId`，与审查 P0 的字段名一致；`ResolvedModel.model` → `modelId`。
- `ProviderSettingsStore.version()` 是 fencing token：每次 `write` +1，与内容是否相等无关。控制器在写入前记下
  版本、写入时再读一次 —— 迟到的拉取/探测因此不会覆盖新状态（有测试）。
- `CachedModel` 的全部能力字段可空。`null` = 服务商没说，不是「不支持」。
- `Providers.all` 完全由 `ProviderCatalog.all` 派生，含 `xai / zhipu / dashscope / kimi / groq / openrouter /
  siliconflow / command-code / opencode / open-design / ollama / lmstudio / local / custom`。
- `custom` 条目的 `baseUrl` 是空串（不是 OpenAI 的地址）：否则一个粘贴的 OpenAI 地址会匹配到「自定义」。
- `LlmPlanner` 现在优先读模型页的账户与角色（`ProviderListBridge`），手写列表退为后备；派生 profile 的 id 是
  `accountId:modelId`，key 从 `llm.profile.<accountId>` 读，不复制凭据。
- Mika 引擎的切换判定走 `MikaFailover`，它把 `ModelError` 映射到本仓库 `Failover.kt` 的规则；Mika 自带的
  `core/agent/Failover.kt` 对 `Auth` 会切换，与本仓库「错 key 处处相同」的规则冲突，故不采用。

## 推断（未设备验证）

- `refreshIfStale` 的调用点（app 启动 / 打开模型页）在 UI 侧，由主控接。本分支只提供方法与「每日检查」开关，
  **没有任何后台定时器**（按 tt 要求不用 WorkManager）。
- `setAutoRefresh` 把「每天检查」写成所有账户同一个值：设置 id 只有一个值，无法表达五个账户五个答案。若主控
  希望按账户分别设置，应改成每账户的 UI 开关直接写 `ProviderAccount.autoRefreshDaily`。
- 思考档位的存储由 SMC-T 负责；`ModelRunSnapshotFactory` 只接收「这个角色选的档位」参数，不自己读。

## 不确定 / 待主控

- Command Code / OpenCode 的地址：`opencode` 取自 Mika 预设表，`command-code` 无可靠来源 → 二者都标
  `needsVerification = true`，`command-code` 的 `baseUrl` 为空。**未查官方文档**（要求不读本机 env/key 文件，
  且本轮不联网取供应商页面）。
- 模型名默认值可能与当前官方列表不同（如 Gemini 的默认仍为 `gemini-2.0-flash`，`Providers.gemini` 早先是
  `gemini-2.5-flash`）。默认值只是表单占位，不写进账户。
- 视觉角色与主模型角色共用同一个 `ModelPair` 类型（都只有「地址 + 凭据」），所以 `VisionAccess` 的构造参数
  没变；`VisionRoleAccess` 是新增的唯一读口。若主控希望 `VisionAccess` 直接吃 `ModelSettingsState`，改一行即可。
