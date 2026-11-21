# PORT-VISION 报告（W1e 看图兜底）

分支 `port/vision-fallback`（worktree `/tmp/pa-vision`），基线 `53ddd37`。
来源：Mika `core/vision/Locator.kt` + `prompts/roles/locate.md`（Apache-2.0，文件头已标出处与改动）。

**本轮只做判定层**：所有规则是纯逻辑，`ask`/`zoom`/`frame` 三个副作用都是注入的，所以测试里没有一帧画面离开过
进程。接入观察层与真实客户端是下一步（见 §5）。

## 1. 何时才发这一帧（`VisionGate`）

**判定顺序就是规则本身：**

1. **开关关** → 不发（`DISABLED`）。
2. **敏感页** → 不发（`PROTECTED`）。**这一条在「有没有用」之前**——因为被扣掉的控件树正是敏感页看起来的样子，
   把有用性放在前面，会让密码页在它最读不出来的时候被拍照。
3. 树够用 → 不发（`TREE_SUFFICIENT`）。
4. OCR 已经找到要找的字 → 不发（`OCR_SUFFICIENT`）。
5. 以上都不是 → 才发。

**「OCR 跑过」不等于「OCR 答上了」**：`wanted` 为空时 OCR 永远不算充分——没有问题的循环恰恰是需要看一眼的那个。
这条有测试。

敏感判定**复用现有信号**（`textFallback.protected`，即 FLAG_SECURE 加本 App 自己的敏感页），不在这里重新推导：
两个地方各自决定「什么是敏感页」，迟早会分歧，而分歧的样子就是泄漏。

## 2. 视觉定位（`VisionLocator`）

每一条都是因为「视觉模型第一次给的框不可信」：

1. **看** — 要一个框；
2. **核名字** — 模型读出的字与要找的不一致就**拒绝**，不是警告。点错元素正是这个检查存在的理由；
3. **复看** — 画红框 + 裁剪放大再问一次 yes/no；
4. **保留原始像素**。放大只为「看」，从不让它重新定义点——从裁剪图映射回来是「悄悄偏几毫米」的经典方式，
   而点偏比点不到更糟。

## 3. 看图模型来自用户配置（`VisionProviders`）

- 能力是 profile 上的**声明事实**（`ProviderProfile.vision`），不是探测出来的：探测要花一次真实调用 + 一张真实图片，
  而 W1e 在**决定要不要提供这个功能之前**就需要答案。
- 选谁：列表顺序里第一个能看的（与故障转移同一条规则）。
- 没有能看的 → `NO_VISION_PROVIDER`；一个都没配 → `NO_PROVIDER`。**两者是不同的答案**，因为主人要做的事不同。
  接线时补了第三种：选中了能看的 provider、但它的 key 现在读不出来 → `NO_KEY`（下一步是重新输入 key，不是去找 provider，
  见 §10）。

把图片发给纯文本模型不会返回「我看不到」，而是 `Malformed` 或一个没人读的 400 body —— 主人看到的是一个没有下一步的
模型失败，而真正的答案是「你的服务商看不了截图」。

## 4. 设置开关（`VisionPref`）

键 `vision_fallback`，**默认开**（tt 2026-11-20 定）；每次判定实时读，所以关掉对下一屏立即生效。
`snapshotFlow(context)` 给页面用——它是**调用那一刻的快照**，不是活流：唯一的写入方是设置页自己，页面本来就知道
新值。一个真正的活流需要一套没有别人使用的监听注册，那是只为维护而存在的机制。

## 5. 一个我自己的测试抓出来的真实错误

`[100,200,300,400]` 到底是**像素**还是 **0–999 归一化**，**从数字本身无法判断**——它在 1080×2400 上既是普通的像素框，
也是普通的归一化框。我第一版按「框的大小」猜，结果把一个真实点击**偏移了 200px**（测试立刻抓到：期望 200，得到 216）。

现在**由调用方声明约定**，默认像素——因为本 App 的提示词就是用像素问的。

## 6. 测试（29 条）

`VisionGateTest`（10）：空树无 OCR → 发；**敏感页即使树为空也不发**（连「本来能帮上忙」也不发）；树够用不发；
OCR 已找到不发；**OCR 跑了但没答上**要发；`wanted` 为空时 OCR 永不算充分；开关关什么都不发且优先于一切；
大小写不敏感；每个 skip 都带原因。

`VisionLocatorTest`（15）：确认后的框给**原始像素**中心；复看确实看的是「加框放大」那张；复看说不即不是 Found；
名字不符拒绝；**无佐证时标 `unverified`**（树的锅，点完看效果）；没框 → NotFound；provider 问不了 → Unavailable
而不是崩；复看失败是 Unavailable 不是「没找到」；像素按像素读；**归一化只在调用方声明时**换算；越界框**拒绝而不是
裁进去**；退化框拒绝；`notFound` 是「没有」不是解析失败；`seen` 能读出；中英 yes/no。

`VisionProvidersTest`（4）：按主人顺序选第一个能看的；全是纯文本 → `NO_VISION_PROVIDER`；一个都没配 → `NO_PROVIDER`；
400/Malformed 只作为**归因**识别，不作为主判据（真正的 malformed 也是 400，把它算作「看不了」会让真 bug 藏起来）。

## 7. 没做 / 下一步

1. **没有接进观察层**：接入点是 `EngineSession.textFallbackFor` 旁边（树空且 OCR 不足时调 `VisionGate`），以及
   `DisplayPlanningView` 那边把视觉找到的点包成带**观察戳**的 `ActionTarget`。A 正在改 `DisplayAgentLoop`，所以这一层
   我没有动循环主体，只准备好了它要调的东西。
2. **`ask`/`zoom`/`frame` 的真实实现**需要 PNG 解码与裁剪（Android `BitmapFactory`），属于 `m0c-lib` 那一侧，我没有写
   ——写了也无法在 JVM 上测，而这一层的价值恰恰是能测。
3. **坐标点按的观察戳**：`ActionParams.TapAt` 已有，`DispatchGate` 的敏感点按规则也在（W1c 时确认过）；把视觉点接进去时
   必须带**这一帧对应的观察戳**，否则「ref 带观察戳」的不变量会在坐标这条路上破掉。这一点写在这里提醒接入的人。
4. `:appui:compileDebugUnitTestKotlin` 已编过（BUILD SUCCESSFUL）。四模块全量等主控信号。

## 8. 合并最新 integrate 与验收

分支已合 `t10/integrate 9b255c4`（走查修复 + A loop-robust + B wire-trust + C deflake + D auto-stall + W5a PR1 +
配对页修复）。**一处冲突**：两个 strings 文件——integrate 在同一个位置加了「停滞 / 弹窗关闭」的文案，而本分支加了
「核对」的文案。两边都保留，它们是两组不同的句子，丢掉任一组都会少一句 App 会显示的话。

合并后：
- `:agent:compileDebugKotlin`、`:appui:compileDebugUnitTestKotlin` 均 BUILD SUCCESSFUL。
- **四模块串行 `--rerun-tasks`，四个都 exit=0**：**1973 tests / 0 failures**
  （m0c-core 586、m0c-lib 157、agent 878、appui 352）。

### 关于 A 的 `pendingObservation` 与 D 的 `ScreenWatch`/`planSwitch`

它们都在观察层，而**本轮 W1e 的产物一行观察层代码都没有改**——`VisionGate`/`VisionLocator`/`VisionAnswer`/
`VisionProviders`/`VisionPref` 都是纯逻辑，三个副作用（`ask`/`zoom`/`frame`）是注入的。所以合并时没有冲突，
也正是我把接入点选在这一侧的原因：真正接进去的时候，A 和 D 已经落地，改动只发生在 `textFallbackFor` 旁边那一个
调用点。

## 9. 重活锁（2026-11-21 起）

四模块串行 `--rerun-tasks` 全量与任何压测脚本一律包在
`bash /Users/cc/code/pocket-agent-int/loop/tools/heavy.sh <名字> <命令...>` 里跑；单模块/单个测试类的增量测试不用。

我这边需要拿锁的：**只有四模块全量这一件**，没有压测脚本。

这解释了我之前遇到的现象：几次 `EXIT=137`（SIGKILL）、Gradle daemon `stop command received`、"机器内存顶不住"。
当时我判定为「别的 worker 的构建抢了 daemon / 内存」，结论没错，但处置是错的——正确的做法是**排队**而不是重试。
`heavy.sh` 的锁是有持有者进程检查的（持有者死了会自动接管），所以它不会因为某个人崩掉而卡死整机。

## 10. 接线（2026-11-21，合 `t10/integrate f9b1a27` 之后）

**接在哪里**：`EngineSession.screenReadingFor` 一次建两件——`TextScreenFallback`（OCR）和 `VisionFallback`（看图），
后者读前者的 `lastFrame`。所以一帧只抓一次、敏感判定只做一次。线从 `DisplayRun` → `DisplayAgentLoop` →
`DisplayAgentStep` 的 `sight` 口进去，模型那头是 `tap_text` 的两个新可选参数 `text` / `label`（`index` 仍是首选）。

**判定顺序**（`VisionFallback.locate`）：

1. 开关 `vision_fallback`（默认开）关掉 → `DISABLED`；
2. 帧的结论（`FrameSample.shareable`，来自 OCR 兜底的那次判定）不共享 → `PROTECTED`。**这一条在“值不值得发”之前**：
   黑名单应用、敏感字段、平色 FLAG_SECURE 平局都不发，哪怕它是唯一能答上的通道；
3. 本页是树视图（`view.textLines` 为空）→ `TREE_SUFFICIENT`。反之，文本视图存在本身就说明树没有答上这一屏；
4. OCR 已经找到要找的字 → `OCR_SUFFICIENT`（`wanted` 为空时 OCR 永不算够，这是纯逻辑层的老规则）；
5. 没有能看的 provider → `NO_PROVIDER` / `NO_VISION_PROVIDER` / `NO_KEY`，不试。

**模型从哪来**：`VisionRuntime.resolve()` 每次请求时读 App 自己的设置。有 provider list 时按主人的顺序取第一个声明
`vision` 的（与 chat failover 同一条规则）；没有 list 时用单模型设置，能力查 `ProviderPresets` 的声明，没声明的 provider
（自定义代理）按纯文本处理。**代码、测试、fixture 里没有任何 key**；没配就什么都不发。key 只在 `VisionClient`
构造时从 `SecretStore` 取出并交给 adapter，不出现在 label、log 或异常里（测试断言 `Ready.toString()` 不含 key）。

**框选到点按之间的四道校验**：

- **名字**：模型读出的 `seen` 与调用方给的 `label` 不符就拒绝（是拒绝，不是警告）；
- **复看**：红框 + 裁剪放大再问一次 yes/no，模型不认就不点；
- **原始像素**：点永远是**原框**的中心；框越界拒绝而不是夹回屏内（夹回会把“看错了图”变成“一个像成功的点”）；
- **观察戳**：两次模型调用可能几秒，屏幕变了就 `Refresh`，旧帧上的点不会进 gate（`SightTapTest` 有专门一条）。

**实现细节（写的时候抓到的两件事）**：

1. 原组合是 `frame(zoom(image, box), box)`：`frame` 拿到的是裁剪图，却拿着**原图坐标**——真实实现里红框会画到裁剪图的错误位置。
   改成 `zoom(frame(image, box), box)`（先在原图上画框，再裁/放大），并在 `VisionLocatorTest` 加了一条只认这个顺序的测试；
   纯逻辑层原有的 15 条不变。
2. `frame` 最后没用 `Canvas` 描边，而是四条实心像素带。原因不是审美：agent 的 host 测试里 `Canvas` 是 no-op
   （画完 `getPixel` 仍是 0），而 `setPixels` / PNG / 缩放都正常。像素带让真机行为和 Robolectric 测试验证的行为
   是同一条路径；`appui` 的 `VisionPngTest` 因此测的是真实现。

**测试（新增 45 条）**：

| 文件 | 条数 | 覆盖 |
|---|---|---|
| `VisionFallbackTest` | 16 | 何时允许发图（树够 / OCR 够 / 开关关 / 没帧 / 没 provider）；敏感页三种（blocked / sensitive / secure）；框校验（名字不符 / 复看不认 / 越界）；复看看的是裁剪图；provider 失败是 `Unavailable` 而非崩溃 |
| `SightTapTest` | 8 | 行命中不花图；确认后的点以 `TAP_XY` + 观察戳提交；未确认不进 gate；敏感页拒绝；无 fallback 有理由；看图期间屏幕变了就 Refresh；`index` 路径不变 |
| `TapTextParseTest` | 6 | `index` 优先；`text` / `label` 解析；空调用是 wait |
| `VisionRuntimeTest` | 9 | list 顺序；纯文本 list 不发；无 key 是 `NO_KEY`；keyless；单模型（OpenAI 发 / DeepSeek 不发）；没配置；请求形状（一条 user message、text + PNG、无 tools、非 stream）；label 不含 key |
| `VisionPngTest`（appui，Robolectric） | 5 | 裁剪尺寸、放大、裁剪中心是原框中心、红框在框边、坏字节 fail-closed |
| `VisionLocatorTest`（+1） | 1 | frame 在 zoom 之前 |

**变异（5/5 被抓）**：

| 变异 | 红 |
|---|---|
| 帧结论写死 `false`（敏感页照发） | 3 |
| 去掉看图后的 stale 检查 | 1 |
| 忽略 provider list（只走单模型） | 6 |
| 去掉 PNG 签名检查 | 1（Robolectric 的 BitmapFactory 对 1,2,3 字节返回了非空 bitmap——这正是签名检查存在的理由） |
| 跳过名字核对 | 2 |

**没做 / 残余风险**：

1. **没有真机 + 真 provider 跑过整条路**：本轮没有 key、没有借模拟器，真实网络调用与设备截图只在代码和
   Robolectric 层验证。要真跑需要一个配了 vision 模型、且 `vision_fallback` 打开的构建。
2. **无树页的元素级敏感检查看不见密码框**（树被 withheld，`elements` 为空）。现有帧判定靠黑名单应用、
   FLAG_SECURE 平色、以及可见的敏感字段；这是 `OCR-FALLBACK` 已有的“一处判定”，W1e 没有另起一套（另起会漂移）。
   但它是本功能最重要的残余风险：真机验证时应专门用设置里的锁屏/密码页确认 FLAG_SECURE 确实覆盖到。
3. 设置页没有开关 UI（`VisionPref` 的键已有，默认开）；按共同规则，Compose UI 归主控。
4. provider list 的 UI（W5c）还没写；resolver 两个来源都支持，list 为空时回落到单模型设置。
5. 两次调用各 20 s 超时；最坏 40 s 会吃掉一步的预算。这是“宁可慢也不跳过复看”的取舍。真机若太慢，下一步是
   把确认调用降到 10 s，或只对 `unverified` 的框做复看（需要再讨论，不在本轮偷改）。

**验收（提交 `17b6596`）**：四模块串行 `--rerun-tasks`，四个 exit=0，**2079 tests / 0 failures / 0 errors**
（m0c-core 608、m0c-lib 183、agent 927、appui 361）。本轮新增 45 条（agent 40 + appui 5），全量在
`heavy.sh b-vision-final` 的锁下跑完。合 `t10/integrate f9b1a27` 无冲突。

