# a16：续跑/段/发送段与首轮 DisplayRun 的参数对照

分支 `fix/vd-frames-1123`（已合 int `b2a95678`）。不碰 appui/5560/真机；未找密钥。

## 参数 × 四条构造点

图例：**✓ 传了**、**→ 本次接上**、**— 不该传（理由）**。首轮在 `EngineSession.kt:2671`，主屏续跑 `:3306`
（实际行号随改动移动），发送段 `runCrossAppSend`，跨 app 段 `runCrossAppSubtask`。

| 参数 | 首轮 | 主屏续跑 | 跨 app 段 | 发送段 |
|---|---|---|---|---|
| engine / planner / displayId / packageName / appName / runId / clock / emit | ✓ | ✓ | ✓ | ✓ |
| budget | ✓ | ✓（remaining） | ✓（meter 剩余） | ✓（meter 剩余） |
| budgetMeter | ✓ | → | ✓ | ✓ |
| observer | ✓ | ✓ | ✓ | ✓ |
| waitForOwner | ✓ | ✓ | ✓ | ✓ |
| actionIdPrefix | ✓（默认 "vd"） | ✓ "vd2" | ✓ "vd-sN" | ✓ "vd-send" |
| neverAdopted | ✓ | ✓ | ✓ | ✓ |
| afterAnswer | ✓ | ✓ | ✓ | — 发送段不等待主人回答后续跑 |
| listTasks / moveTask | ✓ | — 在主人屏，无处可逃 | — 同左 | — 同左 |
| handedOver | ✓ | ✓ | → | → |
| takePendingOpen | ✓ | → | → | — 发送段只点一次 send，不该追随换 app |
| rebuildEngineFor | ✓ | → | → | — 同上 |
| installAllowed | ✓ | → | → | → |
| textFallback | ✓ | → | → | → |
| vision / visionBound / visionLease | ✓ | → | → | → |
| deviceGate | ✓ | → | → | → |
| onAction | ✓ | → | → | ✓（坐标环） |
| displayExists | ✓ | ✓ | ✓ | → |
| sendOutcome | ✓ | ✓ | — 段不结算发送（发送段才结算） | ✓ |

表里“→”九处全部接上。首轮的 `visionBudget`/`actionIdPrefix` 用默认值（`Budget()` 与 "vd"），与既有行为一致。

## 为什么会有这个洞

首轮是手写的一整块；续跑、段、发送段各自只抄了当时用到的子集。于是：

- **自绘 app**（无可访问性树）在首轮能读，在续跑/段/发送段直接停（没有 `textFallback`/`vision`）；
- **锁屏**在首轮被 `deviceGate` 拦住，在其它段会被直接操作；
- **`open_app`** 在首轮能换引擎跟随，在段里只能启动、然后继续用旧引擎的 `targetPackage` 派发。

## 工厂

`EngineSession.displayLayerFor(displayId, leaseId, care, clock)` 返回 `DisplayLayer`：

| 字段 | 内容 |
|---|---|
| `fallback` | `textFallbackFor(displayId)`，两个路由（文本/vision）**共用一个实例**，`lastOutcome`/`lastFacts` 不会各说一套 |
| `vision` | `visionFor(clock)` |
| `visionBound` | 用同一个 fallback 的 `bound(...)`，`leaseId` 为空时如实传空（主屏没有 helper 路由） |
| `visionLease` | `{ leaseId }` |
| `deviceGate` | `care.gate`（CPU 锁不在工厂里：`begin()`/`close()` 是 run 级的，第二次会重复抢同一把锁） |

**主屏续跑**：`leaseId = null`，静帧走 `captureScreenFrame(MAIN_DISPLAY_ID)` 的无障碍截图路径（既有），
没有 helper 路由就没有，工厂不假装有。

## 段内 open_app

- 只许 approved 集合：`openAppDuringRun`（b17 item 2，既有）。
- 换 app 后段的目标包跟着换：段的 `DisplayRun` 现在接 `rebuildEngineFor` + `takePendingOpen`，loop 在确认新包
  在前之后换引擎、采纳新包（`DisplayAgentLoop:826-900`）。
- 段结束后下一段按前台判断：`StagedCrossAppRun` 已按 `adopted` 证据接受我们换的 app（b17 item 9，既有）。

## 测试

`DisplayRunWiringTest`（源级，7 条；该类本就是这个用途，注释里写明“四条构造在一个私有函数里，单测够不到”）：

| 测试 | 断言 |
|---|---|
| `everyConstructionCanReadAPictureWhenTheTreeCannot` | 四条都有 `textFallback`/`vision`/`visionBound`/`visionLease` |
| `everyConstructionRefusesActionsOnALockedPhone` | 四条都有 `deviceGate` |
| `everyConstructionCanFollowTheModelIntoAnotherApp` | 三条追随段都有 `takePendingOpen` + `rebuildEngineFor`；发送段按 `actionIdPrefix = "vd-send"` 排除并写明理由 |
| `everyConstructionPhotographsOnlyTheRunsWindows` | 四条都有 `installAllowed` |
| `everyLaterSegmentBuildsItsSeamsFromTheOneFactory` | 三条后续段都用工厂；全文恰有 3 处 `displayLayerFor(displayId` 调用 |

变异（都变红）：

| 变异 | 红在哪 |
|---|---|
| 续跑再丢 fallback/vision/deviceGate | `everyConstructionCanReadAPictureWhenTheTreeCannot` + `everyConstructionRefusesActionsOnALockedPhone` |
| 段丢 `installAllowed` | `everyConstructionPhotographsOnlyTheRunsWindows` |
| 续跑丢 `rebuildEngineFor` | `everyConstructionCanFollowTheModelIntoAnotherApp` |

四模块全绿：`m0c-core 711 / m0c-lib 332 / agent 1504（1 skip）/ appui 482`，0 fail。

**工厂没有单独的行为单测**：它只能由真 `EngineSession` 调用，而那个类要 Android `Context`；本仓库不对 Session 做
instrumentation，`FakeAgentSession` 是另一套接口。工厂的每个字段都被上面四条源级断言覆盖，且它们各自有变异证明会红。

## 没做

- 未改 appui、未跑真机。
- `sendOutcome` 在跨 app 段仍为空：段不结算发送，结算属于 `runCrossAppSend`（按设计，未改）。
