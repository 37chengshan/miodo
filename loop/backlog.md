# Backlog（主控维护）

## Sessions（最多 5 个；2026-11-17 15:26 更新）
| 名字 | dispatch（最新） | 终端 | 用途 | 状态 |
|---|---|---|---|---|
| A omp | ctx_0726ecd4021c（18:20 A-fix1 msg_4aa55ef0bb2f） | term_37aabf47-1f81-4e69-82f6-fbb3091d1f2c | m0c / agent / 安全闸门 | A-fix1：OCR 8 条 + rebase 到 integrate（/tmp/pa-a，audit/a-merge） |
| W1 omp | ctx_bf01fd248534（前 ctx_651c9c5f78b9） | term_4fa13217-9df4-48f0-965f-fe580560a391 | 客户端 / 协议 / 密钥 / 逻辑 | BCD-B（/tmp/pa-b，audit/bcd-b）；F 与 VOICE 已交付待合 |
| W2 omp | ctx_3fda3e9ad3ef（前 ctx_805be275e0ed） | term_072cea1b-bd50-4f23-8b6e-c350c49362e3 | 渲染 / 动效 | BCD-D（/tmp/pa-d，audit/bcd-d） |
| Codex | ctx_bf17553b004c | term_5c74e701-… | 已退役（审查改用 OCR） | 保留，不再派活 |
旧的 W1、W2 终端（term_0532…、term_b5b5…）已经退出。Orca run：`run_b96916f5d8d4`（新会话先 run-use）。

## 队列（状态：todo / doing / review / done / blocked）
| id | 任务 | 依赖 | needs_device | 状态 | 验收证据 |
|---|---|---|---|---|---|
| T1 | M0-D oracle v2：runner 扩展 + SDK 通过全部 31 个 case | — | no | done | SDK 31/31，主控 08:57 重跑过；OkHttp 正好挂 3 个新 case |
| T2 | M0-D：R8 release APK 体积，模拟器上验证压缩后能跑 | — | no（模拟器） | done | OkHttp +258 KB 对比 SDK +15.4 MB，两个包压缩后都能跑；APK 大小主控核对过 |
| T3 | W1 修 OkHttp，让它也通过 31 个 case | T1, T2 | no | done | OkHttp 31/31，主控 10:09 重跑过 |
| T4 | M0-D 收尾：在 OkHttp 和 SDK 之间做决定，写进 findings；Codex 审 `m0/llm/` | T3 | no | doing（第 1 轮：Codex 结论是「OkHttp 暂定，安全门槛没过」→ oracle v3 共 55 个 case → W2 改 runner、W1 改实现 → Codex 复审） | |
| T5-A | M0-C：`:m0c-core`（合同类型、单一派发闸门、审批、停止、Journal，纯 JVM）+ `:m0target` 测试 App；oracle 是 loop/specs/T5-scenarios.json | — | no | done | 39/39（19 个场景 + 7 行变异 + 11 个单测），主控 10:20 新跑过 |
| T5-P | M0-C 原型：在模拟器上验证「ApprovalActivity 自成任务栈 → BiometricPrompt（PIN）→ finish 后回到目标」，确认前台包名 | 模拟器空闲 | no（模拟器） | done | AOSP API 34 上 Q1–Q5 全部通过，见 m0/proto-auth/NOTES.md；vivo 真机还要复验（加进 D 批） |
| T5-B | M0-C：`:m0c` 无障碍服务和流程胶水（先用占位 UI）+ 模拟器上的 E2E（a、e、g、h 和认证往返）；进程内故障钩子，不用 force-stop | T5-A, T5-P | no（模拟器） | done | E2E 11/11，主控 11:04 重跑过；commit d1c15a6；发现 C1（认证弹窗盖住胶囊） |
| T4b | 冻结 HEAD 后重建 release APK（记哈希），在 Android 自带的 org.json 上回放 tool call 和故障 case（Codex 指出的证据缺口） | T4 | no（模拟器） | done | 17/17 在 R8 release + Android org.json 上通过；APK okhttp 286,281 B（sha256 记在 apk-size/NOTES.md） |
| T5-UI | 胶囊 + ApprovalActivity 的正式 UI（主控，按 ui-37-design 全流程；悬浮窗的 Compose 要接 lifecycle 和 SavedState owner） | T5-B 场景全过 | no | done | 已接进 M0cService，E2E 14/14；TalkBack 退步留到 M1 |
| T6 | 读屏序列化：把文字聚合到可点击节点上（D2），加单测 | — | no | done | --agg 24/24（基线 22/24）；M1 时放进 Kotlin 的序列化 |
| T7 | M0-F 文档：出处清单、Safety Go 确定性用例清单 | T5 | no | todo | |
| T9 | 自动模式（白名单免确认，模型只能升级，支付必须认证）：草案在 specs/T9-auto-mode-draft.md | T5-fix 复审通过 + tt 的 3 个决定 | no | doing（主控：调研中） | tt 已定：模型只能提议、主人认证后才降级；安静发送；微信要支持（备注名 + 头像哈希 + 设备上 OCR） |
| T10 | 主 App 的 UI 和动效：和 iOS 版对齐（净室：两个读者 haiku + omp 各自独立写行为规格 → 主控交叉合并 → 方向卡 + 我们自己的风格 → tt 选 → Compose 实现） | — | no | doing | 不复用 Poki 的 UI 代码、动效参数和品牌（PLAN §6.1） |
| P0-push | **第一次公开推送前**：tt 的昵称已经写进了已提交的文件（goals.json 的题目文字、UiGalleryActivity 的样例数据，results JSONL 里可能也有）→ 换成占位符，并在建远程仓库之前清理 git 历史 | — | no | todo | 挡住推送 |
| D1 | M0-B 剩余项：收集提交类按钮做规则召回（≥ 60 个）；5 种输入框 × 文本变体；微信聊天页标题和输入框能否读到（小号） | — | **yes** | todo | |
| D2 | M0-E vivo 生命周期矩阵：清后台、重启、过夜 8 小时、force-stop；固定任务 | T5 | **yes** | todo | |
| D3 | 用小号重新截干净的微信、支付宝页面，补跑评测 | — | **yes** | done | 支付宝小号 g33–g43、微信分身 g44–g51，都已完成（findings D3 / D6） |
| T8 | 只有截图时的坐标定位：对照实验（叠网格 / 两段式裁切放大 / 换模型），拿微信分身那张图和 g44–g51 离线跑 | — | no | done | 像素坐标：微信 23/24、淘宝 11/15；严格 ref 命中掉到 14/18（要盯） |
| D4 | vivo 真机复验 T5-P：无障碍服务拉起 ApprovalActivity 时，会不会被 vivo 的「关联启动」弹窗（F3）或后台启动限制拦住 | T5-B | **yes** | todo | |

- 2026-11-16 规则（tt）：只把重大、有争议或影响很大的决定拿给 tt；我有推荐、或者比较确定的，自己定，写进 specs，不再让 tt 二次决定。
- P0-push 擦除清单追加：loop/specs/T10-poki-behavior-spec*.md 的文件名和 Sources 行带有品牌名 → 推送前重命名或删除 Sources 行（规格正文可以保留）；scratchpad 里的 poki-src 不进仓库。
- 2026-11-16 22:05 tt：T10 视觉形象选原创小角色（参考图 art/ref/，不照搬）；公开说明「Poki 的 Android 移植」，AGPL 部分可以直接移植；iOS 审批做法记作参考，M1 体验差再换。ART-1 Codex 在跑（ctx_069c5d9863ea）。
- 2026-11-16 22:20 T5-fix3 已提交 47f1bdc，core 77/77、E2E 19/19（主控重跑过，oracle 文件没改）；已发 Codex 第 4 轮。
- P0-push 追加：art/ref/style-ref.jpg 是第三方图，永远不入库；只有 canon.png 和由它生成的帧可以入库。
- 2026-11-16 22:33 Codex 第 4 轮：M0-C 不过（generation 不代表设备内容的版本、epoch 可能回退、admission 里有多次 SET_TEXT、rebind 合同和 admission 矛盾）。E17 结案（合法的失败即关闭）。改走：安全声明重新划定范围（C1–C3，残余时间窗要实测）→ 先和 Codex 对齐 → A 先写出会挂的测试，再修 → 第 5 轮。第 5 轮还不过 → 让 tt 在这几个里选：带限制通过（只在模拟器/测试 App 上，Safety Go 保持关闭）/ 缩小支持的敏感动作范围 / 再加几轮。
- 2026-11-16 22:50 第 5 轮合同冻结（loop/specs/M0C-r5-contract.md：C1'–C3'，K01–K12，A01–A08）；A 开始 T5-fix4。
- 2026-11-16 22:55 ART-1 完成：13 种状态 × 6 帧 = 78 张 512 透明 PNG + sheet + contact（art/mascot/，目前在 git-ignore 里）。主控看过总览图，没有明显走样；预览 GIF 放在 scratchpad。已知问题：每一帧是单独生成的，帧和帧之间描线有细微抖动 → Compose 里先用交叉淡化 + 轻微位移/缩放来平滑，真机上看手感（未验证）。
- 2026-11-16 23:04 tt 决定：角色动画由 tt 自己用视频生成（提示词包 ~/Downloads/mascot-video-kit.zip，13 个动作，每个 3–4 秒，纯蓝 #0047FF 背景）；ART-2 已取消。处理脚本 art/tools/video2frames.sh（抠蓝底 → 15fps → 512 透明 PNG）用合成视频测过：背景 alpha=0，前景不透明。Codex 美术 worker ctx_5e63d157ec5e 空闲。
- 2026-11-16 23:15 tt 的视频 01–06 已处理 → art/mascot/v3（保持原始 24fps，不抽帧；待机、探头各 240 帧，其余各 96 帧）。抠像干净。问题：02 探头、05 拿手机、06 用手机镜头太近，纸箱被裁掉，眼睛偏蓝 → 等 tt 用 kit v2 重新生成（~/Downloads/mascot-video-kit-v2.zip，加了构图约束和 30fps）。tt 去上课了，Mac 可能没电，循环继续推进。
- 2026-11-16 23:35 角色 v4 汇总（art/mascot/v4 + manifest.json，24fps 原始帧）：idle/wave/thinking 用 v3；peek 用 redo；phone_pickup、phone_use、working 用 reroll（redo 那版纸箱被裁掉了）；sleep 用新视频。还缺：08 phone_show、09 waiting、10 success、11 fail、12 tap。wave/thinking 比 idle 小约 10%，Compose 里按每个状态单独缩放来修正。
- 2026-11-16 23:55 T10 原型第 1 版：worktree /Users/cc/code/pocket-agent-t10，分支 t10/ui-proto（8c5087b t10: appui prototype - home/chat/task card/approval card/composer, mascot player (native fps, streamed decode), rose/sage/cream tokens, zh+en）。模块 :appui（假数据，不接引擎）。已有：首页（猫猫 + 问候 + 快捷词条）→ 会话（头部猫猫兼任务状态灯）、消息整块到达、任务卡（步骤呼吸点、完成后折叠）、发送前核对卡（从输入框上沿升起）、发送/停止共用一个按钮。token：玫瑰粉强调 + 鼠尾草绿成功 + 奶油底，亮/暗两套，对比度 ≥4.5。模拟器截图：亮色 6 个状态 + 暗色 3 个，没有崩溃。角色帧按原始 24fps 边解码边播放，素材 21MB（M1 再压缩）。下一步：EN 示例数据、2 倍字号/伪语言压测、MO1 过渡细节、ApprovalActivity 入口、设置/引导页。App 名「小口袋/Pocket」只是占位。
- 2026-11-17 00:08 T5-fix4 主控核对：core 90/90（K01–K12 都有对应测试）；E2E 全套两次：第 1 次 E1/E9/E13 挂，第 2 次只挂 E1（都是失败即关闭，sent=0 → unknown）；E1 单独跑 3/3 通过。C3 里 snapshot 那一项 0/180（被截断，A 如实标了）。已退回 A 查根因，验收标准：连续 3 次全绿 + 冷启动一次。之后再发 Codex 第 5 轮。
- 2026-11-17 00:43 T10 压测：2 倍字号、en-XA、ar-XB、zh-CN 都截了图。修了：RTL 下步数「1 / 4」显示反了（改用 LRI 隔离，没截图复核）、2 倍字号下「新对话」折行。**事故**：主控在 A 跑 E2E 时占用了 emulator-5554（00:41–00:43），已经通知 A 作废这段时间的结果。规则：主控做 UI 截图只用自己单独开的 AVD/端口，不碰 worker 正在用的模拟器。
- 2026-11-17 01:08 T5-fix4 补充版：E1 根因是任务切换时的过渡中间帧（a11y 坐标偏了 100px）。主控核对：动画关着时全套 19/19；**动画开着时 E9、E13 挂了**（失败即关闭）。决定（主控）：敏感点击改成对核实过的节点执行 ACTION_CLICK，不再按坐标点；坐标手势只用于不敏感的动作 → T5-fix5 派给 A，验收要求动画开/关各连续 3 次全绿。
- 2026-11-17 09:07 T5-fix5 完成并提交 63192bd：敏感点击改为语义 ACTION_CLICK。core 93/93（K01–K15）；A 在 5556 跑：动画关 3 轮 + 开 3 轮 + 冷启动 1 轮全绿；主控在 5554 开动画复核 19/19，core 93/93。E16/E17 的失败是 Mac 睡眠导致的，已作废重跑。**Codex 第 5 轮（最后一轮）已派** → ctx_bf17553b004c。
- 10:31 **Codex r6b：⑤⑥ PASS，r6 六项整改全部闭合，M0-C 安全闸门定向复核收尾**（完整 K/A 未重审；真机 Safety Go 仍关闭；已放行原语窗口照旧记为已接受残余）。
- 09:45 T5-fix6c 已提交 4c31fa4（K19/K20 先红后绿；core 99/99 主控复跑；R5 5556 8/8 + 主控 5554 8/8）；Codex r6b 复核 ⑤⑥ 已派。
- 07:45 Codex r6：①–④ PASS；⑤ 持槽区异常漏 flight 槽、⑥ 旧手势回调提前唤醒新 latch → 派 worker A T5-fix6c（task_273f502c8d04）。残余窗口：已放行后、点击前正文被改仍可发出改后内容，属冻结 C1′/C2′ 已接受的「最多一个已放行原语」，收尾措辞不能写成「审批后任何变化绝不发送」。A10 publication 配对可加强（低优先）。
- 07:20 T5-fix6 已提交 da61a74（R5 5554 主控自跑 8/8 + worker 2×8/8，5556 8/8，core 96/96）；Codex 定向复核已派 dispatch ctx_12b7424e7c5f → loop/specs/codex-review-M0C-r6.md。
- 2026-11-17 09:55 **Codex 第 5 轮 FAIL**（loop/specs/codex-review-M0C-r5.md）。主控在源码里核实了三条：① 门卫读的是快照缓存的版本号（latestContentVersion 返回缓存值），审批后改正文发现不了，这是 C1' 的核心漏洞；② 无障碍事件只订了 3 类；③ A 声称已实现的「连续 3 次位置一致」检查根本没实现（报告与代码不符）。还有：测试工具的重试会吞掉第一次的失败证据；异常时 flight 槽位不释放；手势完成标志是全局共用的。决定（主控）：不按「有限制通过」收尾（因为第 1 条打穿核心承诺），派 T5-fix6，先写出能复现问题的 R1–R6 测试（在 63192bd 上必须红），再修。之后只请 Codex 针对这些问题做一次定向复核，不再开完整一轮。worker 汇报规则：每个机制都要给出 file:line 和对应测试，主控会对着源码核实。
- 2026-11-17 11:17 T5-fix6 只完成了一部分：修复都写好了，主控对着源码核实（实时版本号、9 类事件、位置检查确实生效、去掉重试、flight 槽位在 finally 里释放），core 94/94，A10 正文被改的场景结果为 0 发送。缺的：在 63192bd 上先证明测试会红；R2/R3/R4/R6 的专门测试；最终版本的 3+3+1 验收。已退回 A 补齐。之后 Codex 只做定向复核。
- 2026-11-17 13:30 **T10 v2 tt 反馈队列**（照 iOS 1:1，主控亲自做）：
  - [x] T10-a 深色下玻璃太重 → 以 iOS 模拟器实拍为准校准（iOS：Poki 气泡、结束的任务卡 = 实色 secondarySystemGroupedBackground；审批卡 = 玻璃 + amberSoft 色调；输入框/顶栏按钮 = Glass.regular）。iOS 模拟器构建在跑。
  - [x] T10-b 输入框多行：最多几行、增高方向、按钮贴底（iOS ComposerLayout：控件留在底边、编辑框向上长）。
  - [x] T10-c `+` 能上传什么（iOS Attachments.swift：图片、文本文件…）→ 照搬能力范围，Android 用 Photo Picker / SAF。
  - [x] T10-d 快捷词条怎么来、怎么设置（iOS HomeShortcuts：从你的历史会话和常用任务学；长按 编辑/忘掉；ShortcutEditor）。
  - [x] T10-e 提示词记录 + 一键发送（iOS 点词条只填进输入框、不直接发；记录来源 = HomeShortcutStore）。 — 307a746；流光改为 有任务时转、输入时原地呼吸、平时无（tt 07:00）
  - [x] T10-h EN/中文 × 2 倍字号压测（07:34）：首页、对话页、任务卡、胶囊、输入框都不溢出；长句由胶囊 260dp 上限和卡片标题省略号截断，可接受。
  - [x] T10-i tt 08:15 真机反馈：字体/输入框/悬浮卡片整体偏大 → 全局缩一档；称呼改由 AI 首句询问；加 App 图标；出 release 包（不可调试 + R8，帧率明显好于 debug）。
  - T10-perf 帧率优化（tt：真机帧率低）：先用 release 包确认；再查 HomeBackdrop/流光/玻璃 每帧重绘、Marquee withFrameNanos、猫猫逐帧解码；加 baseline profile；Macrobenchmark 量 jank。
  - T10-g 真机验：长按菜单/编辑卡在模拟器上 2–15s 才出现（swiftshader 主线程被动画占满，InputDispatcher 2.2s），真机确认手感与延迟。

- [x] T10-f 自定义名字（2026-11-17 完成，见 t10/ui-proto）（tt '2026-11-17' 要求写入）：首次打开引导加一步「给它起个名字」（默认 喵办/MeowDo）+「它该怎么叫你？」，均可跳过；设置里可改。
  用到的地方：首页问候「晚上好，{用户名}」、顶部名字胶囊、输入框提示「给 {agent} 发消息」、任务/审批卡中的 agent 称呼。
  strings 改为带 placeholder，中英同做；超长名字（20 字 / 30 chars）+ 2x 字号截图验收。顺序：T10-a 玻璃校准之后。

- [x] T5-fix6 R5 安卓套件（da61a74，07:20 复跑 8/8）（主控 2026-11-17 在 5554 跑两次）：#1 6/8（A01/E16、A06/E13 失败），#2 7/8（A01/E16 仍失败，A06 过）。E16-change-during-prep 稳定复现失败 → 派 worker A 查（worker 报告在 5556 上 8/8，需对比环境/时序）；A06/E13 偶发，一并看。日志：主控 scratchpad r5-main.log / r5-main-2.log。

## 2026-11-17 晚（主控，integrate 分支）
| id | 任务 | 依赖 | needs_device | 状态 | 验收证据 |
|---|---|---|---|---|---|
| T10-polish | 打磨轮（提示动画、按压、震动、复制、回到最新、测试连接） | — | no | done | cfe9a0d，5560 亮/暗截图 |
| T10-perf | 被盖住时停动画、edge 只在亮时跑、readiness 出主线程、profileinstaller | — | no | done | fbdd120，gfxinfo 118→0 帧 |
| T10-engine | appui 换 AgentSession（默认 Engine，--ez fake true 走 Fake），ViewModel，PrefsPlanner | — | no | done（前半） | b08d98b + 后续修补；无 key→LLM not configured |
| T10-notify | 进行中通知 + 补 POST_NOTIFICATIONS | — | no | done | 6521b25；后台结束的结果通知未验 |
| M1-fix2 | OCR 复审 9 条 + stop 保留 runId（主控复核加的） | — | no（5556） | doing（A） | 等 m1_e2e.sh 两次干净 + plan_running A/B |
| M1-restore | AgentSession/EngineSession 加 restore(rows)（非 busy），抽屉 open 去掉 Fake 限制 | M1-fix2 合入 | no | todo | |
| M1-i18n | EngineSession / AgentLogic 文案走资源（现在全中文） | M1-fix2 合入 | no | todo | |
| M1-real | 5560 装 post-fix2 的 m0c + m0target + appui，`--ez fixedPlanner true` 跑真任务；验后台结果通知、appui 后台时进程状态（dumpsys activity processes） | M1-fix2 合入 | no（模拟器） | todo | |
| M1-fgs | 若 appui 在目标 app 前台时被判 cached（事件/通知延迟）→ 任务期间前台服务；同时解决进程被杀后通知残留 | M1-real 结论 | 可能 yes | todo | |
| D5 | 真机日（tt 在场）：见 HANDOFF「真机清单」 | 上面全部 | **yes** | todo | |

## 2026-11-17 夜：AUDIT 包 + loop v2
| id | 任务 | 依赖 | needs_device | 状态 | 验收证据 |
|---|---|---|---|---|---|
| LOOP-GPU | 模拟器换成 host GPU，加 emu.sh 和租约，run_e2e 改成 host | — | no | done | 3a7d9a6；28→293 帧/5s；M1 套件在 host GPU 下 1.2 分钟全过 |
| AUDIT-A | m0c 合进喵办（A1–A4）+ **恢复 19/8 安全 E2E**（M1 合并后 adb 发不进 CommandReceiver，主控 15:19 实证） | — | no（5554） | doing（A-fix1：OCR 8 条，含 release 跨包广播带正文） | spec loop/specs/AUDIT-A.md；走 OCR（安全闸门） |
| AUDIT-F | SecretStore（Keystore）+ 统一配置 + Anthropic/Gemini + 预设、地址规范化、模型列表、测试连接 API | — | no | doing（W1 F-fix4；之后最后一轮 OCR，只有可复现的高危泄漏才拦） | 55917ce + F-fix1 3ab321f（audit/f-model）；主控复跑 agent 119/0、core 99/0；主控读码发现 key 失效后不会自愈 → 已修；W1 报 129 绿、oracle 60/0 |
| AUDIT-E | 性能 E1–E6 | — | no（5556） | done（合入 t10/integrate 27bdf20） | 性能复验通过；L2 发现 Composer 工作中流光铺满胶囊（innerPath 丢 fillType）；verify/e（/tmp/pa-ve）已解冲突 |
| UI-GATE | L1 语义门 + L2 截图矩阵 | — | no | done | 1a91f7c（integrate）；`./gradlew :appui:testDebugUnitTest --tests 'dev.pocketagent.appui.gate.*'` 约 10 秒；变异（抽屉设置回调改成空）被抓到；shots.sh 40 张 3.5 分钟。坑：Robolectric 只能用 sdk 34（SDK 36 要 Java 21，本机只有 17）；AGSL 在 JVM 上编译不过，所以用 Shaders.enabled=false 降级 |
| AUDIT-BCD | **拆分：BCD-D 动画→W2，BCD-B 逻辑（B3 B8 B9 C7 C8）→W1，其余主控（audit/bcd-c，/Users/cc/code/pocket-agent-bcd）：C1 C2 C9 B2 返回键标签 + 2 倍字号首页让出提醒条 已做（0d6cd19 4538c62 47ecda4 1b12772 0e454a8，appui 8/0，C1/B2/标签各有变异变红，C9 有 L3 录屏）；C3 复核已正常；B6 判定按设计（只读信息行无箭头无点击）；B5 B10 并入 AUDIT-H；C6 等 f-ui 合入后改 FieldRow；新发现：设置页打开时下层对话仍在语义树里（TalkBack 可达，其中 2 个按钮无标签）**；死按钮、会话持久化、点击区和布局、动画（B2–B10、C1–C9、D1–D10）＋ **L2 新发现：2 倍字号下用户气泡被顶部提醒条盖住**；C5 大部分是误报（Compose 会自动把触控范围扩到 48dp，L1 实测除被遮住的抽屉背景外零违规） | UI-GATE、AUDIT-E 合入 | no | todo（主控） | |
| AUDIT-F-UI | 模型设置页重做（服务商预设、最终地址预览、模型下拉、测试连接分类） | AUDIT-F | no | review（等 f-model 合入后 rebase） | audit/f-ui b91c952 + 键盘修复未提交；agent 层拆到 audit/f-ui-agent 973eb5b 交 W1 合；L1 7/7、变异 2/2；L2 8 格 + 压测；真实 DeepSeek 测试/列表通过 |
| AUDIT-G | 快捷句设置 | AUDIT-BCD | no | todo（主控） | |
| VOICE | 离线 SenseVoice + 云端 ASR（DeepSeek + OpenAI 兼容）+ 路由 + 模型下载 + debug 注入 | AUDIT-F（SecretStore） | no | review（a2b3c42，voice 76 绿；主控云端实测待做；APK release +31.9 MB） | spec VOICE.md；DeepSeek ASR 已实测中英文都对，约 1 秒 |
| VOICE-UI | Muse 式录音条（主控） | VOICE | no | todo | |
| AUDIT-H | Muse 交互：长按回应条 + 菜单、引用回复、外观页 | AUDIT-BCD | no | todo（主控） | |
| AUDIT-GATE | 整包一次 OCR → 真机回归清单 → 一个 APK 给 tt | 以上全部 | yes（最后） | todo | |
