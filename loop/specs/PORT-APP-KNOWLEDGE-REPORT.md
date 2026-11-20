# PORT-APP-KNOWLEDGE 报告

分支 `port/app-knowledge`，基线 `t10/integrate 3dc4c2d`。
来源：`/Users/cc/code/esp32/refs/mika`（github.com/wangzan101/Mika，Apache-2.0，
commit `6408516c6639e474fbd9953be4c4bf7f0e21b763`）。

## 搬了什么

### 数据（原样拷贝）

| 路径 | 内容 |
|---|---|
| `agent/src/main/assets/knowledge/apps/` | 36 个 App，每个 `APP.md`；`wechat` 与 `boss-zhipin` 另有 `references/` |
| `agent/src/main/assets/knowledge/sites/` | 29 个站点 `SITE.md` |

共 72 个 markdown 文件、约 300 KB。文件本身一字未改（front matter 是 Mika 的格式）。

### 代码（移植，非照抄）

`agent/src/main/java/dev/pocketagent/agent/knowledge/`：

| 文件 | 来源 | 处理 |
|---|---|---|
| `FrontMatter.kt` | `FrontMatter.kt` | **原样**，仅把中文注释改写为英文；解析器本身未变 |
| `KnowledgeStore.kt` | `Knowledge.kt` + `KnowledgeStore.kt` + `SiteMatch.kt` | 见下 |
| `AssetKnowledgeSource.kt` | 新写 | 读 `assets/` |
| `KnowledgePrompt.kt` | 新写 | 注入用的一段文本 |

每个文件头写了来源路径 + commit + `Apache-2.0, Copyright Mika authors`；仓库根 `NOTICE` 加了一节。

## 为什么少了 Mika 的 558 行

Mika 用**构建期**扫目录生成 `knowledge/index.json`，再由 `GuideCatalog`（327 行）+ `KnowledgeIndex`（231 行）
读它。原因写在它自己的注释里：**JAR 里的 resources 在运行时列不出来**。

我们放的是 Android `assets/`，`AssetManager.list()` 能列目录。所以生成器、index 格式、catalogue 这一整套
在这里**没有存在理由**——它是为一个我们不面对的约束写的。直接用 `assets.list()` 读完 36 个目录即可。

## 怎么接到我们的架构

两处注入，都放在**固定位置**（provider 前缀缓存）：

| 位置 | 何时 | 知识从哪来 |
|---|---|---|
| 规划 `ModelPrompts.plannerSystem` ← `PlanContext.knowledge` | 规划，还没看屏幕 | 主人原句里的名字/别名 → `KnowledgePrompt.matchPackage` |
| 虚拟屏逐步 `ModelPrompts.displayLoopSystem` ← `ModelDisplayPlanner(knowledge=)` | 每轮 | 已解析的 `plan.pkg` → `KnowledgeStore.byPackage`，**构造 planner 时算一次** |

- 知识段永远接在固定指令**之后**、屏幕/请求**之前**；`null` 时一个字节都不加（不是留空行——空行也是会变的字节）。
- `forEntry` 对相同条目输出**逐字节相同**，有测试钉住。
- reference **只列名字**（`微信：send-moments`），不内联正文：那是整页内容，为每个任务都发一遍比任务本身还贵。
- 未知 App → 返回 `null`，不注入。
- `ModelPrompts.kt` 只动了两个函数签名加一个私有 helper，其余未改（A 的分支也在改它）。

## 没搬什么，以及为什么

| Mika | 为什么不要 |
|---|---|
| `GuideCatalog` / `KnowledgeIndex` / 生成脚本 | 构建期索引是为「JAR 资源列不出来」而存在的；assets 能列，等于给不存在的约束写代码 |
| `AppKnowledgeLearning`（199 行） | 模型自学知识并写回；要真实模型、要写入通道，本任务明令不许调真实模型 |
| `BundledScripts` / `ScriptManifest` / `SiteCommands` | 网站脚本机制；我们没有执行这些脚本的运行时，搬来就是没有调用方的代码 |
| `NOTES.md` 用户备注 / `learnedNotes` | 我们没有用户编辑知识的界面或存储 |
| `ChannelAdvisor` | 渠道选择建议，与本任务的「按包名注入知识」无关 |
| `KnowledgeEntry.trial` / `links` / `commands` / `packageAliases` | 分别服务于自学、直达链接、站点命令、多包别名；我们都没有对应能力。`packageAliases` 在多包 App 出现时再加 |

## 测试（20 条）

`KnowledgeStoreTest`（13，内存 fixture）：front matter 解析（含引号内逗号不分割、无头部文档）；
包名精确匹配；别名→包名（含大小写与空白）；未知 App 不匹配；无 packages 的条目不成为条目；
知识段含正文与 reference 名但不内联正文；中英两种语言的结尾句；**同一段两次渲染逐字节相同**；
超长正文按段落裁切；无正文不产生段；主人原句解析到最具体的 App；提示里知识段**只在有知识时出现且总在尾部**。

`BundledKnowledgeTest`（7，读**真实** 36+29 个文件）：目录存在且每个文件都解析成功；微信/小红书解析到
正确包名；每条都有显示名与正文；有 reference 的两个 App 列出名字而不内联；站点按 host 解析且最长域名优先；
未知 host 不匹配；所有正文都在体积上限内。

最后一条特别重要：只有 fixture 的测试无法证明「真搬进来的 36 个文件是好的」——一个格式错误的头部会静默
少掉一个 App 的知识，agent 照跑，没人会发现。

## 验收

四模块 `--rerun-tasks`，真实退出码 **EXIT=0**：**1157 tests / 0 failures**
（m0c-core 218、m0c-lib 59、agent 567、appui 313）。

约束核对：未改任何 Compose 页面/布局（`git status` 无 appui 改动）；未调用真实模型（全部 fixture / 假 planner）；
未使用 5560；文案走资源（`KnowledgePrompt.kt` 是**模型参数**，与 `ModelPrompts.kt` 同类，已加入
`NoHardCodedCopyTest` 豁免表并注明理由）。
