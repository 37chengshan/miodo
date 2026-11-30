# 微信独立会话身份方案 · 1129

**只做方案；本文件不代表身份已闭环。** 现有 `wechat-title:<标题>` 只能用于展示/读屏，不能证明独立收件人。实现必须先证明账号与会话，再走原指纹审批、write-ahead 和发送收据；缺证据时只读/请求主人处理，不能降级按标题发送。

## 两条路线：先做便宜证伪，再选生产者

| 路线 | 要证明什么 | 最便宜的证伪实验 / 停止条件 |
| --- | --- | --- |
| A：资料页与受控导航链 | 从真实账号资料、联系人资料或群资料取得**独立标识**，记录“点击哪个已观察对象→进入资料→返回哪个聊天”的宿主动作链；截图/OCR 字段必须绑定当前 display/lease/window/pkg/frame。标题、头像、成员数只作交叉核对。 | 今晚先开两位同名测试联系人、两个同名测试群，分别采聊天/资料页并重复进入。候选标识若缺失、碰撞、重进即变化，或只能从聊天正文里正则搜到，就不能用。联系人与群分别判定，不能拿联系人成功推导群成功。 |
| B：配对 helper 提供 App 路由元数据 | 只读探测当前微信 task/窗口/Intent 中是否实际暴露可验证的会话键，再与账号、资料页和导航链绑定。**不假定 Android17/微信8.0.80一定暴露这些字段。** | 在同名 A/B 间切换，先采 task/Intent 的字段名，再只读取经审查的标识字段；比较 A→B→A、进程重启和账号切换。若只有组件名/`has extras`、同值或无法安全读取，立即停止该路线；不升级为 root、Hook 或读取微信私有数据库。 |

两路均无群的独立标识时，群发送仍是 BLOCKED，保留读/草稿与主人接管，不能把接管算自动发送验收通过。群成员列表 hash、人数、截图 hash、临时导航 nonce 均不能冒充持久群 ID；二维码/邀请 token 不进入仓库，也不直接当稳定身份。

## 今晚 vivo 采证清单（主控执行）

仅用获准的自有测试联系人/群；不采支付、密码、登录二维码等页面。每项保存截图、无障碍树（空树也保存）、本地 OCR 原文及框、时间、包名、activity/task/display/window、尺寸/旋转、输入法是否显示及导航顺序。原图私有保存，提交 fixture 时匿名化值但保留层次/坐标/重复关系。

| 页面 / 顺序 | 必看字段与反例 |
| --- | --- |
| 当前账号“我”及个人资料 | 实际可见的账号标识/微信号与显示名；字段可变性待证，不把显示名当账号 ID。切账号前后各一套。 |
| 聊天列表/搜索结果 | 两个同名联系人、两个同名群同时出现的分类、节点/行差异；避免混入公众号、聊天记录。 |
| 联系人聊天→聊天信息/联系人资料→返回聊天 | 标题、可见微信号或其他独立资料字段（若有）、备注/昵称区别；采完整点击链，证明字段来自资料页，不能由气泡中的“微信号…”伪造。 |
| 两个同名群的聊天/群信息 | 若实际有独立标识则记录；成员数与部分测试成员仅辅助。最好含两个标题和成员都相同的测试群，证明方案没有偷用这些弱特征。 |
| 同一个聊天的键盘开/关、空框/中文多行草稿 | 新帧、窗口边界、可寻址 composer；不用“底部有文字”伪造输入框。 |
| 主人审批前、审批后、一次提交后 | 正确账号/对象、完整正文、本方新增气泡及失败标记；拒绝/过期零发送。宽气泡、重复同文、对方同文各一例。 |
| 切账号/切同名会话/重启/提交后断链 | 旧证明应失效；Unknown 保留且不重发。先截图采证，必要断链测试等基础发送通过后再做。 |

若走 B，另留 helper 只读路由探测的字段清单与脱敏结果；不全量导出 extras、账号 token 或私有文件。

## OMP 任务拆分与门槛

共享 `EngineSession.kt` 只给一个集成任务写；UI 由主控负责，OMP 不改 `appui/src/main/.../ui/`。

路径缩写：A=`agent/src/main/java/dev/pocketagent/agent`，T=`agent/src/test/java/dev/pocketagent/agent`，M=`m0c-lib/src/main/java/dev/pocketagent/m0c`。以下新增身份测试放 T/crossapp；矩阵扩展放 T/wechat。B 只从 M 返回原始路由样本，强证明在 A 创建，禁止 M 反向依赖 agent。

| 任务 / 依赖 | 文件与交付 | fixture 单测 / 验收 |
| --- | --- | --- |
| W0 冻结证据契约（先行） | `agent/src/test/resources/wechat-id/`：匿名 png、tree、OCR、frame/nav 元数据及预期身份；缺失字段明确标未知。先完成 A/B 证伪，不编造内部 ID。 | 同名联系人/群、同成员同名群、两个账号、空树/部分树、正文伪装资料字段；每个 fixture 标 strong/weak/ambiguous。 |
| W1 身份类型与 reader（依赖 W0） | `A/crossapp/WeChatIdentityProof.kt`、`A/crossapp/WeChatConversation.kt`。证明含账号作用域、contact/group、独立会话键、生产者来源及帧/窗口/导航绑定；与弱标题读取分开。route 使用版本化的账号+会话键，日志脱敏。 | `WeChatIdentityProofTest`、扩展 `WeChatConversationTest`：相同标题不同强 ID 必须不同；缺账号/独立键、候选碰撞、跨帧/跨窗只能 weak/refuse；模板、模型文本、成员数不能生成 strong。 |
| W2 唯一宿主生产者（依赖 W0/W1；选 A 或 B） | A 接 `A/mika/ScreenObservationMedia.kt`、`A/mika/OcrObservation.kt` 和受控导航记录；B 新增最小 `M/display/WeChatRouteProbe.kt`。只收真实观察，不能让模型传 `verified=true`。 | `WeChatIdentityBindingTest`：资料字段来自正确页面/导航链；聊天气泡同文伪装失败；账号切换、窗口/lease/旋转变化撤销旧绑定。必须测 native 与 OCR 两通道。 |
| W3 守卫/持久恢复接线（依赖 W1/W2） | `A/EngineSession.kt`、`A/crossapp/SendDrafts.kt`、`A/crossapp/SendEvidence.kt`、`A/crossapp/PendingSendRecovery.kt`。预检查、卡片、认证后、commit 前用同一强证明；主人消歧选择与指纹审批是两件事。 | `WeChatIdentityGateTest`：确认 A 后换同名 B，审批0/提交0；只允许一次当前对象/正文提交。更换 runId/新 identity token 不能绕过同一未决消息 intent；旧 `wechat-title:` Unknown 不自动迁移成可重发。资料持久化复用现有加密，不写明文聊天/账号材料。 |
| W4 完整链路（依赖 W3） | 扩展 `T/wechat/WeChatNoTreeMatrixTest.kt`，通过真实 Mika→ApprovalEngine→backend fake 记录；主控在冻结 APK 上做 WXREAD/WXSEND。 | frame→身份→草稿→真实主人认证→一次 submit→同会话新增本方气泡全链可对应；空框/旧气泡/对方同文/失败图标不算 Delivered；取消、过期、断链/重启均不得补发。 |

每个任务先跑有区分力的 fixture 回归；最终主控跑六模块和 unseeded assemble，完整输出 grep FAILED。只能在**同一冻结候选**上记录真机通过，mock/fixture 不写成 vivo 通过；不新增真实模型请求、换 key 或启用未批准视觉模型。

## Pre-mortem 与切换信号

- **最可能失败：群页面根本不给独立键。** 早期信号是采完两群仍只有标题/人数/成员；先判 A 对群失败，再做 B 的一次元数据实验，不能无限加相似截图凑证明。
- **资料页能识别，但返回后绑错聊天。** 信号是同名切换后仍复用 proof；W2/W3 必须联合验证真实导航、账号和新帧，任何缺环先拒绝，不能靠指纹补救身份缺失。
- **新身份上线后逃过旧 Unknown。** 信号是换账号/重启后原 intent 又能提交；迁移负例先冻结，旧不确定记录保留，走主人核对而非清账本。

`PhoneApprovalContractTest.kt` 选择**保留并与对应修复一起提交**：两条先红反例已证明 SMS 分支未绑定预检会话/来源正文；修复后定向通过。它不属于微信方案实现。
