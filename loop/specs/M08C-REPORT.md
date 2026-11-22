# M08c · 发送证据与防重发 —— 报告

分支 `37chengshan/miodo-m08c`，基线 `0d836ed`（`ui/walk-1120`）。没碰 Compose；**没有编辑**
`EngineSession`、`DisplayRun`、`DisplayAgentLoop`（M07b 的并行面）；没读写 `local.properties` /
`seed-model.properties` / `env.md`；未使用模拟器/真机/真实聊天/真实模型/凭据。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/.../crossapp/SendEvidence.kt` | 新增 `ConversationRef` / `ConversationRead` / `ConversationReader`（默认 `ByRef`：标题元素 ref = `conv:<route>`，label 只是显示名）；`BubbleDirection` / `BubbleReader`（默认 `ByRef`：`out:` / `in:`，其余 `Unknown`）；`verifyDraft` 先认 route（同名不同 route → `WrongConversation`，屏上有两条不同 route → `AmbiguousConversation`，票里带 route 而屏上读不出 → `Unreadable`）；`BubbleEvidence` + `bubblesBetween`，`classifyPostSend` 只把**新增 outgoing** 计入送达；`SendLedger` 增加 `State`（`Dispatching` / `Settled`）、`willDispatch`（写前记录，重复票据返回 false）、`state`、`conflicts`（按内容键判重）、`reconcile`（只读对账）；`DraftSendGuard` 增加 `ledger` 与 `onDispatchAuthorized`（写前记录）、`check` 末尾的 `AlreadyPending`；`ApprovedSend.conversation` |
| `agent/.../crossapp/SendDrafts.kt` | `SendDraftBook.approve(..., conversation)`；`SendWiring.guard(drafts, ledger = null, handsOff)`；`SendWiring.requiresOwnerCard(approval, drafts)`（主控在批准路径上问它）；`SendSettlements.settle(..., approved)`；`SendProblemCopy` 两个新码 |
| `m0c-core/.../engine/SendGuard.kt` | `SendProblem.AmbiguousConversation`（`send_ambiguous_conversation`）、`AlreadyPending`（`send_already_pending`）；接口增 `onDispatchAuthorized(request, approval)`（默认空实现，`NONE` 不变） |
| `m0c-core/.../engine/DispatchGate.kt` | 授权完成、token 已消费、stop 检查已过，**prepare 之前**调用一次 `onDispatchAuthorized`（拒绝分支不调用） |
| `agent/.../Texts.kt`、`FixedTexts.kt`、`ResourcesTexts.kt`、`values(+values-en)/strings.xml` | 两句中英拒绝文案（`agent_send_refused_ambiguous_conversation` / `..._already_pending`） |
| 测试 | 新 `SendLedgerTest`（9 条）；`SendWiringTest` 加 `requiresOwnerCard` 一条；`SendEvidenceTest` 的合成气泡改为带方向 `out:`；`DispatchGateSendTest` 加写前顺序/次数一条 |

## 2. 行为（逐条对照）

1. **稳定会话标识**：会话身份是 App 自己的 route（`ConversationRef(pkg, activity, route)`），不是标题文本。
   `verifyDraft` 在 App/epoch/run 之后先读 route：不同 route → `WrongConversation`；屏幕给出两条不同 route →
   `AmbiguousConversation`（**交还**，不猜）；票里带 route 而屏幕读不出 → `Unreadable`。标题仍作为二次证据
   （票里有 `recipientRef` 时仍比对），所以 M08b 的单 App 路径不变。
2. **来自屏幕的草稿**：`SendDraftBook` 的槽标记照旧（`ComposedDraft.slots` → `screenSourced`）。hands-off 下
   仍然**必须主人卡**：`SendWiring.requiresOwnerCard(approval, drafts)` 是给批准路径的钩子；在该分支接上之前
   `DraftSendGuard` 保持 `NotApproved`（fail-closed），并有测试钉住「screen-sourced + hands-off → 拒绝」。
3. **外发前的持久状态**：`DraftSendGuard.onDispatchAuthorized` → `SendLedger.willDispatch(key, draft)` 在
   **任何物理输入之前**写 `dispatching` 记录（key = `runId:approvalId`，记录含内容指纹 `runId|pkg|route|sha256(折叠正文)`
   ——不落正文）。gate 只在「已授权」后调用一次，拒绝分支不写。
4. **崩溃/断线后只读对账**：`SendLedger.reconcile(key, before, after, approved, bubbles)` 只读两张屏 + 气泡方向，
   把 `Dispatching`/`Unknown` 落成 `Delivered`/`NotSent`/`Unknown`；已结算的记录不会被改写；它没有任何发送路径。
5. **不允许二次发出**：`SendLedger.conflicts(draft)` 以**内容**（同 run、同 App、同 route、同折叠正文）而不是
   action id 判断；`DraftSendGuard.check` 在 token 消费前返回 `AlreadyPending`。所以新 action id、自动继续、
   同 run 的恢复流程都拿不到第二次派发；只有 `NotSent` 才放行重试（`mayRetry`）。
6. **入站同文/同名会话不报送达**：送达必须有**新增 outgoing** 气泡且输入框空；`in:` 同文、方向不明的同文都只
   算 `Unknown`。同名会话由 route 区分，屏上分不清就 `AmbiguousConversation` 交还。
7. **单 App 普通路径可验**：无 route 标记、无台账记录的屏幕照旧通过（`theOrdinarySingleAppPathIsUnchanged`），
   gate 的 `aGuardThatAllowsSendsKeepsTheOrdinaryPath` 仍绿。

## 3. 测试与退出码

| 运行 | 结果 |
|---|---|
| 定向 `:agent:testDebugUnitTest --tests "*SendLedgerTest*" --tests "*SendEvidenceTest*" --tests "*SendWiringTest*" --tests "*NoHardCodedCopyTest*"` | **exit=0**；`SendLedgerTest` 9 / `SendEvidenceTest` 8 / `SendWiringTest` 6，0 failures |
| 定向 `:m0c-core:test --tests "*DispatchGateSendTest*"` | **exit=0**（4 条，含写前一次/在 prepare 之前/第二次点击不再 prepare） |
| 四模块全量（`heavy.sh M08C … --rerun-tasks`，等 M07FIX 释放锁后） | **exit=0**（agent 972 / appui 424 / m0c-core 623 / m0c-lib 201 = 2220 tests，0 failures，0 errors） |

关键断言（实际派发次数）：

- `theWriteAheadRunsOnceAuthorisedAndNeverForARefusedSend`：拒绝 → `authorised=0`、`prepared=0`；放行 →
  `authorised=1`、`prepare` 时已看到 1、`prepared=1`；同票第二次 → 不再派发、`prepared` 仍 1。
- `anIdenticalDraftUnderANewActionIdIsRefused`：`ap-1` 的 dispatching 记录 + 新 `ap-2`/新 action id 同内容 →
  `AlreadyPending`；不同正文的新草稿 → 放行；旧记录结算为 `NotSent` 后同文放行。
- `theReadOnlyReconcileSettlesTheRecordButNeverSends`：`Delivered` 后再次 reconcile 返回 null（不改写）；无新
  outgoing → `Unknown` 且 `mayRetry=false`；框里仍有字且无新气泡 → `NotSent` 且 `mayRetry=true`。
- `theWriteAheadSurvivesARestartAndARepeatTapIsNotPrepared`：新 `SendLedger` 同 store 仍 `Dispatching`、`mayRetry=false`、
  `unconfirmed()` 含该 key；同 key 第二次 `willDispatch` 为 false。
- `theGuardWritesTheRecordOnlyWhenTheGateAuthorisedTheTap`：`check` 拒绝时无记录；`onDispatchAuthorized` 后才为
  `Dispatching`（所以被拒的发送不会挡住主人的下一次确认）。

## 4. 变异

| 变异 | 结果 |
|---|---|
| ① `BubbleReader.ByRef`：方向不明 → `Outgoing` | **exit=1**，`aBubbleWhoseDirectionCannotBeReadIsNotDelivery` 红 |
| ② `SendLedger.conflicts` → `false` | **exit=1**，`anIdenticalDraftUnderANewActionIdIsRefused` 红 |
| ③ `willDispatch` 去掉「已有记录则 false」 | **exit=1**，`theWriteAheadSurvivesARestartAndARepeatTapIsNotPrepared` 红 |
| ④ 两条 route 时取第一条（猜） | **exit=1**，`twoSameNamedConversationsAreHandedBackRatherThanGuessed` 红 |
| ⑤ gate 不调用 `onDispatchAuthorized` | **exit=1**（`:m0c-core`），`theWriteAheadRunsOnceAuthorisedAndNeverForARefusedSend` 红 |
| 全部改回后同一命令 | **exit=0** |

## 5. 主控要接的入口（我不改会话/UI）

1. **写前记录**：`EngineSession` 里 M08b 已建的 `sendLedger` 传给 `SendWiring.guard(sendDrafts, sendLedger) { handsOff }`
   （现在 `ledger` 默认 null，所以生产上不写台账——接这一行后 §2.3/2.4/2.5 才在设备上生效；这是本单最小的一行）。
2. **申请主人卡**：在 `AndroidAuthenticator.requestAuth` 路径上问 `SendWiring.requiresOwnerCard(approval, sendDrafts)`；
   为 true 时绕过 auto-approver、照常弹卡。未接时 guard 保持 `NotApproved`。
3. **会话 route**：批准时 `SendDraftBook.approve(..., conversation = ConversationRef(pkg, activity, route))`，route 来自
   App 适配器（deeplink 路径/chat id）；`ConversationReader` / `BubbleReader` 按 App 注入（生产上至少气泡方向需要
   真实现；默认 `out:`/`in:` 是合成约定）。
4. **启动对账**：对 `SendLedger.unconfirmed()` 中状态为 `Dispatching` 的 key 调 `reconcile(...)`（只读），把结果
   作为聊天回执；不要在这条路径上重发。
5. **文案**：两个新 `SendProblem` 已进 `SendProblemCopy` + 中英 strings。

## 6. 没做 / 不确定

- **生产 route 与气泡方向需要真适配器**：本单只交付可注入的读法与合成约定；真 WeChat 的「哪条是出站气泡」
  在真实会话里应来自对齐/布局或 App 自己的标记，未在真机验证（本单不碰设备）。
- **四模块全量已跑**（exit=0，2220 tests，0 failures），见 §3。
- **内容判重的作用域是同 run**（`record.runId == draft.runId`）：恢复流程必须沿用任务的 runId（会话的 runId 就是
  任务 id），换新 runId 的新任务不互相阻塞（否则「明天再发同一句你好」会被误挡）。
- **写前记录与 prepare 之间的极小窗口**：gate 在 stop 检查后、prepare 前写记录；若 prepare 阶段被取消，记录停在
  `Dispatching` → 按不会重发的方向 fail-closed（文档化取舍）。
