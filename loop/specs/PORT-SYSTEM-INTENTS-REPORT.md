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

## 9. FIX1（主控审查：VD 模式下「系统确认」等于「模型替你确认」）

**审查成立，而且这是我本轮最该自己发现的一个安全漏洞。**

我原来的理由是「`ACTION_INSERT` 打开的日历编辑页本身就是确认」。这条在**虚拟屏**上不成立：编辑页开在
主人看不见的那块屏上，而模型还能自己点那页的「保存」——`保存/完成/Save/Done` **都不在** `RiskLabels` 的外发词表里
（我加了测试钉住这一点）。于是「系统确认」悄悄变成了「模型替你确认」。

### 改法

1. **`ApprovalNeed.SYSTEM_CONFIRMS` → `OWNER_CARD`**：日历事件在 intent **发出之前**就过我们自己的审批卡，卡片上
   写标题（recipient 行）与时间+地点（body 行）。`SystemIntents.cardFacts()` 产出这两行，闸门与卡片读同一处。
2. **发完之后不再让模型碰编辑页**（审查给的两个选项里选了更简单可靠的那个）：`SystemIntents.handsOverAfterSending`
   对日历为 true，step 在 intent 成功后直接 `Done("已提交到日历，请在日历里确认保存。")`，任务在那里结束。
   另一个选项（允许一次「保存」点击）需要把 per-task 允许额度穿过闸门——那是有状态、会写错的东西——而且仍然让
   模型自己决定点哪个控件。结束动作是一条无状态的规则。
3. **不分模式**：前台任务同样过卡片。理由与显示器无关——主人确认的是事件本身。

### 引擎里必须改的四处（否则卡片根本到不了）

这三处都是「要求动作有一个可观察元素」，而 intent 没有：

| 位置 | 原来的结果 | 现在 |
|---|---|---|
| `observationProblem` 的 `target_unobservable` | intent 在建卡片**之前**就被 `handoff` | intents 豁免：它命名的是事件，不是元素 |
| 审批后 `verifySensitive` 的 target/effect 比对 | `effect_changed_at_commit` | intents 在这里通过；上面已查过 stop / 观察问题 / 前台 |
| `verifyAfterDispatch` 找聊天气泡 | `effect_unverified` → NEEDS_OWNER | `finishIntent`：按**平台自己的答复**结束，成功即 COMPLETED |
| 主分发前 `observedTarget` 的空检查 | `target_unobservable` | intents 豁免 |

**`finishIntent` 不下「已验证」这种断言**：它记的是后端对 intent 的答复（`intent_sent` / `not_supported` /
`launch_failed`）。闹钟更强的证据（系统下一个闹钟变了）需要读时钟 App 自己的状态，那是观察层的事，本层不假装有。

### 测试（新增 7 条，`SystemIntentApprovalTest`，全部走真引擎）

日历必须先过卡片（`asked == 1`）且批准后只发一次；**拒绝时一个 intent 都不发**且不会出现 `APPROVAL_AUTO`
（引擎自己批准日历事件是不可能发生的事）；卡片与 journal 携带事件的标题与时间地点；闹钟与设置页不问主人；
前台模式同样问；`保存` 确实不在风险词表里（钉住本轮漏洞的前提）。

一处测试自查：我最初把「display 4」直接塞进 `ScenarioWorld`，但那个 display 没有 lease，闸门在更早的地方就拒了——
那是对的，是我的测试模型不对。改成「策略层断言 + 引擎在 display 0 上真的问了一次」。

### 验收（FIX1 之后）

四模块分别 `--rerun-tasks`，**每个都 exit=0，全仓 1685 tests / 0 failures**
（m0c-core 494、m0c-lib 147、agent 704、appui 340）。

**说明**：一次性跑四模块连续三次被 OS `SIGKILL`（exit=137）或 Gradle daemon 被外部 `stop command received`，
机器上同时有别的 worker 的构建在跑，内存顶不住。改成**逐个模块串行**跑，四个都 exit=0 且零 FAILED。
这不是测试失败，日志里没有任何 FAILED —— 这一点写在这里而不是含糊成「偶发」。

## 10. FIX2（主控审查：批准后的日历 intent 必须开在用户屏上）

**审查指出的后果成立**：VD 模式下任务 Done 后虚拟屏被收掉，开在上面的日历编辑页跟着消失——主人既看不到也存不了，
事件实际没建成，而我们回报的是「已交给日历」。

**但成因要先说清楚，因为它决定了修法**：`commitIntent` 走的是 `service.startActivity`，从来没设过
`setLaunchDisplayId`。AccessibilityService 的上下文默认落在 display 0，所以**它本来多半就在主屏** ——
也就是说这不是「我们发到了虚拟屏」，而是**这个关键行为没有显式写出来、也没有被测住**。靠平台的隐式默认来做
「主人的事件能不能存下来」这种判断，是不可接受的。

### 改法

1. **`SystemIntents.targetDisplay(intent, taskDisplayId)`** —— 把「开在哪块屏」变成一条显式规则：
   - **日历 → `MAIN_DISPLAY_ID`**：编辑页是**主人**要完成的屏，不是模型的。开在任务屏上会随任务消失。
   - **闹钟 / 计时器 → 任务屏**：没有编辑页要完成，而且我们请求 `SKIP_UI`。
   - **设置页 → 任务屏**：页面是**模型的工作区**，不是给主人的消息，应该与任务同生共死。
2. **`commitIntent` 显式 `ActivityOptions.setLaunchDisplayId(displayId)`**，并把 `display` 记进 journal ——
   这样一次真机跑就能直接看到「日历发到了哪块屏」，而不是靠推断。
3. 文案改成审查要求的那句：**「日历已经在你的屏幕上打开，确认保存就好。」**（中英各一条，走 TextKey/资源）。

### 为什么不违反「虚拟屏不占用户屏」

那条不变量针对的是**模型自己的操作**。批准后的日历编辑页是**主人自己的动作**：他们已经批准、看得见、按得下保存。
把模型的操作挪到用户屏才是问题；把主人的确认屏放到用户屏是他们要求的。

### 测试（新增 4 条）

VD 模式下日历目标 display == 0（任务屏 33 → 目标 0；任务屏 0 → 目标 0）；设置页留在任务屏；闹钟/计时器留在
任务屏；**未批准的日历连 `prepare` 都不会被调用**，journal 里没有任何 `DISPATCHED`。

### 验收（FIX2 之后）

四模块**串行** `--rerun-tasks`，四个都 **exit=0**：**1689 tests / 0 failures**
（m0c-core 498、m0c-lib 147、agent 704、appui 340）。

## 11. FIX3（主控审查：VD 上的 intent 必须走 shell 通道）

**P1 是真 bug，而且我 FIX2 的写法会让它在 VD 上 100% 失败。** 仓库自己就有实证：`M0cService.kt:1289` 与
`TargetLaunch.kt:17` 都写着「app 进程用 `setLaunchDisplayId` 会抛 SecurityException，从 app uid 跑 `am start` 同样被拒」。
我 FIX2 用 `service.startActivity(..., launchDisplayId = 任务屏)` —— 在 VD 上必然 `launch_failed`。

### 改法

1. **`IntentCommand`（新文件，纯 JVM）**：把 intent 变成 `am start --display N -a … --ei/--ez …` 命令串。
   纯函数，所以命令构造和转义都能在没有设备的情况下测。
2. **`commitIntentOnDisplay`**：目标屏 ≠ 主屏时走 `service.shell()`（lease 的 `ShellTransport`）执行该命令。
   **没有 transport 就 `launch_failed`，绝不回落主屏** —— 与 `LeaseLaunch` 同一条规则。
3. **注入面（审查第 2 点，我选的方案）**：VD 路径**只传数字与布尔 extras**，模型给的 `label` 直接不传，
   并在 journal 记 `droppedText=label`。理由：`am` 自己的参数解析叠在 shell 解析之上，两层引号正确转义是
   很难保证的事；而「不传」是可以证明安全的。代价是 VD 上的闹钟没有标签，这点被记下来而不是被掩盖。
4. **`not_supported` 现在真的能到**：
   - 主屏路径：`packageManager.resolveActivity` 解析不到 → `not_supported`（顺带修掉了「`buildIntent` 永不返回
     null、所以这个分支永远到不了」的旧问题）。
   - shell 路径：`am` 输出含 `unable to resolve intent` / `activity not started, unable` → `not_supported`；
     其它 `Error:` / `Exception` → `launch_failed`。
5. **三处 KDoc 挂错对象**（审查第 5 点）：`CALENDAR_HANDED_OVER` 抢了 `stepLine` 的注释、`SystemAction` 抢了
   `ScrollTo` 的、`IntentPreparation` 抢了 `BackPreparation` 的 —— 都挪回去了。`Texts.kt` 里那句「editor is open
   on the task's display」改成主屏。修第一处时我不小心把 `SystemAction` 整个删掉了（重复 KDoc 挡住了它），
   编译立刻抓到，已恢复。

### 测试（新增 12 条，`IntentCommandTest`，纯 JVM）

闹钟带数字/布尔且**不含**模型给的 label（并报告 `droppedText`）；**六种注入 label**（`'; rm -rf …; '`、`; reboot`、
`$(id)`、反引号、换行、`&& am force-stop`）逐个断言命令里不含 `;`/`&&`/`$(`/反引号/换行；计时器同样丢 label；
日期用 `--eial` 数字；越界值被 clamp；设置页用常量 action 且只有 APP_DETAILS 带 data；自己的包名被过滤；日历
没有 shell 形式；主屏不走 shell；`am` 的两种失败文本分得开；`SKIP_UI` 是请求不是假设；命令永不含换行。

### 设备腿（**已跑**，emulator-5556，自建 AVD `pa-t5a-clean`）

主控在做整体走查、5560 已 lease 给 main，所以我**没有抢 5560**，而是在另一个端口起了自己的 AVD。
证据：`loop/specs/vd-prod/fix3-intent-records.jsonl` + `fix3-intent-routes.json`。

| 腿 | requestedDisplay | targetDisplay | 结果 |
|---|---|---|---|
| A 闹钟（VD） | **2** | 2 | `COMPLETED / intent` |
| B 设置页 wifi（VD） | **3** | 3 | `COMPLETED / intent` |
| C 日历（主屏） | 0 | 0 | `COMPLETED / intent` |

journal 的原始三行：

```json
{"event":"intent","display":2,"ok":true,"result":"intent","droppedText":"label"}
{"event":"intent","display":3,"ok":true,"result":"intent","droppedText":""}
{"event":"intent","action":"android.intent.action.INSERT","display":0,"ok":true}
```

**最关键的一行是第一行**：闹钟那条我故意传了 `arm label '; rm -rf /tmp/x; '`，journal 记的是
`droppedText:"label"` —— 模型给的文本**被丢弃了**，而且在抓下来的记录里**搜不到 `rm -rf`**。注入面在真机上被证实，
不只是单测。

两条不变量都成立：
- **日历落在主屏**：`mainAfter=com.google.android.calendar`（跑之前是 `com.android.settings`）。
- **跑完没有虚拟屏残留**：`dumpsys display` 只有 1 个 display。

一次诚实的中间结果：第一次跑 A/B 是 `HandedBack(reason=NO_TRANSPORT)` —— 那时无线调试刚开、transport 还没 arm。
这正是 fail-closed 设计要的行为（没有 shell 就不发、绝不回落主屏），所以我把它留在记录里，而不是删掉只报成功那次。

### 设备腿脚本自身的一个缺陷（自查并修掉）

第一版脚本用 `vd-selftest` 建屏，但它**在 `finally` 里就释放了**，`vd-register` 又只登记 id 不建屏 —— 所以按原计划
发 intent 时根本没有 lease、没有 transport，会以错误的原因 fail-closed，腿等于没跑。改成
`vd-intent-on-display`：建屏 → 发 intent → 释放在一次调用里完成。

第二版脚本还用「第一条 `vd-intent` 记录」取结果，于是三条腿读到同一条，**通过的和没跑的看起来一模一样**。
改成按索引取。这两个 bug 都不会让测试报错，只会让我交出一份假的设备证据。

### 最终验收

四模块**串行** `--rerun-tasks`，四个都 **exit=0**：**1701 tests / 0 failures**
（m0c-core 510、m0c-lib 147、agent 704、appui 340）。

约束核对：未碰 5560（自建 AVD 在 5556，跑完 kill + release）；未改 Compose 页面；未调真实模型；
未改 `DisplayAgentLoop` 的观察路径（只加了四个工具与解析分支）。
