# W4a 记忆（非 UI 后端）— 报告（port/memory）

分支 `port/memory`，工作区 `/tmp/pa-memory`，基线 **`49e51a5`**（`t10/integrate`，含 W1d + W1f）。**未 push**。

一句话：只做「用户明确说记住」——「记住我妈电话是…」「以后点外卖默认不要辣」存一条并回一句确认，「忘掉…」删掉；存储加密、原子写、坏文件挪开；规划时按任务文本 + 目标 App 确定性选几条拼进固定位置（保住前缀缓存）；敏感内容拒绝并说明原因。**不做**自动从对话学习。

---

## 0. 验收

| 命令（cwd `/tmp/pa-memory`） | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL，`EXIT=0`**；**m0c-core 399 / m0c-lib 138 / agent 669 / appui 333，0 失败** |
| 新增单测 | `m0c-core` 41（`SensitiveGateTest` 11、`MemoryStoreTest` 19、`MemoryContextTest` 11）+ `agent` 23（`EncryptedMemoryFileTest` 10、`MemoryCommandsTest` 13）+ `appui` 6（`MemoryFromChatTest`） |

## 1. 搬了什么、没搬什么

来源：Mika `core/memory/*`、`app/memory/EncryptedMemoryFile.kt`；PhoneGo `phoneagent/core/memory.py`（头部四条选择）。

**搬来的规则**（每条都有具体失效模式）：

| 规则 | 来源 | 为什么 |
|---|---|---|
| 敏感词 + 值的**距离**判定，不是「含数字就拒」 | Mika `SensitiveFilter` | 否则「我妈电话 138…」存不进去，功能等于废掉 |
| 卡号走 Luhn、身份证走 ISO 7064 校验位 | Mika | **形状**判定，不是长度判定：11 位手机号过不了这两个校验，所以自然通过 |
| 中文按相邻两字切词（bigram） | Mika `MemoryIndex` | 中文没空格，「打开蓝牙」与标签「蓝牙」整串比较会零重叠 |
| IDF 按最小语料 50 平滑 | Mika | 只有三条记忆时每个词都「稀有」，不平滑就全过阈值 |
| 单字只参与打分、不算「相关」 | Mika | 「辣」作为查询词有用，但单字命中不足以为证 |
| **固定前缀优于检索**：装得下就全量、按稳定顺序 | PhoneGo / Mika `MemoryContext` | 前缀不变才能命中 provider 的 context cache |
| 每条都保留**它来自哪句话** | PhoneGo | 记错了才查得出是哪句说错的 |
| 写临时文件 → fsync → rename | Mika `EncryptedMemoryFile` | 半截文件不能覆盖好的那份 |
| **解不开就挪开，不覆盖** | Mika | 密钥换了/文件截断，覆盖等于销毁用户唯一一份 |
| **密钥库暂时不可用 ≠ 文件坏了** | Mika | 手机锁着时把记忆挪开，就是静默销毁 |

**没搬**（都写进 NOTICE 与文件头）：

- **自动抽取**（Mika `MemoryExtractor`、PhoneGo 任务后抽取）：W4a 明确不做，只有用户说才存。
- **`pending`/`approve` 流程**：Mika 的 `procedure` 之所以 pending，是因为**模型**归纳的；这里用户自己说的，直接生效。一个只能取一个值的字段是没人维护的字段。
- **`inferred` 来源**：没有自动归纳，也就没有这一种。
- **`lastUsedAt`/`useCount` 落盘**：每次规划都重写加密文件，只为一个记忆页才看的字段——计数只在内存。
- **`markUsed`/`Mode.Full`**：没有「不管多长全塞」的调用者。

## 2. 敏感内容（`SensitiveGate`）

**复用 `CredentialFields`**（引擎闸门判「这是不是密码/验证码框」用的同一份词表），而不是第二份：

- `otpWords`/`passwordWords` + 同词表的 `otpTokens`/`passwordTokens`（整词匹配，`otp` 不匹配 `hotpot`）；
- 加上引擎闸门不需要、但记忆需要的付款词（CVV、卡号、支付密码…）；
- 卡号 Luhn、身份证 ISO 7064；API key 按已知前缀形状。

判定是「**词 + 短距离内的值**」（`GAP=12`），两个方向都查（`密码是 1234` 与 `1234 是密码`）：

| 输入 | 结果 |
|---|---|
| `密码是 1234` | 拒（PASSWORD） |
| `我的密码 abcdef` | 拒 |
| `otp is 998877` | 拒（ONE_TIME_CODE） |
| `4111 1111 1111 1111` | 拒（PAYMENT，Luhn 通过） |
| 校验位合法的 18 位身份证 | 拒（ID_NUMBER） |
| `sk-…` / `ghp_…` / `Bearer …` | 拒（API_KEY） |
| **`我妈电话 13812345678`** | **存**（11 位，Luhn/校验位都不通过） |
| `我家地址是中山路 12 号` / `我生日 1995 年 3 月 12 日` | 存 |
| `改了密码要记得告诉我` | 存（词在，但附近没有值） |
| `密码我早忘了，顺便记一下我生日是 1995 年…` | 存（两件事离得够远） |

**存的时候两边都查**：内容和来源句子（quote）都进同一个加密文件，所以后者也查。

报告里给用户的匹配片段**永远截断**（`4111…11`、`110105…`），因为那句话会进聊天记录和日志。

## 3. 注入（`MemoryContext`）

顺序固定：**置顶 → 本任务 App 的 → 相关性打分**，每组内部也固定（置顶按更新时间倒序、其余按分数）。

- **上限**：≤ **10 条**、≤ **1200 字符**；超了从尾部丢（最不相关的先走），全丢光还不合适就整块不注入。
- **空 store 产出 null 而不是空串**：空串也是前缀里的一个字节，store 恰好空时前缀就变了。
- 头部固定一句：「用户让你记住的事（可能过时；与用户现在说的冲突时以现在为准）」——模型必须知道这些不是指令。
- **确定性**：同一请求 + 同一 store → 同样字节。测试里打乱输入顺序再算一次，结果必须逐字节相同。

放在 `ModelPrompts.plannerSystem` 的**固定位置**：所有指令之后、`knowledgeBlock` 之后。和 knowledge 同一套做法（`takeIf { isNotBlank() }` + `\n\n` 前缀），所以加一条记忆不会移动知识块的字节。

## 4. 存储（`EncryptedMemoryFile`）

- 整份列表一个文件：`files/memory/memory.bin`；
- 格式 `PAM` + 12 字节 IV + AES-GCM 密文（复用仓库已有的 `SecretCrypto` / `AndroidKeystoreCrypto`）；
- **原子写**：临时文件 → `fd.sync()` → `ATOMIC_MOVE`；
- **坏文件挪开**：`memory.bin.broken-<时间戳>`，不覆盖；`brokenFile` 暴露给 UI；
- **密钥库只忙碌时不挪开**：`MemoryCrypto` 把 `KeyStoreException`/`ProviderException` 归成 `KeystoreUnavailable`，只有 `KeyPermanentlyInvalidatedException`（密钥真的失效）才当坏文件；
- **一条坏记录不毁掉整份**：解出来但某条没 id/没内容 → 跳过那一条，其余照读。

## 5. 识别「记住…」「忘掉…」（`MemoryCommands`）

没有 Mika 对应物：Mika 靠模型调 `remember` 工具，我们只有一次规划调用、没有工具通道。所以**本地确定性识别**，规则刻意窄：

- **动词必须在句首**（或紧跟 请/帮我/麻烦/从现在起/from now on… 这类前缀，可叠加）；「打开设置以后记得关掉 Wi-Fi」**不是**记忆请求；
- **问句不是请求**（`你记住我说的了吗？`、`记住密码？`）—— 那是问 App 记不记得；
- 动词后不足 2 个字（`记住`、`记住啊`、`记住吧`）不存；
- 「以后/默认/每次/不要再」→ `Preference`，否则 `Fact`（只影响记忆页分组与未来展示，不影响注入）；
- **认不出就是普通任务**，行为和 W4a 之前逐字节相同——这是安全的错向。

`忘掉` 有三种结果：删掉匹配到的那条、`ForgetUnnamed`（问哪一条）、`NothingToForget`。「忘掉妈」不会删任何东西（`MIN_FRAGMENT=2`）。

## 6. 给 UI 主控的接口（我不碰 Compose）

| 需要什么 | 从哪拿 |
|---|---|
| 列表（按 App 分组） | `MemoryRuntime.of(ctx).items: StateFlow<List<MemoryItem>>`；`byApp(): Map<String?, List<MemoryItem>>`（key 为包名，null = 关于用户本人） |
| 每条要显示的字段 | `MemoryItem`: `content`、`kind`（Fact/Preference）、`appPackage`、`pinned`、`createdAt`/`updatedAt`、`source.quote`（原句）、`source.atMs` |
| 删除 | `remove(id)` |
| 撤销删除（短时） | `forget(text)` 返回 `MemoryEdit.Forgotten(item, undo)` → `undo(undo)`；窗口 **60 秒**（`MemoryStore.UNDO_WINDOW_MS`），过期返回 `MemoryEdit.UndoExpired` |
| 全部清空 | `clearAll(): Int`（返回删了几条） |
| 坏文件提示 | `MemoryRuntime.brokenFile: StateFlow<String?>`（非空 = 上次读到坏文件并已挪开，值得说一句） |
| 置顶 | `setPinned(id, pinned)` |
| 会话接缝（测试用） | `EngineSession(..., memory: MemoryPort?)` |

**注意**：撤销只有**一个槽位**（一个错一次），且 `clearAll` 会清掉它——清空后没有「撤销回」的语义。

## 7. 四模块真实退出码

```
> Task :appui:testDebugUnitTest
BUILD SUCCESSFUL in 2m 26s
96 actionable tasks: 96 executed
EXIT=0
```

| 模块 | 用例 | 失败 | 本单新增 |
|---|---|---|---|
| `:m0c-core` | 399 | 0 | 41（`SensitiveGateTest` 11、`MemoryStoreTest` 19、`MemoryContextTest` 11） |
| `:m0c-lib` | 138 | 0 | 0（未改动） |
| `:agent` | 669 | 0 | 23（`EncryptedMemoryFileTest` 10、`MemoryCommandsTest` 13） |
| `:appui` | 333 | 0 | 6（`MemoryFromChatTest`） |

数据来源：命令取 `EXIT=${PIPESTATUS[0]}`（gradle 进程本身），不用管道末端。

一次中途失败，记下来以免误判：`:agent` 第一次跑红在 `NoHardCodedCopyTest`——是我自己在 KDoc 里写了带引号的中文（`"记住…"`），扫描器把它当字符串字面量。改了注释，不是放宽门禁。另有一次 gradle daemon 被外部停掉（`stop command received`），重跑即绿，与代码无关。

## 8. 已知限制（写清）

1. **只有一条撤销槽**：连续两次「忘掉」只留最后一次可撤销（Mika 也是单槽；多槽需要过期清理，收益不明）。
2. **`appPackage` 在聊天里存的多为 null**：规划前不知道包名。计划真正启动后按 App 存的那条要等下一版（`remember` 已支持 `appPackage`）。
3. **`lastUsedAt`/`useCount` 不落盘**：见 §1。
4. **词表是封闭的**：「记着…」「别忘了…」不识别（会当普通任务）。加词只改 `MemoryWords.kt`，不动逻辑。
5. **不做语义判断**：`Preference` vs `Fact` 靠词表（以后/默认/每次），靠感觉会引入模型。
6. **`记忆中「身份证/银行卡」一律拒**：用户若确实想记「我尾号 1234 的卡」，也会被拒——按设计宁愿多拒。

## 9. 与不变量的关系（没退步）

- 逐动作过 `DispatchGate`/`ApprovalEngine`：没碰；「记住」根本不走任务路径（不启动、不读屏、不调模型）。
- 模型不能自选 App：没碰。
- 文案走资源中英两份：是（`NoHardCodedCopyTest` 与 `AgentLocaleGateTest` 都过；词表文件按 `KnownApps.kt` 先例豁免，解析逻辑仍在扫描范围）。
- 不调真实模型：单测全部假 planner / 假 persistence。
- 不碰 5560、不碰 `DisplayAgentLoop`、不碰观察层：是。
