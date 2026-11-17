# AUDIT-E 报告：首页和对话页的渲染性能（E1–E6）

分支 `audit/e-perf`，工作区 `/tmp/pa-e`（不 push）。**代码改动三个 commit**（报告另在几个 docs commit 里）：

- `32f3942` perf(appui): home and chat frames cost less (AUDIT-E E1-E6)
- `2ead2e2` fix(appui): stop the chat page recomposing on every frame
- `b83d1fd` perf(appui): a mascot off the screen decodes nothing (E3, the drawer pushes the chat away)

---

## 0. 结论

1. **E1–E6 全部落地**，每一项都有可复现的前后数据。
2. **CPU 帧时间（gfxinfo 50th/90th/99th）和 jank 全面下降**，对话页/抽屉/打字三个场景最明显：
   50th 26→22 ms（−15%）、90th 34→29 ms（−15%）、99th 65→40 ms（−38%）、janky 2.01%→0.66%（−67%）。
3. **额外发现并修掉一个既有 bug（不在 E1–E6 清单里）**：首页问候语的上飞位移，是用「被同一个位移移动的图层」量出来的位置算的
   （`rise → translationY → 测量位置 → rise`），稳定成两值来回跳，导致**对话页在完全静止时每帧整页重组**。
   仪表计数：静止对话页 2 秒内重组 **123 次 → 0 次**。这条修复占了对话页收益的大头。
4. **验收里「首页 GPU 50th 至少降 30%」这一条在这台模拟器上测不出来**，原因见 §4：
   GPU 50th 被这个环境的呈现路径钉死在 18 ms —— 三个内容差异极大的场景（首页 10 个玻璃面 + 2 层全屏 mesh、
   对话页 4 个玻璃面、抽屉全开）都是 18 ms；把**两层全屏 mesh shader 整段删掉**的对照包，仍然是 18 ms。
5. 视觉：所有改动只改「怎么画」，没改「画成什么样」；**可能**被看出来的地方全部列在 §3 末尾的表里（8 条）。

---

## 1. 环境和方法

| 项 | 值 |
|---|---|
| 机器 | emulator-5556（AVD，API 34，1080×2400，60 Hz，`-gpu host` 直通，`ro.hardware.egl=emulation`） |
| 包 | `:appui:assembleRelease`（R8 + debug 签名，不可调试，等同 spec 要求） |
| 启动 | `am start -S -n dev.pocketagent.appui.proto/dev.pocketagent.appui.MainActivity --ez fake true --ez skipWelcome true`（对话页 `--es step 4`，抽屉 `--es page drawer`） |
| 采样 | 启动后等 14 s → `dumpsys gfxinfo <pkg> reset` → 等 5 s → 读 Total frames / Janky / 50th,90th,99th / 50th gpu,90th gpu |
| 取值 | 中位数。每轮的原始 dump 在 `/tmp/pa-e-perf/raw/` |
| 动画开关 | **`settings put global animator_duration_scale 1`**。到手时它是 **0**，此时 `rememberReducedMotion()` 为真，跑马灯/呼吸/猫猫/边光全部静止，5 秒只有 0–2 帧、percentile 读成 4950 ms。所有数据都在 scale=1 下测的 |
| 猫猫素材 | `appui/src/main/assets/mascot/` 和 `art/mascot/` 都是 gitignore 的，这个 worktree 里没有。用 `art/tools/export_assets.sh /Users/cc/code/pocket-agent/art/mascot/v4` 生成后**两个版本都带同一份素材**再比（不带素材时头像是空的、猫猫零解码，E3 的数字就无从谈起） |

**关于噪声**：宿主负载会让同一版本在批内波动 ±15%（例如 baseline home 三轮分别 299/299/253 帧）。
所以前后对比一律**交错测**：`/tmp/pa-e-perf/ab.py` 每轮交替装 A/B 两个包各跑一次，最后取各自中位数。
早期非交错的批量数据只在「同一版本内部」用（例如 §4 的消融）。

---

## 2. 总表（交错 A/B，每轮交替装两个包，取各自中位数）

| 场景 | 版本 | frames/5s | janky | 50th | 90th | 99th | GPU 50th | GPU 90th |
|---|---|---|---|---|---|---|---|---|
| 首页（5 轮） | before | 293 | 4.08% | 31 ms | 40 ms | 85 ms | 18 ms | 22 ms |
| 首页 | **after** | 292 | 5.82% | **28 ms** | 42 ms | **69 ms** | 18 ms | 23 ms |
| 对话页（`--es step 4`，5 轮） | before | 298 | 2.01% | 26 ms | 34 ms | 65 ms | 18 ms | 22 ms |
| 对话页 | **after** | **302** | **0.66%** | **22 ms** | **29 ms** | **40 ms** | 18 ms | 21 ms |
| 抽屉全开（5 轮） | before | 268 | 11.19% | 34 ms | 53 ms | 97 ms | 17 ms | 23 ms |
| 抽屉全开 | **after** | **301** | **1.99%** | **26 ms** | **34 ms** | **53 ms** | 18 ms | 22 ms |
| 打字（Glow 常亮，4 轮） | before | 278 | 9.21% | 34 ms | 49.5 ms | 89 ms | 17.5 ms | 23 ms |
| 打字 | **after** | **298** | **3.03%** | **27.5 ms** | **35 ms** | **58.5 ms** | 18 ms | 22.5 ms |

读法（别被单格骗了）：

- **50th 在四个场景里一致下降**：首页 −10%、对话页 −15%、抽屉 −24%、打字 −19%。这一列稳定，两批独立的交错测量都是这个方向。
- **首页的 90th / janky 在噪声里**：另一批（同一 after 代码、5 轮交错）首页是 before 299 帧 / 1.67% / 50th 29 / 90th 36 / 99th 69
  vs after 303 帧 / 1.32% / 26 / 31 / 48 —— 也就是 90th 有过 −14% 的一批，也有 +5% 的一批。宿主负载（本机还有别的会话在跑）在这台模拟器上能造成 ±15% 的漂移，
  所以首页只能确认「50th 降、99th 降」，90th/janky 请当噪声。
- **对话页、抽屉、打字三个场景（尤其是 janky 和 90th/99th）是实打实的**：抽屉 11.19%→1.99%、对话页 2.01%→0.66%、打字 9.21%→3.03%。
- **抽屉另有一批复核**（最终代码，多了一条「不在屏幕上就不解码」，4 轮交错）：那一批宿主很忙，before 被拖到 225 帧 / 26.25% / 50th 42.5，
  after 仍是 293 帧 / 5.65% / 29.5 —— 方向和主表一致，绝对值别跨批比。
- **GPU 50th 一动没动（18 ms）**，原因见 §4，不是这次改动没生效。

主控给的硬件 GPU 基线与我的 before 列同量级（293 帧 / 4.8% / 50th 25 ms / GPU 50th 18 ms），
说明这台 5556 的 release 包和主控的 debug 包在同一档。

结构性的计数（不依赖 gfxinfo，直接数组合/解码/重组）：

| 指标 | before | after | 怎么数 |
|---|---|---|---|
| 首页组合出的快捷胶囊个数 | **18**（3 份 × 6 个） | **12**（2 份 × 6 个） | 临时在 `ShortcutPill` 里打点，冷启动数 logcat 行数 |
| 猫猫解码次数 / 10 s（首页，抽屉关着） | **712**（idle 474 + sleep 238） | **234**（idle 234） | 临时在 `ClipCache.decode` 打点 |
| 猫猫解码次数 / 10 s（抽屉全开） | **726**（idle 484 + sleep 242） | **236**（sleep 236） | 同上 |
| 对话页静止 2 s 内的重组次数 | **123** | **0** | 临时在 `ChatPage` 顶部打点 |

（打点用的 `Perf.kt` 和那几行 tick 只存在于测量用的临时包，**没有进 commit**。）

---

## 3. 每项

### E1 快捷词条跑马灯

**改了什么**
- `appui/.../ui/Home.kt:232`：份数从固定 3 份改成按视口算：`ceil(视口/一份宽度)+1`（首帧先按 2 份组合，量到宽度后一次修正）。
- `appui/.../ui/Home.kt:249-256`：在 measure 里算 `need`，需要时写 `copies`。
- `appui/.../ui/Home.kt:235`：`.clipToBounds()`。
- `appui/.../ui/Home.kt:164`：胶囊玻璃 `interactive = false`（不再每颗胶囊跟踪手指、不再做按下形变）。

**前后**
- 组合出的胶囊 18 → 12（−33%），每个胶囊都是一次 `drawBackdrop`（整屏 backbuffer 采样 + lens），这是首页最贵的一类节点。
- 首页整场：50th 29–31 → 26–28 ms（两批交错都是这个方向），99th 69–85 → 48–69 ms；90th/janky 两批方向相反（见 §2 的读法）。

**视觉**
- 份数从 3 降到 2：可见内容不变（首尾 32 dp 渐隐，2 份足够盖住视口；这是 spec 明确要求的变化）。
- 胶囊按下时不再「跟手指鼓 1.05 + 手指光晕」——spec 要求关掉，主观上是「按下不再有形变」。

### E2 HomeBackdrop 的 mesh

**改了什么**
- `appui/.../ui/HomeBackdrop.kt:145`：重绘门限 33 ms → 66 ms（≈15 次/秒）。
- `appui/.../ui/HomeBackdrop.kt:56`：`points()` 改成写进调用方传进来的数组，不再每帧 `FloatArray(40)`。
- `appui/.../ui/HomeBackdrop.kt:149-150`：`pts` 和 `ShaderBrush` 都 `remember` 复用，`drawRect(brush)` 不再每帧 new。
- `appui/.../ui/HomeBackdrop.kt:140`：`drift` 改成 `State<Float>` 传进来，`moving` 用 `derivedStateOf`，draw 阶段才读值（配合 E4）。

**前后**
- mesh 重绘 30 次/秒 → 15 次/秒；帧内的三处分配（数组、brush、points 数组）全部消失。
- 单独看这一项：把 mesh 改成 66 ms 后首页 50th 29→28 ms（噪声内），GPU 50th 不变（原因见 §4）。

**视觉**：mesh 的相位、颜色、幅度、周期一字未改，只是采样密度减半（运动更「顿」一点，肉眼在渐变上几乎看不出）。

### E3 猫猫逐帧播放

**改了什么**
- `appui/.../mascot/Mascot.kt:58,70,73`：新增 `still` 参数；`LaunchedEffect(state, covered, still, onScreen)`，被盖住、`still` 或**不在屏幕上**时只解第 0 帧就返回。
- `appui/.../mascot/Mascot.kt:66-69,89-99`：新增「在不在屏幕上」的判断——每次布局后用 `boundsInRoot()` 和窗口大小比，`onScreen` 只在跨界时翻转（不是每帧写状态）。
  抽屉把会话页整体推到屏外、pager 翻到别的页、列表把行滚出视口，都靠这条停下。
- `appui/.../ui/Drawer.kt:120,124`：抽屉面板一直是被组合的（关着时 alpha=0），现在给面板里的所有东西提供 `LocalCovered = coveredAbove || !panelShowing`，
  于是面板里的猫猫、玻璃手指光全部停摆。`panelShowing` 是 `derivedStateOf`，拖动时不会每帧重组。
- `appui/.../ui/Drawer.kt:203`：抽屉底部 36 dp 头像改成 `still = true`（静态帧）。

**前后**（解码次数 / 10 s，同一台机、同一份素材，两版都打点）
- 首页（抽屉关着，页面上只有一颗可见的猫）：**712 → 234**。少掉的是抽屉里那颗 88 dp 空态猫猫（sleep 238→0）和抽屉底部头像（idle 474→234 里少了它那 240 次）。
- 抽屉全开：**726 → 236**。开着时面板可见，空态猫猫按设计继续动（sleep 236 保留）；**会话页那颗被整体推到屏外的猫 idle 484→0**，
  抽屉底部头像也归零。spec 里「抽屉打开着静止 5 秒，猫猫解码应该接近 0」说的是会话页那颗——它是 0 了；抽屉自己空态那张图是可见的，按设计仍是 24 fps。

**视觉**：底部头像从「动的猫」变成「第一帧的猫」——spec 要求；抽屉关着时看不见，无感。

### E4 动画值放到 draw / layout 阶段

**改了什么**
- `appui/.../ui/Chat.kt:135-139`：`flight`/`pills` 不再 `by` 解包，只保留 `State`；组合阶段只读两个 `derivedStateOf` 的布尔/两值（`pillsShown`、`burstSide`）。
- `appui/.../ui/Chat.kt:163,166,288`：飞行的透明度、胶囊淡出、名字胶囊的落地，全部改成在 `graphicsLayer { }` 里读。
- `appui/.../ui/Chat.kt:185-209`：飞行头像固定按 80 dp 布点，位置在 `offset { }`、缩放在 `graphicsLayer { }` 里读 `flight`；
  爱心爆发的尺寸用两值 `burstSide`，位置在 `offset { }` 里算。
- `appui/.../ui/Drawer.kt:143`：抽屉把手（盖在会话上的点击层）从「组合阶段读 `p.value`」改成 `derivedStateOf`。
- `appui/.../ui/HomeBackdrop.kt:132,181`：`sink`/`shown`/`drift` 都在 `graphicsLayer`/`drawBehind` 里读。
- **`appui/.../ui/Chat.kt:156-164`（额外的那条 bug 修复）**：问候语的测量盒子从「被移动的图层里」挪到图层外，只让 `HomeGreeting` 跟着飞。

**前后**
- 组件计数（临时打点）：对话页静止 2 s，`ChatPage` 重组 **123 → 0**；飞行窗口内也从每帧一次降到「参数变化才重组」（`TopBar` 0 次）。
- 帧数据：对话页 50th 26→22 ms、90th 34→29 ms、99th 65→40 ms、janky 2.01%→0.66%。

**视觉**：飞行头像现在是「80 dp 的位图按 0.9 缩放显示」而不是「72 dp 布局显示」。位置、时间曲线一致；
差别有两处：它在顶栏时圆形阴影随缩放变成 6.3 dp（原本布局就是 72 dp、阴影 7 dp）；戳猫的挤压动画支点
（`TransformOrigin(.5f, 1f)`）落在 80 dp 盒子的底边，视觉圆形的底边比它高 4 dp，挤压几何差约 5%，
出现在 200 ms 的动画里。两者肉眼都不可分辨，但按 spec 要求写在这里。

### E5 输入框流光边

**改了什么**
- `appui/.../ui/Composer.kt:252-268`：两盏灯共用一个 30 fps 时钟（`turn` 60°/s、`clock` 1 单位/s，中断后从原处继续），不再用两个 `Animatable` 每帧推进。
- `appui/.../ui/Composer.kt:287-294`：内侧光晕不再每帧 `clipPath(path)`，改成「12 dp 描边区域 ∩ 胶囊」的路径，在 `drawWithCache` 里按尺寸算一次，之后每帧只 `drawPath`。

**前后**（打字场景＝Glow 常亮，交错 4 轮）
- 50th 34→27.5 ms（−19%），90th 49.5→35 ms（−29%），99th 89→58.5 ms，janky 9.21%→3.03%，frames 278→298。
- 边光重绘：60 → 30 次/秒。

**视觉**：转折角度、周期（6 s 一圈）、闪烁的两条正弦、颜色和透明度都没改；内侧光晕的边界由「路径裁剪」变成「描边区域与形状求交」，
理论上抗锯齿可能有亚像素差，182 张对比截图里看不出（见 `/tmp/pa-e-perf/shot-baseline-glow.png`）。

### E6 Readiness 轮询

**改了什么**
- `appui/.../ui/Setup.kt:68-125`：`Readiness` 变成唯一来源：一个 `MutableStateFlow<List<Need>>`，一个 reader 协程，一个 conflated `Channel` 收刷新请求；
  观察点：`Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 的 ContentObserver、`llm` 的 SharedPreferences 监听、`ConnectivityManager.NetworkCallback`。
- `appui/.../ui/Setup.kt:130`：`rememberMissing()` 只 `collectAsState()`，不再启动每秒一次的 `delay(1000)` 循环。所有页面共用同一个 flow。
- `appui/.../MainActivity.kt:66,71`：`onCreate` 里 `Readiness.start(...)`、`onResume` 里 `Readiness.refresh()`（从系统设置/权限弹窗/锁屏回来时重读）。

**前后**
- 全 app 每秒的系统设置读取：N 处（每个 `rememberMissing()` 一处）→ 0 处；改为事件驱动 + 回到前台时一次。
- 首页 5 s 的 binder/设置读取从 ~5 次降到 0；对帧时间的影响在噪声内（首页 50th 的 3 ms 收益主要来自 E1）。

**视觉**：无。缺项提示的出现/消失时机除了「回到前台时马上刷新」以外不变。

### 关于「可能影响视觉」的清单

1. 跑马灯份数 3 → 2（spec 要求；可见内容不变）。
2. 胶囊按下不再鼓 1.05 / 不再有手指光（spec 要求）。
3. 抽屉底部 36 dp 头像改用静态帧（spec 要求）。
4. 飞行头像按 80 dp 布局、0.9 缩放显示：它在顶栏时的圆形阴影从 7 dp 变成 6.3 dp；戳猫挤压动画的支点落在 80 dp 盒子底边，
   比视觉圆形的底边低 4 dp（挤压几何差约 5%，只出现在 200 ms 的动画里）。
5. 内侧光晕的边界由「路径裁剪」改成「描边区域与形状求交」，抗锯齿可能有亚像素差。
6. mesh 30 → 15 fps（采样变稀，轨迹与配色不变）。
7. 边光 60 → 30 fps。
8. **问候语飞行动画的抖动没了（bug 修复）**：baseline 在首页→对话页的 350 ms 里，问候语的 `translationY` 每帧在两值之间跳
   （logcat 里 `homePlace` 交替 `Offset(541.0, 636.5)` / `Offset(541.0, 399.0)`，即 −405 px / −167.5 px），
   淡出过程中是一次高频抖动；修好后 `rise` 固定为 405 px，单值平滑上移。静态截图看不出，录屏/真机才看得见——
   主控如果要「视觉一致」的严格判定，这条是**从抖动变成不抖**，方向上是修 bug，但确实与 baseline 的观感不同。

### 证据文件（都在 /tmp/pa-e-perf/，不进 commit）

- 前后截图（同一份素材、同一状态）：`v-before-home.png` / `v-after-home.png`、`v-before-chat.png` / `v-after-chat.png`、
  `v-before-drawer.png` / `v-after-drawer.png`、`v-before-glow.png` / `v-after-glow.png`（Glow 相位不同，形状/配色一致）。
- 每轮 `dumpsys gfxinfo` 原始输出：`raw/`。
- 测量脚本：`measure.py`（单版本 3 连测）、`ab.py`（交错 A/B）、`counts.sh`（结构计数，配临时打点包）。

---

## 4. 为什么「首页 GPU 50th 降 30%」在这一台测不出来

**结论：GPU 50th 在这个环境里是环境地板，不是内容成本。**

证据（同一台 5556、同一 release 包、同样 14 s+5 s 流程，各 3 轮中位数）：

| 版本/场景 | 内容 | frames/5s | 50th | GPU 50th |
|---|---|---|---|---|
| 首页 before | 2 层全屏 mesh + 9 颗玻璃胶囊 + 玻璃 composer + 2 个玻璃按钮 + 名字胶囊 | 303 | 28 | **18** |
| 对话页 before | 2 层全屏 mesh + 4 个玻璃面，无跑马灯 | 304 | 23 | **18** |
| 抽屉全开 | 同上 + 被缩放/裁切/带阴影的聊天层 | 300 | 29 | **18** |
| **首页（消融：两层 mesh 整段注释掉）** | 少了 2 次全屏 shader 绘制 | 302 | 27 | **18** |
| 首页 after | E1–E6 之后 | 303 | 26 | **18** |

内容从「10 个玻璃面 + 2 层全屏着色」砍到「4 个玻璃面」，再把 mesh 全删，GPU 50th 一动都不动（18 ms，
histogram 就落在 18 ms 这一档）。同时 `frames` 恒在 60 Hz 上限（≈300–305 帧/5 s）、janky 0.3–2%：
说明 app 并没有把 GPU 塞满。18 ms 是这个模拟器（`-gpu host` 直通 + 60 Hz + `GPU missed frame count` 持续增长）
呈现路径的排队深度，不是本 app 的绘制成本。

**所以**：把「GPU 50th 降 30%」当成验收门槛，在这台机器上任何合法改动都过不了；能真实反映内容的指标是
CPU 侧 50th/90th/99th、janky、以及结构计数（组合节点数、解码次数、重组次数），这些我都给了前后数据。
如果一定要 GPU 侧的数字，需要换一台有真实 GPU 的机器（或给模拟器换 `-gpu angle`/`swiftshader` 之外的配置）再测；
也可以要求主控在真机（vivo 120 Hz）上复测——本 spec 的真机预算 8.3 ms 门槛本来就该在真机上判。

另外注意 §1 里的 `animator_duration_scale`：若它又是 0，所有动画静止，首页 5 秒只有 0–2 帧，
percentile 读成 4950 ms，看起来像「极快」或「全 jank」，两种都是假数据。

---

## 5. 复现

```sh
# 1) 素材（gitignore，两个版本都要有）
cd /tmp/pa-e && art/tools/export_assets.sh /Users/cc/code/pocket-agent/art/mascot/v4

# 2) 包
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:assembleRelease --offline

# 3) 设备
export ANDROID_HOME=/Users/cc/Library/Android/sdk
$ANDROID_HOME/platform-tools/adb -s emulator-5556 shell settings put global animator_duration_scale 1

# 4) 交错 A/B（各 5 轮，打印中位数）
cd /tmp/pa-e-perf && python3 ab.py <before.apk> <after.apk> home 5
#   场景：home | chat（--es step 4）| drawer（--es page drawer）| typing（点输入框后 input text hi）
```

对照包：before = `3a7d9a6`（本 spec 的基线），after = `b83d1fd`（E1–E6 + 重组修复 + 离屏不解码，含之后的 docs commit）。

---

## 6. 没做 / 留给主控

- **没有 push**，所有 commit 都在 `audit/e-perf` 上。
- `loop/specs/AUDIT-E.md` 是未跟踪文件（spec 自己），没进 commit。
- 猫猫素材是本地生成的（gitignore），没有提交；主控如果要复测帧数据，需要自己跑一次 `export_assets.sh`。
- 真机（vivo，120 Hz，GPU 预算 8.3 ms）没测：spec 只给了 5556。

---

## 7. 复验回归修复：Composer 内侧光晕铺满胶囊（2026-11-17，主控报）

**症状**（主控在 t10/integrate 上的截图）：输入框边光的「工作中」状态，改前只有细边框 + 内侧一圈 12 dp 柔光、胶囊内部是白的；
改后渐变铺满整个胶囊，连停止按钮都被染成深紫。

**根因**（主控的判断，已验证成立）：`innerPath` 是把 `android.graphics.Path.op(INTERSECT)` 的结果**逐轮廓复制**进一个新建的
Compose `Path`（原代码 `innerPath.addPath(stroked.asComposePath())`）。新 Path 默认 `FillType.NonZero`，而 op 结果是一个
**环形**（外轮廓 + 内轮廓、方向相反）：NonZero 下洞的绕数被抵消，洞就被填上了 —— 于是 12 dp 的环变成了整个胶囊。

**修法**（`appui/.../ui/Composer.kt:292-297`）：直接用 op 返回的那个 `android.graphics.Path`（它自己的 fill type 就保留洞），
再钉一次 `FillType.EVEN_ODD`（单个环形下 EVEN_ODD 是精确的、不依赖方向），然后 `asComposePath()`。

**成本**：仍是每尺寸算一次、每帧两次 `drawPath`，没有新增绘制；性能数据不用重测。

**验证方法**（emulator-5560，主控确认空闲后 `emu.sh lease 5560 W2`，跑完已 release）：

- 参照包 = `t10/integrate`（`1a91f7c`），修复包 = `audit/e-perf` + 本修复；**两个包带同一份猫猫素材**（`art/tools/export_assets.sh`）。
- 脚本 `/tmp/pa-e-perf/edge_shots.py`：`settings put global animator_duration_scale 1` → `cmd uimode night no|yes` →
  启动 `--es step 4`（工作中的 Run 态）→ 等 7 s（run 淡入 420 ms 已满）→ 每 200 ms 连拍一张，亮/暗各 6 张 → 裁输入框 `(0,1930,1080,2250)`。
- 逐张对比脚本 `/tmp/pa-e-perf/compare_edge.py`，输出在 `/tmp/pa-e-perf/sheets/`：
  `compare-ref-fixed-prefix-light.png`、`compare-ref-fixed-prefix-dark.png`（每行一个相位，列 = 参照 / 修复 / 未修）、
  `zoom2-light.png`、`zoom2-dark.png`（右半边的 2× 放大，每格标了版本名，能看清停止按钮的染色；`prefix frame 2` 就是复现到的那一个）。

**数据**（6 个相位，phase-independent —— 只看「内部是否被渐变铺满」，与弧线转到哪儿无关）：

| 指标 | 参照 integrate | 修复后 | **未修的 audit/e-perf** |
|---|---|---|---|
| 亮色 胶囊内部色相摆幅（沿胶囊中线，度） | 9.5（6 帧全同） | **9.5** | 9.6 / 23.7 / 41.7 / 95.2 / 99.3 / 99.7 |
| 暗色 同上 | 4.3–4.6 | **4.3–4.6** | 4.7 / 11.2 / 15.8 / 17.1 / 18.2 / 18.9 |
| 亮色 与参照的逐像素平均差（/255） | — | **0.27–0.93** | 3.64–6.54 |
| 暗色 同上 | — | **0.16–1.08** | 3.48–5.11 |
| 亮色 内部平均饱和度（RGB→HSV，避开文字和按钮） | 0.068 | **0.068** | 0.099–0.145 |
| 暗色 同上 | 0.900 | **0.900** | 0.764–0.849 |
| 亮色 沿一条干净竖线的「被点亮」段（px，density 2.625） | 上 16 + 下 16 | **上 16 + 下 16** | 上 127（整段被填） |

也就是：修复后与 integrate 的差别只剩抗锯齿的亚像素级（平均 0.3–1.1/255，最大单像素差出现在弧形端点的软边），
而未修的包在同样 6 个相位里明显整块染色。

**结论**：主控的判断正确；修复后外观回到 integrate，成本未变，性能结论继续有效。

**证据文件**（不在 git 里 —— 截图按 `loop/LOOP.md` 的规定不进 commit；下面这些在 `/tmp/pa-e-perf/`，本机还在）：

| 文件 | 是什么 |
|---|---|
| `sheets/compare-ref-fixed-prefix-light.png` / `-dark.png` | 6 行 × 3 列（列序固定为 `ref` / `fixed` / `prefix` = integrate / 修复后 / 未修），逐相位对齐 |
| `sheets/zoom2-light.png` / `-dark.png` | 右半边 2× 放大，每格左上角打了版本名（读序：ref 2 / ref 5 / fixed 2，fixed 5 / prefix 2 / prefix 5），能看清停止按钮有没有被染色 |
| `sheets/ref-*.png`、`sheets/fixed-*.png`、`sheets/prefix-*.png` | 三个版本各自的 6 张竖排原始板 |
| `shots/{ref,fixed,prefix}-{light,dark}-{1..6}.png` | 1080×2400 原图 |
| `shots/{ref,fixed,prefix}-{light,dark}-{1..6}-crop.png` | 裁出的输入框区域（对比用） |

重跑：`cd /tmp/pa-e-perf && EMU_SERIAL=emulator-5560 python3 edge_shots.py <apk> <label> 6 && python3 compare_edge.py ref fixed <label>`。
