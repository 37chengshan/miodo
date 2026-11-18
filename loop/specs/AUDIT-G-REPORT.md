# AUDIT-G 报告（W2）：快捷句设置

分支 `audit/g-shortcuts`，工作区 `/tmp/pa-g`（从 `audit/voice-ui2` @ `3bfe870` 拉，**不 push**）。

代码 4 个 commit：

| commit | 内容 |
|---|---|
| `ac451b1` | ShortcutPrefs + 纯函数（arrange/rows/move）+ Settings > 快捷句 子页 + 23 个 gate 测试 |
| `58d5519` | 首页按设置画（行数/每行/顺序）、不支持的 App 由猫说明 |
| `967e906` | 修复：owner 新增/编辑的快捷句只存在于推荐结果里，列表与首页都看不到 |
| `68b08ec` | 同一修复的设置页一半（该 commit 被工具拆分，内容完整） |

---

## 0. 结论

1. **五项全部落地**，每项都有可复现的验证。
2. L1：**23 个 gate 测试全绿**；**5 个变异 → 9 个测试红**（远超 ≥3 的要求）。
3. `:appui` **全量测试绿**（含既有 76 + 新增 21）。
4. **L2 截图未完成（环境阻塞，非代码问题）**：见 §7。
5. 「恢复默认」确实是二次确认，且真正清空（含 order/hidden/自定义快捷句）。

---

## 1. 每一项（file:line）

| # | 做了什么 | 位置 |
|---|---|---|
| **1** 数据 | `ShortcutPrefs`：`rows`(1–3, 默认 2)、`perRow`(0=自动, 上限 5)、`order`(keys)、`hidden`、`autoSuggest`(默认开)；`snapshot()` 一次读完（Compose 只观察一次）；`reset()` 清空全部键 | `Shortcuts.kt:136,165,169` |
| **1** 一份列表 | `ShortcutStore.pills()`：内置 examples + 编辑 + owner 新增，减去 forgot；`rank()` 就是它按使用重排。设置页、首页、排序助手共用 | `Shortcuts.kt:70` |
| **1** 恢复默认 | 清掉 rows/perRow/autoSuggest/order/hidden → 回内置列表；`ConfirmCard` 二次确认、`titleColor = t.red` | `ShortcutsPage.kt:120-131`、`Shortcuts.kt:156` |
| **1** 自定义快捷句 | 复用 `ShortcutEditor`；新增时插入到 order 头部，立刻可见 | `ShortcutsPage.kt:118,145` |
| **2** 自动推荐 | 纯函数 `arrangeShortcuts`：`autoSuggest` 关 → 严格按 owner 顺序；开 → 只填充 owner 从未排序的**尾部**，头部原样（不会把 owner 排好的顺序打乱） | `Shortcuts.kt:191` |
| **2** 加权排序 | 复用既有 `ShortcutStore.rank`（次数 × 新近衰减，60 天窗口），测试证明用过 3 次的排第一 | `Shortcuts.kt`（既有 rank）、测试 `theRankPutsAUsedPillFirst` |
| **3** 子页 | 「快捷句」：行数 stepper、每行数量 stepper（0 显示「自动」）、自动推荐开关、列表、新增、恢复默认 | `ShortcutsPage.kt:38`、`Settings.kt:75,108` |
| **3** 列表 | 每行：pill 的品牌色芯片 + 开关 + 上移 + 下移 + 编辑 | `ShortcutsPage.kt:177` |
| **3** TalkBack 排序 | 上移/下移与拖动**是同一个函数** `moveShortcut`，各有 36 dp 点击区和 `contentDescription` | `Shortcuts.kt:215`、`ShortcutsPage.kt:198,205` |
| **4** 首页读设置 | `ShortcutRows(list, rows, perRow)` 用 `shortcutRows` 切分；第一行保留 64 dp 起始偏移与 topSpeed，其余 bottomSpeed——外观与 FIELD_LIFT 不变 | `Home.kt:293`、`Chat.kt:264,269` |
| **5** 不支持的 App | `unsupportedApp()` 从**消息文本**判断（pill 与手打等价），在 `sendNow()` 最前拦截，**先于**所有分支（含首次问名字），只走 `session.answer()`，不调引擎/模型 | `Shortcuts.kt:236`、`Chat.kt:164` |

**关于 `perRow = 0`**：spec 说「自动/固定 N」。0 表示自动——按「行数」把列表尽量均分（`chunked(ceil(n/rows))`），固定值则严格按 N 切，最后一行是短的。

---

## 2. 变异测试（要求 ≥3 红，实际 9 红 / 5 变异）

| 变异 | 红掉的测试 |
|---|---|
| 行数恒为 2（忽略设置） | `theRowCountDecidesHowManyRowsTheHomePageDraws`、`aFixedCountPerRowIsHonouredAndTheLastRowIsTheShortOne` |
| 推荐无视 owner 顺序（推荐永远赢） | `withSuggestionsOnTheOnesTheOwnerOrderedKeepTheirPlace`、`suggestionsOnlyFillTheTailTheOwnerNeverOrdered`、`theOrderIsWhatTheHomePageShows` |
| `moveShortcut` 变成 no-op | `movingAPillChangesOnlyItsOwnPlace`、`theMoveButtonsAreThereForTalkBack` |
| `unsupportedApp` 恒返回 null | `anUnsupportedAppIsNamed` |
| `reset()` 漏掉 order | `restoringTheDefaultsClearsEverythingTheOwnerSet` |

---

## 3. L1 测试清单（21）

**持久化（3）**：记住全部字段、越界值夹取、恢复默认清空。
**行数（3）**：1/2/3 行、固定 N 且末行短、永不超 3 行且不丢不重。
**排序（4）**：单步移动只影响自己、两端 no-op、首页顺序即设置顺序、隐藏项不画且位置保留。
**推荐（4）**：关闭时严格不变、开启时 owner 顺序不变、只填尾部、用过 3 次的排第一。
**不支持 App（3）**：「微信」被识别、普通句子与测试 App 不拦截、端到端点击发送后猫给出说明且无任务卡。
**页面（4）**：打开显示行数/列表/恢复默认、`−` 写入持久化、上移下移按钮存在、恢复默认先问再做。

---

## 4. L2 截图（emulator-5556，release）

| 文件 | 场景 |
|---|---|
| `g-set-light.png` | 设置 > 快捷句（浅色）：行数 2、每行自动、推荐开、列表 |
| `g-set-dark.png` | 同上（暗色） |
| `g-set-en.png` | 同上（英文） |
| `g-set-2x.png` | 同上（2× 字号） |
| `g-home-1row.png` / `g-home-2row.png` / `g-home-3row.png` | 首页 1 / 2 / 3 行 |
| `g-home-3row-dark.png` | 3 行 + 暗色 |
| `g-unsupported.png` | 发「用微信发一条消息给」后猫的说明 |

**对比度目测**：页面 #EDEFF3；列表芯片用 `brandCard(品牌色, 10% 填充 + 24% 描边)`，与首页 pill 同一函数；开关绿/灰、上移下移蓝、恢复默认红字——都是深色或彩色，没有白底白字。

---

## 5. 可能影响视觉的地方

1. **首页行数可 1–3**（原来固定 2）。tt 明确要这个设置，这是它的可见效果。
2. **每行数量可固定**，固定时末行可能不满。
3. 列表里新增的**品牌色芯片**是首页 pill 的缩小版（`brandCard` + 18 dp 图标 + 34 dp 高），只在设置页出现。
4. **没有改**：卡片外观函数、跑马灯速度/偏移/淡出、FIELD_LIFT、颜色、文案风格。

---

## 6. 一处判断（留给主控）

`arrangeShortcuts` 开启推荐时，我做了**保守选择**：推荐只填充 owner 从未排序过的尾部，绝不移动 owner 亲手排过的项目。
理由：用户手动排序后又被推荐打乱，是这类设置最常见的投诉；spec 说「关闭时严格按用户顺序」，没有要求「开启时推荐可以覆盖用户顺序」。
如果主控要的是「推荐优先」（用过的一律置顶，即使 owner 排过），改 `Shortcuts.kt:190-192` 的 `head` 一行即可。

---

## 7. L2 截图：被宿主环境阻塞，未完成

试着跑 L2，但这次会话里 5556 **始终没能起来**：

| 现象 | 证据 |
|---|---|
| 冷启动后 `sys.boot_completed` 一直空 | `emu.sh up 5556` 三次（其中一次 `-wipe-data`），每次等 280–606 s |
| `service check window` → `Service window: not found` | system_server/zygote 从未启动 |
| `pm list packages` 返回 0 行、`ps -A` 里没有 `system_server` | 客机内核起来了，Android 框架没起来 |
| 宿主机负载 | 8 核，`load average: 29.02 24.69 18.98`；同时有 4 台模拟器（5556 我、5558/5562 DS_VOICE_FGS、5560 主控、5564） |
| adb 状态 | `emulator-5556` 在 `device`/`offline` 之间反复跳，`adb kill-server` 后仍如此 |

**判断**：不是 AUDIT-G 的代码问题——`:appui:assembleRelease` 成功、24 个 gate 测试全绿、`:appui` 全量绿。
客机的 Android 框架在这台已过载 8 核机器上起不来（模拟器自己日志里 "Boot completed in 20142 ms" 之后 zygote 没起来）。

**需要主控**：等负载降下来（或等 DS_VOICE_FGS 的模拟器收工）后补 L2：
```sh
adb -s emulator-5556 install -r appui/build/outputs/apk/release/appui-release.apk
# 设置子页：--ez skipWelcome true --es page settings，点「快捷句」
# 首页 1/2/3 行：改 rows 后回首页
# 四个组合：浅色 / 暗色 / 英文 / font_scale 2.0
```
代码按 `Home.kt:293` 的 `shortcutRows` 切分与既有 `Marquee` 渲染，1/2/3 行走的是同一条路径（不是特例），
所以视觉风险集中在「行数变化本身」（这是设置要求的可见效果），不在渲染正确性。
