# VD-MB-S4 报告（W1）

工作区 `/tmp/pa-s4`，分支 `audit/vd-s4`，基线 **`fc76d1c`**（按主控更正 rebase，未停在 `5bae27d`）。**未 push**。

## 0. 验收

| 命令（cwd `/tmp/pa-s4`） | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :m0c-core:test :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks` | **BUILD SUCCESSFUL**：m0c-core **185** / agent **349** / appui **291**，0 失败 |
| 变异 | 4 跑，**3 红**（§4，第 4 个说明理由） |
| 模拟器 | **未做**（§6） |

## 1. Commit 列表（4 个）

| commit | 内容 |
|---|---|
| `1ca5163` | S4 通用循环：`LoopBudget`（12 回合/90 s/连续 3 次相同）、四个交回原因、`DisplayAgentLoop` 与三条 shadow-replay |
| `3f39419` | 提示词改成「选 App + 循环」，删掉「只能 M0 Inbox」与其自相矛盾的「照实填真实包名」 |
| `54c1540` | `AgentLogic.supportsPackage` 从 `pkg == "dev.pocketagent.m0target"` 改为「非空即可」；拦截职责归 blocklist |
| `8d129f9` | `StepEvent.applyTo` 写回 `Row.Task.steps`（`applyStep` 唯一写入点）+ `send(text, options)` 冻结运行方式 |

## 2. 循环（`agent/.../display/DisplayAgentLoop.kt`）

一轮 = observe → view（脱敏 + 本次观察专属 ref）→ 模型 → bind → submit → settle。

| 规格 | 实现 |
|---|---|
| 预算 12 回合 / 90 秒 | `LoopBudget`，每轮先查回合再查时钟；`LoopHandback.TURNS` / `TIME` |
| 连续 3 次相同观察 | 比较「前台窗口 + 可见标签」，**不比较 ref**（ref 每次新铸，会让每帧都像新的）；`LoopHandback.STRANDED` |
| 失败即交回 | `ENGINE` / `NO_VIEW` / `UNCERTAIN`（`ActionStatus.UNKNOWN` 绝不重试——可能已经点下去了） |
| StepEvent | 已知路线先 `Planned` 一次；每个**已验证**的动作 `Appended` 一次；广告/弹窗 `Inserted` 一次且不算路线步骤 |

三条 shadow-replay（`DisplayAgentLoopTest`，9 条用例）是这张卡的契约：

1. **stale ref** —— 模型读过 generation 1，答复到达时已是 generation 2 → 不提交；
2. **重复 ref** —— 两个元素共享 ref（ListView 复用 id）→ 两者都不发 ref，模型无法命名 → 不提交；
3. **按钮换标签** —— 模型思考期间 "Internet" 被系统改成 "Wi‑Fi" → 不提交，重读。

## 3. 接线

- `AgentSession.applyStep(event)`：**默认空实现**，否则 20+ 个测试 fake 与预览都要假装跑循环。`EngineSession` 是唯一真实写入点，规则全在 `StepEvent.applyTo`。
- `Row.Task` 在该行还不存在时由第一条 `Planned` 创建（循环先规划后动作）。
- `send(text, options: RunOptions)`：`frozenMode = options.resolveMode(preferredRunMode())`，**任务开始时解析一次**；再读偏好就是那个已知缺陷。`runModePreference` 是注入的函数（默认 `Auto`），这样 `:agent` 不依赖 appui 的 `RunModePref`；宿主传 `RunModePref::get` 即可。
- 提示词：`steps` 变成「打算先试的几步」，因为模型看不到屏幕。

## 4. 变异（4 跑，3 红）

| # | 变异 | 结果 |
|---|---|---|
| A | 去掉 stranded 检测 | **红** `threeIdenticalObservationsHandBackEarly` |
| B | 去掉回合预算 | **红** `theTurnBudgetHandsBackInsteadOfRunningForever` |
| C2 | **去掉模型调用之后的 stamp 复核** | **红** `aRefWhoseElementWasRelabelledIsNotSubmitted` —— 也就是「思考期间屏幕变了」这条真竞态 |
| C | 去掉模型调用**之前**的 stamp 复核 | **绿**。两次复核里，前一次只覆盖「拿到视图之后、提问之前」这一瞬间，而后一次在模型答复之后再比一次，已经包含同样的失效；把它删掉不改变任何可达路径。我保留它是因为它省掉一次无意义的模型调用（花钱），但它是优化，不是安全线——不为它编一个必然常绿的假测试。 |

## 5. 模拟器证据：**没有**，原因与后续

- 本工作区**不存在** `loop/tools/emu.sh`（`find loop -name emu.sh` 无结果），所以 spec 要求的 `sh loop/tools/emu.sh lease <port> <名字>` 执行不了。
- 主控规则是「同一时间最多一台模拟器，先 lease 再用」，`emulator-5564` 归 A。我不会绕过 lease 自己去开。
- 因此「打开设置看看连的是哪个 Wi-Fi」在主屏路径（Foreground）的**真机/模拟器联调没有做**，本轮交付的是 JVM 回放全绿。要跑通它需要：①主控把 `emu.sh` 放进工作区或指定等价的 lease 方式；②轮到我时用 `RunMode.Foreground` 启动一次任务，证据会落在 `loop/specs/vd-spike/`（与既有 spike 截图同目录）。这是一个**明确的未完成项**，不是"顺手做了"。

## 6. 未解决问题

1. **模拟器联调未做**（§5），需要 lease 通道。
2. **`EngineSession` 还没有真正驱动 `DisplayAgentLoop`**：循环本身、步进、预算、交回都已就位并有测试，但"send → 规划 → 起循环 → 把 `LoopResult` 变成回复"这一段仍需 S3 的 `DisplayObservationBackend`/`DisplayActionSubmitter` 生产实现（当前只有 `DisplayAgentStep` 的提交口）。S3 合入后是一次小的接线，我没有提前编一个假后端去凑绿。
3. `LoopBudget` 的 90 s 用注入的 `Clock`；`EngineSession` 里尚未把 `SystemClock.elapsedRealtime` 接进来（同上，随 S3 接）。
4. `Inserted` 目前只在"窗口不是任务 App"时触发（权限弹窗、评分卡）；真正的"广告"识别需要元素级启发式，属 S5 打磨，不在本轮。
