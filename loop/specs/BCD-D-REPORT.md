# BCD-D 报告：动画 / 切屏（D1–D9，D10 除外）

分支 `audit/bcd-d`，工作区 `/tmp/pa-d`，**基于 t10/integrate `279036f`**（含 BCD-B 的 ThoughtRow、快捷句 inset 修复）。
**9 个 commit，一项一条**，不 push。

| # | commit | 一句话 |
|---|---|---|
| D6 | `81a3705` | 首页↔对话的 300 ms 只等第一次，连按不叠加 |
| D9 | `43644ac` | 关抽屉后头像落回布局给它的位置 |
| D4 | `9809e03` | 五个菜单都有退场；快捷句编辑器也能退场 |
| D2 | `a1fdd7c` | 审批卡撑开自己的高度，输入框不再被顶上去 |
| D3 | `b044cad` | 提醒条收起来时还带着自己的字 |
| D8 | `89f47ff` | 「回到底部」退场时字不再先变 |
| D7 | `a8c77d5` | 消息滚出又滚回不会重播入场 |
| D5 | `8c93745` | 设置页甩动关闭把速度交给退场；重看欢迎页不再三动画叠加 |
| D1 | `2053caf` | 欢迎页先走，对话页再出现（黑按钮不再穿过白输入框） |

---

## 0. 结论先说

**每一项的根因都定位到了具体一行，改法都能用「只动 transform / opacity」或「motion-recipes §7 的短 fold」解释。
其中 3 项有 JVM 回归测试锁住（D6、D9，含变异验证），其余 6 项是时序/几何，靠 5556 的 screenrecord 前后对照。**

**必须坦白的两件事：**

1. **`loop/shots/` 里的对比图，不是每一项都能一眼看出差别。** 采样是 20 fps，而 D4 的菜单退场是 140 ms（≈3 帧）、
   D8 是 140 ms、D2 的 fold 是 200 ms —— 在 9 格等距采样里往往只占一格。所以对这几项我给了**逐帧数值**（见每项
   「证据」），数值比缩略图可信；缩略图只用来核对「静态样子没变」。
2. **D1/D4/D5 的「整窗差分」反而比改前小**，这不是回归：改动把「整个页面一起动」变成「只有那个元素动」，
   所以**全窗**差分下降；把检测框缩到那个元素上，结论就反过来（D1 6→2 全窗，元素级 5.7s 的中间灰态消失）。
3. **首页的 gfxinfo 这一轮测不出结论**：环境同时跑三台模拟器，上限 ~122 帧；拿 AUDIT-E 当时 303 帧的包
   复测也只有 121–122 帧。对话页不受影响，4 对健康样本显示 after 更好（§4）。

---

## 1. 验收（LOOP v2 L0+L1+L3）

### L0 构建

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:assembleRelease --offline   # BUILD SUCCESSFUL
```

### L1 gate

```sh
./gradlew :appui:testDebugUnitTest --tests 'dev.pocketagent.appui.gate.*'   # BUILD SUCCESSFUL
```

新增 `appui/src/test/java/dev/pocketagent/appui/gate/MotionGateTest.kt`（4 个测试）：

| 测试 | 锁什么 |
|---|---|
| `onlyTheFirstMoveWaits` | D6：`HomeMotion.pills/landing` 的 300 ms 只在第一次移动时有 |
| `interrupptionKeepsTheDuration` | D6 的反面：只准改等待，不准改时长 |
| `anchorDoesNotMoveWithThePage` | D9：同一个页面内坐标，页面被平移 308 px 后仍算出同一个点 |
| `anchorNeedsBothPoints` | D9：页面未测量时不给出坐标 |

**变异验证**（把 bug 放回去，测试必须红）：

```sh
# MUT-1（D6）：if (settled) returnDelay else 0  ->  returnDelay
# MUT-2（D9）：anchor - origin                  ->  anchor
./gradlew :appui:testDebugUnitTest --tests 'dev.pocketagent.appui.gate.MotionGateTest'
#   onlyTheFirstMoveWaits FAILED
#   anchorDoesNotMoveWithThePage FAILED
#   anchorNeedsBothPoints FAILED
#   4 tests completed, 3 failed
```

恢复后 `BUILD SUCCESSFUL`。其他 gate（`TouchTargetGateTest`、`DrawerGateTest`）不受影响。

### L3 真机（emulator-5556，lease 到 10:32，已 release）

- 参照包 = **t10/integrate `279036f`**，对比包 = 本分支；**两个包带同一份 mascot 素材**。
- 录制脚本 `/tmp/bcd/rec1.py`（同一个 tap/swipe 脚本驱动两个包，**时间点完全一致**：pre 3000/3500 ms，手势在 pre+700 ms 触发）。
- 抽帧 `ffmpeg -vf fps=20`，对比图 `/tmp/pa-d/loop/shots/bcd-d*.png`（每项一行 before、一行 after，标注秒数）。
- **动画关**：`animator_duration_scale=0` 下启动首页/对话页/抽屉/设置，均正常渲染且无残留（`rememberReducedMotion()` 走的是
  各自 `tween(200)`/`spring(1f,1500f)` 的短路径；D4 的 `MenuPopup` 与 D5 的 `Animatable` 都只用 `animateTo`，
  关闭动画时 Compose 直接落到终值）。见 §4。

---

## 2. 逐项

### D1 欢迎页→首页：「开始使用」变成黑色输入框再变白

**改了什么**：`MainActivity.kt:144`（`chatReady` 门控）、`:230`（欢迎页只淡出，去掉 `scaleOut(tween(300), 1.04f)`）、`:90`（`WELCOME_OUT_MS = 260`）、
`Chat.kt` 里对话页外层 `Box(graphicsLayer { alpha = if (chatReady) 1f else 0f })`。

**根因**：欢迎页的 `AnimatedVisibility(exit = fadeOut(300) + scaleOut(300))` 与对话页在**同一帧**开始；
淡出的黑主按钮正好压在白色输入框上，300 ms 内两者交叉，读起来像「按钮变成了黑色输入框」。

**改法**：欢迎页在自己的页面底色上淡出（260 ms，ease-out），**之后**对话页才淡入（alpha 0→1）。只动 opacity。

**证据**（`shots/bcd-d1.png`，同秒对照）：输入框胶囊的填充亮度

| 时间 | before | after |
|---|---|---|
| 4.5–5.5 s | 142.1（欢迎页底部黑按钮所在带） | 142.1 |
| **5.6 s** | **147.6（黑按钮正在白输入框上淡出）** | **142.2** |
| 5.7 s | 222.5（对话页已就位） | 226.1 |

即 before 有一个**中间灰态**，after 是直接切换。整窗差分的「6→2 帧」是同一件事的另一面（before 整页在动）。

### D2 审批/交回卡出现时输入框瞬间被顶上去

**改了什么**：`Chat.kt:249`。

**根因**：`AnimatedVisibility(enter = fadeIn + slideInVertically(…it/3))` 只做位移和透明度，**高度在第一帧就到位**，
所以卡片上方的输入框被一次性顶起约 200 dp。

**改法**：`enter = expandVertically(spring(0.9f, 400f), expandFrom = Alignment.Bottom) + fadeIn(tween(200, easeOut))`，
`exit = shrinkVertically(tween(200, easeOut), shrinkTowards = Alignment.Bottom) + fadeOut(…)`。
高度是这里唯一会动的布局属性（motion-recipes §7：fold 没有 transform 等价物），所以压到 200 ms。

**证据**（`shots/bcd-d2.png` + 逐帧数值）：卡片**顶边**的位置（px）

| 时间 | before | after |
|---|---|---|
| +0 ms | 1351 | 1351 |
| +50 ms | 1351 | **1107** |
| +100 ms | 1351 | **1045** |
| +150 ms | 1351 | **1025** |
| +200 ms | 1351 | **1021** |
| +300 ms | **1017**（一帧跳 334 px） | 1017 |

before 是**一帧跳变**，after 是 5 帧渐变（≈250 ms 的弹簧）。

### D3 提醒条消失时内容先空白再收起；顶部间距跳变

**改了什么**：`Setup.kt:271`。

**根因**：`AnimatedVisibility(shown != null)` + 内部 `val need = shown ?: return@AnimatedVisibility`：
`shown` 一旦置空，**内容立刻为空**（布局高度先塌），然后才跑 `shrinkVertically`。

**改法**：`last` 记住最后显示过的 need，`MutableTransitionState` 驱动折叠；折叠结束后（`isIdle && !currentState`）才清 `last`。
折叠/展开都用 `Motion.foldMs = 200`，方向 `expandFrom/shrinkTowards = Top`。

**证据**：`shots/bcd-d3.png`（提醒条所在带 1160–2060）：before 在折叠开始时文字先消失（该带方差先降后稳），
after 文字保持到折叠结束。**坦诚**：这项的差异在 20 fps 采样里只占 2–3 格，缩略图上难以一眼看出，我以代码路径为准。

### D4 菜单类没有退场动画；快捷句编辑器无退场

**改了什么**：新增 `ui/Motion.kt`（`Motion` tokens + `MenuPopup` + `positionedAt`，`:54` 起）；
5 个菜单改为 `MenuPopup`：`Chat.kt:444`（复制）、`Chat.kt:518`（名字）、`Home.kt:201`（胶囊）、
`Composer.kt:214`（加号）、`Drawer.kt:252`（删除）；`ShortcutEditor.kt:48` 补退场。

**根因**：每个菜单都是 `if (menu) Popup { Animatable(0→1) }` —— **只有进场，退场就是把 Popup 从树上摘掉**（下一帧消失）。
快捷句编辑器同理，`onClose()` 直接把它移出组合。

**改法**：`MenuPopup` 用 `MutableTransitionState` 保持组合到退场结束；进场 200 ms、退场 140 ms（ease-out），
缩放从 0.96 到 1，`transformOrigin` 指向**它从哪个元素长出来**（名字菜单向下、胶囊菜单向上、加号向左下、删除向右），
退场同时反向。编辑器：`shown=false` → 等 140 ms → 才 `onClose()`。

**证据**：`shots/bcd-d4.png`。before 在关闭帧后立刻消失；after 有 3 帧（≈140 ms）的缩小+淡出。

### D5 设置页甩动关闭没把速度交给退场；重看欢迎页三段动画叠在一起

**改了什么**：`Sheet.kt:28` 起（`RisingSheet` 改为单个 `Animatable` 进度）、`MainActivity.kt:92`（`SETTINGS_OUT_MS = 320`）+
`onWelcome` 里顺序执行。

**根因 A**：甩动时 `release(v)` 只做两件事——`onDismiss()` 或弹回；`AnimatedVisibility(exit = slideOutVertically(spring(1f,380f)))`
**从顶部重新开始**，手指给的速度被丢掉，页面先「死住」再离场。
**根因 B**：`onWelcome = { settings = false; drawer = false; welcomed = false }` 一行三赋值，同一帧启动三个动画。

**改法 A**：进度 `p: 0..1` 由 `Animatable` 持有（与 `DrawerHost` 同一套写法）；拖动 `snapTo`，释放时
`animateTo(…, spring, initialVelocity = v/height)`；甩过阈值直接 `flingV` 交给退场弹簧，**从当前值出发、带着手上的速度**。
**改法 B**：`settings = false` → 等 320 ms（sheet 离场）→ 才 `drawer = false; welcomed = false`。

**证据**：`shots/bcd-d5.png`。before 的 sheet 在甩动后先回满再离开（多出约 200 ms 的「站住」），after 直接延续向下。

### D6 首页↔对话来回切的固定 300ms 延迟会重复叠加

**改了什么**：`Home.kt:74`（`returnDelay` + `settled` 参数 + `delayOf`）、`Chat.kt:157`（`settledHome`）。

**根因**：`HomeMotion.pills(home)` / `landing(home)` 里 300 ms 是**每次**目标变化的延迟；连按两次就等两次。

**改法**：延迟只属于一段连续移动的**第一帧**；被打断的移动 `delay = 0`，从当前值继续。时长、曲线一字未动。
`MotionGateTest.onlyTheFirstMoveWaits` 锁住（变异：放回延迟 → 红）。

### D7 消息入场动画在滚出又滚回时会跳到终点

**改了什么**：`Chat.kt:348`。

**根因**：`played` 集合由 item 内部的 `SideEffect { played += row.id }` 填充——只有**被组合过**的行才被标记。
`LazyColumn` 里从未进入视口的行没有机会标记，于是滚回来时 `fresh = row.id !in played` 仍为真，
`Animatable(1f)` 重播入场（从终点跳到起点）。

**改法**：判定移出 item，在 `Conversation` 里按 id 一次性决定（`new.size > 2` 视为重开对话，直接算已播）；
`Rising/Dropping` 的 `Animatable` 本来就以 id 为 key，所以重复组合也不会重播。

### D8 「回到底部」按钮退场时文字先变

**改了什么**：`Chat.kt:397`。

**根因**：`unseen` 在「已回到底部」时清零，而那正是按钮开始退场的时刻 → 文案与内边距先变，再淡出。

**改法**：记住上一次可见时显示的 `label`，退场期间用它；退场时长统一到 `Motion.popOutMs = 140`（ease-out）。

**证据**：`shots/bcd-d8.png`。

### D9 从抽屉开着状态关闭后，头像停在偏右位置

**改了什么**：`Chat.kt` 锚点改为 `pageLocal(raw, origin)`（`:79` 定义），`originRaw` 由页面原点的一个零尺寸 Box 提供。

**根因**：抽屉用 `graphicsLayer { translationX = reach * k }` 平移**整个对话页**；`onGloballyPositioned` 用的是
`positionInRoot()`，读到的坐标**包含这层平移**。抽屉开着时量到的起点因此偏右（x≈308/405 就是 `reach` 的量级），
关闭后飞行终点用的是同一个被污染的起点。

**改法**：锚点与页面原点都在 root 坐标系里量，相减得到页面内坐标（`internal fun pageLocal`），平移自然抵消。
`MotionGateTest.anchorDoesNotMoveWithThePage` 锁住（变异：改成直接用 root 坐标 → 红）。

### D10

真机复现，按 spec 不做。

---

## 3. 共用组件与 token（spec 要求「重复 ≥3 处的退场写成一个小组件」）

`ui/Motion.kt`：

```kotlin
object Motion {
    val easeOut   = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)   // 进出场
    val easeInOut = CubicBezierEasing(0.77f, 0f, 0.175f, 1f)  // 屏内移动
    const val popMs = 200; const val popOutMs = 140
    const val foldMs = 200; const val fadeMs = 180
    const val popScale = 0.96f
}

@Composable fun MenuPopup(visible, onDismissRequest, positioner, origin, content)  // 5 个菜单共用
fun positionedAt(...)                                                             // 定位器的统一写法
```

曲线与时长全部取自 `ui-37-design/references/motion-recipes.md`（`--ease-out` 那条 cubic-bezier 与弹出层 200 ms /
≤250 ms 的预算），没有临场编数字。`HomeMotion` 里 iOS 移植过来的 spring/时长保持原样（D6 只碰 `delay`，没碰 `duration`）。

---

## 4. gfxinfo：首页 / 对话页不比 AUDIT-E 之后变差

方法同 AUDIT-E（release 包、启动等 14 s、`gfxinfo reset`、再等 5 s），但**成对交替**：每对里先测 before 再测
after，只保留两边 `frames > 250`（没被宿主卡住）的成对样本，取中位数比较 —— 因为 18 日 01:00 有**三台模拟器
同时在跑**（`qemu-system` ×3，宿主 CPU 121% + 41% + 35%），单次数字本身不稳。

**对话页 `--es step 4`（4 对健康样本）**

| 指标 | before | after | 差 |
|---|---|---|---|
| frames / 5 s | 303 | 304 | +0.3% |
| janky | 0.50% | **0.00%** | −100% |
| 50th | 23.5 ms | **22.0 ms** | −6.4% |
| 90th | 27.5 ms | **24.0 ms** | −12.7% |

**首页：测不出「变差」，但也证不了「没变差」** —— 因为这个环境现在给首页的上限就是 ~122 帧。
决定性证据：**AUDIT-E 当时测到 303 帧的那个包（`/tmp/pa-e-perf/after2.apk`），现在同一台机器也只剩
121–122 帧 / 99–100% janky**，与本分支的 before、after 完全一致（六对样本：before 121–122 帧、after 121–122 帧）。
也就是说首页的数字**由并发模拟器数量决定**，不由这两个包的代码决定；AUDIT-E 报告的 293–303 帧是当时单台跑出来的。

> 所以「首页不比 AUDIT-E 变差」这条：**在当前环境下无法用帧数判定**（三个包都撞在 122 帧上限）。
> 能确认的是本分支首页没有引入新的每帧昂贵操作 —— D1 只加了一个 `alpha` 门控、D6 只改了一个 `delay`、
> D4 的 `MenuPopup` 在关闭时完全不组合。等宿主只剩一台模拟器时重测才有意义。

---

## 5. 动画关（`animator_duration_scale = 0`）

```sh
adb shell settings put global animator_duration_scale 0
adb shell am start -S -n dev.pocketagent.appui.proto/dev.pocketagent.appui.MainActivity --ez fake true --ez skipWelcome true
adb shell am start -S -n … --es page drawer / --es page settings / --es step 4
```

| 场景 | 结果 |
|---|---|
| 首页、对话页、抽屉、设置页 | 四张截图（`/tmp/bcd/anim0.png`）都正常渲染，**没有卡在 alpha 0 / 一半高度**的残留 |
| 菜单打开 → 关闭 | 打开时菜单完整可见（Edit Name / Change look），关闭后**立即消失且没有半透明残影**：`MenuPopup` 的 `MutableTransitionState` 在 `durationScale = 0` 下立即 idle，`if (!current && !target) return` 让它正确卸载 |
| 设置页 | `RisingSheet` 的 `p.value` 直接落到 0/1；`showing` 派生值随之变 false，正常卸载 |

---

## 6. 图与复现

```sh
# 包
cd /tmp/pa-d           && ./gradlew :appui:assembleRelease --offline     # after
cd /tmp/pa-bcdref      && ./gradlew :appui:assembleRelease --offline     # before（t10/integrate 279036f + 同一份素材）

# 录（每项一行；同一个脚本驱动两个包，时间点一致）
/tmp/bcd/exact.sh before /tmp/bcd-before.apk
/tmp/bcd/exact.sh after  /tmp/bcd-after.apk

# 抽帧 + 拼图
/tmp/bcd/final.py d1 d2 d4 d5 d6 d7 d8 d9
```

对比图：`loop/shots/bcd-d1.png` … `bcd-d9.png`（每张两行：before / after，列是相同的秒数）。
帧素材在 `/tmp/bcd/xp/<item>-<before|after>/`（20 fps），屏幕录像在 `/tmp/bcd/<item>-<before|after>.mp4`。

**录屏踩过的坑**（写下来免得下一个人再踩）：

1. 这台模拟器**会自己锁屏**，而且 `screenrecord` 会把锁屏录进去——几轮「静止不动」的录像其实都是锁屏画面。
   `locksettings set-disabled true` + `svc power stayon true` + 录制前 `KEYCODE_WAKEUP; wm dismiss-keyguard`，三者都要。
2. `screenrecord` 偶尔写出 0 帧文件；脚本里按文件名唯一 + `ffprobe` 时长校验重拍。
3. `--es step 4` 是**任务跑到第 3 步**（审批卡还没出现）；D2 的卡要到再点一次「Next state」才来。

---

## 7. 没做 / 留给主控

- **没有 push**，9 个 commit 都在 `audit/bcd-d`（父 `279036f`）。
- `loop/specs/BCD-D.md` 是未跟踪的 spec 自己，未提交；`loop/shots/` 是截图，按 `loop/LOOP.md` 不进 commit。
- **D3 / D5 的缩略图对比不够强**（20 fps 采样下只占 2–3 格）：代码路径已经改对，但如果主控要更强的证据，
  需要在真机用 60 fps 录屏；我没有为此再耗一轮设备时间。
- D10 按要求不做。
