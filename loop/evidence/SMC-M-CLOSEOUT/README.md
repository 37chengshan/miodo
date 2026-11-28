# SMC-M 收尾 · 11-28

范围：`CLOSEOUT-SMC-1128.md` 中 SMC-M 负责的凭据 / store / probe 项（P0-1、P0-2、P1-4、P1-5、P2）。基线是
`37chengshan/ui-model` 的 `2e1eedd0`（本分支 HEAD 就是它）；本轮没有改任何 `appui/`（Compose/UI）文件，也没有动
`LlmPlanner` / `EngineSession` / usage 的 run 链。所有新用例都走页面真实入口（`ModelSettingsController` /
`ModelSnapshots` / `ProviderSettingsStore`），假 origin 全部是 `MockWebServer`，没有真实 key。

## 各项：红-before、修复、变异

| 项 | 红-before 用例（真实入口） | 修复 | 变异后观察到的失败 |
|---|---|---|---|
| P0-1 地址换 origin 不得带走旧 key | `AccountOriginBindingTest.movingAnAccountToAnotherOriginIsRefusedWithoutANewKey`、`aDifferentSchemeOrPortCountsAsADifferentOriginToo`；保存被拒、A 的配置和 key 原样、B 收到 0 请求 | `ProviderSettingsStore.saveAccount` 在写任何东西之前检查 origin；拒绝码用页已有的 `KeyEmpty`（“这里要 key”） | 删掉 origin 检查 → 两条用例都红 |
| P0-1 同源换 path / 带新 key 换 origin / 无 key 账户 | `changingOnlyThePathOnTheSameOriginKeepsTheKey`、`movingAnAccountWithANewKeyInTheSameEditIsAllowed`、`anAccountWithNoStoredKeyMayMoveFreely`、`movingWithABlankKeyClearsTheSlotInsteadOfCarryingIt` | 同源只看 scheme+host+port；带 key 的移动是所有者同意；空 key 移动则清槽（账户变 needs-key），不发出请求 | 同上（检查被删时这些用例仍绿，说明拒绝只作用于该拒绝的路径） |
| P0-1 地址+key+版本必须是一对 | `aPairIsNeverBuiltFromAnAddressAndAKeyFromDifferentWrites`：写者在 key 写完后被闩锁卡住，读者此时请求 account+key pair | `ProviderSettingsStore.pair` 与 `saveAccount` 共用同一把锁；key 先写、state 后写，失败回滚 key | 把 `pair` 的读取移出锁 → 读者看到“旧地址 + 新 key”，用例红 |
| P0-1 已有 run 快照不得读走新 key | `aFrozenRunBindingStopsResolvingOnceItsOriginMoved`：A 的快照绑定在 A→B 后解析为 null，新快照拿到 B+新 key | `ModelSnapshots.credentialOf` 经 `ProviderSettingsStore.credentialFor` 校验地址同源与协议；legacy 绑定走 `ModelPair.LOCK` 并核对地址 | 让 `credentialOf` 直接读槽 → 旧绑定读到 `sk-for-b`，用例红（第 223 行 assertNull） |
| P0-2 删除最后一个迁移账户 ≠ 从未迁移 | `LastAccountDeletionTest.deletingTheOnlyMigratedAccountLeavesBothEnginesNotConfigured`（真实 `LlmPlanner.plan` + `ModelSnapshots.snapshot`，假 origin 请求数 0）、`aSavedEmptyListIsAuthorityOverALegacySettingThatIsStillOnDisk`、`theDeletionSurvivesARestartEvenWithTheLegacyFileIntact`、`deletingEverythingThenAddingAnAccountIsNotAMigration` | `decode` 把空数组解码成“所有者保存的决定”；`readOrMigrate` 只在根本没有状态文档时才回退旧配置；旧配置和旧 key 仍留在磁盘给降级 | 把空数组解码回 null → 3 条删除用例红，删除的账户复活 |
| P1-4 连接测试要有工具腿且三态 | `ConnectionTestVerdictTest.aModelThatCallsTheProbesToolWorks` / `aModelThatAnswersInProseIsConnectedButCannotDriveATask` / `aCallForAnotherToolOrWithBrokenArgumentsIsNotAToolCall` / `aWrongKeyIsStillAWrongKeyAndNotAMissingTool`；`ToolProbeTest.aMalformedToolCallIsNamedAsABrokenToolFormat` | 控制器 `testTools()` 先跑连通性、再跑 `ToolProbe`；工具腿校验工具名与“参数是 JSON object”；`WrongTool` 独立于 `NoToolCall`；两条腿都用注入的 `ModelProbe`/`ToolProbe`。传输层改为 `lenientToolArguments = true`，否则坏参数会先变成 `Malformed` 失败，页面无法说“工具格式不对” | `lenientToolArguments=false` → 坏参数用例红（`Fails` cast 到 `ToolsFailed` 失败），提示仍是“传输错误” |
| P1-4 移除 stderr 原始输出 | 代码审查（`grep System.err|println|printStackTrace` 无命中） | 删除 `ToolProbe` 通用 catch 的 `System.err.println`；注释说明该消息可能引用被拒 header（即凭据） | —（删除项无行为测试；保留原行为会再次把异常文本写到 stderr） |
| P1-5 版本检查 + markVerified 同一临界区 | `ConnectionTestVerdictTest.aResultMeasuredOnAnOldConfigurationDoesNotMarkTheNewOne`（probe 在途时换 key，旧成功不标新配置）；`theResultNamesTheConfigurationItMeasured` 断言 accountId/baseUrl/model/configVersion | `markVerifiedIfCurrent` 的 `store.version()` 比较和写 mark 都放进 `ProviderSettingsStore.transaction`（store 锁，settings-port 写入也被排除），不再只靠 controller 锁 | 版本检查与写入拆开时，公开入口没有可观察的交错点；本项以“检查+写入同一 transaction”的结构 + 在途结果用例作为证据，**不声称**已复现那微秒级交错 |
| P1-5 旧绿灯不得留给新配置 | `aKeyChangeClearsTheGreenMarkItWasNotMeasuredWith`：工具探测成功 → 换 key → `verifiedModels` 为空 | `saveAccount` 在地址/协议/key 任一变化时清 `verifiedModels`，同时 `configEpoch +1` | 去掉 `verifiedModels = emptySet()` → 用例红 |
| P2 改配置后的 fetch 不得被旧 flight 吞掉 | `aFetchIssuedAfterAConfigChangeIsNotSwallowedByTheOldFlight`：旧 A 请求被卡住时改到 B 并保存；B 收到 1 条请求、页面显示 B 的列表；旧响应最后返回也不覆盖新结果 | flight 以 `ProviderAccount.configEpoch` 为标签；旧 flight 不许删/发布新 flight 的行；发布用 `state.update` + 身份检查 | 忽略 epoch（旧代码只按 accountId 合并）→ B 请求数 `expected:<1> but was:<0>`，用例红 |
| P2 state+version 一次写、尊重布尔 | `ProviderSettingsWriteTest.theStateAndItsVersionLandInOnePutAll`、`aRefusedWriteLeavesNeitherANewStateNorANewVersion`、`anEditWhoseStateWriteFailsRestoresTheKeyAndSaysNotSaved`、`aNewAccountWhoseStateWriteFailsLeavesNoKeyBehind` | `write` 用一次 `putAll(state, version)`，false 时把旧字节放回；`saveAccount` 在 state 写失败时回滚 ciphertext 并返回 `NotSaved`；controller 的角色/模型/删除写都改成检查布尔 | 拆成两次 `put` 且恒返回 true → 四条用例全红 |

## 三套件（offline，`-Pmiodo.unseeded`）

| 套件 | 用例 | 失败 | 跳过 |
|---|---|---|---|
| `:agent:testDebugUnitTest` | 2167 | 0 | 1（既有设备用例） |
| `:appui:testDebugUnitTest` | 737 | 0 | 0 |
| `:mika-loop-core:test` | 1576 | 0 | 0 |

（R2 之后重跑；上一轮的 2146/729 数字留在 git 历史里。）

全部在最后一次编辑之后重新跑过（`--rerun-tasks` 用于 mika；agent/appui 因源码变化自然重跑）。

## 需要主控接的页面部分（appui 不在本轮改动内）

- 详情页的“测试”按钮应改调 `ModelSettingsController.testTools(accountId, model)`：`verdict` 是
  `Works / ToolsFailed(NoToolCall|WrongTool|MalformedArguments) / Fails(TestResult)` 三态；`result` 保留旧的
  `TestResult` 文案。只跑连通性的调用方仍可用 `testConnection`。
- **地址保存必须和 key 同一次调用**：详情页现在的地址保存只传 `baseUrl`（`ModelSettings.kt:751`），store 会按
  P0-1 拒绝。页面需要在同一个表单里把已填的新 key 一起传给 `updateAccount(baseUrl = …, key = …)`；否则“先存 key、
  再存地址”会第二次被拒——因为那个 key 是在旧 origin 上存的，store 无法把它当成新 origin 的同意。控制器 API
  已支持这次合并写入。
- 页面比较 `ModelProbeResult.configVersion` 与 `ProviderSettingsStore.version()`（或换 key/地址时直接清结果）来丢弃
  过期结果；`accountId/baseUrl/model` 用来把“测的是谁”写进结果行。
- 地址换成另一个 origin 且没有在同一表单里填新 key 时，保存返回 `ModelSettingsProblem.KeyEmpty`。这里**故意复用了
  页已有的“Key 是空的 / a key is required”文案**，因为 `appui/ModelSettings.kt` 的 `problemTexts()` 是穷举
  `when`，新增枚举值会让 appui 编译失败；如果主控要独立文案，再加枚举值 + 两语言字符串即可，agent 行为与测试不变。
- 地址/key 任一变化现在会清 `verifiedModels`，页面“已测通”会自动消失。

## 事实与风险

- `ProviderSettingsStore.write` 的返回类型从 `Unit` 变成 `Boolean`；`VerifiedModelRecorder` 等忽略返回值的调用点
  仍然编译（Kotlin 允许），但“页面保存成功”的判定只在 controller 里看这个布尔。
- 迁移的旧配置与旧 key 仍原样保留在磁盘（降级可读）；快照的 legacy 分支只在“从未接管”时使用它，且
  `credentialOf` 会核对 legacy 地址/协议。
- 账号写顺序固定为 key 先、state 后：进程在两者之间被杀，磁盘上是“旧地址 + 新 key”（请求会鉴权失败，不会把旧
  key 发到新 host）；反向（新地址 + 旧 key）在代码里不会发生：state 写失败会回滚 key。
- 没有真实凭据、没有真实服务调用；全部是 `MockWebServer` 假 origin。
- 本分支相对 `2e1eedd0` 只动 `agent/`（见 `git diff --stat`）。

# R2 · 跨实例/跨重启配对（P0-1b）、逐账户 staleness、P1-5 epoch

## 改法（事实）

- **凭据代**：`ProviderAccount.credentialGeneration`（0 = 历史槽 `llm.profile.<id>`）。`keySlot` 由它决定，
  新一代的槽是 `llm.profile.<id>#<n>`。
- **保存顺序**：新 key 先写进 `generation + 1` 的槽，再把账户的 `credentialGeneration`、地址、`configEpoch`
  一起放进**同一个 `putAll`**；提交成功后才删除旧代槽。进程在两次写之间被杀（或回滚被存储拒绝）时，磁盘上的
  state 仍指向旧代 → 重开只读到旧地址+旧 key；暂存槽没有任何账户指向它。
- **锁**：`ProviderSettingsStore` 的 `STORE_LOCK` 移到 companion（进程内所有实例共享，`forApp` 每次新建也覆盖）。
  `pair()`、`credentialFor()`、`saveAccount()` 与全部整文档改写在同一个锁里；整文档写入一律
  `transaction { read 最新文档 → patch → write }`，不再拿旧文档整份写回。
- **精确到账户的 fence**：`ProviderAccount.sameDispatch` = `configEpoch + keySlot + baseUrl + wireId`。列表拉取的
  成功写回与 `markVerifiedIfCurrent` 用它，而不是全局 `version()`；另一个账户的保存不会再把本账户在途结果判 Stale。
- **P1-5**：`ModelProbeResult` 新增 `configEpoch`（账户自己的代），与既有 `configVersion` 并存；页面现在可以
  用 `a.configEpoch` 比较（appui 已按 `a.configEpoch` 重建结果槽）。
- **SecretStore 返回值**：`remove` / `restore` 返回 `Boolean`；`ProviderSettingsStore.putKey`（清空路径）与
  `forgetKey` 读取它，删除被拒时返回 `KeyNotSaved`，不再声称“已清空”。提交后的旧槽清理是 best-effort：
  删除被拒只留下一个没有账户指向的孤儿 ciphertext，永远不会被当成某个请求的凭据。
- **旧 planner 的 raw-slot 读取**（`llm.profile.<id>` 固定槽）在换代后会找不到 key（安全失败），不会拿错 key；
  SMC-T 正在把这些路径迁到 `ModelSnapshots.credentialOf`。本轮**没有**改 `ModelSnapshots.credentialOf` 与
  `ModelSettingsController.dispatchTarget` 的形状；只给 `ProviderSettingsStore.credentialFor` 加了一个默认 null
  的第 4 参数（binding 的 keySlot），`ModelSnapshots.credentialOf` 传入它。

## 红-before（变异，均已实跑）

| 变异 | 观察到的失败 |
|---|---|
| 配对锁改回实例字段（`pair`/`transaction` 各自 `synchronized(this)`，旧行为） | `aPairIsNeverBuiltFromAnAddressAndAKeyFromDifferentWrites` 红（另一实例的读取在写者暂停期间完成） |
| 同一实例锁变异下跑整文档写者 | `aRoleWriteThatReadAnOldDocumentCannotUndoACrossOriginMove` 红（setAutoRefresh 的旧文档把 B 写回 A） |
| 新 key 仍写账户当前槽（不做 generation） | `aKeyStagedByAKilledSaveIsNeverUsedAfterRestart` 红：重开向 A 发的是 `sk-new` |
| 拉取成功写回重新用全局 `version()` 做 fence | `twoAccountsFetchingConcurrentlyBothKeepTheirLists` 红：B 先写后 A 的列表被判 Stale |
| `SecretStore.remove` 恒返回 true | `SecretStoreTest.aRefusedDeleteIsReportedAndTheCiphertextStays`、`ProviderSettingsWriteTest.aRefusedKeyClearIsNotReportedAsCleared` 红 |
| （上轮）成功列表字段不 redact | `SuccessFieldEchoTest` 两条全红：marker 进 persisted state/UI/usage |
| （上轮）空账户数组解码回 null | `afterARestartThePageAndThePlannerSeeNeitherTheDeletedAccountNorTheLegacySetting` 红 |

对 `setAutoRefresh` 只去掉 `transaction` 的单独变异在共享锁下仍绿：锁本身把读和写之间隔开了，这正是
“进程内共享锁”与“事务内 patch 最新文档”两层要一起才成立的地方；上表的“实例锁”变异复现的是旧代码的真实组合。

## 本轮新增/修改的用例

- `AccountOriginBindingTest.aPairIsNeverBuiltFromAnAddressAndAKeyFromDifferentWrites`：两个 store 实例、同一 fake KV。
- `AccountOriginBindingTest.aKeyStagedByAKilledSaveIsNeverUsedAfterRestart`：key 已落盘、config 未落盘、回滚也被拒。
- `AccountOriginBindingTest.aRoleWriteThatReadAnOldDocumentCannotUndoACrossOriginMove`：整文档旧写者的负控。
- `AccountOriginBindingTest.twoAccountsFetchingConcurrentlyBothKeepTheirLists`：逐账户 staleness。
- `SecretStoreTest.aRefusedDeleteIsReportedAndTheCiphertextStays` / `aRefusedRestoreIsReportedAndTheSameSnapshotCanRetry`。
- `ProviderSettingsWriteTest.aRefusedKeyClearIsNotReportedAsCleared`。
- `ConnectionTestVerdictTest.aResultCarriesTheAccountEpochItWasTakenOnAndASaveMovesIt`，并在目标用例里断言 `configEpoch`。
- `VerifiedModelRecorder.note(binding)` 现在在一个 store 事务里比较 binding 的槽代/协议/同源地址后再写；Mika 的
  `note(accountId, modelId)` 没有身份可比较，仍留给 run 链在 SMC-T 侧传真实 binding。

## 事实与风险

- `ProviderSettingsStore.write`、`read`、`pair`、`credentialFor` 全部在新全局锁下；跨进程（Android 单进程）不适用；
  跨“进程被杀”由提交的 generation 覆盖。
- 旧代 orphan 无法枚举清理（`KeyValueStore` 没有 list 接口）；每代最多一个，且没有账户引用，无法被请求使用。
- `SecretStore.remove/restore` 的返回类型从 `Unit` 变 `Boolean`；忽略返回值的调用点（legacy `ModelSaver`、
  `ProviderListStore`）仍编译。
- 三套件在最后一次代码编辑后重跑（见下）。

## R3 · 删除最后一个无生产的固定槽写入口

`ProviderSettingsStore.putKey`（直接写账户当前槽、不递增代次）已删除；密钥写入只剩 `saveAccount` 的
“暂存下一代 → 原子提交指针”路径。唯一使用它的测试 `ProviderSettingsWriteTest.aRefusedKeyClearIsNotReportedAsCleared`
改为走页面的 `ModelSettingsController.setKey(accountId, "")`，仍断言被拒的清空返回 `KeyNotSaved`、旧密文还在、
已提交代次没有移动。`ProviderListStore.putKey` 是另一个类（手写 provider 列表的旧槽），不在此范围。

R3 三套件（在 `76c4f9b4` 之上、最后一次编辑之后）：`:agent` 2177/0（1 skipped）、`:appui` 737/0、
`:mika-loop-core` 1576/0。
