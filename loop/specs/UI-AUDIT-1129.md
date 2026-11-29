# UI 全面审查 + 打磨交接（2026-11-29 早，小克）

tt 原话："前端还是有非常多不合格的地方，整套看下来总觉得很奇怪"；"思考咋又没有了"；参考 Grok（消息不要气泡、思考和下面间距小、动态状态）。
今天上午 tt 要在 vivo 上实测。**先做 P0，分批 commit+push，每批发一条 orchestration 消息给协调端（我）**，我负责合入 `37chengshan/vivo-int`、打包上真机。

参考素材（只读）：
- Grok 录屏抽帧：/private/tmp/claude-501/-Users-cc-code-esp32/a040ba5a-65c6-4842-aad3-a853974095f3/scratchpad/grok/v1-sheet.png（对话全过程）、/private/tmp/claude-501/-Users-cc-code-esp32/a040ba5a-65c6-4842-aad3-a853974095f3/scratchpad/grok/f35.png（高清一帧：回复排版）、/private/tmp/claude-501/-Users-cc-code-esp32/a040ba5a-65c6-4842-aad3-a853974095f3/scratchpad/grok/v2-sheet.png（"Thinking" 动态胶囊）
- 现状全部界面截图（Robolectric gate shots）：/private/tmp/claude-501/-Users-cc-code-esp32/a040ba5a-65c6-4842-aad3-a853974095f3/scratchpad/audit/sheet0.png、sheet1.png、sheet2.png；原图在 `appui/build/gate-shots/direction-*.png`（跑 appui 测试会重新生成）
- Gemini 之前的 UI 审查：/Users/cc/code/miodo/.refs/gemini/UIREVIEW-1129.md、UIREVIEW2-1129.md（未关的项见下文 R 段）

已经做完（不要回退）：
- 77b89f94 / ca78d2ed：AI 回复无气泡，16/26sp 阅读字号；用户消息白色气泡；思考一行；思考行与下文无间距
- b85b6087：打字时快捷句淡出，键盘起来时首页 ready card 让开，"1 step" 复数

## 为什么"整套看着怪"（根因，P0-D，先做）

单屏都还行，连起来没有统一的设计语言。先用 `ui-37-design` skill 走一遍 direction，把规则写进 `loop/specs/UI-SYSTEM-1129.md`，再全局落地：

- **D1 主按钮两套颜色**：黑色胶囊（保存、先允许通知、按住允许、继续、检查一次、停止键）和品牌蓝（发送键、"去开启"浅蓝 chip、链接）混用。要定一条规则并全 app 统一。
- **D2 小灰字太多**：任务卡副标题、"做了 2 步"、设置行说明、定时任务 meta、连接页说明，大量 10–12sp 的 tertiary 灰字，读不清、显得碎。需要定字号阶梯：正文 16，次级至少 13–14，12 只给时间戳；能读的字至少用 secondaryLabel。
- **D3 卡片规则乱**：回复已经去卡片，但下面这些各是一套：
  - 任务卡：失败用 app 图标 + 红 ✕；运行中用吉祥物头像；等待用吉祥物 + 琥珀描边；完成用 app 图标 + 绿勾。
  - 审批卡：米色底。
  - 通知条：琥珀底。
  - 圆角 14/16/20/24 混用。

  要定：什么才配卡片、统一圆角、统一状态表达方式（建议统一用 app 图标 + 状态点或状态字）。
- **D4 对话页顶栏**：`direction-chat-long` 里，居中的大头像和 "Momo" 标签压在滚动内容上，用户气泡从头像后面穿过去。需要顶部渐隐或模糊 scrim，或者滚动时头像收进顶栏。
- **D5 图标**：粗细和尺寸不统一（回复操作 18dp、设置灰方块图标、chevron 等），统一一套。

## P0-F 功能性可见问题

- **F1 思考 / 动态状态不见了（tt 点名）**：
  - 现状：任务运行时（`direction-chat-task`）对话里没有任何状态行。planner 的 Row.Thought 只在任务开始前出现；任务卡跑起来后，live thought 只在 RunProcess 里（RunProcess.kt:147，卡片内）。
  - 要求（Grok 式）：用户消息下面始终有一行动态状态，从发出到最终回复都在：
    - 进行中：点阵 + 流光字。规划时显示「正在思考 · 3s + 最新一句」；执行步骤时显示当前步骤，如「正在打开设置」。
    - 结束：「思考了 Ns ›」，可展开。
  - 相关代码：ConversationList.kt（"thinking" item 约 260 行、Row.Thought 分支）、Thinking.kt（ThoughtRow）、RunProcess.kt。
  - 若需要 agent 层多给数据（比如当前步骤文字），先发 orchestration 问我，不要改 agent/。
- **F2 外观设置预览**（`direction-appearance`）：还是蓝气泡加卡片回复，要和新对话样式一致。
- **F3 首页快捷句两行**：左右两端在词中间被截断（"消息"、"京东 查"），看起来像溢出。要么两边渐隐，要么从页边距起排。
- **F4 连接与权限页**：6 个一模一样的"去开启"堆在一起；底部"检查一次"按钮在截图里被裁掉，要核对是否遮挡列表。
- **F5 定时任务编辑器时间滚轮**：小时列靠左、分钟列靠右，选中带横跨全宽，不平衡。
- **F6 设置首卡**：全新安装时 "0 次请求 / 0 tokens / 0 个模型" 三格没有信息量（tt 规则：不要无意义的 chip 或数字），考虑空状态时隐藏或合并。
- **F7 回复操作行**：图标小、灰、间距松，和正文的关系弱；Grok 是一行细图标、紧贴正文。

## R 段：之前审查未关的项
- a1-3：输入框 plus / mic / 主按钮三个槽位重排
- ShortcutPill / 抽屉头像 / VoiceBar 触控目标不足 48dp
- OwnerPill / NoticeStrips 退场动画期间仍可点（exit 时 enabled）
- RunProcess 箭头弹簧；LiveOverlay 主题（深色）
- 导出问题日志按钮（需要 session 访问 + FileProvider/manifest。manifest 归后端，先问我）

## 做法 / 并发
- 主工作树：`/Users/cc/code/miodo/.wt/ui-1129`（分支 `37chengshan/ui-1129`），从现在起 UI 归你，小克不再改这个分支。
- 并发：按**文件归属**拆 lane，每个 lane 一个 worktree：从 ui-1129 `git worktree add /Users/cc/code/miodo/.wt/ui-lane-<x>`，做完合回 ui-1129。
  - 同一个文件同一时间只给一个 lane。Chat.kt、ConversationList.kt、MessageBubble.kt、Tint.kt、Markdown.kt 是高冲突文件，谨慎分配。
  - 子代理随你用。
- 验证：
  - `ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:testDebugUnitTest -Pmiodo.unseeded --offline --continue` 必须全绿。
  - 每个改动的屏幕看 `appui/build/gate-shots/direction-*.png` 的 light 和 dark 前后对比。
  - gate 测试只有在它编码的是旧设计时才改，并写注释说明原因。
- 模拟器：最多 2 台，**不要再开新的**。emulator-5558 给 Lane A（A4）用，emulator-5560 给后端（GPT）跑短信复测。UI 先用 gate shots 验证；需要真跑请先问我。

## 红线
- 绝不打开、打印、提交 `appui/seed-model.properties`、env.md、任何 key 文件；不碰任何 `exam/` 目录。
- 不改 `agent/`、`m0c-*`、`mika-loop-core`，以及 EngineSession.kt、MikaRun.kt、M0cService.kt、DeviceBackends.kt、TaskTools.kt、build/manifest、NOTICE（后端由 GPT 收尾，在 `37chengshan/backend-close`）。需要后端配合就发 orchestration 问我。
- commit 结尾：`Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`；只允许 push `origin 37chengshan/ui-1129`，不做其他外部动作。
- 中文 UI 文案自然；不要加无意义标签（tt：用布局和动效表达）；所有可点控件要有触感反馈。注意：PressIndication 已在松手时 tick 一次，`.clickable` 里不要再手动 tick。

## 交付
- 每完成一批：commit + push，然后 `orca orchestration send` 一条简短消息给协调端（列出改了什么、测试结果、gate shot 路径）。
- 全部做完：写 `loop/specs/UI-POLISH-1129-REPORT.md`，再发 worker_done。
