# M08b · 发送证据接线 —— 报告

分支 `wa/m08b-send-wire`，基于 `44b6366`。没碰 Compose UI；没读写 `local.properties` / `seed-model.properties` /
`env.md`；未使用模拟器/真机/真实模型。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/.../crossapp/SendDrafts.kt`（新） | `ComposedDraft`（正文 + 用到的 M07a 槽名集合，`screenSourced = slots.isNotEmpty()`）、`SendDraftBook`（`compose` / `approve` / `current` / `clear`；新 epoch 自动清旧草稿；`screenSourced` 只在「批准正文 == 被标记的正文」时取标记）、`SendWiring.guard(drafts, handsOff)`（**App 生产上唯一构造 guard 的地方**）、`SendSettlement`、`SendSettlements.settle(key, before, after, ledger)`（分类 + 落盘 + 回执 key + `mayRetry`）、`SendProblemCopy.key(SendProblem)` |
| `agent/.../crossapp/SendEvidence.kt` | `DraftSendGuard` 修正 hands-off：`screenSourced && handsOff` → `NotApproved`（hands-off 下的 SUCCESS 是**自动批准**，不是主人的） |
| `agent/.../EngineSession.kt` | 新增 `sendDrafts` / `sendLedger`（`send_ledger` prefs）/ `sendGuard`（`SendWiring.guard`，handsOff 实时读 `SettingId.ApprovalMode`）；`newEngine(..., sendGuard = sendGuard)`；`agent-approval` 事件里记 `ApprovedSend`；`finishRun` 与 `stop()` 清草稿；`DisplayRun(sendOutcome = …)` 回调把结算写成聊天回执 |
| `agent/.../DisplayRun.kt`、`display/DisplayAgentLoop.kt`、`display/DisplayAgentStep.kt` | `SubmitResult` 带上 `request`（loop 才能判断「这是不是 send」）；loop 在 send 类动作 `COMPLETED` + `settle()` 之后调用 `sendOutcome(key, before, after)`；`mayRetry=false` 时写入下一轮 nudge（模型被告知「unconfirmed，不要重发」） |
| `m0c-lib/.../M0cService.kt` | `newEngine(..., sendGuard: SendGuard = NONE)` 并注入 `EngineConfig`；新增 `recipientRef()` 供事件与 config 同源 |
| `m0c-lib/.../AndroidAuthenticator.kt` | `agent-approval` 事件补 `approvalId` / `runId` / `epoch` / `recipientRef`（会话据此记下完整的 `ApprovedSend`） |
| `agent/.../Texts.kt`、`ResourcesTexts.kt`、`FixedTexts.kt`、`values(+values-en)/strings.xml` | 六个 `SendProblem` 的中英拒绝句（`SendRefusedWrongApp` … `SendRefusedNotApproved`） |

## 2. 行为（逐条对照 spec）

1. **构造与注入**：`EngineSession` 用 `SendWiring.guard(sendDrafts, handsOff)` 生成 `sendGuard`，随
   `service.newEngine(runId, displayId, sendGuard = …)` 进入 `EngineConfig`；`M0cService` 另两个 `newEngine`
   调用点（self-check、debug send）不传 → 默认 `NONE`，行为不变。`handsOff` 每次检查都读
   `SettingId.ApprovalMode`（实时，不缓存）。
2. **记录批准的草稿**：`agent-approval`（主人被问的那条）带着 `app/to/body/approvalId/runId/epoch/recipientRef`
   → `sendDrafts.approve(...)`，`ApprovedSend` 落在 `SendDraftBook`；`finishRun`、`stop()`、新 epoch 都会清掉。
3. **screenSourced 推导**：`SendDraftBook.compose(ComposedDraft(recipient, body, slots))` 是**唯一**的来源标记；
   `approve` 取 `composed?.takeIf { it.body == body }?.screenSourced`——是标记而不是字符串比较（测试里
   「正文里恰好有 18°C」不触发，而「用了槽但正文没有可见重叠」触发）。今天还没有组句方调用 `compose`（那是
   M07b 的槽拼接），所以生产上所有正文都按「主人给的」处理——与本单之前的实际状态一致；接线点已在报告 §5 写明。
4. **发后分类**：send 类动作 `COMPLETED` 后，loop 用 `settle()` 的屏幕做 `classifyPostSend(before=action 前,
   after=settle 后)`；`SendSettlements.settle` 落 `SendLedger` 并按 `outcomeKey` 发回执（Delivered 带收件人名 /
   Unknown 固定句 / NotSent）；Unknown 时 loop 的下一轮 nudge 明确「unconfirmed，不要再点发送」，且
   `SendLedger.mayRetry` 对 Unknown 为假（持久化，重启后仍假）。
5. **NotApproved 及其它拒绝文案**：六个 `SendProblem` 各一句中英（「我没有点发送：…请重新确认」）。
6. **不做 UI**：见 §5。

## 3. 测试

| 测试（oracle） | 钉住的性质 |
|---|---|
| `SendWiringTest.appEngineConfigCarriesTheDraftGuard` | `SendWiring.guard`（生产构造点）不是 `SendGuard.NONE`，且行为正确（无正文 → Unreadable、匹配 → 放行） |
| `SendWiringTest.approvalRecordsTheDraftAndANewEpochClearsIt` | 批准后 `current()` 字段完整；新 epoch 覆盖旧草稿；`clear()` 后为空 |
| `SendWiringTest.screenSourcedComesFromTheSlotNotTheText` | 正文像屏幕内容但无槽标记 → false；有槽标记但正文无重叠 → true；hands-off 下 screen-sourced → `NotApproved` |
| `SendWiringTest.unknownOutcomeIsReportedAndTheSendStepIsNotRetried` | 框空无新气泡 → Unknown、回执 `SendUnknown`、`mayRetry=false`、新进程同 store 仍 false；NotSent 才可重试 |
| `SendWiringTest.mismatchAfterApprovalAsksAgainWithAReason` | 换会话 → `WrongConversation` + `SendRefusedWrongConversation`；六个拒绝码都有文案；改正文 → `BodyChanged` |
| 修订：`SendEvidenceTest.theGuardsHandsOffRuleRefusesAScreenSourcedSendWithoutACard` | M08a 的契约按本单修正：hands-off 的 SUCCESS 是自动批准，screen-sourced 一律 `NotApproved` |

### 退出码

| 运行 | 退出码 |
|---|---|
| 定向（`SendWiringTest` + `SendEvidenceTest` + `NoHardCodedCopyTest` + `DispatchGateSendTest`） | **0** |
| 四模块全量（`bash loop/tools/heavy.sh M08B … --rerun-tasks`） | **0**（agent 948 / appui 418 / m0c-core 622 / m0c-lib 197 = 2185 tests，0 failures，0 errors） |

第一次全量跑出一次 `DisplayAgentStepTest.submitsOneRequestBoundToTheObservedNodeAndPropagatesGateUnknown`：它把
`Submitted(flow, line)` 整体比较，而 M08b 给 `Submitted` 加了 `request` 字段；已改成比较 `flow`/`line` 并断言
`request` 就是派发出去的那个（契约更新，不是放宽）。

## 4. 变异

| 变异 | 结果 |
|---|---|
| ① `SendWiring.guard` 改回 `SendGuard.NONE`（生产构造点不接） | **exit=1**，`appEngineConfigCarriesTheDraftGuard`（及另两条）红 |
| ② `SendLedger.mayRetry` 改成「非 Delivered 都可重试」 | **exit=1**，`unknownOutcomeIsReportedAndTheSendStepIsNotRetried` 红 |
| 改回后同一命令 | **exit=0** |

## 5. UI 该接的字段（主控来接）

- **批准卡**：`SendDraftBook.current()` 给出 `ApprovedSend`（`recipient` / `body` / `recipientRef` / `screenSourced`）；
  `screenSourced=true` 时卡片应并排显示槽位值与完整正文（`ComposedDraft.slots` 的每个槽值由 M07b 提供）。
- **回执**：已通过 `say(texts.text(SendSettlements.settle(...).receipt, recipient))` 成聊天行；Delivered 的参数是收件人名。
- **未确认列表**：`SendLedger(store).unconfirmed()`（store 是 `send_ledger` prefs 的 `PrefsKeyValueStore`）；
  本单由 `EngineSession` 持有，UI 需要时加一个只读访问器即可。
- **拒绝原因**：`SendProblemCopy.key(problem)` → `TextKey`（六个，均已进 values/values-en），`AgentLocaleGateTest` 通过。

## 6. 没做 / 不确定

- **hands-off 下「仍然弹卡」没有做**：目前的行为是**拒绝**（`NotApproved`），而不是在 hands-off 里破例弹一张主人卡。
  理由：`AndroidAuthenticator` 只看得到 `Approval`（域里没有草稿来源），要「照样弹卡」需要把 provenance 传进
  authenticator（或让它问 guard）；拒绝是安全的一侧，且文案明确要求重新确认。若要破例，建议下一单在
  `AndroidAuthenticator.requestAuth` 里对「screen-sourced send」绕过 auto-approver（需要把 guard 传进去）。
- **`compose` 还没有生产调用方**（M07b 的槽拼接会把正文与槽名交给 `SendDraftBook`）；因此今天生产上
  `screenSourced` 恒为 false。纯逻辑、拒绝路径与测试已就绪。
- **send 的回执是聊天行**，没有进任务卡的 step 行（`StepEvent.Inserted` 的 receipt 方案未用），因为 Delivered 需要
  收件人名而 loop 不持有它；如果主控希望进卡，给 `DisplayRun` 的 hook 加一个 keyArg 即可。
- **`sendOutcome` 只在 loop 的 `Submitted` + `COMPLETED` 分支调用**；`UNKNOWN`/`NOT_DISPATCHED` 的发送不分类
  （没有 settle 后的屏幕可判），它们的「不确定」由既有 handback 逻辑处理。
- **设备腿未跑**（本项只要 L0/L1）。
