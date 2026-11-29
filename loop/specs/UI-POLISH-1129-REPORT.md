# UI-POLISH-1129 报告

规则见 UI-SYSTEM-1129.md。所有批次都跑过 `:appui:testDebugUnitTest -Pmiodo.unseeded`，结果全绿。

| 批次 | commit | 内容 |
|---|---|---|
| 1 | e42bd01d | F1：每轮常驻动态状态行（思考 / 当前步骤 / 需要你 → 思考了 Ns ›），计划阶段的思考并入，卡片内不再重复 |
| 2 | 47c7011f | D1 发送键改墨色；D4 顶部渐隐；F7 回复操作行；F4 只保留一个「去开启」；F2 外观预览；F3 快捷句边缘渐隐；F5 滚轮居中；F6 隐藏全 0 数据格 |
| 3 | 938f75c5 | 按协调端要求的 Grok 状态行（墨色点阵、灰色动词、墨色细节、无蓝色）；D2 字号阶梯 + 可读灰字 |
| 4 | (本次) | D3：任务卡统一用 app 图标 + 末尾状态标记，去掉琥珀描边；卡片圆角统一为 22 |

改过的 gate 测试：RunProcessGateTest.runningShowsTheRailAndTheLiveThought（live thought 移出卡片，已加注释）。

## 未完成
- D5：图标粗细/尺寸统一（只做了回复操作行）
- R 段：输入框三个槽位重排、48dp 触控目标、退场动画期间仍可点、RunProcess 箭头弹簧、LiveOverlay 深色、导出日志（需要后端/manifest）
- F4 的「检查一次」：截图里被裁掉是 gate 截图高度造成的（页面可滚动），还没在真机上确认
- 卡片里当前步骤的流光仍是蓝色（StepRail 内）
- 没有在 emulator 上看 release 包，只看了 gate shots
