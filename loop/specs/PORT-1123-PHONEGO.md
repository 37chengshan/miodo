# PORT-1123-PG：从 PhoneGo 移植"任务 App 跳到主人屏幕时拉回来"+"空白帧检测"（侧分支，不进明早真机包）

仓库：当前 worktree（从 pocket-agent-int 的 ui/walk-1120 分出）。参考（只读，MIT，可改写搬运；commit 写 "Ported from PhoneGo <sha> (MIT)"）：/Users/cc/code/esp32/refs/phonego（Python 写的 agent，思路照搬，代码用 Kotlin 自己写）。
看：`git -C /Users/cc/code/esp32/refs/phonego show 6be6d1f`、`5af9477`、`5283a24`。

## 背景
我们的任务跑在虚拟屏（VD）上。有些 App 打开新页面时用 NEW_TASK，系统把它放到主屏（display 0），App 就"跳"到了主人自己的屏幕上。已有基础设施：m0c-lib/.../display/TaskMove.kt（`am display move-stack`，用 `cmd activity stack list` 核实）、DisplayTaskRemoval.kt（解析 stack list）、EngineSession.kt（startTaskDisplay、takeOver/moveBackAfterHandOver、service.currentTaskDisplay()/visibleOnMainScreen）、agent/.../display/DisplayAgentLoop.kt / DisplayAgentStep.kt。

## 第 0 步：先调查再写（报告里要有）
我们现在任务**进行中**有没有检测"目标 App 的 task 已经不在 VD 上、跑到 display 0 了"？如果有，现在怎么处理（跟过去？问主人？失败？）。给 file:line。

## 要做
1. **拉回而不是跟随**（6be6d1f）：每一步之后（或观察前）发现本 run 的目标包的 root task 在 display 0 上而不在本 run 的 VD 上 → 用 TaskMove 把它挪回 VD，并用 stack list 核实；**按尝试次数计**，同一个 run 最多 2 次（挪成功又马上跳回也算一次）。超过上限后走现有的兜底（问主人/按现有逻辑），不要新发明 UI；日志一行 `vd-escape pkg=… attempt=n outcome=…`。
   - 判断"在哪个屏"必须读 `cmd activity stack list` 的 RootTask displayId（5af9477 指出 dumpsys activities 会把一个 task 列在它待过的每个屏下，不能用）。
   - 主人自己在用的 App（不是本 run 目标包）绝对不能动。正在交接（handedOverTask != null）时不拉回。
2. **空白帧**（5283a24）：对 VD 截到的帧算"非黑像素比例"（采样即可），<1% 视为空白屏（挪屏后的瞬间常见）——空白帧不要当成"页面没变化/卡住"计入停滞预算，也不要交给规划器当观察；短等后重截。找我们判断停滞/观察的地方接入（StallWatch.kt、RunObserver.kt、DisplayAgentStep.kt）。
3. 每项有单测（纯 JVM：解析 stack list、尝试计数、空白判断、停滞不计空白）。

## 规则
- 只在本 worktree 的分支上 commit，**不要合到 ui/walk-1120**，不 push。主控明天真机后再决定合不合。
- 不改 UI、文案、发送/审批路径（DispatchGate/SendGuard/ApprovalEngine）。
- 跑 `ANDROID_HOME=$HOME/Library/Android/sdk ./gradlew :agent:testDebugUnitTest :m0c-lib:testDebugUnitTest`，全绿。
- 不读 m0/out/、m0/llm/results/、local.properties；不碰 esp32-phone-agent/exam/。
- 报告：第 0 步结论、每项 file:line、测试名、commit sha、没做的及原因。