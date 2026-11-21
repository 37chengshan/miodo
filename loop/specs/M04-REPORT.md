# M04 · Agent-native 设置（第一批，非 UI 部分）

工作区 `/tmp/pa-m04`，分支 `wa/m04-settings`，基线 `t10/integrate` 5bfd51d。没有 push，没有切分支。
本单只做非 Compose 部分：设置类型与解析、入口分流、appui 非 Compose 适配器、状态类监听、资源字符串、测试；Compose 接线留给主控。

## 0. 结论

1. 「你的名字就是澄闪了」现在由规划器识别成**设置提案**，在 App 解析 / 建屏 / 建任务卡之前处理：只写 `persona.agentName`，
   App 解析、launch、建屏各 0 次，回一行助理回复。同一句来自队列回放或定时触发时，一行都不写。
2. 第一批四个 id（`persona.agentName`、`persona.ownerName`、`appearance.theme`、`live.fps`）都是**闭合**的：未知 id、超长名、
   控制字符、非法主题、非法帧率都变成一句澄清问题，绝不猜值、绝不写入。
3. appui 适配器写的就是页面原来的 SharedPreferences key（Names / AppearancePrefs / LiveFpsPref）。三个状态类现在监听
   SharedPreferences，所以「说完名字，界面立刻是新名字」，重启后也保留。写后读回，读回不一致算失败。
4. 规划器 system prompt 中英各加一段固定字节的设置说明（不插日期/名字/状态），两次构造字节相同。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/src/main/java/dev/pocketagent/agent/settings/Settings.kt`（新） | `SettingId`（封闭枚举 + 归一化：trim、NFC、拒绝控制字符、名字 ≤20、主题 system/light/dark、帧率 30/60/90/120）、`SettingChange`、`SettingProblem`、`SettingsPage`（8 个只导航页）、`SettingsRequest`（Set/Get/Open/Clarify）、`SettingWriteResult`、`SettingsPort`、`OwnerInputOrigin`（Owner/Queue/Schedule） |
| `agent/src/main/java/dev/pocketagent/agent/settings/SettingsJson.kt`（新） | 解析 `{"settings":{...}}` 的三个 action；任何不认识的东西 → `Clarify`，不生成 Set |
| `agent/.../AgentTypes.kt` | `AgentPlan` 新增 `settings: SettingsRequest? = null`（默认 null，旧构造点全部不受影响） |
| `agent/.../LlmPlanner.kt` | `PlannerJson.parse` 在要求 title/app/steps **之前**先读 `settings` 对象，设置提案不会被当成任务解析失败 |
| `agent/.../ModelPrompts.kt` | `settingsBlock(zh/en)`：id、值域、页面、三个例子（「你的名字就是澄闪了」/「以后叫我澄闪」/「打开澄闪」），固定字节 |
| `agent/.../EngineSession.kt` | 构造参数 `settingsPort`；`sendInternal(origin)`（默认 Owner；drainQueue=Queue；beginScheduled=Schedule）；计划结果 `settings != null` 时在 blocklist/包解析/apps/建屏/任务卡之前 `applySettings`；回执、失败、get、open、澄清、非本人来源各一条；scheduled 来源补 `reportWindowInterrupted` |
| `agent/.../{Texts,ResourcesTexts,FixedTexts}.kt` + `res/values(-en)/strings.xml` | 18 个 TextKey 与中英资源（成功 4 类、清除 2、失败、open、澄清、非本人、get 4 + 默认名 1、主题词 3） |
| `appui/src/main/java/dev/pocketagent/appui/settings/AppSettingsPort.kt`（新） | `SettingsPort` 的 SharedPreferences 实现（同名同 key；写后回读）；`open(page)` 走可注入回调；`AppSettings` 保存进程内唯一实例；`SettingsKeys` 常量 |
| `appui/.../ui/Names.kt` | `MAX_NAME` 引用 `SettingId.NAME_MAX`；key 用 `SettingsKeys`；加 SharedPreferences 监听，`agent/user/asked` 随存储更新 |
| `appui/.../ui/AppearancePage.kt` | `AppearancePrefs` 三字段改为 state 快照 + 存储监听；`PREFS` 常量公开（只改状态类，没动任何 `@Composable`） |
| `appui/.../ui/VdPages.kt` | `LiveFpsPref.KEY` 公开、`choices` 取 `SettingId.FPS`、加监听（只改状态 object，没动 `LiveViewPage`） |
| `appui/.../MainActivity.kt` | 构造 EngineSession 时注入 `AppSettingsPort`（`AppSettings.port` 单例；onCreate 非 Compose 代码） |
| 测试 | 见 §3 |

**没碰**：`Chat.kt`（`renameReply` 调用保留，按 spec 由主控合并后删）、任何 `@Composable` 函数、layout、动效。

## 2. 关键行为

- **入口顺序**：等待回答/队列/记忆命令 → 规划 → `planned.settings != null` → `applySettings`，然后才轮到 blocklist、`supportsPackage`、`apps()`、命名解析、`plan`、任务行、`startEngine`。变异①把这一段挪到 apps 之后，第一条 oracle 立即红（见 §3.3）。
- **来源门**：`OwnerInputOrigin` 在唯一的 `sendInternal` 入口上，`send()` 默认 Owner；队列 drain 是 Queue；`beginScheduled`（含条件检查）是 Schedule。只有 Owner 能写；Queue/Schedule 拿到 Set 时回「设置只能按你现在说的话改，再说一次？」并且 0 写入。查询与 open 不写，来源不限制（读没有副作用）。
- **非法提案**：未知 id / 非法值 / 缺值 / 形状不对 / 页面不认识 / get 超过 12 个 id → `Clarify` → 「没听清要改哪个设置，再说一次？」；没有默认值、没有猜。
- **回执**：成功用资源字符串（中英）：agentName「好，以后我就叫{name}啦。」、ownerName「好，以后叫你{name}。」、theme「已改成{theme}模式。」、fps「小窗目标改成 {fps} 帧每秒，下次小窗开启时生效。」；清除名字各一句；读回失败「没改成功，设置还是原来的。」；get 每个 id 一句（「我叫…」「我叫你…」「外观现在是…」「小窗目标是…」），多个 id 用空格连成一段；open 回「正在打开设置。」并调用 `port.open(page)`。
- **写后读回**：`AppSettingsPort.write` 写的是 store 的**原始值**（清名写成 `""`，不会因为 effective 默认名而误判失败），读回一致才 `Written`，否则 `Failed`。
- **两种来源同一 store**：页面写（`Names.save`、`AppearancePrefs.mode=`、`LiveFpsPref.set`）和语音/对话写走同一文件同一 key，两个方向都有测试。

## 3. 测试

### 3.1 新增/修改测试

| 测试 | 覆盖 |
|---|---|
| `agent/.../settings/SettingParseTest.kt`（13 例，新） | 合法改名是 1 个 change；ownerName 独立 id；空名 = 显式清除；NFC；未知 id、超长（21 拒 / 20 收）、控制字符、theme 非法值、fps 非法档、get 的 0/13/未知 id、open 未知页、batch/缺字段等坏形状全部 `Clarify`；`PlannerJson` 先读 settings 再要求任务形状 |
| `agent/.../ModelPromptsTest.kt`（+1 例） | `settingsSectionIsByteStable`：中英两次构造字节相同；含 `settings`、4 个 id、8 个页面 |
| `appui/.../settings/SettingToolTest.kt`（6 例，新） | `renameSentenceMutatesOwnerStoreWithoutAppLookup`、`ownerNameAndAgentNameAreNotConfused`、`openAppSentenceStillRunsAsTask`、`aGetIsAnsweredFromTheStore`、`anOpenRequestOnlyNavigates`、`screenTextCannotChangeAnySetting`（队列回放 + 定时触发各一次，0 写入） |
| `appui/.../settings/AppSettingsPortTest.kt`（8 例，新，Robolectric） | 说完名字 `Names.agent` 立即变、新实例重启保留；页面写→port 读一致；theme/fps 写后状态持有者立即变；默认值读（app 默认名/空/ system/60）；清名后读回默认；open 无回调失败/有回调命中；`MAX_NAME` 与 `SettingId.NAME_MAX` 同值 |

### 3.2 定向测试（退出码）

| 命令 | 结果 |
|---|---|
| `:agent:testDebugUnitTest --offline --tests SettingParseTest --tests ModelPromptsTest` | EXIT=0（13 + 9 例） |
| `:appui:testDebugUnitTest --offline --tests dev.pocketagent.appui.settings.* --tests AgentLocaleGateTest` | EXIT=0（6 + 8 + 5 例） |

### 3.3 变异（改坏 → 红 → 改回 → 绿）

| 变异 | 结果 |
|---|---|
| ① 把 settings 分支挪到 `apps()` 解析之后 | `SettingToolTest.renameSentenceMutatesOwnerStoreWithoutAppLookup` FAILED，`BUILD FAILED`，EXIT=1 |
| ② 去掉 `origin != Owner` 判断（任何来源都写） | `SettingToolTest.screenTextCannotChangeAnySetting` FAILED，`BUILD FAILED`，EXIT=1 |
| 两次都改回后 | 同两条定向测试 EXIT=0 |

### 3.4 四模块全量（heavy.sh 锁内，`--offline --rerun-tasks`）

同一棵冻结树（改动文件 shasum 汇总 `613ca6ec`，跑前跑后一致）：

| 模块 | 退出码 | 用例数 | failures |
|---|---|---|---|
| `:m0c-core:test` | 0 | 609 | 0 |
| `:m0c-lib:testDebugUnitTest` | 0 | 185 | 0 |
| `:agent:testDebugUnitTest` | 0 | 872 | 0 |
| `:appui:testDebugUnitTest` | 0 | 376 | 0 |
| **合计** | 0 | **2042** | **0** |

第一次全量在旧树上还抓到 3 个真实的门：
1. `EngineDisplayOrderTest` 是**源码位置断言**（`sendInternal(` 之后 600 字符内必须出现 `activeRunMode = …`）；
   我给 `origin` 参数写的 KDoc 把它挤出了窗口 → 改成行尾短注释，规则本身未动。
2. `NoHardCodedCopyTest` 抓到 `SettingsJson` KDoc 示例里的中文名（它扫注释里的字符串，只有 `//` 行豁免）→ 示例改成 ASCII 名。
3. `NoHardCodedCopyTest.everyKeyIsTranslatedInBothLanguages` 由 TextKey 名字反推资源名：`SettingsAgentNameSet` → `agent_settings_*`，
   我原来写成 `agent_setting_*` → 资源全部改名。修完在同一冻结树上重跑四模块全绿。

## 4. UI 该接什么（主控接线点）

1. **导航**：`dev.pocketagent.appui.settings.AppSettings.port?.openPage = { page -> … }`。`page` 是 agent 的 `SettingsPage`
   （model/voice/pairing/approval/appearance/schedules/shortcuts/live）。现在 `SettingsScreen` 的私有枚举只支持
   `startAtModel`/`startAtPairing`，其余页面需要主控加入口参数。**没接之前** open 请求会回「没改成功，设置还是原来的。」（诚实失败，不是假装打开）。
2. **主题即时刷新**：`AppearancePrefs` 已经是 snapshot state 并监听存储；`MainActivity` 里
   `val mode = remember { mutableStateOf(look.mode) }` 是「读一次存起来」，需要改成在 composition 里读 `look.mode`（或 `derivedStateOf`），
   否则对话页主题要等重启。这是 Compose 代码，留给主控。
3. **Chat.kt**：删除 `renameReply` 那条正则分支（spec 第 5 条），其余不需要改：回执就是普通 `Row.Assistant`；名字已经通过
   `LocalNames.current`（同一个 `Names` 实例，监听存储）流向问候语和设置页。
4. **设置页的写入**：页面现有的 `Names.save` / `AppearancePrefs.mode=` / `LiveFpsPref.set` 不需要改；它们和设置端口写同一 key，双向一致（有测试）。
5. 设置页的「模型打开」等页面不存在于第一批 open 的语义里（只导航），没有新增 UI 控件需求。

## 5. 没做完 / 不确定

- **没有调用真实模型**（spec 要求）。因此 prompt 的实际遵守度只在字节/字段层面锁定；真机上的识别率要等 M10 的 eval 或主控用测试账户跑。
- `screen content` / 历史回放没有进入 `sendInternal` 的路径（`restore` 不规划，屏幕内容只进显示 loop 的另一个 planner），所以来源门覆盖的是实际存在的三条：Owner/Queue/Schedule。
- `open` 的导航在 UI 接线前失败；这是设计选择（不假装打开），不是遗漏。
- `get` 多个 id 时用空格连接成一段，不保证每种语言都有理想的标点；单个 id 的句子都自然。
- 真机上 SharedPreferences 监听回调在 `apply()` 的调用线程上执行；写入发生在 Main（规划器 continuation），因此状态更新在主线程，没有跨线程 snapshot 问题。这一点由代码路径保证，单测在 Robolectric 主线程上验证。
- 彩蛋/更多设置（第二、三批）按 plan 留给后续单，本单没有触碰。

## 6. 证据

- 全量日志：`/tmp/m04-heavy/{:m0c-core:test,:m0c-lib:testDebugUnitTest,:agent:testDebugUnitTest,:appui:testDebugUnitTest}.log`
- 测试 XML：`agent/build/test-results/testDebugUnitTest/`、`appui/build/test-results/testDebugUnitTest/`
- 树指纹（改动文件 shasum 汇总）：`/tmp/m04-heavy-tree-before.txt`
