# CHATS-FIX1 报告（W1）

工作区 `/tmp/pa-c`，分支 `audit/chats-fix1`（从 `t10/integrate` `6df36a4` 拉出），**未 push**。
mascot 资源从 `pocket-agent-int/appui/src/main/assets/mascot` 复制到 `appui/src/main/assets/mascot/`（`.gitignore:14` 已忽略，未进提交）。

## 0. 验收

| 命令（cwd `/tmp/pa-c`） | 结果 |
|---|---|
| `ANDROID_HOME=~/Library/Android/sdk ./gradlew :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**，**65 个用例 0 失败**（新增 6：`MenuInputGateTest` 1、`DeleteRaceGateTest` 1、`PreviewScriptTest` 4；另 `ChatsTest` +1） |
| 变异 | 4 跑，**2 红**（§3，2 个未红的逐条说明理由） |

## 1. 逐条处置（OCR 原文 10 条）

| # | OCR 条 | 处置 |
|---|---|---|
| 1 | **Drawer.kt:252-254（high）** 菜单关掉后「删除」仍能点到 | **成立，已修**。真正的原因在共享组件：`MenuPopup`（五个菜单都用它）退出动画期间仍是 `focusable = true` 且照收指针事件。改法：①`PopupProperties(focusable = visible)`；②退出中（`visible == false`）的内容包一层 `pointerInput`，在 `Initial` pass 消费所有指针事件——「关闭不是一个手势」，渐隐的菜单不能既在画面上又接点击；③`Delete` 额外用 `enabled = menu` 守卫。 |
| 2 | appui/src/debug/AndroidManifest.xml:5-8 | **成立，已修**（一行）：`android:permission="android.permission.DUMP"`。DUMP 为 shell/adb 持有，`adb shell am start` 照旧能开，第三方 App 不能。 |
| 3 | ThinkingPreviewActivity.kt:32（按 Home 后 delay 循环仍在跑） | **成立，已修**：脚本改由**帧时钟**驱动（`PreviewScript.frame(withFrameMillis { it })`）。停住的 Activity 不再收到帧，因此不再消耗；`delay()` 做不到（协程在 composition 销毁时才取消，不是 Activity stop 时）。逻辑抽到 `ui/PreviewScript.kt`，纯 JVM 可测（§3 变异 2 变红）。 |
| 4 | VoiceCallPreviewActivity.kt:33（dark 玻璃） | **no_change_needed**：`VoiceCallPreviewActivity` **在本分支不存在**（`git ls-tree appui/src/debug` 只有 `AndroidManifest.xml` 与 `ThinkingPreviewActivity.kt`）。 |
| 5 | VoiceCallPreviewActivity.kt:36（60 fps snapshot 写） | **no_change_needed**：同上，文件不存在。 |
| 6 | VoiceCallPreviewActivity.kt:38（Verifying 里 End 走到 Done） | **no_change_needed**：同上，文件不存在。 |
| 7 | VoiceCallPreviewActivity.kt:31（重建后状态回退） | **no_change_needed**：同上，文件不存在。 |
| 8 | ThinkingPreviewActivity.kt:25-26（法语手机：标签中文 + 脚本英文） | **no_change_needed**：该文件用 `resources.configuration.locales[0].language.startsWith("zh")` 选脚本，与应用「只有 `values`(zh) / `values-en`」的回落一致——法语手机标签是中文，脚本也是中文（`ZH`）。OCR 描述的「中文标签 + 英文脚本」在这里不会发生。 |
| 9 | **Home.kt:80-83（`settled` 没被调用方跟踪）** | **成立，未改**（理由见 §4）。 |
| 10 | **Home.kt:196（快速二次点 Forget 删错一条）** | **成立，机制已由 #1 的共享修复覆盖**（退出中的菜单不再接收点击）；keying 本身无法证伪，已还原（§4.2）。 |

**合计**：10 条 → 3 条修复（1/2/3）、5 条 no_change_needed（文件不存在或描述与代码不符）、2 条成立但本单不落代码（§4 写明理由与位置）。

## 2. 代码位置

| 改动 | 文件 |
|---|---|
| 退出中的菜单不接收输入（所有菜单共享） | `appui/src/main/java/dev/pocketagent/appui/ui/Motion.kt:60-95` |
| Delete 只在自己的菜单打开时可用 | `appui/src/main/java/dev/pocketagent/appui/ui/Drawer.kt:255-266` |
| 会话 id 严格递增（`integrate` 上同样存在，见 §5） | `appui/src/main/java/dev/pocketagent/appui/ui/Drawer.kt:69-92` |
| 预览导出需 DUMP 权限 | `appui/src/debug/AndroidManifest.xml:5-12` |
| 脚本按帧推进（纯逻辑，JVM 可测） | `appui/src/main/java/dev/pocketagent/appui/ui/PreviewScript.kt`；调用点 `appui/src/debug/java/dev/pocketagent/appui/ThinkingPreviewActivity.kt:31-40` |

新测试：`gate/MenuInputGateTest.kt`（1）、`gate/DeleteRaceGateTest.kt`（1，控制组）、`gate/PreviewScriptTest.kt`（4）、`ui/ChatsTest.kt` 新增 `twoChatsStartedInTheSameMillisecondGetDifferentIds`。

## 3. 变异（4 跑，2 红）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `MenuPopup` 去掉「退出中消费指针事件」 | **红** `MenuInputGateTest.aFadingMenuTakesNoTap`（60 ms 后节点仍在，点击计数从 1 变 2） |
| 2 | `PreviewScript` 第一帧就写（`lastPieceAt = 0`） | **红** `PreviewScriptTest.noFramesNoProgress`（`frame(0)` 之后立即出现文字） |
| 3 | `ShortcutRows` 去掉 `key(it.key)` | 绿 —— 见 §4.2 |
| 4 | `PillMenu` 的 edit/forget 去掉 `enabled = menu` | 绿 —— 见 §4.2（变异 1 的规则已覆盖同一路径） |

## 4. 成立但本单没改的两条（理由，给主控）

### 4.1 Home.kt:80-83 `settled`

**问题成立**：`ChatPage` 里 `var settledHome by remember { mutableStateOf(true) }; LaunchedEffect(home) { settledHome = false }` —— 这个 flag 在**自己的 effect 启动时**被写 false，而 effect 启动又取消了上一个；于是它恒为「刚被置 false」，既观察不到「上一次移动已结束」，也无法区分「第一次移动」和「打断中的重定向」。正确答案来自动画本身（`value == targetValue`）。

**没改的原因**：我把它改成 `Animatable` + `derivedStateOf { value == targetValue }` 后，需要一个能在**中途**读到未 settle 状态的测试；而本仓 Robolectric 的测试时钟下 `Animatable` 在 `animateTo` 里一口气跑完（实测探针：`LaunchedEffect` 内 `animateTo(1f, tween(550, 300))` 的 `value` 从头到尾都是 1.0，`mainClock.advanceTimeBy` 无论 100/400/600/2000 ms 都读不到中间值；默认 `autoAdvance = true` 更是立刻完成）。也就是说这条改动在本仓**无法写出红→绿测试**，按本单「每条修复一个红→绿测试」的验收我不能硬提交一个只有推断、无法证伪的改动。**改法留给主控决定**（代码见上，约 6 行）：若接受「无测试的正确修复」我随时可补；若要求测试，需要先把 Robolectric 的动画时钟打通（另一件事）。

### 4.2 Home.kt:196

**问题成立**：`ShortcutRows` 的 pill 没有 key，Forget A 之后 B 顶进 A 的 composition slot，A 的菜单仍在退出动画里，于是 B 继承 A 的 `menu = true` 并接管后续点击。

**尝试过**（已全部还原，未进提交）：`ShortcutRows` 的两行 `forEach` 外 `key(it.key)`、`PillMenu` 两个 item `enabled = menu`。**两条都无法通过测试证伪**：
- 去掉 `key`：`forgetRemovesThePillItWasOpenedOn` 与 `forgetsItsOwnOpenMenu` 都仍然绿（实测：`DIAG menus=0`，B 没有继承到开着的菜单——Robolectric 的 recomposition 在同一次 `waitForIdle` 内完成，slot 复用没有产生可观测的窗口）。
- 去掉 `enabled = menu`：同一路径已被变异 1（`MenuPopup` 消费指针）挡住，点击根本到不了 item。

于是 Home.kt **全部还原**（`git diff` 零改动），不提交无法证伪的改动。修复的实际价值由 #1 的共享规则提供（这类「菜单退出后仍吃点击」在本仓只有一条通路），如需 keying 本身保留请主控明示。

## 5. 顺带修掉的一条（`integrate` 上的真实缺陷）

全量跑 :appui 时 `ChatsTest.deletingTheCurrentChatWhileATaskRunsIsRefusedUntilConfirmed` 红：`expected:<1795010621428> but was:<1795010621429>`。原因是 `Chats.current` 用 `System.currentTimeMillis()` 生成会话 id，**同一毫秒内新建的两个会话拿到同一个 id**，确认删除删到的是上一条。这不是本单 OCR 条目，但它在验收命令里必红，且修法与我之前在 `audit/think-engine` 上做的一样：`Chats` 用严格递增的 `nextId()`（`max(now, last + 1)`），加载历史时把 `lastId` 抬到已有最大值之上。测试：`twoChatsStartedInTheSameMillisecondGetDifferentIds`；原测试改为先 `open(saved)` 再删（它原来靠「两处恰好同一毫秒」才成立）。

## 6. 没做 / 明确不在本单

1. Home.kt:80-83 的 `settled` 修复（§4.1，测试基建限制）。
2. Home.kt:196 的 keying 保留与否（§4.2，等主控决定）。
3. VoiceCallPreviewActivity 的 4 条（文件不在本分支）。
4. 真机、真实网络、push —— 都没做。
