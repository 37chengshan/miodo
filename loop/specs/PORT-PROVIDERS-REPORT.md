# PORT-PROVIDERS 报告（W5c）

分支 `port/providers`，基线 `t10/integrate d09942e`。

## 1. 多服务商列表

`agent/.../model/ProviderProfiles.kt`：

| 类型 | 作用 |
|---|---|
| `ProviderProfile` | 名称、flavor、base URL、模型、vision、keyless。**key 不在里面** |
| `ProviderList` | 有序；第一个是主用，其余按顺序故障转移 |
| `ProviderPreset` | 可一键添加的预置项 |

**key 不在 profile 里，这是设计而不是整洁**：profile 会被复制进设置页、日志行、报告和异常信息；一个在结构上
装不了 key 的对象，就泄不了 key。`keyId` 由 `id` 派生，所以改名字不会把 secret 指丢。

`ProviderList.from(lastUsed)` 让一次运行从**它已经切到的那个**继续，而不是每步都从第一项重来 —— 否则一次
故障会变成「每步浪费一个失败请求」。

## 2. 故障转移：切换与不切换的分界

`Failover.decide` 是全部判断，**分界搞反比没有故障转移更糟**：

| 失败 | 判定 | 理由 |
|---|---|---|
| 连不上 / 超时 / 429 / 5xx | `NEXT_PROVIDER` | **什么都没生成**，换一家不会让副作用翻倍 |
| 401 / 403（鉴权） | `REPORT` | 九家会给出九个一样的错误和一个非常迷惑的界面 |
| 其它 4xx（请求本身错） | `REPORT` | 同上：换谁都是同一个错 |
| 取消 | `CANCELLED` | 主人停的，哪家都别试，也不算失败 |

每次切换记一行：`provider failover: a -> b reason=timeout`。**不含 key，也不含完整 URL** —— URL 的 query 里
可能带 token，一条泄密的切换日志比没有更糟。

`Failover.next` 用**已尝试集合**而不是位置，所以主人把同一家加两遍也不会让循环回头再试一次已失败的那家。

## 3. Key 前缀建议（只建议，不改）

`KeyHints.suggest`：`sk-ant-` → Anthropic（**确定**）、`sk-proj-` → OpenAI、`sk-` → OpenAI（**不确定**）、
`AIza` → Gemini、`gsk_` → Groq、`xai-` → xAI。

两条规则：

- **短的、认不出的粘贴什么都不建议。** 两个字符不是 key，在主人最没把握的时候给一个错提示是最坏时机。
- **`sk-` 单独出现只算弱提示**：OpenAI、DeepSeek、OpenRouter 和大多数代理共用它。说「这是 OpenAI 的 key」
  会把人送去一个他没选的 host。

## 4. 预置

| id | 地址 | vision | 说明 |
|---|---|---|---|
| deepseek | api.deepseek.com | ✗ | 纯文本 |
| zhipu | open.bigmodel.cn/api/paas/v4 | ✓ | GLM-4v |
| dashscope | dashscope.aliyuncs.com/compatible-mode/v1 | ✓ | 百炼兼容模式 |
| kimi | api.moonshot.cn/v1 | ✗ | |
| openai | api.openai.com/v1 | ✓ | |
| anthropic | api.anthropic.com | ✓ | |
| gemini | generativelanguage.googleapis.com | ✓ | |
| xai | api.x.ai/v1 | ✓ | |
| groq | api.groq.com/openai/v1 | ✗ | |
| local | 127.0.0.1:11434/v1 | ✗ | Ollama / LM Studio，**不需要 key** |
| open-design | （主人填） | ✗ | **只填地址与模型，永不带 key** |

`vision` 是**声明**而不是探测：探测要花一次真实调用，而 W1e 在决定要不要提供这个选项之前就得知道。

## 5. 单服务商 → 列表的无损迁移

`ProviderListStore.migrate`：旧的 provider / baseUrl / model 原样成为第一项，key 从 `SecretStore.LLM`
**复制**到新 profile 的 keyId。

- **复制而不是移动**：回滚到旧版本时旧版本仍能找到它的 key，主人不会在更新后看到一个「没有 key」的页面。
- **id 是派生而非随机**：同一份设置迁移两次得到同一个 id，否则第二次会造出一个 key 指向空的新 profile。
- 迁移在第一次 `read()` 时就写回，所以不会迁移两次。

`needsKey` 对 local 与 Open Design 为 false：前者通常没有 key，后者按指示永不带 key。`putKey` 对 keyless
profile **直接拒绝** —— 一个没人读的 secret 只是多一处泄漏面。

## 6. 给 UI 的接口（页面你做）

```kotlin
val store: ProviderListStore                       // read(legacy) / write(list) / key(profile) / putKey / forget
store.read(legacySettings): ProviderList           // profiles[0] 是主用
list.withPrimary(id) / list.upsert(profile) / list.without(id)
ProviderPresets.all: List<ProviderPreset>          // 含 vision / needsKey / local / keyless
KeyHints.suggest(pastedKey): Hint?                 // providerId / label / baseUrl / confident
Failover.decide(kind) / kindOf(httpStatus)         // 测试连接的结果分类
```

**测试连接的结果类型**：用 `Failover.kindOf(status)` 把 HTTP 结果变成 `FailureKind?`（2xx → null），再由
`Failover.decide` 给出「换一家 / 报出来 / 取消」。这样设置页与运行时的判断是同一个函数，不会出现「设置页说
能连、运行时却切走」的情况。

## 7. 测试（25 条，`ProviderListTest`）

迁移：无损、同 id、key 复制不移动、无 legacy 时为空。顺序：主用是第一项、改主用只挪位置、per-profile key、
序列化里不含 key、keyless 拒绝写 key、往返保留 vision。

故障转移：四类可重试全切、鉴权/坏请求不切、取消不切也不报、HTTP 码分类、下一个未试过的、重复项不会回头、
从已用的那家继续、切换行不含 URL。

预置与建议：每个预置都声明 vision、Open Design 无 key、local 不强制 key、`sk-ant-` 确定、`sk-` 弱提示、
`AIza` → Gemini、太短/认不出的不提示、建议带的地址真实存在。

## 8. 验收

四模块 `--rerun-tasks`，真实退出码 **EXIT=0**：**1453 tests / 0 failures**
（m0c-core 358、m0c-lib 138、agent 633、appui 324）。本轮新增 25 条。

过程说明：有两次 `EXIT=1` 是 **Gradle daemon 被外部停掉**（`stop command received`，别的 worker 的构建
抢了 daemon），不是测试失败；日志里没有任何 FAILED，重跑即绿。

## 9. 没做 / 需要主控知道

1. **没有接进 `LlmPlanner` 的请求路径**：故障转移的**判断**（`Failover`）与**数据**（列表、key、迁移）都在，
   但真正在 `LlmPlanner.plan` 里循环 `profiles.from(lastUsed)` 需要改那条路径，而它同时是 A 在改的
   `ModelPrompts` 邻居。接的时候只需要一处：捕获失败 → `kindOf`/`decide` → `record` 一行进 RunRecord →
   `next()`。
2. **`ModelConfigStore` 未改**：旧的三字段存储保留，`read(legacy)` 读它做迁移。等 UI 页面切到列表后，
   旧存储可以作为兼容保留或删除，由主控定。
3. **`ProviderPreset` 的模型名**会随厂商更新；它们在 `ProviderPresets.all` 一处，改一个地方即可。
