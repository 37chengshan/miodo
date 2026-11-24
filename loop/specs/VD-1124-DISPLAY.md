# VD-1124-DISPLAY（会话 A，worktree port-1123-phonego）
目标：虚拟屏真的在后台跑，点开不套娃，app 逃到主屏能拉回；截图和第二次视频流可用。

## 公共规则
- 基线：pocket-agent-int 的 ui/walk-1120。已有会话先把手上的活提交成 WIP，再 merge ui/walk-1120（本地分支，同一仓库），解决冲突后继续。
- 只改自己的文件范围；不碰 appui/ui 下任何 Compose 界面（主控做），不碰 vivo（10AF3N0RRS003MT）。
- 不调用真模型，不读不打印任何 key，不 push。本地提交可以。
- 模拟器只在规格写明需要时用：5554/5556，先 emu.sh lease，用完 release 并关掉；跑任务时禁止 uiautomator dump（会踢掉无障碍服务）。
- 参考：Mika /Users/cc/code/esp32/refs/mika（Apache-2.0），PhoneGo /Users/cc/code/esp32/refs/phonego（先核对 LICENSE），Poki iOS /Users/cc/code/esp32/refs/poki-latest。搬代码写明来源和 license。动手前在报告里列出对照的参考 file:line。
- 测试先红后绿，跑完贴真实退出码。报告：改了什么、测试结果、没验证什么。
- 不确定就 ask，不要猜。

## 0 先收尾
把手上的 H3/H4 未提交改动完成并提交（helper 独立 looper、每个 lease 一份设备、recapture）。

## 1 判别实验（先做，产出 loop/specs/VD-PROBE-1124.md）
背景：现在 helper 只有 PUBLIC|STEAL_TOP_FOCUS_DISABLED|DESTROY_CONTENT_ON_REMOVAL（Main.java:225 起），PhoneGo 同款，它的注释承认会镜像主屏。Mika 是 ShellService.kt:1853 displayFlags（PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|DESTROY_CONTENT_ON_REMOVAL，13+ 加 TOUCH_FEEDBACK_DISABLED，trusted 再加 TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED，14+ 再加 OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED）。STEAL_TOP_FOCUS_DISABLED 按 Mika 注释需要同时有 OWN_FOCUS 和 TRUSTED。
在 5554 或 5556 上写独立探针（不改产品代码）对比：两种标志 × (am start --display / startActivityAsUser+setLaunchDisplayId)。每格记录：空屏时画面是不是主屏、帧黑不黑、无障碍 root 是否非空、主屏焦点丢不丢、dumpsys display 里实际 flags。另给主控一条能在 vivo 上跑的命令（临时建屏、开设置和淘宝、结束即释放）。
PhoneGo 注释说自成一组的屏渲染为空、am start 报 SecurityException：那是没有 TRUSTED 的情况，要正面验证，不许略过。vivo 的 shell 已确认有 ADD_TRUSTED_DISPLAY、ADD_ALWAYS_UNLOCKED_DISPLAY、MANAGE_ACTIVITY_TASKS、REAL_GET_TASKS。
## 2 按结论改产品代码
helper 用 Mika 的标志；TRUSTED 被拒时退回不可信的那组（Mika createDisplay/retryWithoutTrust）；setFullscreenWindowingMode、IME 策略、DisplayAwake；启动用 startActivityAsUser + setLaunchDisplayId，失败才退回 am start；app 正在主屏被用户用着时不启动（inUseOnMainScreen）。空屏绝不输出主屏画面（判不清就不给帧）。
## 3 逃逸拉回
移植 MainScreenWatch / MainScreenLog / MainScreenSpill（要区分用户自己点开的），挪回用 moveTask。侧分支 37chengshan/port-1123-phonego（b4c505b）里有 VdEscapeGuard，可用可替换，说明理由。拉不回、屏空、进程没了：上报 DegradeCause（见 ENGINE-1124 的契约，字段名以它为准），10 秒内收尾，不空转。
## 4 截图兜底
静态截图失败时用最近一帧视频；敏感页 / FLAG_SECURE / blocklist 的图仍不外发。
文件范围：m0c-lib/**（care/ 除外）、agent/.../display/**（ModelDisplayPlanner、DisplayAgentStep 除外）。
完成标准：m0c-lib、agent 单测全绿；标志选择与退回、逃逸判断、拉不回收尾都有测试；探针报告齐全。