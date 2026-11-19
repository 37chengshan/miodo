# VD-INTEGRATION v1 · 喵办虚拟屏

一句话启动任务。目标 App 在独立虚拟屏运行，聊天显示实时画面和逐步结果。首验设置查 Wi-Fi，再验 M0 Inbox 单次发送，最后验微信给 tt 小号发一句话。App 无法进入虚拟屏时，用户可选主屏 hands-off。设备层采用 PhoneGo 的 Kotlin/Java 源码，循环使用 Kotlin，交付单 APK。App maps 和宏回放留到 M-D。

## 证据与判断

**已知事实**

- [VD-SPIKE](/Users/cc/code/pocket-agent/loop/specs/VD-SPIKE.md) 记录 API 34 AVD 上通过 host adb 建屏、`am start --display` 启动 Settings、观察节点、单次 `ACTION_CLICK` 和 PNG 帧。helper 自带 launch 返回 UID/package 不匹配。探针直接点击节点，覆盖范围到语义点击原语为止。完整审批、微信、SetText 和 App 内配对仍待验。
- Android API 30 起可按 display 读取交互窗口，窗口列表可能只剩模态窗及仍有输入焦点的窗。公开启动 API 受调用者、display flags 和设备功能约束。无线调试的配对授权与 mDNS 发现属于不同阶段。来源：[AccessibilityService](https://developer.android.com/reference/kotlin/android/accessibilityservice/AccessibilityService#getWindowsOnAllDisplays())、[ActivityOptions](https://developer.android.com/reference/android/app/ActivityOptions#setLaunchDisplayId(int))、[ADB](https://developer.android.com/tools/adb)。
- 现有 `ApprovalEngine.submit` 起手重新观察，`request.observationGeneration` 目前只检查非负；审批后及 commit 前会重采并核对目标和效果。commit 还会检查内容版本、最后观察代数和 stop，并在一次物理提交前消费 token、写 journal。现有 target digest 不绑定按钮标签，DeviceInputBackend 记录的是 prepare 时读到的标签，而 prepare 在认证返回之后；同窗同 ref 的标签变化需要新增 VD 回归。当前窗口、IME、坐标范围和 own-UI 归属入口依赖主屏；`EngineConfig.recipientRef` 和 `EffectVerifier` 依赖聊天结构。

**推断与粗概率**

| 判断 | 主观概率 | 依据与会改变判断的证据 |
|---|---:|---|
| API 34 的 M-B 可做成 Settings 查询和 M0 Inbox 安全发送 | 约 80% | 原语已见，仍需跑完整 gate、虚拟屏 SetText、回读和 journal，任何一次跨屏副作用即否决。 |
| API 37 真机可稳定建屏并独立启动微信 | 约 50% | helper 依赖非公开入口，OEM 启动策略、焦点和微信的多屏行为未知；连续三次冷启动隔离通过后再提高判断。 |
| 微信首轮即可实现可归因的单次发送 | 约 35% | 除建屏外，还需要稳定、唯一的会话标题和编辑器，以及新增气泡读回。只要有一项缺失就按 I5 交回。 |

**未决**包括 API 37 配对和重连、实机 helper 权限、直播安全遮挡、微信会话身份、SetText 和出站气泡证据。概率来自一次既有 spike 和源码审查，没有设备复测。

## 不变量与责任层

| 不变量 | 责任层和约束 |
|---|---|
| I1 每次敏感写入经过现有 gate，敏感点击只做一次无障碍节点 `ACTION_CLICK` | S3 沿用 `ApprovalEngine → DispatchGate → InputBackend`，保留认证、token、journal、readback、stop 和 UNKNOWN。SetText 走节点并回读；S4 无物理输入接口。 |
| I2 限定 shell 能力 | S1 raw transport 留在实现内部；S2 暴露建屏、关闭、显式启动、取帧。v1 的 VD 点击、设置文字、滚动均走节点。坐标和全局 Back 在首个 VD 实现禁用；若以后引入手势，需要同 display hit-test、gate 判 `NONE`、显式 display 注入和真机负例。 |
| I3 display 范围内保留 hit-test、own-UI、blocklist、凭证保护 | S3 每次观察、目标、命中、归属和回读都限定同一 display；S4 只投影过滤后的节点。S2/S4 直播另设像素准入。 |
| I4 单 APK、源码构建、凭证留在本机 | S1 私有存储、撤销清理；S2 固定上游 commit，保留版权，构建时由源码生成 helper 资源；M-A 仅有接口、Fake 和 MIT 归属。 |
| I5 缺证据就停止 | S1/S2 失效立即作废 lease；S3 缺窗口、节点、作用域或唯一身份时拒绝；S4 无法证明效果时暂停给用户核对。 |

## S1 · 配对与连接

`Unpaired → Pairing → Connecting → Ready(connectionId)`。配对由用户显式开始，配对码只进内存中的配对通道。首选用户输入；若后续做系统弹窗读取，只能在用户发起的当次配对期间使用专用通道。PhoneGo 的 `PairingService` 有配对码日志及 Intent 调试参数，`Pairing` 会记录证书。集成时删除这些输出和调试入口。新私钥与证书确认 TLS 可用后落 App 私有存储，关闭备份；配对码、证书和私钥不进入普通观察、模型、状态流或日志。

`Ready → Disconnected` 立即令旧 connectionId、helper、lease、ref、帧和审批失效。已配对走有限次带抖动的重连；发现只接本机 adbd，mDNS 只提供候选。建立 Ready 之前要确认端点属于本机 adbd。上游 `AdbShell` 与 `Pairing` 的 trust manager 接受任意证书，TLS 成功本身无法证明端点身份。M-B 要先确定平台可验证的本机身份依据，并用假服务反例验证拒绝行为。必要时仅对 loopback 做有上限的候选探测，停止后关闭所有 socket。区分网络丢失、无线调试关闭、授权被撤销和可重试超时。撤销或忘记必须先取消正在进行的连接并清除本地凭证，提示用户在系统的已配对列表撤销。所有回调带 attempt ID，过期回调不能让状态回到 Ready；每次 Ready 使用新 connectionId。按键重试或服务恢复只恢复连接，任务要重新建屏、观察和规划。

## S2 · 建屏、启动与画面

`VirtualDisplayLease` 绑定非零 displayId、leaseId 和 connectionId，由服务的任务资源管理器持有，按 lease 校验命令。helper 的源码、单 APK 内 assets 打包和进程管理在 M-B 接入。协议需有边界、超时、大小上限、退出确认和幂等 close，部分初始化失败也回收资源。开 App 由可信包名解析成明确组件，先过 blocklist/own-UI 规则，再请求 `am start --display`；模型参数不能拼任意 shell。启动成功要由同 lease 的无障碍窗口确认目标包；返回成功但目标在 display 0、目标缺席或 ACK 丢失，都归 `Uncertain`。host adb 仅供 M-B 测试注入。

帧按 lease 和捕获时间标识，只供当前任务的本地画面，约 2 fps、latest-only。等待目标可见才开始取帧；遇到敏感字段、系统认证/权限页、blocked 包、未知窗口、黑屏/安全内容、遮挡无法判定或 display 已变时清空。完整 display 帧在证实像素能与当前安全窗口范围关联之前，保持禁用；S2 原始像素不能直接成为 S5 数据源。帧不会进入模型、journal、云侧和历史聊天。

**降级契约**。API 37 helper 不可用、明确拒绝启动或虚拟屏不可观察，先停掉 VD action admission，撤销审批和 ref，清空帧并关闭 helper。只有启动已确定未发生，或用户已核对不确定结果后，才可由用户选择 hands-off。display 0 用新 epoch、backend incarnation 和 fresh observation，沿用现有主屏路径；暂停期间不发旧 action。若已有敏感 action 进入 write-ahead/commit 或 ACK 不明确，维持 UNKNOWN 并交 owner 对账，切屏和重连都不触发重发。主屏也缺节点时只交回手动处理。

## S3 · 按 display 改造观察及 gate

M-A 为 `ActionTarget`、`Observation`、`Window`、`Element`、`OcclusionWindow` 加末尾默认 `displayId = 0`；老 caller 和主屏 digest 兼容。收集路径由可信 task route 绑定 display/lease，不能从模型或 target 自动选 display。M-A 的 Android backend 仍仅支持主屏，现有 engine 拒绝非零 target 或含跨屏成员的主屏快照；M-B 要把该拒绝收窄为校验已绑定的 VD backend，完整通过以下条件才开放。

1. 单个 `DisplayObservationBackend` 实例固定一个 display/lease；`currentStamp()` 仅在当前快照仍有效时返回；helper 或连接重建即换 incarnation。应用窗、IME、遮挡窗、尺寸、resolveNode、SetText 回读和 effect verification 全部从这个范围取得。display 0 保持原路径，VD 用 `windowsOnAllDisplays[displayId]`，缺失/空/错屏时返回不可观察。平台窗口入参保留真实 display ID，并归一为当前 bottom-to-top 契约，避免反向认错 foreground。
2. 命中按 `(displayId, windowId)` 比较并保留未知 owner 的遮挡窗。没有可信几何或同屏窗口时拒绝坐标路径。own-UI 归属缓存按 `(displayId, windowId)` 存，窗口消失/换 lease 即清除；只白名单已确认 display、组件、task affinity 的 Inbox。不能用另一屏的 top task 给 VD window 补归属。主屏授权弹窗不进入 VD 快照，但其事件先继续走全局保守 content fence；证明确属另一屏后才考虑降低误失效。
3. VD 绑定真实 windowId 和同快照内唯一 ref。重复 view id、窗口缺失或跨屏只够确定 App 时都交回。目标 digest、语义 identity、preparation/rebind、最后 admission 和 journal 均绑定 display。审批时从已观察节点冻结按钮语义，认证返回与 commit 前分别核对。display ID 可复用，审批还须绑定同 lease 对应 incarnation。恢复读到 VD dispatch 时必须验证原路由的可归因证据，M-B 默认交回对账；历史缺 display 字段的记录仍按主屏解释。
4. 通用模型只提节点操作，recipient/body 和可归因效果仍来自可信 App-specific 证据。M0 Inbox 继续现有证据规则，微信需要从同一会话窗唯一解析标题、编辑器和出站气泡，拿不到就交回。支付、删除和其它提交同样经过敏感分类，当前聊天 digest 无法描述它们时拒绝执行。

## S4 · 每步观察与提交

一个 task 同时一个 step。可信 launcher 先选定 App；循环在同一路由上执行 `observe → redact → model → bind → submit → settle → observe`。模型只看到当步可见节点的临时 ref、简化角色、可分享语义，输出 `tap(ref)`、`type(ref,text)`、`scroll(ref,direction)`、`wait`、`done(answer)`、`ask_user(question)`。模型可建议初始 App，运行中需要换 App 或 Back 时交回 owner；M-A 没有任意包启动或全局 Back 工具。

- S4 从同一不可变观察以真实窗口/包构造 ActionRequest，填入其 generation。模型的临时 ref 只在这一轮有效。模型返回后，绑定层检查该视图与当前 task/epoch/display/incarnation/generation/contentVersion 一致，ref 唯一且窗口匹配。只要模型推理期间发生失效即丢弃提议并重新观察，禁止把旧 ref 换标新 generation。preview 不通过引擎的观察代数刷新。
- M-B 引擎在入口再次核对计划快照身份和最新未失效版本，在自己的 fresh observation 验证 target 所在窗口、身份及提交前语义。fresh capture 可以升 generation，审批合法性由原 task/epoch/lease、重新计算的 target/effect、expiry 及最终 content fence 保证。审批 UI 引起的全局版本增长允许重新采样并核对；收件人、正文、按钮语义、窗口或 lease 已变即撤销本次授权。最后一次核对后又失效则零物理提交。
- 只有 gate 返回 `COMPLETED` 才进入下一步，之后等待稳定和 fresh observation。approval 被拒、SetText 回读失败、stop、UNKNOWN 或无法归因均交回。write-ahead 之后退出或超时只做对账。wait/重规划要受同一总预算限制，起始建议 12 个模型回合、90 秒执行时间（认证另受现有 TTL 约束）、连续 3 个相同观察和无进展便交回。预算与卡住检测在 M-B 落实。
- S5 通过 `AgentSession.liveFrame: StateFlow<LiveFrame?>` 读当前 Bitmap、seq、displayId 和可选的归一化 Tap，步骤沿用 `Row.Task.steps`。由主控定义这些接口。步骤状态来自 gate 结果；`AgentSession.takeOver()` 按 S2 降级契约切到主屏，stop 使用现有引擎停止机制并释放帧和任务资源。

## 替代路线及最便宜的证伪实验

| 路线 | 实验与淘汰线 | 成本 |
|---|---|---|
| 按 display 绑定一组 backend 实例，核心保持单路由；可与在每个设备方法都传 displayId 的实现比较 | JVM fixture 给两屏相同 pkg、windowId、ref 和坐标，在观察、审批、最终回读各切换一次。任一跨屏匹配或一次物理提交即淘汰该实现。 | 约 1 小时，零设备。 |
| 把预览降到目标窗口的公开截图 API，helper 保留建屏 | 在后续已授权 API 34/37 设备测试中，截 Settings 窗口并将遮挡和 FLAG_SECURE 放进用例。10 次采样中有主屏/安全窗内容，或稳定画面低于 1 fps，即淘汰；返回受保护状态可用作降级。参见 [AccessibilityService 截图接口](https://developer.android.com/reference/kotlin/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(kotlin.Int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback))。 | 约 30 分钟，先做一台已授权设备。 |
| API 37 用公开 `DisplayManager` 建 own-content display，显式 public launch 能力探针 | 在 M-C 用最小 Settings Activity 探针观测 window display ID 和主屏焦点；权限拒绝、启动被放到 display 0、黑屏或主屏失焦任一出现即结束这条分支。公共 display 权限取决于 flags。参见 [DisplayManager](https://developer.android.com/reference/android/hardware/display/DisplayManager#VIRTUAL_DISPLAY_FLAG_PUBLIC)。 | 约 30 分钟，一台 API 37。 |
| 先在脱敏观察记录上做模型工具 shadow replay，再开放真 UI 操作 | 从同一条 Settings/Inbox 记录生成 stale ref、重复 ref、按钮换标签三个反例。任一提议被绑定，或一半以上正常导航回合都无法形成唯一节点操作，即延后 live 验收并修 binder/工具契约。 | 约 1 小时，零设备。 |

## Pre-mortem

最可能惨败的情形是 vivo 上 helper 能返回 display ID 和 PNG，微信实际复用主屏 task 或无法得到可识别的目标会话；团队把启动回执和画面当成可以发送的证明。最早信号是 `am start` 成功而目标包只在 display 0、同 lease 的活动窗为空、首次轮询黑帧、SetText 回读为空、标题/ref 在连续观察中多义。M-B/M-C 在 launch 后先断言目标屏和默认屏 sentinel，再验 SetText 与审批；任一错屏事件立即停止。不确定发送只交回核对。

另一个高影响失败是审批耗时、系统窗口变化和重连使送出的动作越过原 lease；早期信号是 stale-generation/handoff 集中在 auth 返回、effect digest 不一致、同一 action 有两次物理提交或未知结果自动回落主屏。以每条 journal 对照 physical event 日志，错屏或重复一次即停；全局 fence 的误拒属于下一轮诊断。

## 里程碑

- **M-A（本次）**：S1/S2 端口、状态和 Fake；S3 display 字段、匹配边界与主屏 fail-closed；S4 当步 ref 绑定和 UI 读流类型、Fake。纯 JVM/Android host 单测。生产连接、helper、设备采集和模型循环尚未接线。
- **M-B（模拟器）**：host adb 替代配对。Settings 读结果及 M0 Inbox 审批一次只发一次；覆盖双屏同名、失效、重连、审批后改收件人/正文/同 ref 按钮标签、stop race、ACK 丢失和已提交后重启。验收零越屏、零重发。
- **M-C（tt 在场）**：API 37 App 内配对和重连，验证建屏、主屏隔离、微信的 SetText 与审批证据；输出一条可核对的成功案例或明确的 hands-off 原因。
- **M-D**：maps、宏回放。
