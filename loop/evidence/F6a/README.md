# F6a · 首次设置、断线修复、通知

基线集成提交 `2b5086d8`（喵办 `788cee9a` + mika-loop-core）。本目录存命令、日志、JUnit 结果与变异记录。

## 交付面

| 面 | 文件 |
| --- | --- |
| 三步实际检查（连接 / 读树 / 操作） | `m0c-lib/.../selfcheck/SetupCheck.kt`（纯 JVM：步骤、时限、跳过规则、问题表）<br>`m0c-lib/.../selfcheck/DeviceSetupProbe.kt`（走 `DeviceSelfCheckPort` 与 `ApprovalEngine.submit`）<br>`m0c-lib/.../selfcheck/SetupSession.kt`（StateFlow、一次一个、事实读取、两个修复） |
| 配对后自己打开无障碍 / 重新打开无线调试 | `m0c-lib/.../care/Recovery.kt`（`WirelessDebuggingRepair`、`WirelessDebuggingConsentPrefs`；无障碍复用既有 `care/Accessibility.kt`） |
| 设置页与就绪卡 | `appui/.../ui/Setup.kt`（检查卡、问题行、两个同意开关）<br>`appui/.../ui/VdPages.kt`（就绪卡加实际检查行；配对页按同意写回无线调试） |
| 通知 | `appui/.../TaskNotifier.kt`（终态、原因、入口、去重、锁屏边界）<br>`appui/.../NotificationActions.kt`（每个 wait 一个 PendingIntent；一条 wait 只消费一次） |

字串：`appui/src/main/res/values/strings_setup.xml` 与 `values-en/strings_setup.xml`。

## 验收命令

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:testDebugUnitTest :m0c-lib:testDebugUnitTest -Pmiodo.unseeded --offline
```

结果见 `junit-m0c-lib.txt`、`junit-appui.txt` 与两模块的 `build/test-results/testDebugUnitTest/*.xml`（未复制，体积大）。

## 用例

| ID | 断言写成的测试 |
| --- | --- |
| SET01 | `m0c-lib`：`SetupCheckTest`（13 项）、`SetupCheckRunnerTest`（7 项）、`RecoveryTest`（12 项）<br>`appui`：`SetupPageGateTest`（7 项）、`SetupRepairCopyTest`（5 项）、`PairingPageGateTest` 新增 2 项、`WalkthroughChatGateTest.aBrokenLinkStillLetsTheOwnerChat` |
| NOT01 | `appui`：`TaskNotifierOutcomeTest`（20 项）、既有 `TaskNotifierActionsTest`（10 项，含 `aTaskThatEndsWithNothingSaidNamesTheAppOnly`） |

## 变异记录

见 `MUTATIONS.md`。

## 未完成 / 推断

- `DeviceSetupProbe` 的读树与操作两步复用 `DeviceSelfCheckPort`，因此需要无线调试连接与虚拟屏；没有配对时
  第一步先失败、后两步按规则跳过。真机上这三步的时间实际上界（20/25/20 秒）没有在设备上量过，是按 W5e 自检
  的各项限额取的保守值 —— **未设备验证**。
- `setup_repair_*` 的五种结局都有字串和单测，但"系统把开关拨回去"只能由真机（新 Wi-Fi 未允许）产生；单测里
  用假 shell 复现了读回为 `0` 的那一半，真机那一半仍是推断。
- 无障碍"被我恢复"走的是既有 `AccessibilityRepair`（W1d 的端口）；本任务没有新增它的命令序列，只加了同意
  开关与页面入口。
