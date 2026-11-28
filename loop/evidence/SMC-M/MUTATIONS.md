# SMC-M 变异记录

规则：`cp` 原文件 → 只改一处 → `./gradlew :agent:testDebugUnitTest --tests <类> -Pmiodo.unseeded --offline` →
必须变红 → 还原。全部已还原并重跑绿。

| # | 改动 | 变红的测试 |
| --- | --- | --- |
| 1 | `ModelRunSnapshotFactory` 的 `SameAsMain` 分支改为返回 `Unavailable(NotChosen)` | `ModelRunSnapshotTest.sameAsMainFollowsMainRatherThanACopyOfIt` |
| 2 | `ProviderAccount.missingFromList` 恒返回 `false` | `ModelSettingsControllerTest.aModelARoleStillUsesSurvivesAndIsMarkedMissing` |
| 3 | `ProviderAccount.withModels` 丢掉 `typedModels`（刷新时清空手填模型） | `ModelSettingsControllerTest.aTypedModelSurvivesEveryRefresh` |
| 4 | `ModelSettingsController.fetchOnce` 失败时写入空列表 | `ModelSettingsControllerTest.aFailedRefreshKeepsThePreviousList` |
| 5 | `ModelSettings.vision` 不再参与 `ProviderClients.supportsImages` | `VisionRoleAccessTest.theSnapshotAndTheClientAgreeAboutEveryProvider` |
| 6 | `VisionRoleAccess` 忽略视觉角色，直接返回主模型 | `VisionRoleAccessTest.theVisionRoleMayNameAnotherAccountThanMain` |
| 7 | `ProviderCatalog.needsKey` 恒为 `true` | `ProviderCatalogTest.everyLocalServerIsKeylessAndEveryOtherProviderIsNot`、`ModelSettingsControllerTest.aLocalAccountWithNoKeyIsStillFetched` |
| 8 | `FailoverChatModel` 链尾重新抛出**最后**一个错误 | `FailoverChatModelTest.everyModelFailingReportsTheFirstReasonNotAWrapper` |
| 9 | `MikaFailover.decide` 把 `Auth` 当成可切换 | `FailoverChatModelTest.aWrongKeyIsReportedAndNeverWalksTheList` |
| 11 | `ProviderSettingsStore.read` 空结果也写盘（审查报的 P0） | `ProviderSettingsStoreMigrationTest.anEmptyReadIsNeverPersisted`、`.aPageSaveAfterAnEmptyReadDoesNotBuryTheLegacySetup` |
| 12 | custom 目录条目改回 `vision = false` | `VisionRoleAccessTest.anOwnerSelectedCompatibilityEndpointAcceptsAPictureByDefault` |
| 10 | `ProviderSettingsStore.version()` 恒返回 0 | 无测试直接失败；由 #2 一类的「旧回答覆盖新状态」测试间接覆盖 —— **不确定**，见下 |

| 13 | `fetchOnce` / `testConnection` 去掉 `configVersion` 比较 | `ModelSettingsControllerTest.aProbeThatFinishesAfterTheKeyChangedProvesNothingAboutTheNewOne` |

#10 已部分收口：版本的**使用**现在有两处（迟到的列表、迟到的探测），都由 #13 覆盖；`version()` 本身恒返回 0 仍不会直接变红，
因为它只是来源，不是判据。

原 #10 说明：`version()` 目前只被写入方用于 `ModelRunSnapshot.configVersion`，控制器靠「写入前再读一次账户是否还在」
防迟到覆盖，而不是靠版本比较。所以把 `version()` 改成常量不会让任何测试变红。这是本轮已知的缺口：若主控要求
「旧配置的回答必须按版本丢弃」，需要在 `fetchOnce` 里比较发起时的 `configVersion` 与写入时的版本，并加一条对应用例。
