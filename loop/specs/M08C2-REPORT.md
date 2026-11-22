# M08c round 2 · 生产接线缺口 —— 报告

工作树 `miodo-m08c`（分支 `37chengshan/miodo-m08c`），先 `git merge --ff-only 71b7e79`（无冲突）。
没改 `EngineSession`、`m0c-lib`、Compose；没改 `contracts.Element`（`chatEvidence` 由主控加，我只提供
`byEvidence { it.chatEvidence }` 的注入点）。无真机/真聊天/真实模型/凭据。

## 1. 改了什么

| 文件 | 改动 |
|---|---|
| `contracts/Approval.kt` | 新增 `requiresHumanConfirmation: Boolean = false`；注释写明「今天所有发送都置 true，直到可信生产数据能区分手填与屏幕来源」 |
| `engine/ApprovalEngine.kt` | 发卡前（`submit` 里、`requestAuth` 之前）同步调用 `SendGuard.onApprovalSnapshot(boundRequest, observation, approval)`，非 null 即 `reject`（无卡、无 token、无派发）；`approval.requiresHumanConfirmation = config.sendGuard.isSend(boundRequest, observation)`；`dispatchApproved` 对 send 校验发卡 observation 与 approval 自身（generation/incarnation/run/epoch）一致（`approval_snapshot_stamp_mismatch` 交还）；**不要求 fresh 的 generation/contentVersion 与发卡时相等**——真机每次抓取都 ++generation，fresh 由既有 target/effect/lease 校验 + guard 稳定 route 复核 |
| `engine/SendGuard.kt` | `SendProblem.LedgerUnavailable("send_ledger_unavailable")`；`onDispatchAuthorized` 改为返回 `SendProblem?`（旧默认 null）；新增 `onApprovalSnapshot(request, observation, approval): SendProblem?`（默认 null） |
| `engine/DispatchGate.kt` | `onDispatchAuthorized` 的答案**被执行**：非 null → `GateRefusal(refuse(wire), REJECTED)`，`dispatched=false`，`prepare` 不执行 |
| `agent/crossapp/SendEvidence.kt` | `ConversationReader.byEvidence` / `BubbleReader.byEvidence`（访问器可读 `chatEvidence`，`ByRef` 同逻辑）；`ApprovalOrigin` + `OwnerAuth`；`ApprovedSend.ledgerKey`；`classifyPostSend` 增 `conversations` 参数并在 **before 与 after** 都核 route（after 换同名 route 但新 outgoing → `Unknown`）；`SendLedger` 重写（见 §2）；`DraftSendGuard` 增 `bubbles`/`record`/`ownerAuth`/`requireProvenConversation`，`onApprovalSnapshot` 同步写完整草稿，`onDispatchAuthorized` → `beginDispatch` |
| `agent/crossapp/SendDrafts.kt` | `SendDraftBook.recordTicket`（发卡快照同步落成 draft，`screenSourced` 取 composed 的槽标记；之后的异步 `approve` 同票不改写）；`SendWiring.SendGuardOptions`（handsOff/ledger/conversations/bubbles/ownerAuth/requireProvenConversation）+ `guard(drafts, options)`；`SendSettlements.settle` 传注入了 Reader 的 `ledger.settle(draft, …)` |
| 文案 | `SendRefusedLedgerUnavailable`（中英）+ `SendProblemCopy` |

## 2. 关键不变量

1. **写前记录是一笔可验证的事务**：`SendLedger.beginDispatch(draft, origin)` 在**一个** `synchronized` 临界区里
   先查同内容未决记录，再用**一次** `KeyValueStore.putAll({记录, 索引})` 写入并检查 `Boolean`；false →
   `DispatchBegin.Refused(LedgerUnavailable)`，gate 直接拒绝（不再「写了但没落盘也照发」）。
2. **票据与内容两种 key**：`ApprovedSend.ledgerKey = runId:approvalId`（写前/结算用，不用 actionId）；内容键
   `pkg + route + SHA-256(折叠正文)` 用于**跨进程/跨 runId** 的未决判重（`conflicts` 不再比较 runId）。
3. **谁在阻止谁**：`Dispatching`/`Unknown` 阻止同内容；`Approving`、`Delivered`、`NotSent` 不阻止；同一 ticket
   自身永远不能再 `beginDispatch`（`AlreadyPending`）；`Delivered` 的新任务可显式再发（测试钉住）。
4. **会话绑在发卡那一刻**：`onApprovalSnapshot` 用 `requestApproval` 的原始 observation 读 route，同步
   `recordTicket` 成完整 draft（approvalId/run/epoch/正文/route + composed 的 screenSourced）；`dispatchApproved`
   只校验「发卡 observation == approval 的 generation/incarnation」，不重读首次绑定，也不要求 fresh 抓取的
   generation 相等（真机每次 capture ++generation）。
5. **人工 vs 自动**：`requiresHumanConfirmation` 由发卡前 `isSend` 置 true；guard 对「`requiresHumanConfirmation`
   或 `screenSourced`」的发送只认 `OwnerAuth == Owner` 且 `authResult == SUCCESS`（Automatic/Unknown 一律
   `NotApproved`，hands-off 开着也一样）。`OwnerAuth` 由主控的 AndroidAuthenticator 只在真人工 SUCCESS 后给票据 id。
6. **送达证据双屏核 route**：`classifyPostSend(before, after, approved, bubbles, conversations)`；after 屏同名换
   route（即使新增 outgoing、输入框清空）→ `Unknown`。
7. **只读对账**：`reconcile` 只读两屏 + 气泡方向；已结算不改写；`unconfirmed()` 只含 `Dispatching`/`Unknown`。

## 3. 测试与退出码

| 运行 | 结果 |
|---|---|
| 定向 `:agent`（`SendLedgerTest`/`SendEvidenceTest`/`SendWiringTest`/`NoHardCodedCopyTest`） | **exit=0**（15 / 8 / 6，0 failures） |
| 定向 `:m0c-core`（`ApprovalSnapshotTest`/`DispatchGateSendTest`） | **exit=0**（3 / 4，0 failures） |
| 四模块全量（`heavy.sh M08C2 … --rerun-tasks`） | **exit=0**（agent 1003 / appui 424 / m0c-core 628 / m0c-lib 201 = 2256 tests，0 failures，0 errors） |

关键断言（实际派发次数）：

- `theWriteAheadIsOneDurableTransactionAndAFailedStoreRefuses`：`putAll=false` → `Refused(LedgerUnavailable)` 且
  store 无记录；健康 store → 记录与索引同在一次调用、`originOf` 保留。
- `aRepeatTicketIsRefusedByItsOwnRecord`：同票第二次 `beginDispatch` → `AlreadyPending`；新进程同 store 仍
  `unconfirmed` 且 `mayRetry=false`。
- `anUnresolvedIdenticalSendBlocksANewRunId`：`run-0` 的 dispatching + `run-9` 新票同内容 → guard `AlreadyPending`；
  不同正文放行。
- `aDeliveredSendDoesNotBlockANewTaskButTheOldTicketCannotReplay`：`Delivered` 后新 run 同内容放行；旧 ticket
  `beginDispatch` 仍拒绝。
- `automaticAndUnknownAnswersAreRefusedForASendEvenUnderHandsOff`：Automatic/Unknown（hands-off 开）→ `NotApproved`；
  Owner → 放行；`requiresHumanConfirmation=true` 的普通正文同规则。
- `theCardSnapshotIsTheDraftAndALaterEventDoesNotOverwriteIt`：guard 发卡前同步写 draft（ap-1/run-1/正文/route/槽标记），
  之后 `approve(同票)` 返回同一 booking，不覆盖 route。
- `aSameNamedConversationAfterTheTapIsNotDelivery`：after 换 route + 新 outgoing + 空框 → `Unknown`、`mayRetry=false`。
- `aSnapshotRefusalHappensBeforeTheCardExistsAndBeforeAnyDispatch`（m0c-core）：`Unreadable` → `NOT_DISPATCHED`、
  `authenticator.approvals == 0`、`prepared == 0`、无 `APPROVAL_REQUESTED`、有 `DENIED`。
- `aSendCarriesTheHumanConfirmationFlag…`：send 卡 `requiresHumanConfirmation=true`，snapshot 就是发卡时 observation。
- `aForwardGenerationBetweenCardAndTapStillDispatches`：auth 时 re-capture（generation 2，同屏同正文）→ `COMPLETED`、
  `prepared == 1`（真机 generation 前进不再误拒）。
- `aSameNamedConversationUnderAFreshScreenIsRefusedWithoutDispatch`：发卡屏 `conv:chat-42`、auth 期间切到
  `conv:chat-43`（同标题同正文）→ `NOT_DISPATCHED` / `send_wrong_conversation`、`prepared == 0`、`physicalInjections == 0`。
- `theGateExecutesTheWriteAheadsRefusal`：guard 返回 `LedgerUnavailable` → gate 拒绝、`prepared == 0`。

## 4. 变异（全部先红后绿）

| 变异 | 结果 |
|---|---|
| ① `putAll=false` 当成功（写前不落盘照发） | **exit=1**，`theWriteAheadIsOneDurableTransaction…` 红 |
| ② `conflicts` 加回 `runId` 比较（旧作用域） | **exit=1**，`anUnresolvedIdenticalSendBlocksANewRunId` 红 |
| ③ `blocks` 把 `Delivered` 也算未决 | **exit=1**，`aDeliveredSendDoesNotBlockANewTask…`、`theCardSnapshot…` 红 |
| ④ guard 不看 `OwnerAuth` | **exit=1**，`automaticAndUnknownAnswersAreRefused…` 红 |
| ⑤ after 屏 route 不核（去掉双屏校验） | **exit=1**，`aSameNamedConversationAfterTheTapIsNotDelivery` 红 |
| ⑥ gate 忽略 `onDispatchAuthorized` 的答案 | **exit=1**，`theGateExecutesTheWriteAheadsRefusal` 红 |
| ⑦ engine 忽略 snapshot 拒绝（照常发卡） | **exit=1**，`aSnapshotRefusalHappensBeforeTheCard…` 红 |
| ⑧ 去掉发卡快照一致性校验（防御性，harness 无路径） | **未覆盖**（§6 记录，不冒充已测） |
| ⑨ `requiresHumanConfirmation` 恒 false | **exit=1**，`aSendCarriesTheHumanConfirmationFlag…` 红 |
| 全部改回后同一命令 | **exit=0** |

## 5. 主控要接（我不改会话/UI）

1. `EngineSession` 换成选项重载：
   `SendWiring.guard(sendDrafts, SendGuardOptions(handsOff={…}, ledger=sendLedger, conversations=ConversationReader.byEvidence { it.chatEvidence }, bubbles=BubbleReader.byEvidence { it.chatEvidence }, ownerAuth=…))`。
   **在接上之前，旧的 `guard(sendDrafts){…}` 用默认 `requireProvenConversation=true`，会在发卡前拒绝所有发送**（fail-closed）。
2. `AndroidAuthenticator` 消费 `Approval.requiresHumanConfirmation`：只走真主人验证；并在**真人工 SUCCESS 之后**才把
   `approvalId` 记给 `OwnerAuth`（Automatic/Unknown 不给 Owner）。
3. 结算：`sendLedger.settle(draft, before, after, bubbles, conversations)`（key 由 draft 算），或
   `SendSettlements.settle(..., approved=draft, bubbles=…, conversations=…)`；不要再传 actionId 当 key。
4. 启动对账：对 `sendLedger.unconfirmed()` 的 `Dispatching` 记录跑 `reconcile(key, before, after, approved, bubbles)`（只读）。
5. 广播只渲染卡：draft 由 `onApprovalSnapshot → recordTicket` 同步写入，`approve` 同票不改写（主控已移除广播里的 approve 写）。

## 6. 没做 / 不确定

- 四模块全量已跑（exit=0，2256 tests，0 failures），见 §3。
- `Element.chatEvidence` 与真 WeChat 的 out/in 判定仍未在真机验证；本单只提供严格 Reader 的注入点与合成约定。
- 「发卡 observation 与 approval 的 generation/incarnation 一致」是防御性校验：`submit` 里两者是同一对象，harness
  无法构造不一致，因此没有变异/回归覆盖它。
- 写前记录与 `prepare` 之间仍有极小窗口：prepare 阶段被取消则记录停在 `Dispatching`，按不会重发方向 fail-closed。
- 内容判重跨 runId 但**需要主控启动对账**把过期的 unconfirmed 落成 `Unknown`（或由主控在 UI 上给「已确认未发出」→
  `record(NotSent)` 的显式入口），否则一句很久以前的未决正文会一直阻止新的同文发送。
