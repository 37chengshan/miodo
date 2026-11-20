# 中途 NO_VIEW 根因（vd/midrun-noview）

基线上游 `a291a61`（含 `a4dcf61`）。两个提交：`e90226f`（NO_VIEW）、`1434f48`（appui flake）。

## 1 根因：三种状态被压成一种

设备复现（5560，replay：`tap:Network → tap:Internet → done`），logcat 关键行：

```
vd-observe display=32 chosen=com.android.settings/1193 elements=50   ← 旧页，完全可读
vd-observe display=32 empty after 8000ms; not observable known=0:[…],32:[w1195=-/1] capture=w1195=no_root
```

`w1195` 是切页后的新窗口：`AccessibilityWindowInfo.root` 返回 **null**，且 24 秒不恢复。
同期 `dumpsys window windows` 对该窗口显示：

```
mViewVisibility=0x0  mHaveSurface=true  isReadyForDisplay()=true  isOnScreen=true
```

**页面完全绘制了，是无障碍服务没有把新窗口的 root 交给我们。**

而 `captureFrom` 里是 `window.root ?: continue` —— 静默丢弃，于是「窗口在但 root 未就绪」与
「这个 display 上没有窗口」得到同一个空结果，调用方无法区分，只能报「读不到屏幕」。

第二条线索来自主控的日志：`chosen=…/770 elements=3` —— 页面读到了 3 个节点，但
`DisplayPlanningView.from` 仍返回 null（没有可操作节点），旧规则把它算作一次「盲读」。

所以是**三种状态被压成一种**：

| 真实状态 | 旧行为 |
|---|---|
| 没有该 app 的窗口（真读不到） | 盲读 |
| 窗口在、root 拿不到（服务侧问题） | 盲读（且无日志） |
| 窗口在、元素在、但无可操作节点（加载中） | 盲读 |

## 2 修法

### 2.1 把「加载中」与「读不到」分开（可修的部分）

- `DisplayPlanningView.from` 现在给出 `Refusal`：`NO_SCREEN` / `NOTHING_ACTIONABLE`。
- loop 只对 `NO_SCREEN` 花盲读预算；`NOTHING_ACTIONABLE` 用自己的 `EMPTY_PAGE_MS = 12_000`
  （与冷启动同量级——从主人视角，「页面没出现」和「页面出现但还空」是同一种等待）。
- 加载中的读**不再计入**「屏幕不再变化」（`STRANDED`）：看起来一样正是加载的样子。
- 两个预算都有读数上限兜底（注入时钟不前进时不能死循环——这次真的踩到了，`DisplayAgentLoopTest`
  在预算改成时间后就挂住）。

### 2.2 空捕获要重试而不是放弃

`DisplayObservationBackendImpl` 原来 `if (captured.isEmpty()) break` 立刻放弃等待；display 正在重建
窗口集时那一次空读就结束了观察。现在空捕获与「顶层窗口无元素」一样重试到 deadline。

### 2.3 诊断日志（任务要求，以后好查）

```
planning-view refused=<rule> kind=<NO_SCREEN|NOTHING_ACTIONABLE> window=<pkg>/<id>
    elements=<n> inWindow=<n> visible=<n> roles={…}
vd-observe display=<id> empty after <ms>ms; not observable known=<每屏窗口清单> capture=<跳过原因>
```

`from` 在 `agent` 模块（纯 JVM，`Log` 会抛 "not mocked"），所以走一个 `logger` 注入点，由
`EngineSession` 接到 logcat。

## 3 未达成的验收项

**「在 5560 上用 replay 走到 Internet 页后能继续读到 Wi-Fi 列表」没有达成。**

证据：上面的 `capture=w1195=no_root` 在修复后**仍然出现**，且 `dumpsys` 同时证明窗口
`isReadyForDisplay=true`。这不是 App 侧能改变的行为：`windowsOnAllDisplays` 给的
`AccessibilityWindowInfo` 对该窗口 root 为 null，App 没有任何 API 能要求平台重新绑定。

已排除的方向（都在 5560 上实测）：

| 尝试 | 结果 |
|---|---|
| 等更久（4 × 8 秒） | 仍 no_root |
| 加 `flagIncludeNotImportantViews` | 首页元素 30 → 50（改进），no_root 依旧 |
| 空捕获重试（本次改） | 空捕获不再即时放弃，但该窗口本身始终无 root |
| 重启无障碍服务 | 服务实例不变，仍 no_root |
| 窗口切换后输入一次 | display 已随任务结束，未能测到 |

**结论**：`root == null` 是平台侧（无障碍服务对虚拟屏上新建窗口的内容连接），不是「页面没渲染」，
也不是我们读到了缓存。需要主控决定下一步：换 API（例如 helper 侧截图 + OCR，或改成在同一个 Activity
内不新建窗口的导航方式），或把它作为已知平台限制记录。

## 4 测试

`LoadingPageTest`（5 条，假时钟）：

| 测试 | 断言 |
|---|---|
| `theRefusalSaysWhichFailureItIs` | 三种状态的 refusal 值 |
| `aPageStillLoadingIsNotReportedAsUnreadable` | 40 次空页读（20 s）后列表到达 → 仍能完成，不 NO_VIEW |
| `aLoadingPageIsNotDeclaredStranded` | 10 s 加载不被判 STRANDED |
| `aPageThatNeverGainsANodeIsStillHandedBack` | 永远没有可操作节点 → 仍以 NO_VIEW 结束（预算不是无限等） |
| `anEmptyPageGetsLongerThanTheBlindAllowance` | 两个预算的大小关系 |

变异：`NOTHING_ACTIONABLE → NO_SCREEN` → **caught**（这是原 bug 的形状）。

`BlindBudgetTest` 调整：`blank()` 改为「无窗口」，因为「窗口在但空」现在语义上属于加载中。

## 5 appui flake（主控划入范围）

`VoiceBarFixGateTest.abandoningEndsTheTakeAndReleasesTheLease`：`expected null, but was
Recording(elapsedMs=0, level=0.3)`。

根因：collector 先判 `take === t`、再调 `report`，`abandon` 在两步之间清掉 take 并发布 `null`，
collector 随后把 `Recording` 覆盖回去。

修法：`take`/`last` 改 `@Volatile`，所有 take 转换进同一把锁，`report(null)` 合成一步并拒绝为
已失效 take 发布非 null phase。

**失败率对比**（每次 `--rerun-tasks` 全量 appui）：改前 3/6 失败，加 volatile 后 1/6，
加锁后 **0/6**。

`RealCallControllerTest.aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt` 同族：确认卡在
会话仍 `Speaking` 时就被发布（提示还没交给说话器）。改为只在 `AwaitingConfirm`（提示播完）出卡。

## 6 验收

四模块 `--rerun-tasks`，直接读退出码（未 `| tail`）：**exit=0**。
appui 全量连跑 6 次：**6/6 exit=0**。
