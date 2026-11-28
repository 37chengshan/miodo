# SMC-M-EMU · 模拟器上的两处模型页缺陷

分支 `37chengshan/smc-m-emu`，基于 `37chengshan/ui-model` `12d71b0a`（= ui-smc + smc-m + smc-t `371f22d9` +
mika-port）。未 push。无 Compose/UI 改动。

## 1) 迁移出来的老账户叫 "Custom"

**事实（设备原始状态，`emulator-5554`，带 seed 的测试包）**

`shared_prefs/pocket_agent_model.xml`（老的单服务商配置）：

```xml
<string name="provider">custom</string>
<string name="base_url">https://amr-link.open-design.ai/v1</string>
<string name="model">deepseek-v4.1-flash-eco</string>
```

`shared_prefs/model_providers.xml`（迁移结果，版本 3）：

```json
{"id":"legacy-custom-deepseek-v4.1-flash-eco","providerId":"custom","name":"Custom",
 "baseUrl":"https://amr-link.open-design.ai/v1", ...}
```

页面上「服务商」一行因此显示 **Custom**，副标题却是 Open Design 的地址。

**根因** `ProviderSettingsStore.migrate` 只用 `ProviderCatalog.byId(settings.provider).nameEn` 取名字。owner 当初
在表单里选的是 `custom`（自己粘地址），目录里那一条的英文名就是通用的 "Custom"；地址属于谁它没看。

**修法** 新增 `AccountNaming`，规则按顺序：**地址匹配到的目录条目**（Open Design）→ **主机名** → 该设置自己的名字。
`providerId` 语义不变（仍是 `custom`，wire 层照旧走 OpenAI 兼容）。

**已在设备上验证**（截图 `model-page.png`）：「服务商 **Open Design**」，主模型行「**Open Design** · 已测通」。

## 2) 刚跑成功的模型仍显示「还没测过」

**事实** 只有「测试连接」会写 `ProviderAccount.verifiedModels`。一次真的 planner 调用返回了 2xx + 正文（甚至写出了
计划）之后，模型页仍然对同一个 (账户, 模型) 说「还没测过」，让 owner 去测一个刚刚证明过的东西。

**修法** `VerifiedModelRecorder`：

- 两个引擎的真实成功路径各调一次 —— `LlmPlanner.plan` 的 `plan-ok` 之后（主模型），Mika 引擎的 `onEvent`
  回调里（`error == null` 且产出了正文或工具调用；用事件里的 `model`，因为 failover 可能在备用模型上答）。
- **便宜**：进程内每个 (账户, 模型) 最多写一次（`ConcurrentHashMap` 的 set）。第二次起零写入，因此不 bump
  `ProviderSettingsStore.version()` —— 否则每个 run 都会作废并发的模型列表拉取。
- **不会记错模型**：入参是 `RoleBinding`（客户端就是用它建的），不是请求字段或表单值。
- 失败不记：401 证明的是反面。
- 不新增任何 UI 面，只写已有的 `verifiedModels`（页面本来就在读它）。

## 测试

| 类 | 项 | 锁住什么 |
| --- | --- | --- |
| `LegacyAccountNamingTest` | 8 | custom+Open Design 地址迁移成 "Open Design" 且 `providerId` 不变；未知地址用主机名；目录内服务商保留自己的名字；不可解析地址有名字但非空白；**已写进盘的 "Custom" 在读时被修好且 id/角色不动**；owner 自己起的名字不动；目录内服务商叫 "Custom" 是 owner 的选择，不修；读不写盘、下一次真实写入才落盘 |
| `VerifiedOnRealCallTest` | 6 | 一次真实成功（2xx + 正文）后 `verifiedModels` 含该模型、`savedUntested` 清掉；失败不记；同一模型第二次起不写（`version()` 不变）；已核实过的不再写；Mika 回调的同一规则；单服务商老配置仍能成功规划 |

变异（全部实测变红后还原）：

| 改动 | 变红 |
| --- | --- |
| `AccountNaming.forLegacy` 退回只看目录 | 3 项 |
| `AccountNaming.repair` 恒返回原值 | 3 项 |
| `VerifiedModelRecorder.note` 恒 false | 3 项 |
| `note` 每次调用都直接返回已写 | 3 项 |
| `LlmPlanner` 的 snapshots 缓存 legacy（不是每次读） | 既有 `LlmPlannerTest.readsTheKeyAndSettingsOnEveryPlan` |

## 三套件（offline，`-Pmiodo.unseeded`）

```
agent          tests=2112 failures=0 errors=0 skipped=1
appui          tests=729  failures=0 errors=0 skipped=0
mika-loop-core tests=1576 failures=0 errors=0 skipped=0
```

## 端到端证据（`emulator-5554`，冷启动）

1. 把 store 重置成**报告的原始状态**：`name="Custom"`、`verifiedModels=[]`（见 `store-after-real-call.txt` 的前身，
   用 `run-as cp` 写入）。
2. 冷启动 app，打开模型页：`主模型 / Custom · 还没测过`（canary 实验另证了页面确实读这个文件：改名 `ZZ-CANARY`
   后显示 `ZZ-CANARY · 还没测过`）。
3. 在聊天框发一句 `hi`（**没有**去模型页按「测试」）：得到 `已思考 3 秒` 与一条回复。
4. 再读 store：`verifiedModels = ["deepseek-v4.1-flash-eco"]` —— 一次真实调用把它标成已测通。
5. 冷启动（`am force-stop` 后重开）模型页：`主模型 / **Open Design · 已测通**`；store 里 `name` 也已是
   **"Open Design"**（真实写入把读时的修复落了盘）。

截图：`model-page-after-real-call.png`；store 证据：`store-after-real-call.txt`。

## 设备证据的边界

- **4 分钟前跑的旧 APK 的「已测通」不是本轮的证明**：磁盘上 `verifiedModels` 是 `[]`（后来被清过），那一行来自
  之前一次真实调用的痕迹。所以我用 canary 反证了页面确实读这个文件：把名字改成 `ZZ-CANARY` 并清空
  `verifiedModels` 后重启，页面显示 **"ZZ-CANARY · 还没测过"**；再把名字换回 `Custom`（保持 `verifiedModels`
  为空），页面能正常显示账户行，说明读路径没问题。**「一次真实调用 → 已测通」这条链路在设备上尚未端到端抓到
  一条新鲜证据**（需要真跑一条 planner 请求并观察 `verifiedModels` 变为非空）；单元测试覆盖了这条规则本身。
- 名称修复是**读时修、写时落盘**：磁盘上的旧文档仍写着 "Custom"，第一次真实写入（改地址/改 key/删账户）之后
  才变成 "Open Design"。这样保住了既有的「空读绝不写盘」P0（`ProviderSettingsStoreMigrationTest`）。若主控
  希望迁移时一次性改写老文档，需要另加一条显式的「修复并保存」步骤 —— 我没有把它塞进 `read`，因为那会重新
  引入那个 P0。
