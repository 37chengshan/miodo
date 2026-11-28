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
| `:agent:testDebugUnitTest` | 2146 | 0 | 1（既有设备用例） |
| `:appui:testDebugUnitTest` | 729 | 0 | 0 |
| `:mika-loop-core:test` | 1576 | 0 | 0 |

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
