# M07a · 跨 App 证据槽与顺序状态机（纯逻辑）—— 报告

分支 `wa/m07a-crossapp`，基于 `bd75e5b`。**没有改 `EngineSession` / `DispatchGate` 的运行路径**（M07b 再接）；
没有碰任何 Compose UI；没读没写 `local.properties` / `seed-model.properties` / `env.md`；未使用模拟器/真机/真实模型。

先读了 `loop/specs/W5A-DESIGN.md` 的 :84–129（§1.3 槽位与原文引用）、:201–266（§2 三种切换与防注入三层）、
:473–495（PR 2/3 验收）三段，本单按它们实现核心状态机。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `agent/.../crossapp/CrossAppRunState.kt`（新） | 全部新类型与状态机：`ObservedFact`、`SlotValues`（按 `SlotShape` 归一化）、`EvidenceSlot`（internal 构造，含逐字 `text` 与比较用 `normalizedValue`、来源 pkg/stamp/runId/expiry）、`EvidenceSlots.produce()`（**模型只提供"声明值"，只用于在观察里找匹配行**，找不到就不产出）、`StepSource`/`TargetDecision`/`CrossAppTargets.forPkg()`（确认集合规则，屏幕来源一律问人）、`CrossAppProblem`、`StepReport`、`HandoffResult`（Next/Done/NeedsOwner/Failed/Refused）、`ApprovedDraft`、`CrossAppRunState`（`advance`、`requestStep`、`plannerView`、`refreshSlot`、`observeScreen`/`resolveRef`、`noteNoProgress`、`approveDraft`/`draftStillApproved`、`fail`） |

另：`agent/.../Texts.kt` / `ResourcesTexts.kt` / `FixedTexts.kt` / `values(+values-en)/strings.xml` 新增
`TextKey.CrossAppInserted`（「临时切到 %1$s」/ "Temporarily switching to %1$s."）——状态机只交出 App 名
（`Next.insertedApp`），句子是资源，否则会被 `NoHardCodedCopyTest` 拦下（第一次全量跑确实是它红的）。

`CrossApp.kt` 的 `SlotName`/`SlotShape`/`SlotNeed`/`Subtask`/`AllowedApps` 原样复用，未改任何既有文件的行为。

## 2. 行为（逐条对照 spec）

1. **槽只能由受信观察构建**：`EvidenceSlot` 构造器 `internal`，生产路径是 `EvidenceSlots.produce(name, shape,
   claimed, facts, runId, now, ttl)`：
   - `claimed` 是模型声明的值，**永不存储**；它只用来在 `facts` 里找逐字（或按 `SlotShape` 归一化后）相等的那一行；
   - 找不到 → 返回 null（该步不产出槽），下一步在 `Next.missingSlots` 里看到「这个槽没有值」；
   - 找到 → 槽的 `text` 是屏幕原文，`sourcePkg`/`stamp`/`observedAt+ttl` 都来自那条观察。
   - 同一规则在状态机内（`advance`）与重读路径（`refreshSlot`）都走这个函数。
2. **顺序状态机**：`advance(completed, evidence)`（spec 原签名）+ `advance(StepReport, evidence)`（带模型声明的
   重载）。流程：完成必须**是当前子任务**（否则 `Refused(NotTheCurrentStep)`）→ 产出值需被观察证实（声明与观察
   矛盾 → `Failed(SlotAltered)`，已核实的前序槽保留）→ `index++` → 下一个子任务；没有下一个 → `Done(已验证槽)`。
   计划内切换：**沿用同一个 `displayId`**（不重新租屏），`freshObservation=true`，并清空该屏的 ref（见下）。
3. **集合外 App**：`CrossAppTargets.forPkg(pkg, allowed, planPkgs, source)`——不在确认集合 → `AskOwner`；来源是
   `Screen` → 即使集合内也 `AskOwner`（屏幕文字是内容不是指令）；集合内但不在 plan → `Use(inPlan=false)`，卡片插
   「临时切到 <app>」。`advance` 遇到下一个计划步骤的 pkg 不在集合 → `NeedsOwner(OutsideConfirmedSet)`，**不启动**。
4. **不携带旧 ref**：`observeScreen(pkg, refs)` 记录当前屏的 ref；`resolveRef(ref)` 要求 ref 属于当前观察**且**
   `observedPkg == currentPkg`；切包时两者都清空，所以旧屏的 ref 一律不可用。测试钉住：切包后 `resolveRef("temp")`
   == null，重新观察新屏后只有新 ref 可用。
5. **失败**：`effectConfirmed=false` → `Failed(reconcile=true)`，`verified` 保留已核实的槽（不重试未知效果）；
   `fail(problem, reconcile)` 供调用方报告「什么都没发生」的失败。
6. **草稿绑定**：`approveDraft(recipient, body)` 记下精确收件人、正文，以及**批准时**可用槽的 `normalizedValue`；
   `draftStillApproved(draft, recipient, body)` 在收件人/正文变了、或某个槽的值变了时返回 false（重新批准）；
   同一值重新观察（新 stamp）**不**失效。
7. **`plannerView()`**：只给**当前步骤 `needs` 里列出的**、仍可用的槽（`name→text`）；无关槽不出现，过期/异 run 的槽
   也不出现。
8. **有效期与 run**：`EvidenceSlot.usable(now, runId)` = 同 run 且未过期；`observedAt + DEFAULT_TTL_MS`（10 分钟）；
   观察来自别的 run → `produce` 不产出。
9. **per-app 无进展**：`noteNoProgress()` 计数；切包时归零；切包后 `currentPkg` 更新。
10. **不接 EngineSession / DispatchGate**：本文件无任何调用方，纯状态与规则（M07b 接）。

## 3. 测试（oracle）

| 测试 | 钉住的性质 |
|---|---|
| `CrossAppPlanTest.outOfSetCannotLaunchOnScreenInstruction` | 屏幕/模型要求集合外 App → `NeedsOwner(OutsideConfirmedSet)`、不启动、run 停在原计划；集合内但未计划 → `Next` + 「临时切到 …」 |
| `CrossAppPlanTest.aScreenCanNeverSelectAnAppEvenOneTheTaskWasConfirmed` | 更强的一条：屏幕来源即使指向集合内 App 也是 `AskOwner` |
| `EvidenceSlotTest.slotOnlyFromObservedFact` | 声明 25°C 晴 vs 屏幕 18°C 多云 → 不产出；无声明 → 不产出；匹配 → 槽文本/来源/stamp/到期都来自观察；NUMBER 归一化（18 vs 18°C 多云）且文本逐字保留 |
| `EvidenceSlotTest.slotOnlyFromObservedFactAtTheRunLevelToo` | 同一规则经状态机：矛盾 → `Failed(SlotAltered)` 且无槽；无声明 → 下一步 `missingSlots` 含该槽 |
| `EvidenceSlotTest.expiredOrForeignRunSlotUnusable` | 过期后 `slot`/`verified`/`plannerView` 都不给；异 run 观察不能造槽 |
| `EvidenceSlotTest.plannerViewOmitsUnrelatedSlots` | 下一子任务只需 weather 时 view 只有它；无关槽不进请求但留在 `verified` |
| `EvidenceSlotTest.changedRecipientInvalidatesApprovedDraft` | 换收件人/改正文/槽值变化 → 批准失效；同值新 stamp 不失效 |
| `CrossAppRunStateTest.plannedSwitchKeepsLeaseButDoesNotCarryOldRef` | 切包 `displayId` 不变、`freshObservation=true`、旧 ref 不可用、新屏 ref 可用 |
| `CrossAppRunStateTest.failureKeepsVerifiedFirstStep` | 第二步效果未确认 → `Failed(reconcile=true)` 且 `verified` 保留第一步槽 |
| `CrossAppRunStateTest.perAppNoProgressResetsOnSwitch` | 3 次无进展，切包后归零 |
| `CrossAppRunStateTest.aStepForAnotherAppDoesNotStayTheCurrentApp` | 切包后 `currentPkg` 是新的；单步计划结束 → `Done` |

### 退出码

| 运行 | 退出码 |
|---|---|
| 定向（`--tests "*crossapp*"`，10 tests） | **0** |
| 四模块全量（`bash loop/tools/heavy.sh M07A … --rerun-tasks`） | **0**（agent 919 / appui 403 / m0c-core 620 / m0c-lib 197 = 2139 tests，0 failures，0 errors）。第一次跑出 `NoHardCodedCopyTest` 一条：`Next.insertedLine` 里写了中文句子「临时切到 …」，改成 `Next.insertedApp` + `TextKey.CrossAppInserted` 后复跑绿 |

## 4. 变异

| 变异 | 结果 |
|---|---|
| ① `EvidenceSlots.produce` 去掉「声明值必须在观察里找到」的校验，直接拿声明造槽 | **exit=1**，`slotOnlyFromObservedFact`（及另两条槽测试）红 |
| ② 切包后允许旧 ref：删掉切包时的 ref 清空，并去掉 `resolveRef` 的 `observedPkg == currentPkg` 守卫 | **exit=1**，`plannedSwitchKeepsLeaseButDoesNotCarryOldRef` 红 |
| 改回后同一命令 | **exit=0** |

## 5. UI 该接的字段（主控来接）

- **卡片**：`HandoffResult.Done.slots` / `Failed.verified` 是「已核实的值」；`Next.insertedApp` 用
  `TextKey.CrossAppInserted`（已进 values/values-en）组成「临时切到 X」那一行；
  `NeedsOwner(problem=OutsideConfirmedSet, pkg)` 的批准卡文案应为「要打开 <app> 吗？它不在这个任务确认过的 App 里」。
- **还需要一条资源**：`SlotAltered` 对应的「正文里的值和查到的值不一样」（M07b 的发送核对会用）。本单没有
  消费方，所以只加了上面那条确定会被卡片用的 key。
- **槽的展示**：`EvidenceSlot.text`（逐字）、`sourcePkg`、`stamp` —— 设计要求提示词/卡片写「来自 <pkg>/屏幕 #<stamp>」。
- **生命周期**：`CrossAppRunState(runId, subtasks, allowed, displayId, now)`；每次观察后 `observeScreen(pkg, refs)`；
  屏上无变化时 `noteNoProgress()`；发送前 `approveDraft(recipient, body)`，发前 `draftStillApproved(...)`。

## 6. 没做 / 不确定

- **没有接 EngineSession / DispatchGate**（spec 明确要求本单不接；`slot_value_altered` 等闸门检查是 M07b）。
- **只加了一条资源字符串**（`CrossAppInserted`）；`SlotAltered` 的文案等 M07b 有消费方时再加，避免死 key。
- **`advance` 的模型声明入口**：spec 的签名只有 `(completed, evidence)`，但「模型不能给值」需要模型声明的入口，
  所以保留原签名（委托）并加 `advance(StepReport, evidence)` 重载；`StepReport.claimed` 只作搜索键。主控如果更
  喜欢别的形状，改这一处即可，测试用的是重载。
- **`SlotValues` 的归一化**是保守实现（PHONE 取数字、NUMBER 取数字、URL 小写去尾斜杠、TIME 小写压缩空白）；
  设计里 `18°` vs `18°C` 已覆盖，更复杂的本地化日期/小数格式没做。
- **TTL 固定 10 分钟**（`EvidenceSlots.DEFAULT_TTL_MS`），没有配置项；到期后槽失效、下一步会看到 missingSlots。
- **未跑设备腿**（本项只要 L0/L1）。
