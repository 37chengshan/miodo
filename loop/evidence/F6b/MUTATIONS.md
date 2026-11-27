# F6b 变异记录

每个变异从对应文件的当前版本出发，撤掉一处修复，跑对应测试，再还原。`/tmp/f6b-mut.sh`：备份 → 打补丁
（带 `assert 旧串 in 源码`，补丁没落地就失败）→ `./gradlew <module> --tests <filter> -Pmiodo.unseeded --offline`
→ 还原。

期望：每个变异都让测试变红。绿的就是测试没抓住，要重写测试。

| # | 撤掉的修复 | 文件 | 测试 | 结果 |
|---|---|---|---|---|
| N1 | 记忆每次重读（改成渲染一次后缓存） | `mika/MikaMemoryPinning.kt` | `MikaMemoryPinningTest.aForgottenMemoryIsNotInTheBlockRenderedBeforeTheForget` | 红 ✅ |
| N2 | `fresh()` 真的核对 id（改成恒 true） | `mika/MikaMemoryPinning.kt` | `MikaMemoryPinningTest` | 红 ✅ |
| N3 | 记忆走 `ContextKind.Memory` 外壳（改成裸文本） | `mika/MikaMemoryPinning.kt` | `MikaMemoryPinningTest.memoryGoesInAsTheLoopsOwnMemoryLayer` | 红 ✅ |
| N4 | 主人的开关盖过文件默认（去掉开关覆盖） | `knowledge/KnowledgeMeta.kt` | `KnowledgeMetaTest` | 红 ✅ |
| N5 | 停用的知识"不存在"（改成 byPackage 里过滤、仍留在 `all()`） | `knowledge/KnowledgeStore.kt` | `KnowledgeMetaTest.switchingAnEntryOffRemovesItFromTheNextLoad` | 第一次绿，改测试后红 ✅ |
| N6 | bundled 条目回退到 build 版本（去掉回退） | `knowledge/KnowledgeMeta.kt` | `KnowledgeMetaTest` | 红 ✅ |
| N7 | 版本不一致算漂移（去掉版本检查） | `routines/RouteGuards.kt` | `RouteGuardTest` | 红 ✅ |
| N8 | 锚点比对（去掉锚点检查） | `routines/RouteGuards.kt` | `RouteGuardTest` | 红 ✅ |
| N9 | 每一步之间也检查漂移（只在开头检查一次） | `routines/RouteGuards.kt` | `RouteGuardTest` | 红 ✅ |
| N10 | 结果未知的写标记为 uncertain（改成恒 false） | `routines/RouteGuards.kt` | `RouteGuardTest.driftAfterAWriteIsReportedAsUncertainAndNeverRetried` | 红 ✅ |
| N11 | guard 取自 runStarted 的那一屏（改成保存时现读） | `routines/RoutinesForTasks.kt` | `RoutinesForTasksTest` | 第一次绿，改 fixture 后红 ✅ |
| N12 | 读不出的 guard 当不存在（改成抛异常） | `routines/RouteGuards.kt` | `RouteGuardTest.aGuardThatDoesNotParseIsAbsentRatherThanFatal` | 红 ✅ |

## 两个第一次是绿的，都说明测试写弱了

**N5（停用的知识只是藏起来）。** 原测试只断言 `byPackage()` 查不到，而变异在 `byPackage` 里补了
`it.meta.enabled` 过滤——于是行为看起来一样。真正的问题是 `all()` 里还留着它，`KnowledgePrompt.matchPackage`
（规划期按名字找包的那条路）仍能选中一条主人关掉的指引。改法：断言它**不在 `all()` 里**，并断言
`matchPackage` 也找不到它。重跑 N5 → 红。

**N11（guard 不是取自开头那一屏）。** 原 fixture 的 `startScreen()` 每次返回同一个对象，所以"开始时读"和
"保存时读"拿到的东西一样。改法：让 fixture 在 run 中途换成任务结束时所处的聊天页，并断言 guard 的 activity
是开头的 LauncherUI、锚点是开头的三个词。重跑 N11 → 红。
