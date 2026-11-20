# PORT-ACTION-EFFECT 报告（W1b + flake）

分支 `port/action-effect`，基线 `t10/integrate efd7b79`。

## 0. 偶发修复（单独 commit `fcd05d9`）

`DeleteRaceGateTest.theItemItselfStillDeletes` 的根因是**固定 900 ms 等待**：断言在菜单退场动画和删除任务
跑完之前就读了 storage。改成轮询 storage 的尺寸（同时推进 compose 的虚拟帧时钟，否则只 sleep 会空转），
断言没有被放宽 —— 真没删仍然会红，只是不再因为机器慢 100 ms 而红。

**连跑中发现同型的第二、第三个偶发**，都在 `RealCallControllerTest`，成因完全一样：`awaitUi` 等待的是
**一个瞬时**状态（`Confirm`、`Verifying`），而返回之后**又读了一次** `state.value` —— 那是更晚的第二个快照，
控制器已经走过那个状态。两处都把断言搬进 wait 的 predicate 里，同一时刻取状态与它的伴随事实。

这三处合起来是同一个教训：**等待本身不是同步点**，只有「等待时读到的那个值」才是。所以我先只改了
`DeleteRaceGateTest` 就跑 5 次，第 4 次换了个测试红；改完第二个又跑，第 5 次红了第三个。逐个修完再跑才算数。

## 1. 动作效果判定（Mika ActionEffect，Apache-2.0）

`m0c-core/.../engine/ActionEffect.kt`：把「动作前后界面状态的结构差异」做成纯函数。

- 元素按**内容**对齐（role + label + resourceId），绝不按序号 —— 两次读屏的编号不通用，按序号比会把每一项都
  算成变了。
- 四类计数分开：`added / removed / moved / edited / toggled`，外加 `focusMoved`。只是挪了位置的算 `moved`，
  不是 removed+added（否则一次滚动会被报成翻天覆地）。
- `major` 同时看**绝对数**和**占比**（≥3 且 ≥10%）：五个元素变三个是换页面，两百项里变三个是某一行在动。
- 判词：`done / small_change / no_effect / place_changed`（Mika 的 wire 名）。
- **读不到 ≠ 没效果**：任一侧读失败一律 `small_change`，因为「没效果」会叫模型重试一个可能已经生效的动作。
- `feedback()` 输出 `effect.*` 一行给下一轮，`no_effect` 明确写「别原样再来」。

一处自查：我第一版 `judge` 里两个分支返回同一个值（都 return `SmallChange`），是**不可能影响结果的判断**。
已合并，并在注释里写明为什么 `loading` 只该影响「完全没变」那一支。

## 2. 点击兜底（Mika ClickFallback）

`ClickFallback.mayFallback` / `pickTarget`：

- **敏感动作不兜底**。判定用 `RiskLabels` —— 就是审批门用的那张表。两张不同的「是否敏感」词表是等第一次
  分歧就出 bug 的设计。
- 无标签的自绘图标靠 `resourceId` 兜（`btn_send`、`pay_now`）。
- 坐标反查目标时取**面积最小**且不超过屏 35%/高 50% 的可点节点：整屏 wrapper 会把重试变成「导航走」。

## 3. 打字与发送核对（Poki，AGPL，Swift→Kotlin）

`TextLanded` 扩三规则（`afterFailure`）：

| 读回 | 结论 |
|---|---|
| 全在 | `AlreadyThere` —— 算打好了，再打一次就重了 |
| 空（占位符不算文字） | `RetryOnce` —— 没有任何东西会被加倍 |
| 其它（别人的字、打了一半、读不到） | `DoNotRetype` —— **绝不重打** |

`afterSend`：输入框空了 = 消息离开了 composer；还握着同一段字 = 回车没发出去；握着别的字 = 清空后另起了草稿，
也算离开。**不声称「送达」** —— 失败的和在途的在树里长得一样，没有任何 App 被核实过区分标记。

## 4. scroll_to / wait_until（Poki Actions.swift）

`ScreenSearch`：读-决定-动，不是「读一次然后猛滑」。

- `scroll_to`：先看**已经读到**的这一屏；没有才滑。滑到**同一屏两次**就停（列表到底了，再滑二十次也是同一件事），
  另有滑动预算上限。
- `wait_until`：`gone=true` 时「本来就没有」算立即满足（主人要的是「等到它消失」，屏幕上没有就是消失了）。
  超时原因单列 `TIMED_OUT`，不复用 `OUT_OF_SWIPES`（那会说「滑完了」，但一次都没滑）。
- 两者都进了 `ModelDisplayPlanner.TOOLS`；`scroll_to` 在 step 里**真的提交一次滚动**（挂到列表项上，过同一个
  gate），而不是只返回 Refresh —— 只 refresh 等于原地空转，是个假实现。

## 5. 测试

`ActionEffectTest`（14）：够多的变化=done；同一屏=no_effect；一行变=small_change；加载中不是没效果；
换地方压过一切；读不到不是没效果；焦点移动算变化；挪位只算一次不算两次；feedback 文案；
敏感词表就是审批门那张；无标签靠 id；最小目标；没有合适目标时不给坐标。

`TypingEffectTest`（14）：三条打字规则；发送核对四种情形；读不到不算已发送；scroll_to 不滑也能找到、
只在读之后滑、到底就停、超预算停、读不到不盲滑；wait_until 立即满足/继续读/超时；settled 需要两次相同。

`ModelDisplayPlannerTest` 的**工具白名单**按新工具更新（那条测试本来就在守护「只提供循环真能做的工具」，
加工具是有意的契约变更，`open_app` 仍然禁止）。

## 6. 验收

- **appui 全量 `--rerun-tasks` 连跑 5 次：5/5 exit=0**（三处偶发逐个修完后才算数）。
- 四模块 `--rerun-tasks`，真实退出码 **EXIT=0**：**1226 tests / 0 failures**
  （m0c-core 247、m0c-lib 85、agent 581、appui 313）。本轮新增 28 条。

约束核对：未改 Compose 页面/布局；未碰 `DisplayObservationBackendImpl` / `DisplayPlanningView`；
`ModelDisplayPlanner` 只加了两个 ToolSpec 与解析分支（提示词正文未动，留给主控解冲突）；
未调用真实模型；未使用 5560。Poki 与 Mika 的来源已在文件头与根 `NOTICE` 写明。

## 7. 没做 / 需要主控知道

1. **效果判定尚未接到循环的下一轮**：`ActionEffect` / `feedback()` 是判定与文案，把 `effect.*` 真正塞进给
   模型的下一轮需要改 `DisplayAgentLoop` 的观察与反馈通道，而 A 正在改观察层。这是「接线」不是「实现」，
   判定本身有 14 条测试。
2. **`wait_until` 的 `settled` 分支没有接**：`ScreenSearch.settled` 有测试，但工具参数里只暴露了
   `text` / `gone` / `timeout_ms`。原因同上：要「等静止」得连续读两屏，那是循环的事。
3. **`scroll_to` 的预算跨轮计数**在本层没有持久化：step 每轮独立，滑了几次由循环记。当前实现每轮滑一次、
   读到目标就停；预算上限 `maxSwipes` 由模型参数给出但没有跨轮账本。
