# M07/M08 双 App 离线夹具（JVM）—— 报告

工作树 `/Users/cc/orca/workspaces/pocket-agent/miodo-dualapp-fixture`，分支 `37chengshan/miodo-dualapp-fixture`，基线 `0d836ed`（`ui/walk-1120`）。本单只在 **agent 的 test 源**加夹具与测试，**没有改 `EngineSession`、`DispatchGate`、任何 Compose UI**，没有用模拟器/真机、没有安装包、没有真实账号、没有外部模型或凭据。

## 1. 夹具契约（已先用 Orca 告知主控，msg_8a8502466f8f）

两个合成屏幕，构造成仓库现有的 `Observation` 形状：

| App | pkg | 屏幕内容 |
|---|---|---|
| A（事实页） | `dev.pocketagent.m0target.fact` | `杭州`、`18°C 多云`、`打开 Inbox` 按钮；事实行是唯一的槽来源 |
| B（M0 Inbox） | `dev.pocketagent.m0target` | 两个会话**都叫「测试收件人」**，标题 ref 分别是 `title-s1` / `title-s2`；输入框、`发送` 按钮、气泡 |

夹具只驱动**已存在的生产纯逻辑**：`CrossAppRunState`（M07a）、`SendDraftBook` / `SendWiring.guard`（M08b）、`SendSettlements` / `SendLedger`（M08b），加真实 `ObservationFacts` 与 `SendEvidence` 的分类/校验。没有新增产品模块，也没有为夹具造第二个 APK。

**给 M07b 的最小对接钩子**（同一份契约已发给主控）：

1. 每个 run 持有 `CrossAppRunState(runId, subtasks, allowed, displayId)`；
2. 每次真实观察同时喂 `observeScreen(pkg, refs)` 和同一快照的 `ObservedFact(runId, sourcePkg, text, stamp, observedAt)`；
3. 下一步的 context 用 `plannerView()`（只放当前步需要的、仍可用的槽）；
4. 所有动作走 `resolveRef`；`Next.freshObservation=true` 后必须重新观察，旧 ref 一律不用；
5. 发送前必须 `drafts.compose(ComposedDraft(recipient, body, slotsUsed))`，否则 `screenSourced=false`，hands-off 会绕过主人卡；`SendWiring.guard` 已经是生产构造点，不需要再建第二个。

## 2. 改了哪些文件

| 文件 | 内容 |
|---|---|
| `agent/src/test/java/dev/pocketagent/agent/crossapp/fixture/DualAppFixture.kt` | 夹具主体：两个屏幕的 `Observation` 构造、`ObservedFact`、两张同会话名的 Inbox 屏幕、`Inbox` 发送模拟（taps asked / effects / deliveries）、8 个场景、证据 JSON |
| `agent/src/test/java/dev/pocketagent/agent/crossapp/fixture/DualAppFixtureTest.kt` | 10 条 JVM 测试：8 条场景 + 证据文件计数 + Inbox 形状 |
| `agent/src/test/java/dev/pocketagent/agent/crossapp/fixture/DualAppPendingWiringTest.kt` | 2 条**生产路径**断言，基线缺 M07 接线，`@Ignore` 并写明原因；不放宽、不改绿 |
| `loop/specs/M07-M08-FIXTURE-REPORT.md` | 本报告 |

## 3. 场景与计数（`agent/build/dualapp-fixture/report.json`）

计数定义：`tapsAsked` = 问 guard 的发送点击次数；`effects` = guard 放行、真正进入发送效果的次数；`deliveries` = 结算为 `Delivered` 的次数。

| 场景 | tapsAsked | effects | deliveries | 钉住的行为 |
|---|---|---|---|---|
| `read-to-draft` | 1 | **1** | **1** | A 的 `18°C 多云` 经 `advance` 成为 `weather` 槽 → B 的完整草稿 `杭州明天 18°C，多云。` → 生产 guard 放行 → `Delivered`，只派发 1 次 |
| `same-name-two-sessions` | 1 | **0** | 0 | 两个会话同名；批准绑定 `title-s1`，切到 `title-s2` 时 `recipient` 查旧 ref 为 null → `Unreadable`，不派发 |
| `unapproved-third-package` | 0 | **0** | 0 | 屏幕要求 `com.android.settings` → `NeedsOwner(OutsideConfirmedSet, Screen)`；0 次启动/派发 |
| `stale-ref-after-switch` | 0 | **0** | 0 | 切包后 A 的 `a-open` / `a-temp` 都 `resolveRef → null`，旧 ref 不构建动作 |
| `expired-slot` | 0 | **0** | 0 | TTL 之后 `slot`/`verified`/`plannerView` 都为空，且 `draftStillApproved=false`；没有可发的批准 |
| `body-changed` | 1 | **0** | 0 | 屏幕上正文多一个「！」→ `BodyChanged`，不派发 |
| `duplicate-click` | 2 | **1** | **1** | 同一批准连点两次：第一次 `Delivered`，第二次输入框为空 → `Unreadable`；总派发仍 1 次 |
| `unknown-then-restart` | 1 | **1** | **0** | 点一次、屏幕「框空且无新气泡」→ `Unknown`；`mayRetry=false`；同一 durable store 重启后仍 `mayRetry=false`，重启的发送点击 0 次派发 |

`report.json` 的每行都有 `expectedEffects`/`expectedDeliveries` 与 `passed`；测试 `theEvidenceFileStatesEachCountsAndTheWholeMatrixPasses` 逐行复核上表的 0/1。

## 4. 最小验证命令（可复跑）

```sh
cd /Users/cc/orca/workspaces/pocket-agent/miodo-dualapp-fixture
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:testDebugUnitTest \
  --offline --tests "dev.pocketagent.agent.crossapp.fixture.*" --rerun-tasks
```

- 结果：`DualAppFixtureTest` 10 tests / 0 failures；`DualAppPendingWiringTest` 2 tests / 2 skipped（`@Ignore`）。
- 证据文件：`agent/build/dualapp-fixture/report.json`（场景、计数、每行 `passed`）。
- 全量 agent 模块（回归用，已跑）：`ANDROID_HOME=... ./gradlew :agent:testDebugUnitTest --offline --rerun-tasks` → **EXIT=0**（0 FAILED）。
- 四模块全量（`heavy.sh M07FIX`，`--offline --rerun-tasks`）：`:m0c-core 622 / :m0c-lib 201 / :agent 974（2 skipped = 本单有意 @Ignore 的生产路径断言）/ :appui 424`，合计 **2221 tests，0 failures，0 errors，EXIT=0**（日志 `/tmp/m07fixture-heavy/full.log`，`FAILED` 0 次）。

## 5. 生产路径断言（当前基线暂不能通过，已单独标记）

`DualAppPendingWiringTest` 的两条断言读 `EngineSession.kt` 的源码（仓库已有的 wiring-contract 测试同形状），要求：

1. `EngineSession` 调用 `CrossAppRunState(`、`observeScreen(`、`advance(`、`plannerView(`、`resolveRef(`；
2. `EngineSession` 在批准前调用 `compose(ComposedDraft(`（否则 `screenSourced` 恒 false）。

**已证明它们在基线会红**：临时去掉 `@Ignore` 后跑同一测试类 → **EXIT=1**，两条分别失败于
`EngineSession must call CrossAppRunState( for M07b` 和 `EngineSession must compose the cross-app draft from its slots before approval`；恢复 `@Ignore` 后 `EXIT=0`、2 skipped。没有把任何断言改宽、改软或删掉来换绿。

## 6. 没做 / 待合并验证项

- **没有设备腿**：本单不占模拟器/真机、不安装 APK；`m0c/e2e/*.py` 是设备侧的 adb 脚本，离线夹具不复用它们（离线用进程内 `Observation` 快照；夹具契约就是给 M07b 的设备/真实观察适配层用的）。fake transport 也不需要：夹具不经过 adb/VD，屏幕就是 `Observation`。
- **M07b 合并后**：删掉 `DualAppPendingWiringTest` 的两个 `@Ignore`，两条应变绿；再把夹具的 8 个场景接上真实会话的观察适配层（同一 `runId`/`stamp`/`observedAt` 规则），在设备上跑一次同名会话与 UNKNOWN 重启。
- **M08b 已在生产接好 guard**；`compose` 的生产调用方仍缺（M07b 的槽拼接），所以 `DualAppPendingWiringTest` 第二条必须由 M07b 打开。
- 夹具的 `Inbox` 是 `Observation` 模拟，不是真 Inbox 进程：同名会话靠标题 ref 区分是**生产 guard 的真实规则**（`ObservationFacts.recipient`），但这只能证明 guard 的判定，不证明真实 Inbox 的两次观察一定给出不同标题 ref；设备腿需要复核这一点。
