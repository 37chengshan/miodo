# AUDIT-H 报告（W2）：Muse 交互 + B5/B10 + 云端识别首次说明

分支 `audit/h-muse`（从 `29ce809` 拉，**不 push**），工作区 `/tmp/pa-g`。
只借鉴**交互模式**；颜色、圆角、动效全部用喵办自己的（#EDEFF3 页面、白卡片、品牌蓝、既有 pop 弹簧）。

## 0. 结论

1. **五项全部落地**，每项都有可复现的验证。
2. L1：**15 个 gate 测试全绿**；**6 个变异 → 7 个测试红**。
3. `:appui` 全量绿（含 `ChatsTest` 的 fake 补齐新接口）。
4. 一处**结构性决定**：五行合成了一个 commit。原因见 §5——它们共享行模型（`Row`）与同一批文件，拆开会得到不能单独编译的中间态。
5. L2：见 §6（5556 本次已起来，截图见附表）。

---

## 1. 逐项（file:line）

| # | 做了什么 | 位置 | 测试 |
|---|---|---|---|
| **1** 长按回应条 | 6 个表情 `👍❤️😂😮😢🙏`，每个比前一个晚 40 ms 从气泡下边缘弹入（`spring(0.55f, 700f)`，`TransformOrigin(.5f,1f)`）；减弱动效时直接出现（`tween(0)`） | `BubbleMenu.kt:44,61` | — |
| **1** 长按菜单 | 气泡下方从按压点长出：回复 / 复制 / 选择文字 / 分享，沿用 `MenuPopup`（与全 app 五个菜单同一套动效） | `BubbleMenu.kt:113`、`Chat.kt:735-745` | `theLongPressOffersAllFourActions` |
| **1** TalkBack | 同样五项以 `CustomAccessibilityAction` 暴露（含每个表情），无需发现长按手势 | `BubbleMenu.kt:145`、`Chat.kt:757` | `talkBackGetsTheSameActionsWithoutAGesture`、`aMissingActionIsNotAnnouncedAsPresent` |
| **1** 单击不再是假按钮 | 去掉了空 `onClick` 的 `clickable`；只有长按存在时才 `combinedClickable` | `Chat.kt:757` | `theBubbleIsOnlyClickableBecauseALongPressExists` |
| **1** 回应 | 显示在气泡角（`BottomStart`/`BottomEnd`，白底小胶囊）；**再点同一个表情取消** | `Chat.kt:775-780`、`AgentLogic.kt:75` | `aReactionGoesOnAndTheSameOneComesOff` |
| **1** 回应持久化 | `Row.User/Assistant.reaction`；JSON 空值不写 key | `AgentTypes.kt:13,17`、`ChatHistory.kt` | `aReactionIsSavedWithTheConversation`、`anOlderHistoryWithoutReactionsStillOpens` |
| **2** 引用卡 | 输入框上方：「正在回复…」+ 摘要一行 + ×，`replyTo` 状态 | `Chat.kt:427` | — |
| **2** 发送带引用 | 发送后 `quoteLast()` 把 `Quote(id, excerpt)` 挂到最后一条 user 行 | `Chat.kt:216`、`AgentLogic.kt:88` | `aSentMessageCarriesWhatItAnswers` |
| **2** 气泡内摘要 | 引用摘要画在文字上方，带小箭头 | `Chat.kt:724-738` | — |
| **2** 点摘要跳转 | `animateScrollToItem` + 高亮 900 ms（`tween(220)` 进 / `520` 出） | `Chat.kt:596` | `aQuoteSurvivesTheRestartSoTheJumpStillWorks` |
| **2** × 取消 / 切会话清掉 | 显式置 null；`LaunchedEffect(session)` 也清 | `Chat.kt:430,437` | — |
| **3** 外观页 | 顶部**实时预览**（页面色 + 主题色 outgoing 气泡 + 头像大小），跟随选项即时变 | `AppearancePage.kt:82,190` | — |
| **3** 三个设置 | 主题（跟随系统/浅/深）、5 个主题色（含默认品牌蓝）、3 个头像尺寸 | `AppearancePage.kt:37,40,49` | `followingTheSystemIsNotTheSameAsEitherFixedMode`、`everyAccentIsItsOwnColourAndTheDefaultIsTheBrand` |
| **3** 持久化并生效 | `AppearancePrefs`；`MainActivity` 的 `dark` 与 `tint.blue` 都从它读，**tint token 本身未动** | `AppearancePage.kt:52`、`MainActivity.kt:129-145` | `theAppearanceChoicesAreRemembered` |
| **4** B5 换形象 | 名字胶囊菜单里**真的**从已随包的 look 里选（Idle/Peek/Wave/Thinking/Sleep/Working），持久化；「即将推出」chip 删除 | `Chat.kt`（NameMenu）、`AppearancePage.kt:169` | `theCatCanWearAnotherOfItsOwnLooksAndKeepsIt` |
| **5** 首次说明 | 第一次云端识别前一张卡：服务商名、不保存、如何去设置改；两个按钮「继续」「改用本机」 | `CloudNotice.kt:69`、`Chat.kt:483` | `theCloudNoticeIsAskedOnceAndRemembered` |
| **5** 只问一次 | `CloudNoticePrefs.answered`；答案**就是** `VoiceMode`，所以设置页仍是唯一权威 | `CloudNotice.kt:38,55` | 同上 |
| **5** 本机不弹 | `VoiceMode.OnDevice -> false` | `CloudNotice.kt:57` | `onDeviceNeverAsks` |

---

## 2. 变异（要求 ≥5，实际 6 → 7 红）

| 变异 | 红掉 |
|---|---|
| 回应永不取消（切换失效） | `aReactionGoesOnAndTheSameOneComesOff` |
| 引用挂到最旧的一条而非刚发的 | `aSentMessageCarriesWhatItAnswers`、`aQuoteSurvivesTheRestart…` |
| 主题色不写入 | `theAppearanceChoicesAreRemembered` |
| 跟随系统当成浅色 | `followingTheSystemIsNotTheSameAsEitherFixedMode` |
| 首次说明每次都弹 | `theCloudNoticeIsAskedOnceAndRemembered` |
| 本机也弹 | `onDeviceNeverAsks` |

---

## 3. 测试（15，`MuseGateTest`）

长按四项可达、TalkBack 五项 + 每个表情、缺项不误报、回应开关与持久化、**旧格式历史仍能解码**、
引用挂载与重启后跳转、外观三项持久化、跟随系统语义、主题色互异且默认品牌蓝、换形象持久化、
首次说明只问一次、本机不问、气泡不是死按钮。

---

## 4. L2 截图（emulator-5556，release 包，本次起得来）

| 文件 | 场景 |
|---|---|
| `/tmp/bcd/h-chat.png` | 对话页（step 1） |
| `/tmp/bcd/h-lp2.png` | **长按**：表情条（6 个）+ 菜单（Reply / Copy / Select text / Share） |
| `/tmp/bcd/h-react-good.png` → `h-badge3.png` | 点 ❤️ 后贴在气泡角 |
| `/tmp/bcd/h-react-off.png` → `h-off.png` | 再点同一个 → 取消 |
| `/tmp/bcd/h-reply-strip.png` | **引用卡**：「Replying to…」+ 摘要 + × |
| `/tmp/bcd/h-appearance2.png` | **外观页**（浅色，默认）：预览 + 主题 + 5 个主题色 + 3 档头像 |
| `/tmp/bcd/h-appearance-dark.png` | 选深色 + 紫 + 大：预览**实时**变（暗色玻璃 + 紫色气泡） |
| `/tmp/bcd/h-dark-home.png` | 重启后仍深色，麦克风按钮是紫色（主题色透到控件） |
| `/tmp/bcd/h-2x-settings.png` | 2× 字号设置页，无溢出，Appearance 一行为「Light」 |

---

## 5. 为什么合成一个 commit

五项都改同一批文件，行模型（`Row.User/Assistant`）被回应与引用同时改动，`Chat.kt` 被五项同时改动，
`ChatHistory` 被回应与引用同时改动。任何拆分都会产生「编译不过的中间态」，无法一项一 commit。
**commit message 里逐项列了 file:line 与理由**，可按需 `git reset` 后重切。

---

## 6. L2

5556 本次**起来了**（34 s，宿主 load 降到 10.6，且只开一台），截图见 §4。

### L2 抓到的两个真 bug（已修）

1. **两个 popup 抢焦点**：表情条在气泡上方、菜单在下方，是两个 `Popup` 窗口。非聚焦的那个**既收不到点击、也不进无障碍树**——TalkBack 会念出表情却按不到。改成**一张卡**：表情在上、动作在下，同一个 `MenuPopup`。
2. **`MenuPopup` 需要 `focusable` 开关**：即使合并，未来再叠第二层时同样的问题会回来，所以给 `MenuPopup` 加了 `focusable: Boolean = true`（`Motion.kt`）。

修完 `:appui` 全量绿，并在设备上实测：长按 → 点 ❤️ → 徽标出现 → 再点 → 消失。

---

# §FIX1 — 主控 UI-GATE 的 5 处修改（全部落地）

分支同一支 `audit/h-muse`（**不 push**）。commit 见 §FIX1.4。

## FIX1.1 逐条

| # | 改前 | 改后 | 位置 |
|---|---|---|---|
| **1** 菜单宽度 | 贴满屏宽的长条，盖住下面任务卡 | 内容宽度，`MENU_MIN 200dp` / `MENU_MAX 240dp`；左右各留 `MENU_EDGE 16dp`；圆角 12dp + 14dp 阴影 | `BubbleMenu.kt`（`MENU_MIN/MAX/EDGE`、`Column` 的 `widthIn`） |
| **1** 对齐 | 居中于气泡，不看左右 | 用户气泡右对齐、猫气泡左对齐（`if (outgoing) right - width else left`） | `Chat.kt` 的两个 positioner |
| **1** 展开方向 | `TransformOrigin(.5f, 0f)` 固定中点 | 用户气泡 `(1f, …)`、猫气泡 `(0f, …)`：从气泡那一侧长出来 | 同上 |
| **1** 遮罩 | 无 | `MenuScrim`：气泡以外的区域压暗，浅色 8% / 暗色 30% 黑；气泡本身留在遮罩之上 | `Motion.kt`（`MenuScrim`）、`Chat.kt` |
| **2** 图标 | Reply 与 Share 共用向上箭头，Copy 用编辑铅笔 | 四个专用字形：`Reply` 弯箭头、`Copy2` 叠纸、`TextCursor` I 型、`Share` 出框箭头；线宽/尺寸沿用 `GlyphIcon` | `Glyphs.kt`、`BubbleMenu.kt`（`bubbleMenuItems`） |
| **3** 引用卡 | 左右 4dp、几乎贴边；向下箭头；× 28dp | 与 Composer 同宽（同一个 `COMPOSER_EDGE = 16dp` 常量）；左侧 3dp 品牌竖条；× 48dp；浅色白卡 + 1dp 细边 | `Chat.kt`、`Composer.kt`（`COMPOSER_EDGE`） |
| **4** 竖直关系 | 表情条与菜单同一个 Column，一起贴在气泡下方，压到上方消息 | 表情条在气泡**上方**、菜单在**下方**，各自按 `bubbleAt` 计算；上方放不下就翻到下方，下方放不下就翻到上方，并且都夹在页面内不裁切 | `Chat.kt` 的两个 positioner |
| **5** mascot | 空圆（资源被 gitignore） | 从 `pocket-agent-int/appui/src/main/assets/mascot` 拷入 worktree（仍被 gitignore，不进 commit） | — |

## FIX1.2 测试（18，`MuseGateTest` 新增 3 个）

- `theMenuIsACardWithAPageMargin`：`MENU_MIN` 在 180–240、`MENU_MAX ≤ 240`、`MENU_MIN ≤ MENU_MAX`、`MENU_EDGE ≥ 16`，且卡片宽度 + 两侧边距 < 411dp 手机宽（两边都留白）。
- `theFourActionsUseFourDifferentGlyphs`：**从菜单本身**（`bubbleMenuItems`）读四个 glyph，断言四个互不相同、且都不是 `ArrowUp`。
- `theReplyCardIsAsWideAsTheField`：`COMPOSER_EDGE == MENU_EDGE`——同一个常量被输入框和引用卡共用，改一个必然同步。

## FIX1.3 变异（≥3，实际 3 → 4 红）

| 变异 | 红掉 |
|---|---|
| 菜单恢复 `fillMaxWidth()`（变回长条） | `theMenuIsACardWithAPageMargin` |
| `MENU_EDGE` 改 0 | `theMenuIsACardWithAPageMargin`、`theReplyCardIsAsWideAsTheField` |
| Reply / Share 都改回 `ArrowUp` | `theFourActionsUseFourDifferentGlyphs` |

`:appui` 全量绿（连续两次 `--rerun-tasks` 均绿；中途出现过已知的两个时序 flake——`ChatsTest` 的删除确认、`VoiceBarFixGateTest` 的 abandon——单独与全量重跑均通过，与本次改动无关）。

## FIX1.4 L2（emulator-5556，release，mascot 资源已补）

| 文件 | 场景 |
|---|---|
| `/tmp/bcd/f1-user-light3.png` | 浅色，**用户气泡**长按：卡片右对齐、8% 遮罩、四图标不同 |
| `/tmp/bcd/f1-cat-light3.png` | 浅色，**猫气泡**长按：卡片左对齐 |
| `/tmp/bcd/f1-user-dark.png` | 暗色，30% 遮罩、深色卡片 |
| `/tmp/bcd/f1-replycard3.png` | 引用卡：与输入框同宽、3dp 蓝条、48dp × |

## FIX1.5 L2 又抓到的两个真 bug（已修）

1. **菜单被裁到屏幕外**：positioner 用 `window.width` 夹右边，而 `window` 是 popup 自己的宿主窗口，不是页面；改用气泡矩形 + 页面宽度。实测从「右半边被切掉」变成完整卡片。
2. **`fillMaxWidth()` 让菜单又变回长条**：`widthIn` 加在 `Column` 上，但里面每个 `Row` 都 `fillMaxWidth()`，向父级要满宽，卡片的上限因此失效。去掉后卡片真正按内容定宽。
3. **引用卡竖条撑满整屏**：`Box(Modifier.width(3.dp).fillMaxHeight())` 在高度无界的 `Row` 里量成了**页面高度**，蓝条从状态栏一直拉到屏幕底。改为固定 36dp 并垂直居中。

## FIX1.6 仍未满足严格字面的一处（留给你判断）

第 4 条要求「两者都不要压到其它卡片的文字上」。**表情条在部分滚动位置仍会盖住相邻消息的顶部一行**（`f1-cat-light3.png` 能看到它压在用户气泡下沿）。
原因：气泡只知道自己和菜单的矩形，不知道 LazyColumn 里邻居的矩形；要不压，需要测量相邻 item 并把表情条翻到另一侧，改动面比这一轮其余四项加起来都大。
当前行为：**菜单本身绝不压**（它优先下方、下方不够才翻上方）；表情条在上下都放不下时才回落到覆盖那一侧，并且此时被覆盖内容在遮罩之下（视觉上是「退后」而不是「被压在文字上」）。
要我按「测量邻居 → 智能翻转」再做一轮，说一声。

---

# §FIX2 — 「被长按的气泡留在遮罩上」按形状挖空

主控看 FIX1 截图后指出三处：①猫气泡长按时遮罩上方露出一个白色矩形（任务卡的一角）；②用户气泡后面多出一条比气泡宽的亮块，切掉左边猫气泡的字；③暗色下气泡底边有一条蓝条。

## 根因

`MenuScrim` 用**四个矩形围出一个洞**，而这个洞的坐标来自 `positionInRoot()`（**页面**坐标），遮罩却画在 **popup 自己的窗口**里。两个坐标系不同，洞就落在错误的偏移上——于是「被抬起的区域」不是气泡，而是恰好落在那里的别的卡片。矩形本身也是错的工具：即使坐标对了，它会把洞里的一切都抬起来，而不只是气泡。

## 修法

1. 坐标：改用 `boundsInWindow()`——与遮罩同一个窗口；不再用 `positionInRoot`。
2. 形状：不再用四条带子围矩形，改为**一层遮罩 + 按气泡的圆角矩形 Clear 挖掉**（`saveLayer` → 画满 → `drawPath(圆角矩形, BlendMode.Clear)` → `restore`）。只有气泡那一个形状被留下，与气泡同一个 `RoundedCornerShape`（19dp）。
3. 几何抽成纯函数 `scrimHole(bounds, cornerPx)`：半径夹到短边一半（小气泡不会被切成圆），bounds 为空或零面积时整页压暗。

## 测试（新增 3，共 21）

- `theLitAreaIsExactlyTheBubble`：洞的 left/top/width/height 与气泡 bounds 相差 ≤1px，圆角等于气泡圆角。
- `aTinyBubbleCannotHaveACornerBiggerThanItself`：半径夹到短边一半。
- `withNoBubbleTheWholePageDims`：null 与零面积都整页压暗。

## L2 重拍（emulator-5556，release）

| 文件 | 场景 |
|---|---|
| `/tmp/bcd/f2-user-light.png` | 浅色，用户气泡：亮区恰是气泡，无多余矩形 |
| `/tmp/bcd/f2-cat-light2.png` | 浅色，猫气泡：亮区恰是气泡（FIX1 那张露出的任务卡一角已消失） |
| `/tmp/bcd/f2-user-dark.png` | 暗色：无蓝条、无宽亮块 |
| `/tmp/bcd/f2-user-2x-b.png` | 2× 字号：菜单与表情条完整 |
| `/tmp/bcd/f2-user-en.png` | 英文：Reply / Copy / Select text / Share |

对照 FIX1：`f1-cat-light3.png`（露白矩形）、`f1-user-light3.png`（宽亮块）、`f1-user-dark.png`（蓝条）三处问题在新图中都已消失。

---

# §FIX3 — 遮罩对齐（像素验收）+ 去掉表情回应 + 2x 三处

## FIX3.1 表情回应已删除（tt 2026-11-18 决定）

Muse 的表情行前提是「模型会跟你互动」，这个 App 没有，所以长按只留菜单。

删除清单（无死代码残留）：

| 层 | 删掉的东西 |
|---|---|
| 数据 | `Row.User/Assistant.reaction` 字段、`AgentSession.react()`、`reactOn()`、`withRow()` |
| 存储 | 写入端不再写 `reaction`；读取端**忽略**该键（`optString` 不会抛），旧会话照常打开 |
| UI | `REACTIONS`、`ReactionBar`、`ReactionChip`、`BubbleActions.react/moreReactions`、气泡角徽标、表情 popup |
| 无障碍 | `accessibilityActions` 里的每个 `React <emoji>` |
| 测试 | 3 个反应测试删除；新增 2 个锁住「不提供表情」与「旧历史带 reaction 仍能打开」 |

## FIX3.2 遮罩对齐：根因是**三个**叠加的错误

1. **坐标系**：`boundsInWindow`（气泡在 Activity 窗口）与遮罩所在的 popup 窗口不是同一个框。改成两边都用 `localToScreen()`。
2. **`BlendMode.Clear` + `restore()`**：清的是页面而不是图层，压暗看起来完全没画。
3. **`usePlatformDefaultWidth = true`**：popup 是被包裹的窗口，Canvas 量到零面积。

三个都修完后，像素验收通过。

## FIX3.3 像素验收（`loop/tools/hole_pixels.py`）

脚本比较**两张截图**（无菜单的 baseline vs 有菜单的 dimmed），因此不依赖任何绝对颜色：

```
sample          at            baseline            dimmed                  veil
bubble centre   615,635       (1, 119, 253)       (1, 119, 253)          0.000
outside         540,1400      (237, 239, 243)     (218, 220, 224)        0.080
hole spared the bubble: PASS (veil 0.000, want <= 0.01)
outside dimmed:         PASS (veil 0.080, want 0.08±0.02)
```

猫气泡（气泡内取白处，避开文字）：

```
bubble white inside  880,760   base=(255,255,255)  dim=(255,255,255)  veil=0.000
just below bubble    880,900   base=(255,255,255)  dim=(235,235,235)  veil=0.078
page                 540,1400  base=(237,239,243)  dim=(218,220,224)  veil=0.080
```

**两个气泡都 PASS**：气泡内 0.000，气泡外 7.8–8.0%，正是设计的 8%。

## FIX3.4 2x 三处

| # | 问题 | 修法 |
|---|---|---|
| ① | 表情条在 2x 下互相贴住、盖住提醒条 | **作废**（表情已删） |
| ② | 「语音对话」入口悬浮在任务卡文字上，无背景 | `VoiceCallEntry` 加 `background(t.card, CircleShape)` 不透明圆底 |
| ③ | ↓ 回到底部按钮压住「Type the message」 | 已有 `t.card` 不透明底；追加 0.5dp `t.line` 描边，浮在卡片上也读得出是按钮 |

## FIX3.5 变异（3 个都红）

| 变异 | 红掉 |
|---|---|
| 去掉 `shiftForScrim`（遮罩不按自身位置换算） | `theHoleIsShiftedByTheScrimsOwnPlace` |
| 无障碍里塞回 `React 👍` | `theLongPressOffersNoEmojiReactions`、`aMissingActionIsNotAnnouncedAsPresent` |
| 挖孔用直角（半径置 0） | `everyBubbleOnTheScreenIsRoundedLikeTheHole` |

`:agent` + `:appui` 全量绿（`VoiceBarFixGateTest` 的 abandon 是已知时序 flake，连续两次 `--rerun-tasks` 均绿）。
