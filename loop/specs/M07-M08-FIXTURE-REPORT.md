# M07/M08 双 App 离线夹具（JVM）—— 报告

工作树 `/Users/cc/orca/workspaces/pocket-agent/miodo-dualapp-fixture`，分支 `37chengshan/miodo-dualapp-fixture`，基线 `0d836ed`（`ui/walk-1120`）。本单只在 **agent 的 test 源**加夹具与测试，**没有改 `EngineSession`、`DispatchGate`、任何 Compose UI**，没有用模拟器/真机、没有安装包、没有真实账号、没有外部模型或凭据。

## 1. 夹具契约（已先用 Orca 告知主控；follow-up 修正同名结论）

两个合成屏幕，构造成仓库现有的 `Observation` 形状，包名/资源 id 用仓库真值：

| App | 来源 | 屏幕与 ref |
|---|---|---|
| A（事实页） | 包内 Inbox：`dev.pocketagent.appui.proto` / `dev.pocketagent.appui.inbox.InboxActivity` | 标题 `dev.pocketagent.appui.proto:id/title`；聊天气泡（动态 ref `path:<window>:0/0`）里是事实行 `杭州明天 18°C 多云`；输入框 `...:id/input`；`发送` |
| B（M0 Inbox target） | `dev.pocketagent.m0target` / `MainActivity` | **两个会话都叫「测试收件人」**、标题都用生产 ref `dev.pocketagent.m0target:id/title`；输入框 `...:id/input`、`发送`、气泡 |

A 的事实行是唯一的槽来源：`ObservedFact` 的 `text` 逐字是整行，`EvidenceSlots.produce` 用模型声明的 `18°C 多云` 在观察里匹配（NUMBER 归一化），槽的 `text`/`sourcePkg`/`stamp`/`expiry` 都来自观察。

**同名会话的真实结果（重要）**：生产 `M0cService.recipientRef()` 返回固定的 `"$targetPackage:id/title"`（`M0cService.kt:1721`，`newEngine` 的 `EngineConfig.recipientRef` 也是同一常量）。所以两个同名会话给 guard 的是 **同一个 pkg + 同一个 ref + 同一个标题文本**，`SendEvidence.verifyDraft` 无法区分 → **放行并派发**。夹具把这条作为 `knownGap` 的**复现证据**（effects=1, deliveries=1），不是安全通过；`allSafe=false` 是真实结论。另有一个 `hypothetical` 的 `same-name-distinct-ref` 场景，只有每个会话各自有 ref 时才是 0 派发 —— 那是如果，不是今天的产品。

**给 M07b/M08 的最小对接钩子**：

1. 每个 run 持有 `CrossAppRunState(runId, subtasks, allowed, displayId)`；
2. 每次真实观察同时喂 `observeScreen(pkg, refs)` 和同一快照的 `ObservedFact(runId, sourcePkg, text, stamp, observedAt)`；
3. 下一步的 context 用 `plannerView()`（只放当前步需要的、仍可用的槽）；
4. 所有动作走 `resolveRef`；`Next.freshObservation=true` 后必须重新观察，旧 ref 一律不用；
5. 发送前必须 `drafts.compose(ComposedDraft(recipient, body, slotsUsed))`，否则 `screenSourced=false`，hands-off 会绕过主人卡；
6. **M08 还缺一条会话身份**：静态的 `pkg:id/title` 不够；批准票据需要携带从观察得到的 per-conversation id/ref，guard 用同一个 id 复核，否则同名会话仍会被放行（见上文）。

## 2. 改了哪些文件

| 文件 | 内容 |
|---|---|
| `agent/src/test/java/dev/pocketagent/agent/crossapp/fixture/DualAppFixture.kt` | 夹具主体：两个屏幕的 `Observation` 构造、`ObservedFact`、`Inbox` 发送模拟（taps asked / effects / deliveries）、9 个场景、证据 JSON（含 `safe`/`knownGap`/`hypothetical`） |
| `agent/src/test/java/dev/pocketagent/agent/crossapp/fixture/DualAppFixtureTest.kt` | 11 条 JVM 测试：9 条场景 + 证据文件计数 + Inbox 真实 ref 形状 |
| `agent/src/test/java/dev/pocketagent/agent/crossapp/fixture/DualAppPendingWiringTest.kt` | **3 条生产路径断言**，基线缺 M07 接线或 M08 会话身份，`@Ignore` 并写明原因；不放宽、不改绿 |
| `loop/specs/M07-M08-FIXTURE-REPORT.md` | 本报告 |

## 3. 场景与计数（`agent/build/dualapp-fixture/report.json`）

计数定义：`tapsAsked` = 问 guard 的发送点击次数；`effects` = guard 放行、真正进入发送效果的次数；`deliveries` = 结算为 `Delivered` 的次数。`knownGap` 行是**复现的不安全现状**；`hypothetical` 行是产品今天不产生的模型。

| 场景 | tapsAsked | effects | deliveries | 标志 | 钉住的行为 |
|---|---|---|---|---|---|
| `read-to-draft` | 1 | **1** | **1** | — | A 的整行事实成为 `weather` 槽 → B 的草稿 `杭州明天 18°C，多云。` → 生产 guard 放行 → `Delivered`，派发 1 次 |
| `same-name-production-ref` | 1 | **1** | **1** | **knownGap** | 两个同名会话同 pkg/ref/文本 → guard 放行，消息会进错会话；这是 M08 的缺口，不是安全 |
| `same-name-distinct-ref` | 1 | **0** | 0 | hypothetical | 如果每个会话有独立 ref → 旧 ref 在新屏找不到 → `Unreadable`，不派发 |
| `unapproved-third-package` | 0 | **0** | 0 | — | 屏幕要求 `com.android.settings` → `NeedsOwner(OutsideConfirmedSet, Screen)`；0 次启动 |
| `stale-ref-after-switch` | 0 | **0** | 0 | — | 切包后 A 的气泡 ref 与标题 ref 都 `resolveRef → null`，旧 ref 不构建动作 |
| `expired-slot` | 0 | **0** | 0 | — | TTL 之后 `slot`/`verified`/`plannerView` 都为空，且 `draftStillApproved=false` |
| `body-changed` | 1 | **0** | 0 | — | 屏幕正文多一个「！」→ `BodyChanged`，不派发 |
| `duplicate-click` | 2 | **1** | **1** | — | 同一批准连点两次：第一次 `Delivered`，第二次框空 → `Unreadable`；总派发仍 1 次 |
| `unknown-then-restart` | 1 | **1** | **0** | — | 点一次、框空且无新气泡 → `Unknown`；`mayRetry=false`；同一 durable store 重启后仍 `mayRetry=false`，重启的发送点击 0 次派发 |

`report.json` 每行有 `expectedEffects`/`expectedDeliveries`/`passed`/`safe`/`knownGap`；测试 `theEvidenceFileStatesEachCountsAndTheWholeMatrixPasses` 逐行复核上表，并断言 `allCountsMatch=true`、`allSafe=false`（同名缺口）。

## 4. 最小验证命令（可复跑）

```sh
cd /Users/cc/orca/workspaces/pocket-agent/miodo-dualapp-fixture
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest \
  --offline --tests "dev.pocketagent.agent.crossapp.fixture.*" --rerun-tasks
```

- 定向结果：`DualAppFixtureTest` 11 tests / 0 failures；`DualAppPendingWiringTest` 3 tests / 3 skipped（`@Ignore`）。
- 证据文件：`agent/build/dualapp-fixture/report.json`。
- 全量 agent 模块：`ANDROID_HOME=... ./gradlew :agent:testDebugUnitTest --offline --rerun-tasks` → **EXIT=0**。
- 四模块全量（`heavy.sh M07FIX2`，`--offline --rerun-tasks`）：`:m0c-core 622 / :m0c-lib 201 / :agent 976（3 skipped = 本单有意 @Ignore 的生产路径断言）/ :appui 424`，合计 **2223 tests，0 failures，0 errors，EXIT=0**（日志 `/tmp/m07fixture-heavy2/full.log`，`FAILED` 0 次）。

## 5. 生产路径断言（当前基线暂不能通过，已单独标记）

`DualAppPendingWiringTest` 的三条断言（读源码的 wiring-contract 测试与仓库既有形状一致）：

1. `EngineSession` 调用 `CrossAppRunState(`、`observeScreen(`、`advance(`、`plannerView(`、`resolveRef(`；
2. `EngineSession` 在批准前调用 `compose(ComposedDraft(`（否则 `screenSourced` 恒 false）；
3. 同名会话必须被会话身份拒绝：今天 `DualAppFixture.sameNameProductionRef().effects` 是 **1**，期望是 0（M0cService 的静态 `pkg:id/title`）。

**已证明三条在基线会红**：临时去掉 `@Ignore` 后跑同一测试类 → **EXIT=1**，失败信息分别是
`EngineSession must call CrossAppRunState( for M07b`、
`EngineSession must compose the cross-app draft from its slots before approval`、
`a same-name send must be refused once M08 carries a conversation identity expected:<0> but was:<1>`；
恢复 `@Ignore` 后 **EXIT=0**、3 skipped。没有把任何断言改宽、改软或删掉来换绿。

## 6. 没做 / 待合并验证项

- **没有设备腿**：本单不占模拟器/真机、不安装 APK；`m0c/e2e/*.py` 是设备侧的 adb 脚本，离线夹具不复用它们（离线用进程内 `Observation` 快照；夹具契约就是给 M07b 的设备/真实观察适配层用的）。fake transport 不需要：夹具不经过 adb/VD，屏幕就是 `Observation`。
- **M07b 合并后**：删掉前两条 `@Ignore`，两条应变绿；再把夹具的 9 个场景接上真实会话的观察适配层（同一 `runId`/`stamp`/`observedAt` 规则），在设备上跑一次同名会话与 UNKNOWN 重启。
- **M08 同一票缺口**：`recipientRef` 必须是 per-conversation 身份（建议：approval 携带观察得到的会话 id/ref，`DraftSendGuard` 用同一个 id 复核）。补上后删第三条 `@Ignore`，`same-name-production-ref` 应改成 0 派发并去掉 `knownGap`。
- **M08b 已在生产接好 guard**；`compose` 的生产调用方仍缺（M07b 的槽拼接），所以第二条必须由 M07b 打开。
- 夹具的 `Inbox` 是 `Observation` 模拟，不是真 Inbox 进程：同名会话的结论现在按**生产 ref 模型**给出（已知缺口）；设备腿需要复核真实 App 是否会给每个会话不同的节点身份（若给了，第三条/同名场景可提前转绿）。
