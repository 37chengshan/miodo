# vivo 真机排查清单（2026-11-23 05:15–05:30，V2405A，Android 17，1260×2800 @120Hz）

装的包：vivo-1124-base（2bc1e9a，**debug 包**）。证据在 scratchpad（截图 / 120fps 录屏 / logcat），关键帧条已看过。
先汇总，后看代码，按根因成批修（tt 11-23 定的排查方式）。

## A. 转场 / 动效
| # | 现象 | 证据 | 怀疑根因 |
|---|---|---|---|
| A1 | 设置里二级页（连接与权限、外观…）进出是**淡入淡出**，不是推入；淡入时**底下的抽屉「对话」列表透出来**（重影） | tr_to_conn / back_conn / to_look 帧条 | 子页用 crossfade；页面背景在过渡中不是不透明的，抽屉层在下面 |
| A2 | 抽屉 → 设置：设置页从**左下斜着滑上来**；返回时斜着滑下去 | tr_to_settings / back_settings | 进入动画同时带 x/y 偏移（slide 方向写错或叠了两个动画） |
| A3 | 抽屉 → 打开某条对话：首页「早上好/需要喵办做什么」和对话气泡**叠在一起**淡入；这一段掉 3 帧（17ms×3） | tr_to_chat | 首页空态和对话内容交叉淡化而不是先后；切换时一次性组合大量消息 |
| A4 | 设置子页返回后，设置列表**滚动位置回到顶部** | w3→w5 | 列表 state 没 remember/saveable 到导航栈 |
| A5 | 对话页按返回**直接退出 App**（回桌面） | topResumed=launcher | 返回键在对话页未处理（需定：回首页还是退出） |
| A7 | tt 05:42：点开一条对话后**整个对话页抖一下** | — | 进入后再滚到底/重排（与 A3 同查） |
| A6 | 「掉帧」体感：测得转场多数满帧 120Hz，但装的是 **debug 包**（Compose 在 debuggable 下明显慢）；首页一直 120Hz 重绘（快捷条滚动），uiautomator 因界面永不 idle 而失败 | gfxinfo、uiautomator "could not get idle state" | debug 包 + 常驻动画；悬浮窗 90 帧取流也在吃 CPU（任务中未量） |

## B. 按压反馈
| # | 现象 | 证据 |
|---|---|---|
| B1 | 返回按钮按下是**大块深灰圆形**（Material ripple），很丑 | pr_back |
| B3 | tt 05:41：**全部按钮按压严禁出现方块阴影**（包括设置行整行灰底） | — |
| B4 | tt 05:43：**全部按钮 / 开关都没有震动反馈** | — |
| B2 | 资料卡按下整卡变灰；设置行整行灰（偏 Android 默认 indication，不是我们设计的反馈） | pr_profile / pr_row |

## C. 任务 / 模型
| # | 现象 | 证据 | 怀疑根因 |
|---|---|---|---|
| C1 | 「现在再试一下」→ 模型反问「再试哪个任务？」：**不知道之前的对话** | 截图 vc_now | 规划请求没带会话历史（或只带了本轮） |
| C2 | 「暂时没法把『微信』静音，它可能会出声」——实现细节甩给用户，且排在失败卡**后面** | 截图；log mute outcome=OriginalUnknown why=Unparsable | vivo 上读原静音状态的输出解析不了；提示文案/位置不对 |
| C3 | 微信：**虚拟屏上 0 个无障碍节点** → planning-view refused=no_elements_for_window → 一直空转到超时「这一任务的时间用完了」 | log vd-observe elements=0 | 微信在 VD 上不给 a11y 树；截图识别兜底开着却没接上/没触发 |
| C4 | 「看看淘宝」→「已安装的应用里没有找到淘宝」，但**淘宝装着**（首页快捷条还推荐淘宝） | 截图 w1 | 包可见性（queries）或应用列表来源不全 |
| C6 | 问「你能看到什么 App / 能看到多少 App」→ 只说几个，或直接报错「模型回复看不懂」；不给完整列表和数量 | tt 11-23 05:32；log 05:32:22 plan-failed kind=PARSE why=planner sent invalid JSON: not an object | 应用列表来源不全（同 C4）+ 提示词/工具没有「列出全部已装 App」的能力 |
| C7 | 「打开 Notion」→「整理笔记」→ 模型问在哪 →「Notion」→ 又问在 Notion 里做什么：多轮完全没上下文 | tt 05:37 | 同 C1（G3） |
| C5 | 「『微信』还没接上，现在只能操作 M0 Inbox」 | 截图 | 发送白名单只放了 M0 Inbox（设计如此，但 tt 要能用微信） |

## D. 浮窗 / 配对 / 设置
| # | 现象 | 证据 | 怀疑根因 |
|---|---|---|---|
| D1 | 悬浮小窗**花屏**（斜条纹），tt 也见过全黑 | 截图 vc_now | VD 帧 stride / 像素格式和绘制不匹配；黑屏可能是没帧或 secure |
| D5 | 任务（打开 Notion）完成后**悬浮小窗消失**；tt：只要虚拟屏上还开着 App，就应一直在 | tt 05:34 | 浮窗生命周期跟任务走，不跟虚拟屏走 |
| D2 | 配对成功后「找到配对服务，输入配对码」通知**还在、一直转圈**（008576 留在框里） | 截图 vp1 | RemoteInput 回复后没 update/cancel 该通知（ID） |
| D3 | 无线调试页「已连接」，但诊断「虚拟屏」「心跳」都是「—」 | w4 | 诊断数据没接/没刷新 |
| D4 | 设置首屏有时「无线调试 已断开」（05:16），之后「已连接」 | 截图 | 状态来源/刷新时机（待查） |

## 根因分组（代码定位后，11-23 05:36）
- **G1 导航（A1 A2 A3 A4 A5 E1）**：设置是一张从底部升起的 sheet（Sheet.kt RisingSheet），盖在抽屉和对话上；从抽屉进设置时抽屉没关（MainActivity.kt:381）；子页 AnimatedContent 只滑 1/3 宽度 + 淡入淡出（Settings.kt:80-84），旧页半透明时露出底层；子页没有 SaveableStateHolder，主列表回来重建、滚动归零（Pages.kt:52）；对话页没有返回处理；抽屉里没有定时任务入口。
- **G2 按压（B1 B2）**：自定义 PressIndication 写了但没装到 LocalIndication（PressFX.kt:126），普通 clickable 全是默认 ripple（返回键 Pages.kt:43-47，抽屉各按钮 Drawer.kt:300/323/356/360…）。
- **G3 对话上下文 / 应用列表（C1 C4 C6）**：LlmPlanner.plannerMessages 只发 system + 上下文 + 当前一句，**不带任何历史**（LlmPlanner.kt:117-131，EngineSession.kt:1135）——「整理笔记→在哪→Notion→在 Notion 里做什么」也是这个；「没找到淘宝」「微信还没接上」是模型自己编的（代码里没有这些字），说明给它的已装 App 列表（installedAppsForPrompt）不全或被截断；模型回长列表时不是 JSON 对象 → 「看不懂」（plan-failed PARSE not an object）。
- **G4 静音（C2）**：appops 读原状态时没拿到退出码标记（ShellCommands.exitCode → Unparsable，Audio.kt:252-261 / Accessibility.kt:39-57），每个任务都把失败那句话发给用户（EngineSession.kt:1850-1863）。tt：静音应做到；实在不行**只在第一次提示一次**，是 App 底层的事，不是每次都说。
- **G5 截图帧（C3 D1）**：helper 从 RGBA ImageReader 拷帧时 copyPixelsFromBuffer **不管 rowStride**（helper Main.java:357-385）→ 花屏；同一路帧给 OCR/识图兜底，log「ocr-fallback outcome=no_capture」→ 微信 0 节点时兜底拿不到图，只能空转到超时。
- **G6 浮窗生命周期（D5）**：浮窗跟任务走，任务结束就收；应跟虚拟屏上还开着的 App 走。
- **G7 配对通知（D2）**：成功后只发 4712「配对成功」，4711（带 RemoteInput 的输入框）没有显式 cancel（PairingForegroundService.kt:278-305）。
- **G8 诊断（D3）**：VdLink.diag 没有任何写入者（VdPages.kt:48-49），永远是「—」。
- **G9 性能（A6）**：真机装的是 debug 包；仓库里本就有给手机用的 release 配置（不可调试、R8、debug 签名）。

## F. 视觉
| # | 现象 | 要求 |
|---|---|---|
| F1 | 对话页顶部角色和导航按钮下面，消息是直接被切掉的 | tt：顶部（角色 + 导航）应**浮在消息上面**，消息从底下滚过；加入**液态玻璃** |

## E. 信息架构
| # | 现象 | 要求 |
|---|---|---|
| E1 | 「定时任务」藏在设置里的一行 | tt：应是**左侧栏单独入口 + 单独页面**（和「对话」并列） |

## 待查（这次没走到）
语音通话全流程、外观页切角色、首页快捷条点击、通知点击回跳、深色模式、TalkBack。
