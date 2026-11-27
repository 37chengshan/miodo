# F6b · 记忆、App 知识与技能、录到的路线

基线 `1617b7a6`（37chengshan/mika-port：2b5086d8 + F3 Mika 适配层 + F6a）。分支 `37chengshan/f6b-memory`。

## 交付面

| 面 | 文件 |
| --- | --- |
| MEM01 记忆进上下文 | `agent/.../mika/MikaMemoryPinning.kt`（`ContextKind.Memory` 一条消息；`block(read)` 强制每次重读；`fresh()` 判定旧块失效；`MikaMemoryForPlanner` 与既有 `PlanContext.memory` 同一渲染） |
| SKILL01 知识/技能来源、版本、启停 | `agent/.../knowledge/KnowledgeMeta.kt`（`KnowledgeMeta`、`KnowledgeSourceKind`、`KnowledgeSwitches`、`KnowledgeMetaRules`）<br>`agent/.../knowledge/KnowledgeStore.kt`（`load(switches, bundledVersion)`、`loadWithProblems`、`inventory()`）<br>`agent/.../knowledge/KnowledgePrompt.kt`（段首一行来源与版本） |
| ROUTE01 带断言的路线 | `agent/.../routines/RouteGuards.kt`（`RouteGuard`、`RouteDrift`、`GuardedRoute`、`RouteGuardStore`）<br>`agent/.../routines/RoutinesForTasks.kt`（录制时在 `runStarted` 取页面，保存后写 guard；`guardFor` 回退到只校验包名） |

## 关键设计（为什么不是另一种写法）

- **不另开注入路径。** 记忆走 `ContextKind.Memory`——上游声明 pinned、不裁剪的那一层。`EngineSession` 的
  `PlanContext.memory` 仍由同一个 `MemoryContext.build` 渲染，所以两条路是同一句话，不是两份约定。
- **`block()` 收函数而不是列表。** 缓存渲染字符串是"忘了还会被召回"的唯一来源；签名让"拿着旧块发出去"变成
  调用方必须显式做的事，`fresh()` 给它一个判据。
- **停用的知识是"不存在"，不是"藏起来"。** 所有选择路径都只看见 `KnowledgeStore` 里的条目，所以关掉一条之后
  没有任何后续代码能误选到它——这就是"下一次 run 就生效"的实现方式（不依赖谁去清缓存）。
- **guard 是旁挂文件，不是 `Routine` 的字段。** `Routine` 的落盘格式在 `m0c-core` 有版本号，加字段会让所有
  已存路线一起换格式；guard 自己不解析就当作不存在，路线仍可跑（只校验包名）。

## 命令

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest :m0c-core:test :mika-loop-core:test -Pmiodo.unseeded --offline
```

JUnit：`junit-summary.txt`；变异：`MUTATIONS.md`。

## 未做 / 未接线（推断与边界）

- **接线归 F5/F4**：`MikaMemoryPinning` 与 `RouteGuards` 是契约与数据层，`EngineSession`（F5 管）还没调用它们。
  本任务按要求没动 `EngineSession`、`DisplayRun`、聊天页与任务卡，所以这三个能力的"下一次 run 生效"目前是在
  数据层成立的（`block()` 每次重读、`load()` 每次重算），接线时只要按函数签名调用即可。
- **`KnowledgeSwitches` 的落盘实现没有加**：`agent` 模块要在纯 JVM 上可测，`SharedPreferences` 包装属于宿主层；
  本任务只提供接口 + 内存实现（`MemoryKnowledgeSwitches`），宿主写三行即可。
- **没有编辑 UI**（任务明确不做）：启停与版本的入口在设置页，属于后续任务。
- **SKILL.md 只声明不执行**：技能正文是一条流程，loop 现在没有执行它的 runner；`KnowledgeMeta` 只负责来源/版本/启停，
  假装能跑就是"有 loader 没 runner"。
- **真机未验**：guard 的三种漂移在单测里用 fixture 覆盖（改版页 = 新增版本 + 换锚点），真机上"App 更新后路线退出"
  没有实测；`RouteLiveScreen.appVersion` 的读取（PackageManager）留给接线方，读不到时按"未知"处理（不判漂移）。
