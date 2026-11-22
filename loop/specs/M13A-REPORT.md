# M13a · 猫猫彩蛋 · 策略层（非 UI）—— 报告

分支 `wa/m13a-delight`，基于 `d79214e`。只做非 UI 部分：没碰任何 `@Composable`、layout、动效；`ui/Play.kt`
里**唯一的改动**是把原本就非 Compose 的纯分类函数 `easterEgg` 改成委托新 matcher（台词表与随机变体仍留在原处，
行为不变），没有改任何 Composable。没读没写 `local.properties` / `seed-model.properties` / `env.md`，没跑设备。

## 1. 改了哪些文件

| 文件 | 改动 |
|---|---|
| `appui/.../mascot/DelightMatcher.kt`（新，非 Compose） | `DelightMatch`（Meow / CatQuestion / HighFive / Goodnight / HeadPat）+ `normalize()` + `match()`：**整句**匹配（去首尾空白与标点、大小写不敏感），保留原有 `all-喵` / `(meow|nya)+` 规则 |
| `appui/.../mascot/MascotDelightPolicy.kt`（新，非 Compose） | `DelightTrigger`（12 个，各带 `MascotState`、`DelightText?`、自己的间隔、窗口、是否 direct）；`DelightWindow`（Install/Night/Day/Session）；`DelightText`（`@StringRes` 枚举）；`DelightSource`（Foreground + 8 个非前台来源）；`DelightEvent`、`DelightOptions`（全量快照）、`Delight`；`MascotDelightPolicy.choose(event, options, now): Delight?` 与 `nightKey/dayKey/windowKey` |
| `appui/.../mascot/DelightPrefs.kt`（新） | SharedPreferences（`PrefsKeyValueStore`）上的 `enabled`、install id、各 trigger `next.*`、全局限频 `next.global`、当日计数 `shown.day/count`、one-shot 标记 `used.*`；`options(...)`、`decide(...)`（快照 → choose → record，一步）、`record(...)`、`reset()`、`DelightGates` |
| `appui/src/main/res/values/strings.xml`、`values-en/strings.xml` | 11 句彩蛋台词（`delight_meow` … `delight_owner_done`），中英各一份 |
| `appui/.../ui/Play.kt` | `easterEgg` 委托 `DelightMatcher.match`（台词表/随机与 `zh` 参数不变）；删掉因此不再使用的私有 `Char.isIdeographic` |
| `agent/.../settings/Settings.kt` | `SettingId.DelightEnabled("delight.enabled")`；`normalize` 接受 `on/off/true/false` → 规范为 `on`/`off` |
| `agent/.../EngineSession.kt` | 写成功与查询两条路径各一句回执（`SettingsDelightOn` / `SettingsDelightOff`） |
| `agent/.../Texts.kt`、`ResourcesTexts.kt`、`FixedTexts.kt`、`values(+values-en)/strings.xml` | 两个新 key 与中英文案（回执） |
| `appui/.../settings/AppSettingsPort.kt` | `DelightEnabled` 的 read/write/stored，直接落到 `DelightPrefs` 的同一个 prefs 文件（句子与页面同一个开关） |

## 2. 行为（逐条对照 spec）

1. **纯策略**：`choose(event, options, now)` 无 Compose、无时钟、无 prefs；`Delight = (mascotState, text?,
   oneShotId?, still)`，8 个 `MascotState` 全部复用现有资产。
2. **限频**：每个 trigger 自己的间隔（表中那列：Meow 30 s、CatQuestion 1 h、HighFive 60 s、AvatarDoubleTap
   60 s、AvatarHold 5 min；窗口类无间隔）+ **全局 30 s**（对所有 trigger 生效，先判全局再判自身）；
   「非直接请求」每自然日最多 2 个（direct = 主人主动对猫说话/点按/长按：Meow、CatQuestion、HighFive、
   AvatarDoubleTap、AvatarHold、Goodnight；indirect = 其余 6 个）。四个窗口：
   **install**（`installId`，重装算新）、**night**（`nightKey`：以 6 h 为界，01:30 属于前一晚）、
   **day**（本地日期）、**session**（调用方给的 `sessionId`）。时区与跨午夜都由注入的 `zone`/`now` 决定。
3. **抑制**：`enabled=false`、后台（`foreground=false`）、任务运行中、等待审批、通话中、低电 → null；
   `reduceMotion` **不**抑制，只把 `Delight.still` 置 true（给静帧变体）；`source != Foreground`
   （Screen/Message/Notification/Schedule/Model/TtsEcho/Approval/Failure）→ 一律 null。
4. **整句匹配**：`DelightMatcher`；`Play.kt` 的纯分类已移出并复用（台词表留在 Play.kt）。
5. **持久化**：`DelightPrefs`（见上）；`delight.enabled` 已注册进 M04 `SettingId`，`AppSettingsPort` 读写的
   就是 `DelightPrefs` 的同一个文件与 key（测试证明「说一句话」与「策略看到的开关」是同一个值）。
6. **文案**：11 句进 appui `values` / `values-en`（`DelightText` 枚举引用 `R.string`，UI 不需要映射表）。

默认值：`enabled` 默认 **on**（彩蛋在 M13a 之前就有，关掉是主人显式动作）。

## 3. 测试（oracle）

| 测试 | 钉住的性质 |
|---|---|
| `MascotDelightPolicyTest.offAndBusySuppressAllDelights` | 关掉 / 任务中 / 等审批 / 通话 / 后台 / 低电，12 个 trigger 全 null |
| `MascotDelightPolicyTest.globalCooldownWinsAcrossTriggers` | 两个不同 trigger 相隔 1 s：第二个被全局 30 s 拦下；30 s 后放行 |
| `MascotDelightPolicyTest.dailyCapCountsOnlyIndirect` | 非直接 6 种在当日 2 个后全 null；direct 不受限；新的一天重置 |
| `MascotDelightPolicyTest.onceEverTriggersFireOnce` | 三个 install-once 各只一次、重装再来；session-once 同理 |
| `MascotDelightPolicyTest.goodnightOncePerNightAcrossMidnight` | 22:30 与次日 01:30 同属一晚；次日 20:00 是新的一晚 |
| `MascotDelightPolicyTest.nonForegroundSourcesNeverTrigger` | 8 个非前台来源 × 12 trigger 全 null |
| `MascotDelightPolicyTest.reduceMotionGivesStillVariant` | `still=true` 且 state/text 不变；正常为 false |
| `DelightMatcherTest.wholeSentenceOnly` | 「喵」中、「我家的喵很可爱」不中、「Meow!」中；问句/击掌/晚安/摸摸头；空串与普通句子 |
| `DelightPrefsTest.survivesRestart` | 开关、全局与自身 cooldown 跨「重启」（新实例同文件）仍生效 |
| `DelightPrefsTest.oneShotWindowsSurviveRestartToo` | 晚安窗口跨午夜、跨重启；次晚重新可播 |
| `DelightPrefsTest.theDailyCountSurvivesRestartAndResetsWithTheDate` | 当日计数与日期跨重启；次日重置 |
| `DelightPrefsTest.theInstallIdentityIsMadeOnceAndKept` | install id 只生成一次 |
| `AppSettingsPortTest.theDelightSwitchIsTheSameStoreThePolicyReads` | `delight.enabled` 写读回、`DelightPrefs.enabled` 同步 |

### 退出码

| 运行 | 退出码 |
|---|---|
| 定向（上表全部 + `AppSettingsPortTest`） | **0** |
| 四模块全量（`bash loop/tools/heavy.sh M13A … --rerun-tasks`） | **0**（agent 908 / appui 403 / m0c-core 620 / m0c-lib 197 = 2128 tests，0 failures，0 errors）。第一次跑出 `NoHardCodedCopyTest` 一条：`Settings.kt` 的 KDoc 里写了带引号的中文例句（被当作硬编码文案），改成英文括注后复跑绿 |

## 4. 变异

| 变异 | 结果 |
|---|---|
| ① `MascotDelightPolicy.choose` 删掉 `if (now < options.globalNextAt) return null` | **exit=1**，`globalCooldownWinsAcrossTriggers` 红 |
| ② `DelightMatcher.match` 把整句相等改成 `compact.contains("喵")` | **exit=1**，`wholeSentenceOnly` 红 |
| 改回后同一命令 | **exit=0** |

## 5. UI 该接的字段（主控来接）

- **调用**：`DelightPrefs(store).decide(DelightEvent(trigger, DelightSource.Foreground), DelightGates(...), now)`；
  `DelightGates` 要填 `foreground / taskRunning / waitingForOwner / inCall / reduceMotion / lowBattery / sessionId`
  （`reduceMotion` 读系统「移除动画」+ app 自己的开关）。
- **播放**：`Delight.mascotState`（Mascot 的 8 态；`FirstLiveFrame` 用 `PhonePickup`，需要 UI 再串 `PhoneUse`
  250 ms 淡入）、`Delight.text`（`@StringRes`，`context.getString(delight.text.resource)`；null 表示只有动作）、
  `Delight.still`（true 时用静帧）、`Delight.oneShotId`（只为日志/调试）。
- **开关**：`DelightPrefs.enabled`（页面开关写它，与 `delight.enabled` 句子同一个文件；关掉后本地取消已排队
  occurrence、正在播的特效由 UI 顺滑停回普通头像）。
- **聊天侧**：`Play.kt` 的 `easterEgg(text, zh)` 已走 matcher；`ui/Chat.kt` 如果要从它切换到 policy，直接调用
  `decide(DelightEvent(DelightTrigger.Meow/CatQuestion/…))` 并用返回的 `Delight.text` 取代现有随机台词即可
  （现有随机变体保留在 `easterEgg` 里，任选其一）。
- **M04 提示词词表**：`delight.enabled` 本单**没有**加进模型的 setting id 词表（M04b 正在改同一处，避免冲突）；
  合并后由主控补一行（`SettingId`/`SettingsJson` 已能解析该 id，只差提示词里那句可选项）。
- **`TextKey.SettingsDelightOn/Off`**：回执已进 agent 的 values/values-en，`AgentLocaleGateTest` 通过。

## 6. 没做 / 不确定

- **静帧资产**：`still=true` 只是策略输出，Mascot 侧要用哪一帧（当前 clip 的第一帧还是单独静帧图）由主控的
  UI/动效决定；资产目录未新增。
- **`HighFive` 的「Wave 末帧 + 小掌印」**、`FirstLiveFrame` 的 Pickup→Use 衔接、`OutfitTry` 的「不换任务状态」
  都是表现层，策略只给起点状态。
- **「明确互动可走自己的间隔」的解释**：本轮实现为「自身间隔 + 全局 30 s 都生效」（spec 的「+ 全局 30 s」写在
  一起，我按更严格的一侧实现）；若主控希望 direct 绕过全局，只需在 `choose` 里把全局判断放到 `!trigger.direct`
  分支并有 1 条测试随之翻转。
- **设备腿**：本项只要 L0/L1，未跑模拟器；动画/无障碍/暗色与 2x 矩阵留给主控的 UI 阶段。
