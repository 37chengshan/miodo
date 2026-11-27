# F8-FILE · 文件沙箱（授权的文件夹）

基线：集成提交 `2b5086d8`（喵办 788cee9a + mika-loop-core）。分支 `37chengshan/f8-files`。

## 做了什么

| 面 | 文件 | 说明 |
| --- | --- | --- |
| 标识空间与名字规则 | `agent/.../files/Folders.kt` | `/folders/<key>/…`；`..`、绝对主机路径、`content://`、控制/格式字符一律 `invalid_folder_path`；文件上限 1 MiB、列目录 200 行 |
| 沙箱规则 | `agent/.../files/FileSandbox.kt` | 三条：路径在授权空间内、grant 当下仍然有效、每次写入都要 owner 批准；`reads`/`writes` 只统计真正发生的操作 |
| 文档树后端 | `agent/.../files/DocumentTree.kt` | 逐段按名字走 tree root；`Documents.isInside` 拒绝越界文档（`path_escaped`）；重名拒绝；写后读回，失败恢复旧内容 |
| 授权存储 | `agent/.../files/FolderGrants.kt` | key = grant URI 的 SHA-256 前 24 位（重启不变）；authorize 校验可读写，revoke 先释放平台 grant |
| 四个工具 | `agent/.../files/FileTools.kt` | `list_folder_files` / `read_file` / `write_file` / `save_to_folder`；导出先查密钥（`Redactor` + `SensitiveGate`） |
| 平台适配 | `agent/.../files/AndroidFolders.kt` | `DocumentsContract` + `ContentResolver.persistedUriPermissions`，一行平台调用对一行接口 |
| 工具表接线 | `ModelDisplayPlanner` | 同 `list_apps` 的「回合内回答」形状；只有 grant 存在时出现在 `offered()`；与 app 工具共用 3 次上限 |
| 会话接线 | `EngineSession.modelDisplayPlanner` | 只对 owner 自己发起的运行提供工具；写入走现有 `waitForOwner` 卡片、通知、Stop |
| UI 入口 | `appui/.../ui/FoldersPage.kt` + `Settings.kt` | 设置 → 虚拟屏区「授权的文件夹」一行 → 页面：列出、撤销、系统选择器授权；样式用现有 `GroupedPage/Section/SettingRow` |

## 用例（FULL-PLAN-DRAFT §5 FILE01）

| 断言 | 测试 |
| --- | --- |
| 越界路径（`..`、软链接/重定向、其他 App 目录）一律拒绝 | `FileSandboxTest.everyPathOutsideTheGrantedFoldersIsRefusedBeforeAnyProviderIsTouched`、`theWritePathIsHeldToTheSameRule`、`DocumentTreeTest.aPathOutsideEveryGrantIsRefusedBeforeTheProviderIsAsked`、`aDocumentTheProviderServesFromOutsideTheGrantIsRefused` |
| 未授权文件夹读取量为 0 | `FileSandboxTest.anUnauthorizedFolderReadsNothingAtAll`、`aFolderThatStoppedExistingIsRefusedWithoutBeingRead`、`aRefusedReadIsNotCountedAsARead`、`FileToolsInPlannerTest.aPathOutsideTheGrantIsAnsweredAsARefusalNotAsAnAction` |
| 写入需要批准，拒绝后写入量为 0 | `FileSandboxTest.aWriteTheOwnerDidNotAllowWritesNothing`、`aHostWithNoCardCanReadAndCanNeverWrite`、`FileToolsInPlannerTest.aRefusedWriteIsReportedAndNothingIsWritten` |
| 导出内容不含密钥 | `FileSandboxTest.anExportCarryingAKeyIsRefusedAndNothingIsWritten`、`FileToolsTest.aSaveCarryingAKeySaysWhy` |
| 撤销授权后立刻失效 | `FileSandboxTest.revokingAGrantStopsTheVeryNextCall`、`revokingOneGrantLeavesTheOtherUsable`、`aGrantRevokedWhileTheCardWasUpCannotBeSpent`、`FolderGrantStoreTest.revokingReleasesTheGrantBeforeForgettingIt`、`FileToolsInPlannerTest.theFileToolsAreAnnouncedOnlyWhileTheGrantIsLive` |

## 命令与结果

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest :appui:testDebugUnitTest -Pmiodo.unseeded --offline
```

见 `commands.txt`、`gradle-final.log`、`junit.txt`：`:agent` 1681 项（0 失败、1 skip）、`:appui` 506 项（0 失败）。这 1 个 skip 是既有的设备项（`-Dpa.real.adb` 未给时 `assumeTrue` 跳过），不是本次改动带来的。

新增测试数：

| 模块 | 新增测试类 | 用例数 |
| --- | --- | ---: |
| `:agent` | `files/FileSandboxTest` | 20 |
| `:agent` | `files/DocumentTreeTest` | 20 |
| `:agent` | `files/FolderGrantStoreTest` | 9 |
| `:agent` | `files/FileToolsTest` | 11 |
| `:agent` | `display/FileToolsInPlannerTest` | 8 |
| `:appui` | `gate/FoldersPageGateTest` | 8 |
| | **合计** | **76** |

## 变异

15 条，全部变红（`mutations.txt`，逐条含 Gradle 输出）。每条都是撤掉一条修复：

M1 路径规则、M2 隐藏字符、M3 grant 存在性、M4 写入批准、M5 批准后重读 grant、M6 导出密钥检查、M7 revoke 释放平台 grant、M8 越界文档（`isInside`）、M9 重名拒绝、M10 写后读回、M11 authorize 可写校验、M12 无 grant 时不提供工具、M13 `hasGrants`、M14 非 plain name 过滤、M15 计数只在真正发生时加。

M9 第一次跑用错了变异点（`singleOrNull` → `firstOrNull` 与前面的 `matches.size > 1` 重复，属等价变异）；换成把 `matches.size > 1` 短路后变红。

## 许可

Mika Apache-2.0（commit `6408516c`）。`NOTICE` 已登记移植清单、每条实质改动和未移植部分（Mika 的 Linux 沙箱、python/shell、下载目录 share）。每个文件头也写明来源与改动。

## 没做的与阻塞项

- **真机 SAF 端到端未跑**：`ResolverGrants` / `ResolverDocuments` 是 `ContentResolver` 的一行一调用适配，JVM 测试用 `FakeDocuments` 覆盖了所有规则，但真机上「系统选择器返回的 tree URI → `takePersistableUriPermission` → 实际读写」这条链没有设备证据。属于设备项，不是代码缺项。
- **模型工具在真机上的行为未验**：没有跑真实模型（任务规定只用假模型和回放）。
- `FolderHolder` 在 `EngineHost` 里 `runCatching` 包了一层：没有 documents provider 的设备上文件工具直接不提供，而不是崩溃。
- 会话只按「是不是 owner 自己发起的运行」决定给不给工具对象；**grant 是否仍然有效由工具层每次请求现查**（`FileTools.hasGrants` → `offered()`），所以运行中途撤销会在下一轮就生效，而不是停在 planner 构建的那一刻。
- 聊天页与任务卡未改（按任务要求）。
