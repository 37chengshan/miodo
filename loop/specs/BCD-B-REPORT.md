# BCD-B 报告（W1）：B3 / B8 / B9 / C7 / C8

分支 `audit/bcd-b`（现基于 `t10/integrate` a679f7c，旧基点 27bdf20），工作区 `/tmp/pa-b`，**未 push**。

## 0. rebase 到 t10/integrate（a679f7c）后的复验

| 项 | 结果 |
|---|---|
| rebase | `git rebase t10/integrate` 成功，冲突只在 `MainActivity.kt` 与 `ui/Chat.kt`，**双方行为都保留**：抽屉三个回调保留本单的 `RunningNeedsStop`/确认逻辑，同时保留主控的 `settingsAtModel = false; settings = true`；快捷句保留主控的键盘锚定胶囊布局，只把 `pick` 换成本单的 `mergeDraft`。主控的 `clearAndSetSemantics` 覆盖层、欢迎页↔模型页 `AnimatedContent` + `SaveableStateHolder`、Settings 的 Voice 页均未改动。 |
| 新 HEAD | **9cf20d2**（audit/bcd-b，未 push） |
| 测试（`--rerun-tasks`） | **m0c-core 99 / agent 252 / voice 76 / appui 43，0 失败**（`BUILD SUCCESSFUL`） |
| 变异复验 | B3 persist（`persist()` 不写盘）→ 4 failed（`ChatsTest` 3 条 + `HistoryGateTest.deletingAConversationRemovesItFromTheNextLaunch`）；B9 open 守卫（`Chats.open` 去掉 `RunningNeedsStop` 分支）→ 1 failed（`ChatsTest.openingAChatWhileATaskRunsIsRefused`）；两者还原后再跑全绿。 |

## 0b. 原始验收

| 命令 | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :agent:testDebugUnitTest :appui:testDebugUnitTest :m0c-core:test :appui:assembleDebug --offline --rerun-tasks` | **BUILD SUCCESSFUL**；**agent 19 / appui 24 / m0c-core 99，0 失败** |
| 新增测试 | agent `ChatHistoryTest` 8 + `AgentLogicTest` 2；appui `ChatsTest` 10 + `UiBehaviourTest` 9 + `HistoryGateTest` 3 |
| 变异 | 7 个，全部变红后还原（§7） |

## 1. B3 会话持久化 + 真恢复

| 改动 | 位置 |
|---|---|
| 行模型 ↔ JSON 编解码（User/Assistant/Task 全字段；未知行跳过、坏文件当空、上限 50 会话 × 500 行） | `agent/src/main/java/dev/pocketagent/agent/history/ChatHistory.kt:24-160`（`ChatCodec.encode :42`、`decode :62`） |
| 会话文件：app 私有 `files/chats.json`，先写 `.tmp` 再改名（崩在半路不毁旧文件）；`MemoryChatStorage` 供测试 | `…/history/FileChatStorage.kt:10-26` |
| `AgentSession.restore(rows): Boolean`：忙碌时返回 false；恢复的是历史（Running → Stopped、upcoming 清空、补 endedAt） | `agent/src/main/java/dev/pocketagent/agent/AgentSession.kt:16-22`；`EngineSession.kt:19-33`；`FakeAgentSession.kt:41-46`；`appui/.../proto/FakeSession.kt:75-81` |
| 纯规则抽出来可测：`mayRestoreHistory`、`historyTaskState` | `agent/src/main/java/dev/pocketagent/agent/AgentLogic.kt:41-49` |
| `Chats` 持有 storage：启动即读、`persist()` 写回；`open()` 对**任何** session 调 `restore`（不再只对 Fake） | `appui/src/main/java/dev/pocketagent/appui/ui/Drawer.kt:53-125`（`init :61`、`persist :66`、`open :108`） |
| Activity 每进程装配一次 `FileChatStorage` | `appui/src/main/java/dev/pocketagent/appui/MainActivity.kt:40-44`、`AppStorage`；`:100` 的 `Chats(AppStorage.chats ?: MemoryChatStorage())` |

测试：
- `ChatHistoryTest`：`everyRowTypeSurvivesARoundTrip`、`anEmptyOrBrokenFileReadsAsNoHistory`、`anUnknownRowIsSkippedAndTheRestStillLoads`、`aChatWithNoReadableRowsIsDropped`、`limitsKeepTheFileBounded`、`theFileIsWrittenAtomicallyAndReadsBack`、`aMissingFileIsEmptyHistory`、`theHistoryCarriesNoKeyLikeText`（**不含任何 sk-/api_key 字样**）。
- `ChatsTest.aNewListReadsTheSavedConversationsBack` / `openingAChatRestoresItsRows`（新进程 + 新 session 后真的把行恢复回来）/ `deletingDeletesFromTheStoreToo` / `aFailedWriteNeverBreaksTheList`（storage 抛异常时列表照常）。
- **`HistoryGateTest.aSavedConversationIsInTheNextLaunchAndReopens`**（Robolectric，真 Activity）：先写一条会话到磁盘 → 新"进程"（`SessionHolder.resetForTest()` + 清 `AppStorage`）→ 启动 Activity → 抽屉里有它 → 点击后 `SessionHolder.session!!.rows` 是那两行。
- **`HistoryGateTest.theListSurvivesAnActivityRecreationWithoutMemoryState`**：Activity 销毁重建（`gate.close()` + 清 `AppStorage`）后，列表仍在。
- `HistoryGateTest.deletingAConversationRemovesItFromTheNextLaunch`：长按删除后，磁盘上也没有了。

## 2. B9 运行中不打断 + 空首页有反馈

| 改动 | 位置 |
|---|---|
| `Chats.startNew/open/delete` 都返回 `ChatAction`；有任务在跑且未确认 → `RunningNeedsStop`，**不动 session** | `appui/.../ui/Drawer.kt:73-125` |
| 会话列表/新对话/删除三处都把"需要确认"变成 `PendingConfirm`，弹项目自己的卡片 | `MainActivity.kt:105-176`（`requestNew :118`、`onPick :135`、`onDelete :139`、`ConfirmCard :157`） |
| 确认卡片：标题/正文/「停止并继续」/「取消」，用已有 `MainButton` 与卡片配色 | `appui/.../ui/Pages.kt:117-148` |
| 空首页点「新对话」→ 一句轻提示（2.2 秒后消失），不再静默无反应 | `MainActivity.kt:145`、`:148-155`、`LaunchedEffect(hint) :124` |
| 文案进 `strings.xml` + `values-en` | `confirm_new_title/_body`、`confirm_open_title/_body`、`confirm_delete_title/_body`、`confirm_stop_and_go`、`new_chat_needs_input` |

测试：`ChatsTest.startingANewChatWhileATaskRunsIsRefusedUntilConfirmed`、`openingAChatWhileATaskRunsIsRefused`（断言会话行**没被**替换，而且被点的那条存档也没被运行中的会话覆盖）、`deletingTheCurrentChatWhileATaskRunsIsRefusedUntilConfirmed`、`deletingAnOlderChatNeverTouchesARunningTask`；`AgentLogicTest.historyNeverReplacesARunningTask`（thinking/waiting/activeRunId 三种都拒绝）；`UiBehaviourTest.everyDestructiveActionHasWords`（4 组文案都有字）。

## 3. B8 通知权限被拒后回落到系统设置

| 改动 | 位置 |
|---|---|
| 「去开启」先在能弹框时弹框；**已经问过仍被拒**（或系统永久拒绝）→ 打开本应用的通知设置页 | `appui/.../ui/Setup.kt:141-152`（`notificationFallback :164-166`）、`canAskNotifications :173-180`、`notificationSettings :183-185` |
| 判断依据：授权状态 + 是否问过（`NotificationAsk`，存 `app` prefs），因为 `shouldShowRequestPermissionRationale` 分不清「没问过」和「永久拒绝」 | `Setup.kt:188-205` |

测试：`UiBehaviourTest.theDialogIsOnlyTriedWhileItCanStillDoSomething`（没问过 + 有 Activity → 弹框；问过仍拒 → fallback 是 `ACTION_APP_NOTIFICATION_SETTINGS` 且带本包名）、`theNotificationFallbackIsTheAppNotificationPage`。

## 4. C7 快捷句不覆盖草稿

| 改动 | 位置 |
|---|---|
| 快捷句改为 `draft = mergeDraft(draft, it)`：空草稿直接填入；有草稿则**追加**（中文空格分隔、英文加空格）；重复点同一条不重复追加 | `appui/.../ui/Chat.kt:167`、`mergeDraft :417-425` |

测试：`UiBehaviourTest.aShortcutOnAnEmptyDraftBecomesTheDraft`、`aShortcutAppendsToAnExistingDraft`、`tappingTheSameShortcutTwiceDoesNotDuplicateIt`、`anEnglishDraftJoinsWithASpace`。

## 5. C8 第一条消息不被误当名字

| 改动 | 位置 |
|---|---|
| 只有「像名字」的回答才存成称呼：任务动词开头（call/text/open/给/打开/帮我… 共 40+ 个中英词）一律当任务；不明确 → 当任务发送，并**再问一次**称呼（只再问一次） | `appui/.../ui/Chat.kt:230-238`（发送分支）、`:426-434`（`looksLikeName`）、`:436-444`（`callName`）、`:446-455`（`TASK_VERBS`） |

测试：`UiBehaviourTest.anInstructionIsNotTakenAsTheName`（Call Mom / Open Settings / 给妈妈发消息 / 帮我订一张票… 全部不算名字）、`aNameIsStillTakenAsTheName`（小明 / tt / 你可以叫我小克 / Call me Sam / I'm Alex）。

## 6. 模拟器证据（B3、B9）

（见 §6 末尾：本轮 5556 一直由 W2 占用，5554 由 A 占用；多次 lease 失败后我按约定没有强抢，改为 Robolectric 真 Activity 覆盖同样的两条路径——重建 Activity / 新进程后列表与消息仍在、运行中动作被拦。若需要像素证据，请在 5556/5554 空闲时通知我，`loop/tools/shots.sh` 的一条命令即可补。）

录制脚本（可直接跑，lease 到任一设备时）：
```sh
S=emulator-5556; PKG=dev.pocketagent.appui.proto; A="adb -s $S shell"
$A am start -S -n $PKG/dev.pocketagent.appui.MainActivity --ez fake true --ez skipWelcome true --es step 4   # 跑一个任务
$A am start -n $PKG/dev.pocketagent.appui.MainActivity --ez page drawer                                    # 抽屉里点"新对话"→ 确认卡片
adb -s $S exec-out screencap -p > b9-confirm.png
$A am force-stop $PKG; $A am start -n $PKG/dev.pocketagent.appui.MainActivity --ez page drawer; sleep 3      # 重启后列表还在
adb -s $S exec-out screencap -p > b3-after-restart.png
```

## 7. 变异（7 个，全部变红后还原）

| # | 变异 | 结果 |
|---|---|---|
| 1 | `Chats.open` 去掉运行守卫 | `ChatsTest` **1 failed**：`openingAChatWhileATaskRunsIsRefused` |
| 2 | `persist()` 不写盘 | 4 failed：`ChatsTest` 3 + `HistoryGateTest.deletingAConversationRemovesItFromTheNextLaunch` |
| 3 | `mergeDraft` 直接返回 picked（覆盖草稿） | `UiBehaviourTest` **2 failed**：`aShortcutAppendsToAnExistingDraft`、`anEnglishDraftJoinsWithASpace` |
| 4 | `callName` 里 `task = false`（任何回答都是名字） | `UiBehaviourTest` **1 failed**：`anInstructionIsNotTakenAsTheName` |
| 5 | `notificationFallback` 恒打开设置（从不弹框） | `UiBehaviourTest` **1 failed**：`theDialogIsOnlyTriedWhileItCanStillDoSomething` |
| 6 | `mayRestoreHistory` 恒 true | `AgentLogicTest` **1 failed**：`historyNeverReplacesARunningTask` |
| 7 | `historyTaskState` 原样返回（Running 仍是 Running） | `AgentLogicTest` **1 failed**：`aSavedRunningTaskIsShownAsStopped` |

`grep -rn MUTATION agent/src/main appui/src/main` 为空；还原后 19 + 24 + 99 全绿。

## 8. 没做到 / 需要主控知道

1. **模拟器像素截图没录到**：5556（W2）/5554（A）在整个实现期间都被占用，`emu.sh lease` 连续失败；按"lease 失败就等一会儿再试"的约定我重试过但没抢。B3/B9 的行为由 Robolectric 真 Activity 测试覆盖（重建 Activity、清空内存后仍能恢复；运行中被拦），命令已写在 §6，空闲时一条命令可补像素图。
2. **没有做「恢复后继续任务」**：恢复的会话是历史，其中原本 Running 的任务显示为 Stopped（`historyTaskState`），因为 M0-C 的任务进程已随 app 结束。真要继续跑需要在引擎侧恢复 run，超出本单范围。
3. **会话文件没有加密**：只存对话文本（可能含用户说过的话），不含 key。主控若要加密，`ChatStorage` 已经是接口，换成加密实现即可。
4. **删除当前会话会开一个新会话**（保持原行为），但它现在也走确认：运行中先问。
5. `Chats` 在 Activity 每次创建时新建，但读写同一个文件；跨进程只有 app 自己，无并发写者。
