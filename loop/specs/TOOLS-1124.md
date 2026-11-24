# TOOLS-1124（会话 C，新 worktree）
目标：吃透参考，补齐模型工具，定时任务能手动建。

## 公共规则
- 基线：pocket-agent-int 的 ui/walk-1120。已有会话先把手上的活提交成 WIP，再 merge ui/walk-1120（本地分支，同一仓库），解决冲突后继续。
- 只改自己的文件范围；不碰 appui/ui 下任何 Compose 界面（主控做），不碰 vivo（10AF3N0RRS003MT）。
- 不调用真模型，不读不打印任何 key，不 push。本地提交可以。
- 模拟器只在规格写明需要时用：5554/5556，先 emu.sh lease，用完 release 并关掉；跑任务时禁止 uiautomator dump（会踢掉无障碍服务）。
- 参考：Mika /Users/cc/code/esp32/refs/mika（Apache-2.0），PhoneGo /Users/cc/code/esp32/refs/phonego（先核对 LICENSE），Poki iOS /Users/cc/code/esp32/refs/poki-latest。搬代码写明来源和 license。动手前在报告里列出对照的参考 file:line。
- 测试先红后绿，跑完贴真实退出码。报告：改了什么、测试结果、没验证什么。
- 不确定就 ask，不要猜。

## 1 对照矩阵（先做，产出 loop/specs/REF-MATRIX-1124.md）
逐项对照 Mika、PhoneGo、poki-latest 与我们：模型工具全表、任务卡/提问/排队、悬浮胶囊、小窗与全屏查看、模式与降级、定时任务页、设置、通知。每行：我们 file:line、参考 file:line、差距、建议（搬/改/不做+理由）、优先级。同时核对 VIVO-BUGS-1123.md 的 C1–C7、D1–D5 在当前代码里是否真修了。没查到就写没查到。
## 2 模型工具
现状：ModelDisplayPlanner.kt 的工具约 16 个，没有 open_app（原来故意排除；tt 2026-11-24 同意任务中途打开另一个 app）。补 open_app（同一块屏打开）、list_apps、home、long_press、swipe、press_key（回车/搜索/返回）、open_link、clipboard、share_text，以及矩阵里判为高优先级的。每个：参数校验、敏感动作仍走 ApprovalEngine（长按、分享、打开链接也要过），单测、提示词、评测用例。已装 app 列表要完整（淘宝、Notion 能查到）。
## 3 定时任务逻辑层
对照 Mika PlanEditorDialog、LocalScheduleAdmin：创建/编辑/复制/暂停/立即执行/删除，TriggerSource.User，可空的目标 app 包名，校验，预览接下来三次执行，旧数据迁移。给界面一个无 Compose 的类（PlanDraft → 校验 → 保存）和可搜索的已装 app 列表（名称+包名）。不做条件触发。
文件范围：agent/.../display/ModelDisplayPlanner.kt、DisplayAgentStep.kt、ModelPrompts.kt、LlmPlanner.kt、InstalledApps.kt、scheduling/、trigger/；m0c-core 的 trigger/。不改 EngineSession.kt（需要时 ask 主控）。
完成标准：m0c-core、agent 单测全绿，矩阵每条有可打开的行号。