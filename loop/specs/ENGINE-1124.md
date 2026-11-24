# ENGINE-1124（会话 B，worktree port-1123-mika）
目标：模式和降级说得清；排队、提问、失败、静音的会话状态做对。只出状态和逻辑，界面主控接。

## 公共规则
- 基线：pocket-agent-int 的 ui/walk-1120。已有会话先把手上的活提交成 WIP，再 merge ui/walk-1120（本地分支，同一仓库），解决冲突后继续。
- 只改自己的文件范围；不碰 appui/ui 下任何 Compose 界面（主控做），不碰 vivo（10AF3N0RRS003MT）。
- 不调用真模型，不读不打印任何 key，不 push。本地提交可以。
- 模拟器只在规格写明需要时用：5554/5556，先 emu.sh lease，用完 release 并关掉；跑任务时禁止 uiautomator dump（会踢掉无障碍服务）。
- 参考：Mika /Users/cc/code/esp32/refs/mika（Apache-2.0），PhoneGo /Users/cc/code/esp32/refs/phonego（先核对 LICENSE），Poki iOS /Users/cc/code/esp32/refs/poki-latest。搬代码写明来源和 license。动手前在报告里列出对照的参考 file:line。
- 测试先红后绿，跑完贴真实退出码。报告：改了什么、测试结果、没验证什么。
- 不确定就 ask，不要猜。

## 0 先收尾
H2 静音（VIVO-BUGS-1123.md）：修到 AudioTest 全绿并提交；提示只在第一次出现。
## 1 契约（先做、先提交，主控和会话 A 都等它）
写 loop/specs/MODE-CONTRACT-1124.md 并实现：
- enum DegradeCause { NOT_PAIRED, DISCONNECTED, CREATE_FAILED, ESCAPED_TO_MAIN, APP_CLOSED_BY_SYSTEM, NO_PICTURE }
- data class ScreenStatus(mode: RunMode, readiness, actual)：readiness = Ready/NotPaired/Disconnected/Failed；actual = Virtual/Main/None
- data class DegradeNotice(runId, cause, appLabel, asksMain: Boolean)
- AgentSession 暴露 screenStatus: StateFlow<ScreenStatus>、degrade: StateFlow<DegradeNotice?>、answerDegrade(allowMain: Boolean)；FakeAgentSession 同步。
三种模式（tt 定）：Auto = 优先虚拟屏，用不了先问再转主屏（删掉 SayThenOpen 的直接打开，不论聊天是否可见）；VirtualOnly = 绝不动主屏，停下并给原因；Foreground = 直接主屏。VirtualFellBack 这类句子不再写进消息流。相关：RunOptions.kt、EngineSession.kt 的 startTaskDisplay/fellBackToOwnerScreen/confirmOpenOnOwnerScreen。运行中降级也走同一条路。
## 2 会话状态（VIVO-BUGS-1123.md H5 H7–H12 H14 H18）
- H7/H9 排队对照 Poki iOS：没有任务在跑就不排队；任务在等回答时，新话当回答；队列项可撤可改。
- H10 系统提示移出消息流：SessionNotice 列表（类型、文字、是否一次性）。
- H11 提问：结构化（问题全文、可选项、对应任务）。
- H14/H18 失败：具体原因 + 下一步，放在任务行状态里。
- H5/H12 步骤：已完成 / 进行中 / 未开始 三态。
文件范围：agent/src/main/java/dev/pocketagent/agent 下除 display/、trigger/、scheduling/、LlmPlanner、ModelPrompts 外；m0c-lib 的 care/。EngineSession.kt 只有你改。
完成标准：每条 H 有先红后绿测试，agent、m0c-lib 单测全绿，appui 能编译（缺的接口给默认实现，不改界面）。