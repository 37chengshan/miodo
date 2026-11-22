# M08a · 发送证据（非 UI）—— 报告

分支 `wa/m08a-send`，基于 `e38dbd8`。没碰任何 Compose UI；没读没写 `local.properties` / `seed-model.properties`
/ `env.md`；未使用模拟器/真机/真实模型。先读了 `W5A-DESIGN.md` :248–265（§2.5 发送前确认与草稿核对）再实现。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/.../crossapp/SendEvidence.kt`（新） | `ApprovedSend`（runId/approvalId/epoch/pkg/recipientRef/recipient/body/screenSourced）、`SendCheck`（Passed/Refused）、`DeliveryResult`（Delivered/Unknown/NotSent）、`SendEvidence.verifyDraft`、`requiresOwnerCard`、`classifyPostSend`、`isSendClass`、`outcomeKey`、`DraftSendGuard`（实现 m0c-core 的 `SendGuard`）、`SendLedger`（持久化 Unknown） |
| `m0c-core/.../engine/SendGuard.kt`（新） | `SendProblem`（WrongApp/WrongConversation/BodyChanged/StaleApproval/Unreadable/NotApproved，各带 `wire` 名）+ `SendGuard` 接口（`isSend(request, observation)` / `check(request, fresh, approval)`）+ `NONE` |
| `m0c-core/.../engine/DispatchGate.kt` | `dispatch` 在 **`tokens.consume` 之前**、`prepare` 之前调用 `config.sendGuard`：send 类动作先用 `revalidate` 读一次**当前**屏幕，不匹配 → `Stage.REJECTED` + `ActionResult(NOT_DISPATCHED, problem.wire)`，不消耗批准、不 prepare |
| `m0c-core/.../engine/EngineConfig.kt` | 新增 `sendGuard: SendGuard = SendGuard.NONE`（默认不改旧行为；app 层注入实现） |
| `agent/.../Texts.kt`、`ResourcesTexts.kt`、`FixedTexts.kt`、`values(+values-en)/strings.xml` | `TextKey.SendDelivered / SendUnknown / SendNotSent` 与中英文案（回执） |

`CrossAppRunState`（M07a 的 `ApprovedDraft`/`draftStillApproved`）没有被改：M08a 的 `ApprovedSend` 是**发送时刻**的
核对（收件人读自屏幕、正文逐字比较、run/epoch 绑定），M07a 的是**批准记录**的比较；两者在 M08b 接线时合并。

## 2. 行为（逐条对照 spec）

1. **发送前核对** `verifyDraft(approved, fresh)`：
   - `fresh.taskId != approved.runId` 或 `fresh.epoch != approved.epoch` → `StaleApproval`；
   - 前台包与 `approved.pkg` 不同 → `WrongApp`；读不到前台包 → `Unreadable`；
   - 用 app 自己的会话标题 ref 读收件人（`ObservationFacts.recipient(ref)`，从不「屏幕上第一个 Text」）：
     读不到 → `Unreadable`；与批准时不同 → `WrongConversation`；
   - 输入框正文（`ObservationFacts.body`）折叠空白后与批准正文不同 → `BodyChanged`；读不到 → `Unreadable`。
   - 全部通过 → `Passed`。比较是折叠空白后的逐字比较：重排/换行算同一个，改一个字符不算。
2. **发送后证据** `classifyPostSend(before, after)`：
   - 以 `before` 的输入框正文为「批准正文」（不信任调用方记着的值）；
   - **Delivered** 需要两个条件同时成立：会话里出现**新增的**、正文逐字一致的气泡，**且**输入框已清空；
   - 输入框仍是原文、且没有新气泡 → **NotSent**；
   - 其余（读不到、包变了、框空了但没有新气泡、有新气泡但框里还有字）→ **Unknown**。草稿消失**不算**成功。
3. **接入 DispatchGate（precommit）**：send 类动作（`EditorAction("send")` 或点 `RiskLabels` 判定为 `SEND` 的
   按钮）在 `tokens.consume` **之前**被检查；不通过 → 不点、不 prepare、批准不消耗（新卡而不是重新批一遍）。
   `SendGuard.NONE` 是默认，没接 send 的宿主行为不变；单 App 发消息也走同一条路径（guard 不关心是否跨 App）。
4. **重连/重启不重放 Unknown**：`SendLedger`（`KeyValueStore`）记 `delivered/not_sent/unknown` 与时间戳；
   `mayRetry(key)` 只对 `NotSent` 为真，`unconfirmed()` 列出仍 Unknown 的发送。测试用「同一 store 的新实例」模拟重启。
5. **hands-off**：`requiresOwnerCard(approved, handsOff)` = `screenSourced || !handsOff` —— 屏幕来源的正文任何模式都
   需要卡；普通正文在 hands-off 下可自动批准。
6. **回执**：`outcomeKey(result)` 给出 `TextKey`（Delivered 带收件人参数），中英资源与 `AgentLocaleGateTest` 一致。

## 3. 测试（oracle）

| 测试 | 钉住的性质 |
|---|---|
| `SendEvidenceTest.sameDisplayDifferentConversationConsumesNoApproval` | 同 app 同屏、标题换成「爸爸」→ `WrongConversation`；核对本身不消耗任何东西，同一份 draft 在原会话仍 Passed |
| `SendEvidenceTest.bodyChangedNeedsNewApproval` | 正文改一个字符 → `BodyChanged`；仅空白差异 → Passed |
| `SendEvidenceTest.aDraftFromAnotherRunOrAppIsStaleOrWrong` | 异 run/epoch → `StaleApproval`；异包 → `WrongApp`；无输入框 → `Unreadable` |
| `SendEvidenceTest.draftDisappearingIsNotDelivery` | 框空且无新气泡 → Unknown；新气泡+框空 → Delivered；新气泡但框里有字 → Unknown；框里有字无新气泡 → NotSent；包变了 → Unknown |
| `SendEvidenceTest.outcomeUnknownNeverReplaysAfterReconnect` | Unknown 落盘 → 新实例（重启）`mayRetry=false`、`unconfirmed` 含它；改记 NotSent 后才可重试 |
| `SendEvidenceTest.screenSourcedDraftAlwaysRequiresApprovalInHandsOff` | screenSourced 在 handsOff 下仍需卡；普通正文不需要额外卡 |
| `SendEvidenceTest.theSendClassIsThePressAndNeverTheTyping` | 点「发送」/`EditorAction("send")` 是 send；SetText 与 `search` 不是 |
| `SendEvidenceTest.theGuardsHandsOffRuleRefusesAScreenSourcedSendWithoutACard` | screen-sourced 草稿 + 自动批准（无 SUCCESS）→ `NotApproved`；有 SUCCESS 才放行；普通草稿在 hands-off 下放行 |
| `DispatchGateSendTest.precommitBlocksMismatchedDraft` | 草稿不匹配 → 不 dispatched、`send_body_changed`、`prepare` 为空；**同一 approval 随后仍可用**（未被消耗） |
| `DispatchGateSendTest.aGuardThatAllowsSendsKeepsTheOrdinaryPath` | 匹配时照常 dispatch（上面那条不是因为所有 send 都被拒） |

### 退出码

| 运行 | 退出码 |
|---|---|
| 定向（`SendEvidenceTest` + `DispatchGateSendTest`） | **0** |
| 四模块全量（`bash loop/tools/heavy.sh M08A … --rerun-tasks`） | **0**（agent 928 / appui 418 / m0c-core 622 / m0c-lib 197 = 2165 tests，0 failures，0 errors）。第一次全量也是 exit=0，但随后的一次定向 `--tests` 运行把 m0c-core 的结果 XML 覆盖成了过滤后的 7 个类，所以又完整重跑了一轮取得这组数字 |

## 4. 变异

| 变异 | 结果 |
|---|---|
| ① `verifyDraft` 去掉收件人比较（同 app 任意会话都通过） | **exit=1**，`sameDisplayDifferentConversationConsumesNoApproval` 红 |
| ② `classifyPostSend` 把「输入框清空」直接判为 Delivered | **exit=1**，`draftDisappearingIsNotDelivery`（及 Unknown 那条）红 |
| 改回后同一命令 | **exit=0** |

## 5. UI 该接的字段（主控来接）

- **回执行**：`SendEvidence.outcomeKey(DeliveryResult)` → `TextKey`；Delivered 用当前收件人名作为参数。
  Unknown 的固定句是「我点了发送，暂未确认是否送达，请查看」。
- **批准卡**：目标会话名 + 完整草稿（`ApprovedSend.recipient` / `ApprovedSend.body`）；`sendSourced` 为 true 时
  卡上并排显示槽位值与正文（设计 §2.5）。
- **未确认列表**：`SendLedger(context store, clock).unconfirmed()` 可显示「这些发送还没确认」，不需要按钮。
- **接线位置**：`EngineConfig(sendGuard = DraftSendGuard(approved = { … }, handsOff = { … }))`；`approved` 由会话在
  批准时记下（含 `screenSourced` 标记，来自 M07a 的槽），`handsOff` 读现有审批模式设置。

## 6. 没做 / 不确定

- **`screenSourced` 由调用方给**：本单没有从 M07a 的槽自动推导它（需要 M08b 的接线：正文由哪个槽拼成）。
  纯规则与拒绝路径已实现并测试。
- **`SendProblem.NotApproved`**（`send_not_approved`）是「screen-sourced 草稿没有主人 SUCCESS 批准」的拒绝码；
  卡片文案还没加（等 UI 接线时补一条资源）。
- **`unknown` 只落盘、没有 UI**；跨重启的「待确认」提示是主控的卡。
- **设备腿未跑**（本项只要 L0/L1）。真实微信的「发送后气泡/输入框」形态未验（L2/L4 的 fixture 用自有 App）。
- **`classifyPostSend` 的气泡判定**沿用 `ObservationFacts.bubbleCount`（同 pkg 的可见 TEXT 与正文逐字相等）；
  若某个 App 的消息气泡和正文在文本上不完全一致（例如加时间戳），会落到 Unknown —— 这是有意的保守。
