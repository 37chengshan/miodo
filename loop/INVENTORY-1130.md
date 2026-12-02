# 11-30 问题总清单（Miodo / 喵办）

规则：先列全、带证据，再按根因批量修；每项修完要有同一脚本的前后数字或录屏，才算"修好"。
证据目录（不入 git）：`loop/evidence/emu-1130/`（模拟器，虚拟屏，debug 包）、`loop/evidence/vivo-1130/`（真机）。

## P0 速度 / 功能

| # | 问题 | 证据 | 根因 | 状态 |
|---|---|---|---|---|
| S1 | 虚拟屏上每次截图约 8 秒（vivo 每步固定 ~8 s 的来源） | vd4：`port-time call=screenshot ms=7717`，同一行 `waitMs=35 xferMs=26` | 发 frameb64 前清旧回复的循环 `?: return@repeat` 不会停，16 次 × socket 500 ms | ✅ 模拟器 eb4b0a80：截图 0.1–0.3 s；同任务执行等待 100+ s → 7.9 s；**vivo 待复测** |
| S2 | 主屏读屏在会动的页面上每次等满 8 s | bt：tapRef 30 s；总 133 s | 稳定判定要连续 3 次相同、无上限 | ✅ 模拟器 f0c17f14：133 s → 46 s（600 ms 上限只在 rootOnScreen 时生效）；**vivo 待复测** |
| S3 | 无文字标签的控件拒绝点（京东搜索框） | jd2：`semantic_target_unlabeled` ×3；6 次 approval-auto | 无标签控件被判 UNKNOWN→要批准→批准后语义点击又因无标签拒绝，永远点不了；也是"已自动批准：发给京东"那句提示的来源 | 改：只有门控判为 UNKNOWN（无标签、周围无敏感词、非发送）时才按中心坐标点，发送/重叠发送词仍拒绝（UnlabeledTapPolicyTest）；**vivo 京东待验** |
| S4 | 回答核查（verifier）多花 41 s，还多跑一轮 | vd1 trace：turn 7 第二条 durationMs=41235 | 点按后结果里已带新读屏，仍被算作"改了状态没重读"→ 请核查模型；核查模型思考很长 | ✅ 照 Mika 产品路径 reviewFinalAnswer=false。同任务 vd5→vd7：总 109 s → 56 s，LLM 87 → 48 s，8 → 5 步，没有核查轮 |
| S5 | 模型思考过程是英文，直接显示在"Thinking"行 | 所有 trace 的 reasoning 都是英文 | 系统提示词是英文；principles.md 里加的规则不生效 | ✅ 模型侧+UI 兜底（76386bd9 + 本次）。同一任务（查看字体大小，zh 语言）中文思考轮数：修前 lz0 0/12、lz1 0/9（只加英文语言行）→ 修后 lz2 9/15、lz3 4/6（runtime_state 末尾加一行用户语言写的"请用中文思考"）。模型仍会偶尔回到英文，所以实时行加兜底：思考文字不是 app 语言时改显示当前步骤，完整思考仍在"思考了 Ns"里。Compose 测试 LiveLineLanguageTest（zh）：修前实时行显示 "The seekbar has no value info." → 修后显示"查看 · 字体大小"，中文思考照常显示。虚拟屏真机画面待 T4 |
| S6 | LLM 时间占大头：vd5 总 109 s，LLM 87 s；模型在设置页反复 phone_query/extract | vd5 mika-step | 每轮首 token 5–7 s（思考）；工具选择绕路 | todo（先量） |
| S7 | find_visually 28–65 s | jd2 step 4 | 两次看图调用 + 两次截图（截图已修） | 待 vivo 复测 |
| S8 | 模型看的图和点击坐标对不上（normalized vs pixel） | jd 运行的思考日志 | — | 待 vivo |
| S10 | 收尾轮模型调了已关闭的工具（读了 3 次滑块没新数据 → 收尾 → 它还想 run_command），直接判失败"连续 3 次没有读到新数据"，答案明明已在屏上 | mn11：`mika-end ending=failed rule=guard`，trace turn 8 调 run_command | finalTurn 里"有调用、无文字"一次就 closeoutFailed | ✅ 告诉模型"工具已关，用已看到的回答或结束"再问（最多 3 次）；测试 finalTurnToolCallIsToldToolsAreClosedThenAnswers；mn12 同一任务 done、给出了字号答案 |
| S9 | 点按生效但页面 1 s 后才变 → 被当成"没点上"，补点旧页面的容器，弹"点按前确认 content_parent"等 90 s | vd6：`port-time call=tapRef ms=92096`，录屏 33 s 出现审批卡 | 补点前只等 300 ms；设置打开子页要约 1 s | ✅ 补点前最多再看 1.2 s（每 150 ms 读一次）；vd7 tapRef 1.8 s、无审批。测试 tapRefWaitsForASlowPageChangeBeforeFallingBack（旧逻辑下失败） |

## P1 界面（任务进行中的动态，模拟器虚拟屏录屏 vd5）

| # | 问题 | 证据（vd5 录屏秒数） | 根因猜测 | 状态 |
|---|---|---|---|---|
| U1 | **任务卡乱跳**：每轮在卡片上方插入/移除一行 "Thinking · Ns …"，卡片和下面所有内容上下跳一行 | 8→11 s、16→17 s、39 s | 状态行在"没在想、有当前步"时整行 return 掉；有字 48dp、没字 36dp | ✅ 状态行整个运行期都在（在想→Thinking，在做→当前步），行高固定 48dp；思考按轮收尾。逐帧量卡片顶边（cardtop.py）：vd5 运行中跳 4 次 → vd7 状态行引起的 0 次；剩 1 次是实时小窗出现时的让位动画（U5），1 次是自动滚动（U4） |
| U2 | 计划进度一直停在第 1 步"打开设置"，做完第 2、3 步也不动 | 9–100 s | 11-30 改成"不再按工具次数推进"后没有新的推进依据 | ✅ PlanCursor：工具 reason 和后面某步明显对上才前进，只进不退（PlanCursorTest 6 条）；vd7 进行中从"打开设置"走到"找到显示与触控" |
| U3 | **核查模型的 JSON**（`{"checks":[{"criterion"…`）作为聊天气泡显示出来，还有 "Thinking Verdict…" 行 | 约 120 s | verifier 用同一个模型和流式回调 | ✅ 随 S4 不再跑核查；vd7 结尾直接是回答 |
| U4 | 回答流式输出时自动滚动，把正文滚到顶栏/头像底下，头像压字；菜单按钮有残影 | 100–125 s、end.png | 自动跟随总是滚到列表末尾，长回答把本轮的卡片和回答开头推到顶栏下 | ✅ 跟随最多滚到本轮第一行（主人那句）贴顶，回答在下面长；放得下就照旧到底；主人自己滚过去后照常跟到底（ChatGPT 式）。结束帧本轮内容压在顶栏下：vd8 卡片顶 y=72/600（在头像下）→ vd10 y=220、顶栏下 0 行；vd10 4 分钟运行卡片只动 2 次（小窗让位、结尾一次滚动） |
| U5 | 虚拟屏实时预览小窗压住任务卡文字和模型的话 | 11–100 s | 小窗浮在列表上，没给内容让位 | ✅ 小窗展开时会话在它那一侧留出 132dp（弹簧过渡），收成胶囊/消失就还回去；vd7 全程不压字 |
| U6 | "已自动批准：发给 com.jingdong.app.mall" 提示（tt：不该有） | vivo 截图 | agent-approval-auto 发了一条 TERMINAL_FAILED 提示 | ✅ 删掉这条提示（连同 TextKey.AutoApproved 和两条字符串）；状态照旧更新 |
| U7 | 提示条堆叠占屏幕 1/3："No screen lock…"、"An earlier message may already have been sent…"、失败时卡片里和下面各说一遍 | vd4/vd5 每帧 | 常驻提示无收起；失败双重显示 | ✅ 聊天里不再常驻"没有锁屏"条（只影响发送确认，届时运行会说；首页清单保留）；未确认发送条缩成一句 + 自带"核对"按钮（原来要用户手打命令）。结束帧提示区占屏高：vd7 17.8% → vd8 6.8%。"失败说两遍"这次没复现（vd9 失败型任务变成了模型提问），留待真机 |
| U8 | 发送后输入框里还留着刚发的话 | vd3/vd5 每帧 | 只是测试脚手架：autoSend 直接 session.send，没走输入框；手动发送会清（Chat.kt 发送后 draft = ""） | ✅ autoSend 时不再预填输入框；vd8 输入框为空 |
| U9 | "思考了 653 秒" 标签把整个任务时长算成思考 | vivo | 结束时用 运行开始→结束 | ✅ 计划思考 + 每轮思考的真实时长；vd7 运行 59 s 显示"Thought for 27s"。卡片里不再重复第二个不同的数（原来 21 s） |
| U10 | 任务结束后悬浮的头像+绿勾一直留在别的 App 上 | bt end.png（设置页右侧）；mn11（主屏，失败）end / +8 s / +15 s 三张都还挂着带红 "!" 的球 | 统一胶囊（CapsuleHost）收到"完成/失败"后没人再收起；旧胶囊的 FINISH_MS 收起在 Host 显示时被跳过 | ✅ publishFinish 后 1.8 s 收起（期间被展开或来了新任务则不收）；mn12 同一任务 end / +8 s / +15 s 三张都没有球 |
| U11 | 首页自动弹键盘；分享草稿追加到旧草稿；语音键和发送键同位置 | vivo 11-30 | — | todo |
| U12 | 头像错误角标压住卡片；通话 ASR 垃圾进历史 | vivo 11-30；vivo 12-01 t10 pdd/jd 全程挂着红 "!" 球（capture-vivo-tasks） | 球：t10 早于 U10 的 1.8 s 收起；且结束后 MainScreenBall(up=false)/LiveOverlay 都不再碰 host，被展开过的结束球回到 App 也没人收。通话：每句识别结果都直接 session.send，噪声/语气词/猫自己的声音都成了任务（pdd 通话没人说话却规划了 3 次） | 390e5fdc：回到 App 时收起无主的完成/失败球（只收 COMPLETED/FAILED）；通话新一轮先过 isCallNoise（<2 个字母数字、纯语气词、最近 3 条回复里 ≥6 字的片段），确认词不受影响。单测 appui 815→820/0（CallNoiseTest 4、MainScreenBallTest +1）。**真机待 vivo 复看**（模拟器无障碍未接，主屏任务跑不了） |
| U13 | 模型边做边说的那句（"I'll open Settings first."）是英文，而且整个运行期都挂在卡片下面 | vd7 | 和 S5 同源：系统提示词英文 | 语言 ✅：lz2/lz3 旁白都是中文（"我先打开系统设置。"，各 1/1）；"一直挂着"要虚拟屏复看，待 T4 |
| U20 | 任务结束后卡片上方"Thinking"行一直挂着，看起来像思考球不动了（tt 12-02） | lz7/search1 end.png（12-02） | 不是动画坏了：结束态的球本来就是静止的（DotMode.Done）。agy① 改成 reasoning_effort=none 以后，整次运行没有思考内容也没有思考时长，结束行就退回 think_untimed，而英文版这个词就是 "Thinking"，和运行中一模一样，再配上静止的球，看着像冻住了 | ✅ ae3ef28e：没有思考也没有时长时不显示这一行；英文 think_untimed 改为 "Reasoning"。EndedStatusLineTest 2 条，appui 826/0。模拟器 u20 录屏：运行中 15–17 s 每帧球的点都在变（emu-1130/u20/ball.png），结束后卡片上方不再有这一行（sheet.png） |
| U21 | 卡片写"1 step"，实际 13 次工具调用 | lz7 end.png | — | todo |
| U22 | 失败卡片"All right: I did not open it."，停止键和 Thinking 行仍在 | 12-02 02:49 截图（虚拟屏未连） | — | todo |
| U23 | 宽表格右列被截断看不全（5 列，来源列） | search1 end.png/end2.png | — | todo |
| U24 | 模型用 end_not_done 结束时，它写的中文原因不显示在聊天里；卡片只显示通用英文 "I stopped on my own: nothing more could be done on this screen"，end_not_done 本身还被列成 "A step · refused"。同样是没装 App，微信/京东是 failed，拼多多是 done | 12-02 t4-wechat-v2 / t4-jd-v2 / t4-pdd-v2 | — | todo |
| U14 | 未确认发送没有可读记录时，"核对"是死路：问答卡说"没有可读的核对记录"，点跳过又多一条提示，原提示永远消不掉 | 模拟器 11-30 23:32 截图 | 无记录的未确认发送只能跳过，不能标记"我看过了" | todo（要设计：保留防重发，但允许主人确认后收起） |
| U15 | 回答的排版"看起来不行"（tt 12-01，拿 ChatGPT 在同一台 vivo 上的截图对比） | font0：同一段内容、模拟器调成 vivo 同样的 358dp 宽；haiku 对比 + 像素测量 | 字体本身一样（笔画中位宽都是 5px）；差在层级和表格：H2 18sp≈正文、表格有底色/外框/竖线、列表点是浅灰小点 | 模拟器 ✅ / vivo 待 tt 看（模拟器的拉丁字体和 vivo Sans 不同）。正文 16/25→17/26，段距 14→18dp；H1/H2/H3 20/18/17→24/22/18sp；表格去底色/外框/竖线，首列贴正文左缘（原来缩进 12dp）、列间距 20dp；列表 6dp 正文色实心点、文字缩进 26→32dp。font1 同内容实测：正文行距 26.1dp（ChatGPT 25.9）、H2 字形高 21dp（ChatGPT 20）、列表缩进 32.4dp（ChatGPT 32）；font1v：编号/嵌套圆环/复选框/引用内列表对齐正常 |

## P2 测试脚手架

| # | 问题 | 状态 |
|---|---|---|
| T1 | 改了 seed-model.properties 的 key 不会写进已有服务商，每次要手动粘贴 | ✅ 8e4e3a5c：seedModel 每次启动都保证种子账户存在、带种子 key、是 main。新 AVD 新装：修前 plan-failed UNCONFIGURED（accounts=[]）→ 修后 accounts=1、main=种子模型，lz2/lz3 正常规划并跑完 |
| T4 | 新 AVD（win-gpu miodo_pixel7，API 36）配不上对：无线调试已开（已允许此网络），点"使用配对码配对设备"后系统在 33027 起了配对服务，但 app 的 PairingPortFinder（NSD）一直没找到，通知停在"正在找手机的配对服务…"。在这之前，虚拟屏相关项（S5/U13 画面、U11/U12/U14）在新 AVD 上只能用前台模式或 Compose 测试 | todo |
| T2 | 装包后无障碍被系统关掉，`settings put` 同值不会重绑 | ✅ 脚本改为先写 null 再写服务名 |
| T3 | 模拟器虚拟屏：adb root 会让 transport-arm 拒绝（not_shell），要 unroot；模拟器 run_mode 曾是 Foreground | ✅ 已配对、Auto |

## 还没列进来、要补录的（顾问 11-30 指出）
- 动画抽搐：任务卡"查看过程/收起"展开收起、抽屉、设置页、会话滚动 —— 在模拟器虚拟屏任务中录展开/收起；从 vivo-1130/interact 录屏按 marks.txt 时间点抽帧。
- U1 要有数字：逐帧跟踪任务卡顶边 y，统计跳动次数，修前修后同任务对比。
