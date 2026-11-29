# UI-POLISH-1129 报告

规则见 UI-SYSTEM-1129.md。所有批次都跑过 `:appui:testDebugUnitTest -Pmiodo.unseeded`，结果全绿。

| 批次 | commit | 内容 |
|---|---|---|
| 1 | e42bd01d | F1：每轮常驻动态状态行（思考 / 当前步骤 / 需要你 → 思考了 Ns ›），计划阶段的思考并入，卡片内不再重复 |
| 2 | 47c7011f | D1 发送键改墨色；D4 顶部渐隐；F7 回复操作行；F4 只保留一个「去开启」；F2 外观预览；F3 快捷句边缘渐隐；F5 滚轮居中；F6 隐藏全 0 数据格 |
| 3 | 938f75c5 | 按协调端要求的 Grok 状态行（墨色点阵、灰色动词、墨色细节、无蓝色）；D2 字号阶梯 + 可读灰字 |
| 4 | 97ac570b | D3：任务卡统一用 app 图标 + 末尾状态标记，去掉琥珀描边；卡片圆角统一为 22 |
| 5 | 4437c5ea | D5：`IconSize`/`IconStroke` 统一全应用图标尺寸与粗细；R 段：输入框三按钮重排与 48dp 触控区、全局 `< 48dp` 按钮补齐、`RunProcess` 箭头弹簧动画、`LiveOverlay` 接入 `AppearancePrefs` + `MiodoTheme` 深色模式 |

| 6 | a4a1f758 | 录音条发送键改墨色、波形改中性墨色（D1），录音条按钮 48dp 触控区、去掉录音条多余的上下 4dp，切换时输入框高度不跳 |
| 7 | 68ac2e5e | 「关于」页加「导出问题日志」：调后端 `ProblemLogs.shareIntent`（只开放 diagnostics/ 的 FileProvider），系统分享面板发出；还没有任务记录时行内显示「还没有记录」。ProblemLogEntryTest 锁住入口 |
| 8 | 6db467c3 | 按 Gemini UIREVIEW3（.refs/gemini/UIREVIEW3-1129.md）：P0 每轮只留一个转动点阵（状态行转，任务卡当前步改墨色呼吸圈）、审批卡「按住允许」墨色、连接与权限页可选组不再出第二个实心按钮、外观预览用完成态+「›」并用主题色链接、表格 °  不再孤字换行、行内代码底色可见；P1 次级胶囊/横幅按钮/思考深度选中态去品牌蓝、拉取模型提示可读、运行中副标题 13sp、审批卡/交接卡去猫头和琥珀描边改琥珀圆点、工具名中文、过程摘要用点阵、抽屉头像 48dp、OwnerPill 退场禁点、定时任务「+」墨色 48dp、「备用 0 个」不显示 |
| 9 | fd158bbc | UIREVIEW3 剩余：25 处 GlyphIcon 字面量换成 IconSize/IconStroke（只留三处 10dp 小圆片里的叉/勾和按比例算的尺寸）；审批「取消」与选择文本「完成」触控区 48dp；模型页提示/测试说明 13sp、实时小窗文字 12sp |
| 10 | 17a4a8fd | 撤回批次 8 里状态行「正在做」：执行中仍显示当前步骤（UI-AUDIT F1、UI-SYSTEM 规则 4）。卡片折叠时没有步骤列表，这一行是聊天里唯一的进度；重复转动已由卡片的墨色呼吸圈解决 |
| 11 | (见 git log) | UIREVIEW3 P2：主题色同步到全部品牌色（新 `Tint.withAccent`：填充、链接文字、浅底、头像底、阴影；蓝色保持 Poki 原值；主界面与悬浮窗共用，AccentTintTest 锁住）；首页快捷句只留 Marquee 一层 52dp 渐隐 |

本机复核：批次 5、6 后 `:appui:testDebugUnitTest -Pmiodo.unseeded` 753 项 0 失败。

改过的 gate 测试：RunProcessGateTest.runningShowsTheRailAndTheLiveThought（live thought 移出卡片，已加注释）。

## 未完成
- F4 的「检查一次」：截图里被裁掉是 gate 截图高度造成的（页面可滚动），还没在真机上确认
- 没有在 emulator 上看 release 包，只看了 gate shots


## UIREVIEW3 剩余（下一批）
- 触控区 < 48dp 且有底色的胶囊（改了会变外观，等真机手感再定）：首页快捷句 38dp、主题色圆点 34dp、ShortcutsPage 步骤/移动键、定时任务 Pill、思考深度 LevelChip 40dp、Tabs 32dp、RepeatBar 42dp、TaskCard 36dp 胶囊、自检「再查一次」32dp、LiveWindow 40dp
- P2 不做：回复操作行改 40dp 宽（违反规则 7 的 48dp）、全角问号标题光学居中（收益太小）
