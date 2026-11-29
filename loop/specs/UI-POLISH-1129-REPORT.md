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
| 7 | (见 git log) | 「关于」页加「导出问题日志」：调后端 `ProblemLogs.shareIntent`（只开放 diagnostics/ 的 FileProvider），系统分享面板发出；还没有任务记录时行内显示「还没有记录」。ProblemLogEntryTest 锁住入口 |

本机复核：批次 5、6 后 `:appui:testDebugUnitTest -Pmiodo.unseeded` 753 项 0 失败。

改过的 gate 测试：RunProcessGateTest.runningShowsTheRailAndTheLiveThought（live thought 移出卡片，已加注释）。

## 未完成
- F4 的「检查一次」：截图里被裁掉是 gate 截图高度造成的（页面可滚动），还没在真机上确认
- 没有在 emulator 上看 release 包，只看了 gate shots

