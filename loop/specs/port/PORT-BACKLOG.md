# 搬运清单（PORT-BACKLOG）

日期：2026-11-20。来源盘点：INV-MIKA-UI.md、INV-MIKA-CORE.md、INV-PHONEGO.md、INV-POKI.md（同目录）。
tt 11-20：三个参照（Mika Apache-2.0 / PhoneGo MIT / Poki AGPL-3.0）能搬的都搬；我们仓库 AGPL-3.0，三者都可合法并入。
规则：非 UI 交 worker，UI 主控做；搬来的文件头写来源路径 + commit + 原许可；NOTICE/THIRD_PARTY 记一笔；同一能力三家重复时只选做得最好的一家（下表「选」列）。
不变量（不退步）：逐动作过 DispatchGate/ApprovalEngine；模型不能自选 App（open_app 缺席，W5a 重新设计闸门前不放开）；敏感点击只用语义 ACTION_CLICK；ref 带观察戳；模型失败分类文案；离线 ASR/TTS；虚拟屏不占用户屏。

## W0 进行中
| 项 | 谁 | 分支 |
|---|---|---|
| 树质量 + 截图 OCR 兜底（Mika TreeQuality/VisibleText/PhoneOcr） | A | vd/ocr-fallback |
| App/网站知识库（Mika knowledge，36 App + 29 站） | B | port/app-knowledge |
| 任务排队 + 定时/条件触发（Mika FollowUpQueue + core/trigger） | C | port/queue-triggers |

## W1 日常任务能做完（非 UI，最高优先）
| # | 项 | 选 | 源 | 规模 |
|---|---|---|---|---|
| W1a | 循环鲁棒：预算可调 + 50/75% 进度提示 + 末轮只许 finish + 部分完成答案；卡死监视（同屏、同调用、交替对）；回复兜底（光说不做、工具调用泄漏成文字）；提示词护栏（日期行、屏上文字不是指令、答案语言跟任务） | PhoneGo 预算/提示 + Poki StallWatch + Mika LeakedToolMarkup/TurnPolicy | phoneagent/core/agent.py,prompts.py；Poki PiLoop.swift；Mika model/LeakedToolMarkup.kt, agent/TurnPolicy.kt | M |
| W1b | 动作效果判定 + 点击通道兜底（非敏感）+ 返回降级；type 失败恢复 + 聊天 App 发送核对；scroll_to / wait_until 工具 | Mika ActionEffect/ClickFallback/BackAffordance + Poki Computer/Actions | 见 INV-MIKA-CORE #3、INV-POKI #4/#5 | M |
| W1c | 启动鲁棒（核对前台、弹窗宿主、unwind、singleTask 预检）+ 分身选择框；按名找 App（装机列表 + 中文别名）；开屏广告/升级弹窗自动关（静止 0.7s，每步 ≤2） | PhoneGo virtual.py/apps.py + Mika LaunchChooser + Poki InstalledApps/KnownApps/Repair | 见各 INV | M |
| W1d | 设备保活：任务期间唤醒锁 + 锁屏暂停等解锁；无障碍被关的自愈（默认提示、用户同意后才自动重开）；任务期间静音（带持久账本） | Mika KeepAwake/DeviceStateWatcher/TaskGate/AccessibilityRepair/AppMuter + PhoneGo AgentService wake lock | 见 INV-MIKA-CORE #2/#6/#11 | M |

| W1e | 看图兜底：树 + OCR 仍不够时把截图发给看图模型；视觉定位（二次框选 + 红框复看，保留像素坐标）；敏感页永不发；设置开关默认开 | Mika vision/Locator.kt + VisionService + roles/locate.md；Poki 读屏附截图 | M（A 做完 OCR 后接） |

## W2 卡住时交给你、再接着做
| W2a | 接管并续跑（任务挪到主屏 → 你处理 → 挪回继续，同一次运行内等待）；验证码识别 + 按 App 冷却；续做被中断的任务；失败后从检查点继续 | Mika Takeover + PhoneGo move-stack/hand_over + Poki ChatContinuation | M–L（非 UI 后端；卡片 UI 主控） |
| W2b | 通知栏按钮：停止 / 继续 / 回复 / 选项作答 / 接管；审批仍需鉴权 | Mika TaskService addAction | 主控（UI） |

## W3 结果可信、可追溯
| W3a | 有证据的完成：答案引用屏上内容的确定性核对（不另调核验模型）；停止后的交代 | Mika Grounding/EvidenceLedger/StopSummary + Poki finish_task details | M（非 UI） |
| W3b | 运行记录 → 时间线 / 报告 / 回放；用量账本（token、用时） | Mika record/RunTimeline/TaskReport/TaskPlayback + PhoneGo usage.py | 后端 worker，页面主控 |

## W4 记忆与技能
| W4a | 记忆：先只做「用户明确说记住」，加密存储，开局注入相关记忆；记忆页（按 App 分组、撤销） | Mika memory + PhoneGo memory.py 待批准流程 + Poki Memory 页 | M |
| W4b | 技能：录制成功路线 → 参数化回放，屏幕不符即停，失败自动标陈旧；「教喵办」示范录制 | Poki Routines.swift + Mika replay/teach | L |

## W5 能力范围
| W5a | 跨 App 任务（分解 + 结果带到下一步），重新设计「能开哪个 App」的闸门 | PhoneGo agent.py 分解 + Mika AppTools | M–L |
| W5b | 系统 Intent 工具：闹钟、计时器、日历、设置深链（过 DispatchGate） | Mika SystemActionTools/OpenLink | S–M |
| W5c | 模型：多个自定义服务商 + 故障转移、key 前缀识别、更多预设（智谱/百炼/Kimi/本地） | Poki CustomProviders + PhoneGo 预设 | S–M |
| W5d | 入口：快捷设置磁贴、默认助手角色、分享到喵办、App Shortcuts | Poki Entry + Mika CapsuleTileService | M（主控） |
| W5e | 兼容性自检（驱动 m0target 做点按/打字/滚动/返回读回）+ 可分享诊断（脱敏） | Mika selfcheck + Redactor/DiagnosticsCollector | M |
| W5f | 内置浏览器（WebView）任务 | Poki Browser / Mika web | L（后排） |
| W5g | 备份导出/导入（排除密钥，口令加密） | PhoneGo Backup.java | M（后排） |

## UI（主控做，按 Mika UI Top10 + Poki）
1. 接管与交还流（卡片 + 胶囊 TakeoverBar）← W2a
2. 通知栏按钮 ← W2b
3. 插话 / 排队下一件 / 撤回编辑（输入栏托盘、插话胶囊）← C
4. 可交互悬浮胶囊（批准、回答、插话、停止、件数角标、双击发屏幕）
5. 结果可信：未核实提示、来源页、停止后交代、用时/token、时间线、报告、回放 ← W3
6. 失败/中断恢复按钮、暂停/排队状态卡 ← W2a
7. 定时任务页（多时刻、预览下三次、最近记录）← C
8. 按住说话（上滑发送/取消）
9. 配对向导 + 设置总状态卡（一键修复、稍后再说）；设置分组
10. 常用任务 + 填写项 + 「存为常用任务」
11. Markdown/表格渲染、附件真正送给模型（Poki MessageBubble/Attachments，MIT 衍生需声明）
12. 侧栏：搜索、置顶、归档带撤销
视觉保持喵办自己的（浅灰底白卡、小猫）；Poki 品牌素材永不复用（不受 AGPL）。

## 不搬（及原因）
- Mika 自主模式/「只拦花钱」审批、Poki「Never Ask」默认、无逐动作闸门的批量 do/path：与我们的安全底线相反。
- IrreversibleDetector 判定逻辑（词表可喂给 RiskWords）。
- proot 沙箱、Chaquopy/Python（包体大、冻死）、PSTN 电话、微信渠道、MCP/relay、root/Shizuku 启动、短信自动填码、拟人节奏、Backtape、主动读通知学习：收益小或风险/隐私面大。
- Poki ThreadsDrawer.swift（源自 OpenBot，PolyForm Noncommercial）：许可不兼容。
- PhoneGo 爬虫 + 宏回放整套：依赖 Python，与 Mika KB 重叠；只借「启动后核对包名」「落点校验」思路。

## 已定
- 2026-11-20 tt：「屏幕画面可以」→ 截图可发看图模型（敏感页除外），见 W1e；VD-INTEGRATION S2 已加修订。
