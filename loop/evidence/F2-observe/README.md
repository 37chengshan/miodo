# F2 · 读屏:丢节点修复 + raw→filtered→prompt 三段对齐

基线 `2b5086d8`。证据来源:`/Users/cc/orca/workspaces/pocket-agent/mika-port/loop/evidence/2026-11-27-jd-m6mini/`
(主屏 `jd-main-uiautomator.xml`、`model-trace.jsonl`、`logcat.txt`)。虚拟屏那份 dump 当时没取,所以 fixture
是从**主屏同一界面**的结构合成——节点形状、id、desc、bounds、clickable 全部逐字段照抄,只把根缩到搜索栏子树。

## 改了什么

### 1. 收集规则(`m0c-lib/.../ElementCollect.kt`,新文件)
从 `M0cService.collectElements` 的内联遍历搬出来,变成纯 JVM 函数(`ScreenNode` → `Element`),这样真机树的规则
可以在 JVM 测试里跑。规则来源:
- Mika `app/src/main/java/com/wangzan101/mika/cap/phone/a11y/ScreenReader.kt:66-113`(Apache-2.0):
  可见 + 可交互的节点即使没有名字也入表,用子节点的 text/desc/**hint** 聚合;`searchField` 按平台类名读。
- Portal `app/src/main/java/com/mobilerun/portal/core/AccessibilityTreeBuilder.kt:30,121,164`(AGPL-3.0):
  子节点先于父节点(post-order),父节点只为子树让路、不占自己的 ref。

**两个实测 bug:**
- 旧规则 `visible && (viewId != null || text != null || EDIT_TEXT)` —— 京东搜索输入区是无 id、无文字、无 desc 的
  可点 `ViewGroup`,直接被丢掉,于是模型只看到不可点的 `搜索栏`。
- `named` 里含 `viewId != null` 让 `NO_LABEL_NOT_ACTIONABLE` 永不可达:只有 id 没文字的节点仍然进表,变成空
  label 的 `(not actionable) other: `(京东页 108 行里 15 行)。现在 `named` 只认 text/desc/hint,id 只做 ref 身份。

### 2. 诊断记录(`M0cService` + `ObserveTrace*` + `TraceCapture` + `agent/.../ObserveTraceWriter.kt`)
- debug 包(`FLAG_DEBUGGABLE`)每次观察写 `files/observe-trace.jsonl`,一行一个窗口:
  `runId/taskId/epoch/displayId/leaseId/windowId/pkg/windowSource/incarnation/generation/contentVersion/
   capturedAt/source/truncated/captureNote/windowInventory` + `counts{visited,kept,dropped,filtered}` +
  `nodes[]`(path/depth/children/role/pkg/viewId/text/desc/hint/visible/bounds/clickable/scrollable/**outcome**)+
  `filtered[]`(送模表的每一行)+ `prompt`(实际发送的屏幕段落,逐字)。
- `outcome` 是 `kept:<ref>:<reason>` 或 `dropped:<reason>`,reason 见 `KeptBecause`/`DropReason`——"节点在哪一层丢"
  是读这个字段,不是再猜。
- 5MB 轮转,保留 `.1`;`ObserveTrace(null)`(release)每个调用都是 no-op。
- 记录只在 `ObserveTraceWriter.write` 写,由 `M0cService.takeTrace()` 一次性交接,所以记录不会和下一轮的树错配。

### 3. 有类型的降级(`agent/.../ScreenFallback.kt` + 接进 `DisplayAgentLoop`)
- `ScreenFallback.decide(...)` 是唯一决策点:树有可执行目标 → `TREE`;有行无可执行目标 → 先 `OCR`(有
  `TextScreenPlanner` + OCR 时)再 `VISION`(有可用 provider 且能绑 frame);都没有 → `NONE` + 类型化原因
  (`rows_none_actionable` / `no_rows`)。
- 循环里新增:树表全无 ref 且无文字时按上述顺序降级;仍不行则 `NO_VIEW` 的 `detail` 带上那个原因。
- `source`(tree/ocr/vision)写进记录的 `source` 字段,所以"这一表是图读出来的"和"树丢了节点"不会被混淆。
- 过期/别屏/别 lease/受保护/敏感 frame → `VisionFallback` 的既有 typed refusal,测试断言 **上传 0、提交 0**。
  变异时发现循环侧**根本没检查** frame 的 display/lease/stamp(只看 `shareable`),于是把这条规则抽成
  `BoundFrame.bindsTo(observation, displayId, expectedLease)`,`VisionFallback.locate` 和循环共用同一份。

### 4. 提示词(`agent/.../ModelPrompts.kt`)
- `PlanningNode.searchField` + `Element.searchField` 一路传到行渲染;`rowOf()` 抽出来,送模表和 trace 的
  `filtered`/`prompt` 用**同一个函数**,不会漂移。
- `[search field]` 只在有行带它时解释一次;行由 parts 拼,空 label 不会多空格。

## 测试

| 文件 | 数量 | 覆盖 |
|---|---|---|
| `m0c-lib/.../ElementCollectJdTest.kt` | 19 | 京东 fixture(输入区/搜索按钮/扫啊扫/拍照购入表)、post-order、薄容器无 ref、id-only 丢弃、不可见/无面积丢弃、重复行留可点、hint 命名、searchField、凭据子节点不外泄、访问上限截断、record 开关、own package 剪枝 |
| `m0c-lib/.../ObserveTraceTest.kt` | 7 | 三段一行、转义、5MB 轮转、null sink、写不进去不抛、TraceCapture 的元素表就是建表的那一份 |
| `agent/.../ObserveAlignmentTest.kt` | 10 | 行渲染的 searchField 标记、只在该有时解释、三段对齐、多窗口各写一条、无 capture 不写、抛异常不炸 run、release 不写、stamp 身份 |
| `agent/.../ScreenFallbackTest.kt` | 19 | 决策表(tree/OCR/vision/NONE 各种组合)、过期 frame / 别屏 / 别 lease / 受保护 / 敏感 → 上传 0 提交 0、视觉候选仍走 DispatchGate、有树不用图 |
| `agent/.../JdSearchBarPromptTest.kt` | 9 | **TREE01/OBS01 的验收断言**:京东树 → `DisplayPlanningView.from` → prompt,搜索输入区/搜索按钮/扫啊扫 都有 ref 且解析回本 window,`搜索栏` 仍可读但不是 target,searchField 标记,filtered 与 prompt 逐行一致 |

## 变异验证

见 `mutation.md`。
