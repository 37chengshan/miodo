# 11-30 问题总清单（Miodo / 喵办）

规则：先列全、带证据，再按根因批量修；每项修完要有同一脚本的前后数字或录屏，才算"修好"。
证据目录（不入 git）：`loop/evidence/emu-1130/`（模拟器，虚拟屏，debug 包）、`loop/evidence/vivo-1130/`（真机）。

## P0 速度 / 功能

| # | 问题 | 证据 | 根因 | 状态 |
|---|---|---|---|---|
| S1 | 虚拟屏上每次截图约 8 秒（vivo 每步固定 ~8 s 的来源） | vd4：`port-time call=screenshot ms=7717`，同一行 `waitMs=35 xferMs=26` | 发 frameb64 前清旧回复的循环 `?: return@repeat` 不会停，16 次 × socket 500 ms | ✅ 模拟器 eb4b0a80：截图 0.1–0.3 s；同任务执行等待 100+ s → 7.9 s；**vivo 待复测** |
| S2 | 主屏读屏在会动的页面上每次等满 8 s | bt：tapRef 30 s；总 133 s | 稳定判定要连续 3 次相同、无上限 | ✅ 模拟器 f0c17f14：133 s → 46 s（600 ms 上限只在 rootOnScreen 时生效）；**vivo 待复测** |
| S3 | 无文字标签的控件拒绝点（京东搜索框） | jd2：`semantic_target_unlabeled` ×3；6 次 approval-auto | 无标签控件被判 UNKNOWN→要批准→批准后语义点击又因无标签拒绝，永远点不了；也是"已自动批准：发给京东"那句提示的来源 | 改：只有门控判为 UNKNOWN（无标签、周围无敏感词、非发送）时才按中心坐标点，发送/重叠发送词仍拒绝（UnlabeledTapPolicyTest）；**vivo 京东待验** |
| S4 | 回答核查（verifier）多花 41 s，还多跑一轮 | vd1 trace：turn 7 第二条 durationMs=41235 | 点按后结果里已带新读屏，仍被算作"改了状态没重读"→ 请核查模型；核查模型思考很长 | todo |
| S5 | 模型思考过程是英文，直接显示在"Thinking"行 | 所有 trace 的 reasoning 都是英文 | 系统提示词是英文；principles.md 里加的规则不生效 | todo（要实测） |
| S6 | LLM 时间占大头：vd5 总 109 s，LLM 87 s；模型在设置页反复 phone_query/extract | vd5 mika-step | 每轮首 token 5–7 s（思考）；工具选择绕路 | todo（先量） |
| S7 | find_visually 28–65 s | jd2 step 4 | 两次看图调用 + 两次截图（截图已修） | 待 vivo 复测 |
| S8 | 模型看的图和点击坐标对不上（normalized vs pixel） | jd 运行的思考日志 | — | 待 vivo |

## P1 界面（任务进行中的动态，模拟器虚拟屏录屏 vd5）

| # | 问题 | 证据（vd5 录屏秒数） | 根因猜测 | 状态 |
|---|---|---|---|---|
| U1 | **任务卡乱跳**：每轮在卡片上方插入/移除一行 "Thinking · Ns …"，卡片和下面所有内容上下跳一行 | 8→11 s、16→17 s、39 s | 思考行是卡片上方独立的一行，按轮出现消失 | todo |
| U2 | 计划进度一直停在第 1 步"打开设置"，做完第 2、3 步也不动 | 9–100 s | 11-30 改成"不再按工具次数推进"后没有新的推进依据 | todo：按工具 reason 匹配计划步骤推进 |
| U3 | **核查模型的 JSON**（`{"checks":[{"criterion"…`）作为聊天气泡显示出来，还有 "Thinking Verdict…" 行 | 约 120 s | verifier 的输出走了主回答的流式通道 | todo |
| U4 | 回答流式输出时自动滚动，把正文滚到顶栏/头像底下，头像压字；菜单按钮有残影 | 100–125 s、end.png | 去掉遮罩后没有给顶栏留安全区；自动滚动策略 | todo |
| U5 | 虚拟屏实时预览小窗压住任务卡文字和模型的话 | 11–100 s | 小窗浮在列表上，没给内容让位 | todo |
| U6 | "已自动批准：发给 com.jingdong.app.mall" 提示（tt：不该有） | vivo 截图 | sayNotice(agent_auto_approved) | todo：删除 |
| U7 | 提示条堆叠占屏幕 1/3："No screen lock…"、"An earlier message may already have been sent…"、失败时卡片里和下面各说一遍 | vd4/vd5 每帧 | 常驻提示无收起；失败双重显示 | todo |
| U8 | 发送后输入框里还留着刚发的话 | vd3/vd5 每帧 | autoSend 路径没清草稿（要查手动发送） | todo |
| U9 | "思考了 653 秒" 标签把整个任务时长算成思考 | vivo | — | todo |
| U10 | 任务结束后悬浮的头像+绿勾一直留在别的 App 上 | bt end.png（设置页右侧） | LiveOverlay 结束后不收 | 待确认是否设计如此 |
| U11 | 首页自动弹键盘；分享草稿追加到旧草稿；语音键和发送键同位置 | vivo 11-30 | — | todo |
| U12 | 头像错误角标压住卡片；通话 ASR 垃圾进历史 | vivo 11-30 | — | todo |

## P2 测试脚手架

| # | 问题 | 状态 |
|---|---|---|
| T1 | 改了 seed-model.properties 的 key 不会写进已有服务商，每次要手动粘贴 | todo |
| T2 | 装包后无障碍被系统关掉，`settings put` 同值不会重绑 | ✅ 脚本改为先写 null 再写服务名 |
| T3 | 模拟器虚拟屏：adb root 会让 transport-arm 拒绝（not_shell），要 unroot；模拟器 run_mode 曾是 Foreground | ✅ 已配对、Auto |

## 还没列进来、要补录的（顾问 11-30 指出）
- 动画抽搐：任务卡"查看过程/收起"展开收起、抽屉、设置页、会话滚动 —— 在模拟器虚拟屏任务中录展开/收起；从 vivo-1130/interact 录屏按 marks.txt 时间点抽帧。
- U1 要有数字：逐帧跟踪任务卡顶边 y，统计跳动次数，修前修后同任务对比。
