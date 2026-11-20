# PORT-SYSTEM-INTENTS 报告（W5b）

分支 `port/system-intents`，基线 `t10/integrate 56275c5`。

## 1. 四个工具

`m0c-core/.../sysintent/SystemIntent.kt`：

| 工具 | 平台接口 | 说明 |
|---|---|---|
| set_alarm | `AlarmClock.ACTION_SET_ALARM` | `EXTRA_SKIP_UI=true`（**请求**静默，不假设） |
| set_timer | `AlarmClock.ACTION_SET_TIMER` | 同上；0 秒被拒 |
| add_calendar_event | `Intent.ACTION_INSERT` + `vnd.android.cursor.dir/event` | **打开日历自己的编辑页**，不是直写 provider |
| open_settings | `Settings.ACTION_*` | **白名单**八个页面，未知页面不映射 |

## 2. 审批判断（这是本轮最关键的取舍）

| 动作 | 判定 | 理由 |
|---|---|---|
| 闹钟 / 计时器 / 设置页 | `NONE` | 不离开手机，主人在对应 App 里能撤销 |
| 加日历 | `SYSTEM_CONFIRMS` | 见下 |
| 直写日历 provider | `NEVER`（本版不提供） | 没有任何东西会确认它 |

**加日历为什么不用再弹审批卡**：`ACTION_INSERT` 打开的日历编辑页**本身就是确认**——主人看见标题、时间和
地点，按下保存才会成真。在它前面再加一次胶囊，等于同一个动作问两次，而**第二次是人们会直接点过去的那个**。
这个判断写成一个函数 `SystemIntents.need()`，让闸门与规划器不可能各说各话。

反过来，`NEVER` 不是摆设：如果将来有人加一个直写日历的动作，`SensitivityRules` 会给它
`SensitivityReason.SYSTEM_UNCONFIRMED`（新增的、自己的原因，不是从点击词表借一个）——**拒绝，而不是请主人批准**，
因为「平台会悄悄做这件事」不是主人点一下就能改变的。

## 3. 动作在闸门里的形状

`ActionParams` 新增 `System(intent)`，`ActionKind` 新增 `SYSTEM_INTENT`。

**它是自己的 params 类型，不能建模成 tap**：intent 没有目标元素，把它当成某个控件上的点击是对「要求了什么」的
谎报，闸门随后会去判断一个并不存在的目标。设备层新增 `IntentPreparation`：`prepare` 直接 Ready（没有节点可解析、
也没有可能被换标的元素），`rebind` 原样通过，`commit` 时才真正 `startActivity`。

结果三分类对主人是不同的：`not_supported`（**没人接这个 intent** → 回退到操作界面）、`launch_failed`、
`completed`。日志只记 intent 的 action 与失败异常的**类名**，不记 extras —— extras 是主人的数据。

## 4. 「悄悄设好」怎么验证

Mika 的做法我保留并改了一处：闹钟能不能算成功，看系统自己报的「下一个闹钟」前后有没有变。

- **变了** → 成功（电话自己的报告动了，不是某个 App 自称成功）。
- **没变** → 我原本写成「看那个时刻是不是在过去」，然后测试告诉我这是错的：**两种情况从这里看完全一样**——
  可能是先前就有更早的闹钟（设置其实成功了），也可能是个过期的旧值（没成功）。所以正确答案是 **null（判不了）**，
  不是 false。猜错任何一边都更糟：一边让主人重设一个已经存在的闹钟，另一边告诉他成功了而其实没有。

## 5. 规划器

`ModelDisplayPlanner.TOOLS` 追加四个，解析里对畸形输入**回退到 `Wait`**：小时越界、0 秒计时器、缺标题或缺开始
时间、未知设置页——都是「不要做点什么」而不是「尽力猜一个」。`open_settings` 的未知页面直接不映射：白名单就是
全部保证。

工具白名单测试（`theOfferedToolsAreExactlyWhatTheLoopCanDoAndNoOpenApp`）按新增四项更新，理由写在测试里；
`open_app` 仍然禁止。

## 6. 测试（12 条，`SystemIntentTest`）

闹钟/计时器/设置页不需要审批；加日历是「系统确认」；闸门对普通 intent 返回 `NONE`（不是 sensitive）；
可验证性区分；下一个闹钟变了=成功；**没变一律判不了**（两个方向都写出理由）；读不到=未知不是失败；
设置页白名单是闭集且未知不映射；每个页面都有 wire 名且不重复；`SKIP_UI` 是请求而非假设；intent action 没有元素目标。

## 7. 验收

四模块 `--rerun-tasks`，真实退出码 **EXIT=0**：**1675 tests / 0 failures**
（m0c-core 484、m0c-lib 147、agent 704、appui 340）。本轮新增 12 条。

## 8. 没做 / 需要主控知道

1. **非 VD 规划路径（`AgentPlan`）直接给 intent 计划**没有做。`AgentPlan` 的形状是
   `title/app/pkg/to/body/steps`，塞进一个 intent 要么改它的契约、要么加一个可选字段，而它现在正被别的分支
   用着。**这一轮的 intent 只从循环工具进入**（`DisplayTool.SystemAction`），规划器仍然选 App。若要在规划阶段
   就给出「设个 7:30 的闹钟」而不开 App，需要给 `AgentPlan` 加一个 `intent` 可选字段——那是一次契约变更，
   交给你定。
2. **设备侧未验证**（不碰 5560）：`buildIntent` 的每个 action 常量按 Android 文档写，但「模拟器上没有闹钟 App
   时 `not_supported` 长什么样」需要一次真机跑。
3. **`alarmLanded` 目前没有调用方**：它是判定规则，接进 `DeviceBackends.commitIntent` 之后需要一个「读系统下一个
   闹钟」的端口，那个端口属于观察层旁边的东西，A 在改那片。
