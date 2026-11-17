# AUDIT-A：把 m0c 合进喵办（A1–A4），恢复安全 E2E

主控：Claude。执行：worker A。分支 `audit/a-merge`，工作区 **/tmp/pa-a**（只在这里改，用绝对路径）。
来源：loop/specs/AUDIT-2026-11-17.md 的 A 节。tt 已定：用户只装一个「喵办」；快捷句点到暂不支持的 app 时，由猫说明「暂时只支持测试 app」。

## 禁区（硬性）
- 不读、不打印、不复制任何密钥文件，也不读 local.properties。尤其是 /Users/cc/code/esp32/refs/ 下面的任何文件。
- 不碰 esp32-phone-agent/exam/。不动真机，只用 emulator-5554。用之前先 `/Users/cc/code/pocket-agent-int/loop/tools/emu.sh lease 5554 A`，跑完 `release 5554 A`。
- 不放松任何安全闸门逻辑。m0c-core 和 M0cService 里的审批、派发、Journal 语义一律不改，只做搬家和接线。

## 要做的
1. **A1 模块化**：把 `:m0c` 里的产品代码（M0cService、ApprovalActivity、*ApprovalUi、DeviceBackends、AndroidAuthenticator、FaultHooks、M0Paths、E2eRecorder、ScriptedPlan 等）搬进新的 Android library `:m0c-lib`（namespace 保持 `dev.pocketagent.m0c`，包名不变，避免大面积改名）。
   - `:m0c` 留作只用于测试的壳 app（applicationId 不变，依赖 :m0c-lib，debug 源集里的 CommandReceiver / UiGalleryActivity 留在这里），保证老的 E2E 还能装、能跑。
   - `:appui` 依赖 :m0c-lib。最终喵办 APK 自带无障碍服务和 ApprovalActivity。服务的 label 和 description 用喵办的字符串（中英）。
   - 在 appui 的 manifest 里给 `<application>` 加上 allowBackup=false。
2. **A3 就绪检查**：`appui/.../ui/Setup.kt:54` 的 `ENGINE = "dev.pocketagent.m0c/"` 改成查本 app 自己的服务（`context.packageName + "/dev.pocketagent.m0c.M0cService"`）。
3. **引擎接线**：`EngineSession.command()` 现在 `setClassName("dev.pocketagent.m0c", …)`。合并后改成发给本 app 自己（同进程优先：能直接调就直接调；做不到就 setPackage(context.packageName)），事件回传同样只在本 app 内。签名权限的声明要保留，因为测试壳 :m0c 和 agentdemo 还要用。
4. **A2 和 A4 文案**：EngineSession 和 AgentLogic 里写死的中文全部改成资源（:agent 加 res，中英两份），包括：
   - 不支持的包名：「这个我暂时只能在测试 App 里做，<app> 还不行。」（英文版自己写，语气一致）
   - 规划失败：不再直接显示 `t.message`。至少分四类：未配置模型 / 网络或超时 / 密钥无效（401、403）/ 模型回复看不懂。原始异常只进 logcat，不进聊天，也不能带上 key。
   - 忙碌时再发：「我还在处理上一条任务……」也要走资源。
5. **恢复安全 E2E（这是阻塞项）**：M1-wire 之后 CommandReceiver 要求 signature 权限，`adb shell am broadcast` 进不去，所以 `m0c/e2e/run_e2e.py`（19 个场景）和 `r5_android.py`（8 个）在 integrate 上已经跑不了（主控 15:19 实证：`M0c service did not answer commands`，logcat 只看到 Enqueued，没有 cmd-received）。
   修法自己选，要求只有两条：release 包里没有任何新的入口；debug 测试路径能用 adb 驱动。可选做法：
   - 只在 :m0c 壳的 **debug** 里另加一个不要权限的 receiver；
   - 或者让 harness 改成经由已经持有权限的 agentdemo 转发。
   在 spec 回报里说明你选了哪种、为什么。

## 验收（主控会亲自重跑）
- `./gradlew :m0c-core:test :agent:testDebugUnitTest :appui:assembleDebug :appui:assembleRelease :m0c:assembleDebug --offline` 全部 BUILD SUCCESSFUL（以退出码为准，不要靠 grep）。core 99/99 一个不少。
- 在 emulator-5554 上（硬件 GPU）：
  - `run_e2e.py` 19/19；
  - `r5_android.py` 8/8；
  - `m1_e2e.sh` 全过（m1 套件要改成只装喵办一个 app 跑通「允许」和「拒绝」两条路径，m0c 壳 app 不装）。
  - 每套连续 2 次全绿，另外 `POCKET_KEEP_ANIMATIONS=1` 再跑一次。
- 新单测：不支持的包名 → 回中文或英文资源串，不再是写死的字符串；四类规划失败各一条。
- 回报（写到 /tmp/pa-a/loop/specs/AUDIT-A-REPORT.md）：每条改动给 file:line，每个结论给对应的测试或日志路径，再列出做不到的地方。主控会对着源码逐条核实。
- 完成后在分支上 commit（结尾带上 Co-Authored-By 行的事交给主控，你只写清楚 message），不要 push。
