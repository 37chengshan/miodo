# F6a 变异记录

每个变异都从对应文件的当前版本出发，撤掉一处修复，跑对应测试，再还原。
`/tmp/mutate.sh` 做的事：备份 → 打补丁（带 `assert 旧串 in 源码`，补丁没落地就直接失败）→
`./gradlew <module> --tests <filter> -Pmiodo.unseeded --offline` → 还原。

期望：每个变异都让测试变红（BUILD FAILED）。绿的就是测试没抓住，要重写测试。

| # | 撤掉的修复 | 文件 | 测试 | 结果 |
|---|---|---|---|---|
| M1 | 同一次结束只通知一次（去掉 `task.id !in told`） | `TaskNotifier.kt` | `TaskNotifierOutcomeTest.theSameEndingIsAnnouncedOnce` | 红 ✅ |
| M2 | 失败先说原因（改回"模型最后一句优先"） | `TaskNotifier.kt` | `TaskNotifierOutcomeTest.aFailureLeadsWithItsReasonNotTheModelsLastWords` | 红 ✅ |
| M3 | 锁屏只显示应用名（公开版本改成任务文字） | `TaskNotifier.kt` | `TaskNotifierOutcomeTest.aQuestionIsNeverOnTheLockScreen` | 红 ✅ |
| M4 | 每个 wait 一个 PendingIntent（改回按 action 建 + `FLAG_UPDATE_CURRENT`） | `NotificationActions.kt` | `TaskNotifierOutcomeTest.aPendingIntentForAnEarlierWaitKeepsItsOwnKey` | 红 ✅ |
| M5 | Stop 不受 wait 检查（去掉"Stop 永远执行"） | `NotificationActions.kt` | `TaskNotifierOutcomeTest.stopIsAlwaysAllowed` | 红 ✅ |
| M6 | 一条 wait 只消费一次（去掉 `key in consumed`） | `NotificationActions.kt` | `TaskNotifierOutcomeTest.oneActionPerWait` | 红 ✅ |
| M7 | 依赖失败是"跳过"不是"失败"（删掉 needs 检查） | `SetupCheck.kt` | `SetupCheckRunnerTest.aFailedLinkSkipsTheRestWithoutFailingThem` | 红 ✅ |
| M8 | 每一步有自己的时限（`future.get()` 无限等） | `SetupCheck.kt` | `SetupCheckRunnerTest.aStepThatNeverAnswersIsAFailureNotASpin` | 红 ✅ |
| M9 | 连接问题不挡纯聊天（`blocksTasks` 全改 true） | `SetupCheck.kt` | `SetupCheckTest.aBrokenLinkDoesNotStopChat` | 红 ✅ |
| M10 | 没有同意就不修（去掉两个 consent 条件） | `SetupCheck.kt` | `SetupCheckTest.nothingIsRepairedWithoutTheOwnersSwitch` | 见下 |
| M11 | 读回失败不说"系统又关掉了"（TurnedBack 当成 Done） | `Recovery.kt` | `RecoveryTest.aSwitchTheSystemPutsBackIsReportedAsSuchNotAsSuccess` | 见下 |
| M12 | 写系统前先读（`AlreadyOn` 分支去掉 → 每次重写） | `Recovery.kt` | `RecoveryTest.anAlreadyOnSwitchIsNotWrittenAgain` | 见下 |
| M13 | 无障碍修复保留别的服务（`without` 改回整串清空） | `care/Accessibility.kt` | `RecoveryTest.aPausedServiceIsRemovedAndAddedBack` | 见下 |

## 第一次 M1 是绿的：测试真的抓到了东西

第一版 `told` 集合写在 `announce` 的同一个判断里，但 `shownTask` 在此之前已被 `cancel()` 之外的路径清掉，
所以 `task.id !in told` 永远为真，`told` 是死代码。变异 M1 绿 → 说明"去重"其实是 `shownTask` 在起作用，
而 `shownTask` 一旦被别处清零（新 Activity、下一次 `update` 走进 `over` 分支）就会再通知一次。

改法：加 `watched`（这个 notifier 真的看着它跑过），把"是不是新闻"从"上一次显示过没有"改成
`task.id in watched && task.id !in told`。重跑 M1 → 红。
| M14 | 某个问题行没有去处（`OpenSecurity` 的分支去掉） | `Setup.kt` | `SetupPageGateTest.everyBlockingStateRendersWithItsOwnRoute` | 红 ✅ |
