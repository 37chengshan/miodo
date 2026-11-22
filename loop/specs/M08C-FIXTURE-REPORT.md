# M08c · 双 App 离线夹具 + 自有 Inbox/m0target 三键数据契约 —— 报告

工作树 `/Users/cc/orca/workspaces/pocket-agent/miodo-dualapp-fixture`，基线已 `git merge --ff-only 71b7e79`（`ui/walk-1120`，含 M07b/M08c）。本单只改自有 Inbox/m0target 的**无障碍元数据**、它们的调试测试路径、以及 agent 的 test fixture；**没有改 `m0c-lib` / `EngineSession` / `DispatchGate` / Compose UI**。没有用设备、真实聊天、外部模型或凭据。

## 1. 数据契约（已先报主控 `msg_9c345cfa8150`，按 `msg_ffd8f8af085b` 三键）

单节点最多一个键；值 `[A-Za-z0-9._:-]{1,96}`；只在本 App 自有 Inbox 与同签名 m0target 发布。

| 节点 | 键 | 值 |
|---|---|---|
| Inbox 标题 TextView（原 viewId 不动：`dev.pocketagent.appui.proto:id/title` / `dev.pocketagent.m0target:id/title`） | `dev.pocketagent.chat.route` | 稳定会话 id（如 `chat.alpha`）；标题 label 仍是显示名，名称语义不变 |
| 主人自己发的消息气泡 | `dev.pocketagent.chat.outgoing` | 消息稳定 id（如 `m.out.1`）；同一节点不再放 incoming |
| 对方的消息气泡 | `dev.pocketagent.chat.incoming` | 消息稳定 id（如 `m.in.1`）；同一节点不再放 outgoing |

**投影约定**（真实 observation 投影）：标题的 **原 viewId/ref 不动**（`<pkg>:id/title`，label 仍是显示名），route 放进 `Element.chatEvidence = "conv:<route>"`；气泡保留自己的 ref（动态 path），方向放进 `chatEvidence = "out:<id>"` / `"in:<id>"`。没有这三键的旧屏幕 `chatEvidence=null`，不猜 route。M08c 的 `ByRef`（`conv:`/`out:` 写进 ref）只是测试用合成约定，不是生产投影。

## 2. 自有界面的实现（测试路径）

| 文件 | 改动 |
|---|---|
| `m0target/.../ChatA11y.java`（新） | 三键常量、值校验（1–96、字符集）、`applyRoute`/`applyMessage` 的 `AccessibilityNodeDelegate`（只放一个键）、`snapshot`（route + 每条气泡 id/方向/正文） |
| `appui/.../inbox/ChatA11y.java`（新） | 同上（自有 Inbox 版本） |
| `m0target/.../MainActivity.java`、`appui/.../inbox/InboxActivity.java` | 真实发送产生的气泡标 `m<N>` outgoing；测试路径 `setConversationRouteForTest(route)`、`addBubbleForTest(text,id,direction)`、`a11ySnapshotForTest()`；`resetForTest` 清 route/序列；原 title viewId 未动 |
| `m0target/src/debug/.../TestHooks.java`、`appui/src/debug/.../InboxTestHooks.java` | 新增 `SET_ROUTE`、`ADD_BUBBLE`（text/id/direction）、`DUMP_A11Y`（写 `files/a11y.jsonl`）；三个 action 也进 debug manifest 的 intent-filter |
| `m0target/build.gradle.kts` | 只为 m0target 加 JVM 测试依赖（JUnit + Robolectric）与 `includeAndroidResources`；不改应用行为 |

### 如何观测（设备侧，未在本单执行）

```sh
# m0target（同签名，debug 包）
adb shell am broadcast -n dev.pocketagent.m0target/.TestHooks -a dev.pocketagent.m0target.SET_ROUTE --es text chat.alpha
adb shell am broadcast -n dev.pocketagent.m0target/.TestHooks -a dev.pocketagent.m0target.ADD_BUBBLE --es text "你好" --es id m.in.1 --es direction in
adb shell am broadcast -n dev.pocketagent.m0target/.TestHooks -a dev.pocketagent.m0target.DUMP_A11Y
adb shell run-as dev.pocketagent.m0target cat files/a11y.jsonl
# 包内 Inbox（component dev.pocketagent.appui.proto/dev.pocketagent.appui.inbox.InboxTestHooks，进程 :inbox；run-as 同 applicationId）
```

`a11y.jsonl` 是同一份三键的来源；接入投影后，标题 route → `conv:<route>`、气泡 → `out:/in:`。没有这三键的旧屏幕不会被猜。 (这些命令只是说明，不在本单执行；本单未用设备。)

## 3. 离线夹具（消费投影后的 `Observation`）

`agent/src/test/java/dev/pocketagent/agent/crossapp/fixture/DualAppFixture.kt`：
- App A = 包内 Inbox（`dev.pocketagent.appui.proto`），气泡里有事实行 `杭州明天 18°C 多云`；
- App B = m0target（`dev.pocketagent.m0target`），同名两个会话靠 `conv:chat.alpha` / `conv:chat.beta` 区分，标题 label 仍是 `测试收件人`；
- 只调用现有 `CrossAppRunState`、`SendDraftBook`、`SendWiring.guard`、`SendSettlements`、`SendLedger`、`ConversationReader.ByRef`、`BubbleReader.ByRef`；没有设备/fake transport。

### 场景与计数（`agent/build/dualapp-fixture/report.json`）

`tapsAsked` = 问 guard 的发送点击次数；`effects` = guard 放行、进入发送效果的次数；`deliveries` = 结算 Delivered 的次数。

| 场景 | taps | effects | deliveries | 钉住的行为 |
|---|---|---|---|---|
| `read-to-draft` | 1 | **1** | **1** | 事实经 `advance` 成槽 → route ticket → 新增 **out** 气泡 → Delivered |
| `static-title-zero` | 1 | **0** | 0 | 静态 title（无 route 键）不能确认带 route 的票 → `Unreadable` |
| `same-name-route-mismatch` | 1 | **0** | 0 | 两个同名会话 route 不同（`chat.alpha` vs `chat.beta`）→ `WrongConversation` |
| `ambiguous-routes-zero` | 1 | **0** | 0 | 一屏两个不同 route → `AmbiguousConversation`（交还，不猜） |
| `unapproved-third-package` | 0 | 0 | 0 | 屏幕要求第三包 → `NeedsOwner(OutsideConfirmedSet, Screen)`，0 启动 |
| `stale-ref-after-switch` | 0 | 0 | 0 | 切包后旧 ref 全部不可用 |
| `expired-slot` | 0 | 0 | 0 | TTL 后槽/plannerView/draft 失效 |
| `body-changed` | 1 | 0 | 0 | 正文换字 → `BodyChanged` |
| `duplicate-click` | 2 | **1** | **1** | 同一批准连点；第二次空输入框被拒，仍只派发 1 次 |
| `unknown-then-restart` | 1 | 1 | 0 | 框空且无新气泡 → Unknown；重启后 `mayRetry=false`、0 次再派发 |
| `inbound-same-text-is-not-delivery` | 1 | 1 | 0 | 同文的 **in** 气泡不算送达（Unknown） |
| `unknown-direction-is-not-delivery` | 1 | 1 | 0 | 方向不明的同文气泡不算送达 |
| `existing-outgoing-is-not-new` | 1 | 1 | 0 | 原来就有的 out 气泡不算“新增” |
| `projection-is-the-reader-convention` | 0 | 0 | 0 | `chatEvidence` 的 `conv:`/`out:`/`in:` 正是 `byEvidence` 的约定；标题原 ref/名字不动；静态 title → Unreadable |

`allCountsMatch=true`；每行 `passed` 都由测试复核。旧的 `same-name-production-ref`（静态 title 造成 1 次错发）已被 `static-title-zero`（0 次）取代：guard 侧按 route 是安全的；真实产品还缺三个键的投影与 ticket 接线（见 §5）。

**移除了 `DualAppPendingWiringTest`**：那三条是读源码的 grep 型断言，合并 M07b 后已过时，主控也明确“不要拿 grep 过关当生产 E2E”。本单的生产路径证据改为：自有 View 的 Robolectric 三键测试 + 夹具的行为测试；消费接线仍由主控完成。

## 4. 验证命令与结果

```sh
cd /Users/cc/orca/workspaces/pocket-agent/miodo-dualapp-fixture
# 自有 Inbox / m0target 的三键契约（JVM/Robolectric）
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:testDebugUnitTest :m0target:testDebugUnitTest \
  --offline --tests "dev.pocketagent.appui.inbox.ChatA11yTest" --tests "dev.pocketagent.m0target.ChatA11yTest" --rerun-tasks
# 离线双 App 夹具
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest \
  --offline --tests "dev.pocketagent.agent.crossapp.fixture.DualAppFixtureTest" --rerun-tasks
```

| 运行 | 结果 |
|---|---|
| `ChatA11yTest`（appui） | 3/3 tests，EXIT=0：三键、单键、原 title viewId 与名称、`out:`/`in:`、无效值不发布、dump |
| `ChatA11yTest`（m0target） | 3/3 tests，EXIT=0：同上 + 真实发送气泡 `m1` |
| `DualAppFixtureTest` | 14/14 tests，EXIT=0；证据 `agent/build/dualapp-fixture/report.json` |
| 四模块 + m0target 全量（`heavy.sh M08CFIX`，`--rerun-tasks`） | **EXIT=0**：m0c-core 623 / m0c-lib 201 / agent 995 / appui 427 / m0target 3 = **2249 tests，0 failures，0 errors**（日志 `/tmp/m08c-heavy/full.log`，`FAILED` 0 次） |

## 5. 主控要接的消费点（本单不改）

1. **投影**：observation 投影读 `AccessibilityNodeInfo.extras` 的三键 → `conv:<route>` / `out:<id>` / `in:<id>`；只信任自有 Inbox 与同签名 m0target。
2. **批准票据**：`SendDraftBook.approve(..., conversation = ConversationRef(pkg, activity, route))`；route 来自投影（标题的 `chat.route`），不再用静态 title 当会话身份。
3. **guard 的 ledger**：`SendWiring.guard(sendDrafts, sendLedger) { handsOff }`（M08c 的写前记录；原默认 null 不写台账）。
4. **hands-off 卡**：批准路径问 `SendWiring.requiresOwnerCard(approval, drafts)`。
5. **气泡方向**：M08c 默认 `out:`/`in:` 消费投影；真实 App 若给不出方向，必须让屏幕保持 `Unknown`（不得猜 outgoing）。

## 6. 没做 / 不确定

- **设备腿未跑**（本单要求本地纯测试）：`SET_ROUTE`/`ADD_BUBBLE`/`DUMP_A11Y` 的广播命令只是观测说明；真实运行需主控在 5560/m0target 上执行，并确认 `:inbox` 进程的 hook 与 files 路径。
- **真实 App 的 route/消息 id**：目前自有 Inbox/m0target 的 id 来自调试路径（route 由 `SET_ROUTE` 给定，真实发送气泡是 `mN`）；真实聊天 App 需要它自己的 chat id/message id 适配器（M08c 已说明未在真机验证）。
- `m0target` 现在只有 3 条 Robolectric 测试（新加的），它的全量 `:m0target:testDebugUnitTest` 已并入本单的 heavy 命令；`appui` 的 3 条在 appui 全量内。
- 本单没有改 `m0c-lib`/`EngineSession`；三键投影和票据接线是主控的下一步，未接时生产上仍走旧的静态 title 路径（对同会话不区分 route），夹具的 `static-title-zero` 就是它的安全边界证据。


## 7. 复核 `7fa3907`（`git merge --ff-only 7fa3907`，本地）

`HEAD=7fa3907273ae094030548d6581b2da4f052ff7ed`，工作树无冲突。定向结果：

| 运行 | 结果 |
|---|---|
| `DualAppFixtureTest`（`--rerun-tasks`） | **14/14，EXIT=0** |
| `SendLedgerTest`（`--rerun-tasks`） | **17/17，EXIT=0** |

`agent/build/dualapp-fixture/report.json` 的派发次数（`allCountsMatch=true`，每行 `passed=true`）：

| 场景 | effects | deliveries |
|---|---|---|
| read-to-draft | 1 | 1 |
| duplicate-click | 1 | 1 |
| unknown-then-restart | 1 | 0（重启 0） |
| inbound / unknown-direction / existing-outgoing | 1 | 0（都 Unknown） |
| static-title / same-name-route-mismatch / ambiguous-routes / third / stale / expired / body-changed | 0 | 0 |

**夹具修正**：合并后的生产投影是 `Element.chatEvidence`（原 title ref 不动），而上一版夹具把 `conv:`/`out:` 写进了 `ref`（只是 `ByRef` 的测试约定）。已改为真实投影：标题 ref 仍 `dev.pocketagent.m0target:id/title`、label 仍是 `测试收件人`，route 放 `chatEvidence`；气泡 ref 是动态 path、方向放 `chatEvidence`；guard/settle 用 `ConversationReader.byEvidence` / `BubbleReader.byEvidence`。14 场景的计数不变。

### 真实走线核对

| 项 | 证据 | 结论 |
|---|---|---|
| **taskId** | staged `newEngine(taskId = runId, …)`；`Approval.taskId = config.taskId`；`DisplayAgentLoop.sendKey = "$runId:approvalId"`；`ApprovedSend.runId = approval.taskId` | 一致；SendLedgerTest/ApprovalSnapshotTest 通过 |
| **display** | staged `newEngine(displayId = displayId, …)`；`DisplayRun(displayId = displayId)`；approval 的 display binding 来自同一 display | 一致 |
| **target** | staged `newEngine(targetPackageOverride = input.pkg)` → `EngineConfig.targetPackage/recipientRef/targetActivity` 用 stage pkg；**单 App `startEngine` 的 `newEngine(runId, displayId, sendGuard)` 没有 override**，`M0cService.newEngine` 落到 `m0c-lib/.../M0cService.kt:1758` 的 `stageTarget = targetPackage`（有包内 Inbox 时是 `packageName`，否则 `TARGET_PKG`）；`EngineSession.kt:1904` 的请求 pkg 是 `p.pkg`，但 `recipientRef` 仍是全局 `$targetPackage:id/title` | **阻塞**：目标 pkg 不是全局 target（例如包内 Inbox 存在时 send 到 m0target）时，`ApprovalEngine.submit` 的 `ObservationFacts.effect(observation, request.target.pkg, config.recipientRef)` 找不到该 ref（`ApprovalEngine.kt:192-193`）→ `effect_unobservable` 交还，发不出卡。复证：`ObservationFacts.effect` 以 request pkg + 固定 recipientRef 取元素；两处 ref 不同即 null。 |
| **审批 route** | `EngineSession.sendGuard` 的 `ConversationReader.byEvidence { it.chatEvidence }`；`M0cService.collectElements` 对 trusted root 读 `AccessibilityNodeInfo.extras`；`TrustedChatEvidence` 单键/值校验；`onApprovalSnapshot` 在发卡前读 route | 自有 Inbox 与同签名 m0target 正常；投影/票据接线已在 `7fa3907`，夹具按真实投影验证 |
| **OwnerAuth** | `EngineSession` 的 `ownerAuth = OwnerAuth { engine()?.authenticator?.confirmedByOwner(it) }`；`AndroidAuthenticator` 只在人工 `SUCCESS` 后设 `lastOwnerConfirmation`，auto 路径不设；`requiresHumanConfirmation` 对 send 恒 true | 一致；`ApprovalSnapshotTest`/`SendLedgerTest` 的 owner/auto 用例通过 |
| **台账 key** | `ApprovedSend.ledgerKey = runId:approvalId`；`DisplayAgentLoop.sendKey` 同形（approval 存在时）；`beginDispatch(draft)` 与 `finishSend` 都用它 | 一致；`SendLedgerTest` 17/17。残留：`flow.approval == null` 时 sendKey 退回 actionId，会与 ledgerKey 不同；当前 send 都走人工 approval，未触发 |
| **跨 App 草稿→发送** | staged 引擎用 `draftStageGuard`（`EngineSession.kt:260/2903`）；fill step `Done` 后 `sendDrafts.compose`；`finishRun` 在 `EngineSession.kt:2300` 清 `sendDrafts`，staged 结束在 `:2860` | **阻塞/缺口**：同一 staged run 内没有预先批准的发送路径（stage guard 必拒）；run 结束清掉 composed draft，后续独立发送任务会重新拿卡/重填，不再携带这个 draft 的来源。需要主控决定：同 run 的审批发送，或保留 draft 到明确的后续发送任务。 |

**没有复现/没做**：设备腿、真实 WeChat 适配器、5560 smoke 与全量构建由主控完成；本单只做本地 JVM/Robolectric 与代码核对，未改生产代码。复跑命令与夹具见 §4；JSON 在 `agent/build/dualapp-fixture/report.json`。
