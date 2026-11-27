# F8-FILE 变异验证记录

规则：把每条修复撤掉，必须有测试变红。命令在 worktree 根执行：

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest \
  --tests 'dev.pocketagent.agent.files.*' --tests 'dev.pocketagent.agent.display.FileToolsInPlannerTest' \
  -Pmiodo.unseeded --offline
```

每条变异：改一处源文件 → 跑上面命令 → 记录红/绿 → 复原（`git checkout -- <file>`）。

| # | 变异 | 期望变红的测试 | 结果 |
| --- | --- | --- | --- |
| M1 | `SandboxPaths.parts` 不再拒绝 `..` / 不以 `/folders/` 开头 | `FileSandboxTest.everyPathOutsideTheGrantedFoldersIsRefusedBeforeAnyProviderIsTouched` | RED ✓ |
| M2 | `SandboxPaths.parts` 的 `hiddenChar` 判断改成 `false`（放行 bidi/控制字符） | `FileSandboxTest.aNameWithAHiddenCharacterIsRefused` | RED ✓ |
| M3 | `FileSandbox.liveGrant` 去掉 grant 存在性检查（任何 `/folders/x` 都通过） | `FileSandboxTest.anUnauthorizedFolderReadsNothingAtAll` | RED ✓ |
| M4 | `FileSandbox.write` 不问 approval 直接写 | `FileSandboxTest.aWriteTheOwnerDidNotAllowWritesNothing` | RED ✓ |
| M5 | `FileSandbox.write` 在 approval 之后不重读 grant | `FileSandboxTest.aGrantRevokedWhileTheCardWasUpCannotBeSpent` | RED ✓ |
| M6 | `FileSandbox.export` 去掉 secret 检查 | `FileSandboxTest.anExportCarryingAKeyIsRefusedAndNothingIsWritten` | RED ✓ |
| M7 | `FolderGrantStore.revoke` 不释放平台 grant（只清自己的表） | `FolderGrantStoreTest.revokingReleasesTheGrantBeforeForgettingIt` | RED ✓ |
| M8 | `TreeFolderFiles.checkInside` 改成空操作 | `DocumentTreeTest.aDocumentTheProviderServesFromOutsideTheGrantIsRefused` | RED ✓ |
| M9 | `TreeFolderFiles.find` 的重名拒绝短路 | `DocumentTreeTest.twoFilesWithOneNameAreRefusedRatherThanGuessedBetween` | RED ✓（第一次的变异点 `singleOrNull`→`firstOrNull` 与 `matches.size > 1` 重复，属等价变异，已换成短路那条） |
| M10 | `TreeFolderFiles.write` 写后不读回 | `DocumentTreeTest.aWriteThatCannotBeReadBackIsNotReportedAsSuccess` | RED ✓ |
| M11 | `FolderGrantStore.authorize` 不再验证 writable | `FolderGrantStoreTest.authorizeRefusesAFolderThatCannotBeWritten` | RED ✓ |
| M12 | `ModelDisplayPlanner.offered` 无条件加文件工具 | `FileToolsInPlannerTest.withNoFolderTheFileToolsAreNotAnnounced` | RED ✓ |
| M13 | `FileTools.hasGrants` 恒为 true | `FileToolsInPlannerTest.theFileToolsAreAnnouncedOnlyWhileTheGrantIsLive` | RED ✓ |
| M14 | `TreeFolderFiles.list` 不过滤非 plain name | `DocumentTreeTest.aNameThatIsNotAPlainNameIsNeverOffered` | RED ✓ |
| M15 | `FileSandbox` 的计数在拒绝时也加一 | `FileSandboxTest.aRefusedReadIsNotCountedAsARead` | RED ✓ |
