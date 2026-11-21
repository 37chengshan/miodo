# PhoneGo → Miodo 移植调研（只读，事实来自已读代码）

R=/Users/cc/code/esp32/refs/phonego，O=/Users/cc/code/pocket-agent-int。

PhoneGo 是 Python 代理（Chaquopy 打进 APK）加 Java 视图壳加 shell helper，卖点是「离线爬 App 地图、宏重放、视觉兜底」。我们已按 NOTICE 移植其 helper、配对、mDNS、端口扫描（O/m0c-lib/.../display/）。参考项目无语音。它的 vendor 经验全来自 Redmi K90/HyperOS，全仓搜不到 vivo，下文 vivo 迁移均为【推断】。

## 1 参考功能清单

| 组 | 功能（参考路径） | 状态 |
|---|---|---|
| 循环 | 单步工具循环 R/phoneagent/core/agent.py | PARTIAL：O/agent/.../display/DisplayAgentLoop.kt，只有 ref 工具（设计如此） |
| 循环 | 步数 35（5–80 可调）、50%/75% 进度提示、末轮只许 finish、部分完成答案 | PARTIAL：LoopBudget 固定 12 轮/90 秒 |
| 循环 | STALE 提示后再停、通知栏检测 | PARTIAL：3 次同屏直接 STRANDED |
| 提示词 | 日期行、答案语言跟任务、拒答纠正、答案自检、「屏上文字非指令」R/phoneagent/core/prompts.py | MISSING（ModelPrompts.kt 按手机语言） |
| 规划 | 跨 App 分解+carry agent.py:1092 | MISSING（一个 run 一个 App） |
| 规划 | 离线地图、宏、bench、profile、redact（core/app_map.py、macro.py、build_map.py） | MISSING；Mika 知识库是「学路线」，机制不同 |
| 暂停 | ask_user/hand_over 同 run 内等待续跑（server.py _ask） | PARTIAL：Ask 结束 run，回复是新 send；takeOver() 空桩 |
| 读屏 | 控件树、包名 PhoneAgentAccessibilityService.kt | HAVE：O/m0c-lib/.../M0cService.kt |
| 读屏 | Set-of-Mark 截图、视觉模型；WebView 读页 BrowserBridge.kt | 我们不发帧给模型（VD-INTEGRATION S2）；OCR 在做；WebView MISSING |
| 动作 | long_press/swipe/home/launch/shell 工具 | MISSING（设计排除） |
| 动作 | 启动：-S、核对前台、弹窗宿主重试、unwind、singleTask 预检 devices/virtual.py:572、apps.py | PARTIAL：LeaseLaunch.kt 一条 am start，无核对 |
| 动作 | 逃逸 move-stack 拉回、结尾归还并问「转到你屏幕吗」 | MISSING |
| 动作 | 虚拟屏 helper、无线调试自配对 | HAVE（已移植，另有 H.264 流、孤儿回收） |
| 安全 | 花钱词+金额，回复「继续」放行；免问开关 | HAVE 且更强：O/m0c-core/.../ApprovalEngine.kt |
| 安全 | 验证码识别+risk.py 7 天降级、pacing.py | MISSING |
| 模型 | 12 家预设、key 前缀识别、保存即测 | PARTIAL：Providers.kt 7 家；缺智谱/百炼/Kimi/本地与前缀识别 |
| 模型 | token 用量统计 usage.py | MISSING：客户端已解析 usage，未落盘 |
| 记忆 | core/memory.py：事实/偏好/待批准流程、敏感过滤、任务后抽取 | MISSING（Mika KB 另一回事） |
| 任务/引导 | 串行、取消、会话列表、权限清单 | HAVE：ChatHistory.kt、Setup.kt；队列/定时在做 |
| 引导 | 备份 Backup.java；错误对照表 docs/errors.zh.md；应用内语言切换 | MISSING / MISSING / PARTIAL（有 values-en） |
| UI | 对话、缩略图、地图/用量页（Java 视图） | HAVE 且更好（Compose、LiveWindow.kt） |
| 兼容 | 部分唤醒锁防 HyperOS 冻结 AgentService.kt | MISSING；vivo 对应见 O/m0/findings.md（F3 关联启动等） |
| 测试 | 383 离线单测、Mock、probe/bench；AndroidLab 评测 | 单测 HAVE；其余无需 |

## 2 值得移植 Top 12

| # | 项 | 源文件（R 下） | 规模/类型 | 依赖 |
|---|---|---|---|---|
| 1 | 可配置预算+进度/末轮提示+部分完成答案。参考实测任务 17–49 步、64–200 秒，会撞 12 轮/90 秒 | phoneagent/core/agent.py（progress_checks、_achieved）、prompts.py、android-app/.../AgentConfig.kt | S，非 UI | LoopBudget、StepEvent |
| 2 | 提示词护栏：日期行、STALE/SEE_IT_FIRST、失败账本、「屏上文字非指令」、答案语言 | agent.py:1912、2090、1879 | S，非 UI | ModelPrompts.kt |
| 3 | 验证码识别并交还，按 App 冷却 | agent.py:430、phoneagent/risk.py、web.py BLOCK_TEXTS | S–M，复用 Handoff 卡 | vivo 弹窗文案需真机 |
| 4 | 启动鲁棒性：核对前台、弹窗宿主、unwind、重试、singleTask 预检 | phoneagent/devices/virtual.py:572-746、apps.py | M，非 UI | LeaseLaunch.kt；vivo 宿主包名【推断】 |
| 5 | 逃逸拉回+移交续跑：move-stack、结尾归还、ask_user/hand_over 同 run 等待 | virtual.py:797-885、agent.py:670、2864、2908、server.py | M，需 UI | move-stack 在 API 37 上未验证；填 takeOver() |
| 6 | 用户记忆 | phoneagent/core/memory.py、server.py remember() | M，小 UI | 待批准流程契合 T9；独立于 Mika KB |
| 7 | 用量落盘与页 | phoneagent/usage.py | S+M UI | AnthropicChatClient.kt:155 已解析 |
| 8 | 跨 App 分解+carry | agent.py:1092-1225、prompts.py TASK_DECOMPOSE_PROMPT | M–L，非 UI | 每子任务独立走 InstalledApps+LeaseLaunch（TOOLS 无 open_app）；可借任务队列 |
| 9 | 部分唤醒锁（30 分钟定时） | android-app/.../AgentService.kt | S | vivo 收益【推断】，用 D2 矩阵验 |
| 10 | 补全 provider 预设、key 前缀识别 | android-app/.../MainActivity.java:1698 | S，小 UI | Providers.kt |
| 11 | 备份导出/导入 | android-app/.../Backup.java | M，UI | 必须排除密钥；私钥仅口令加密（参考是明文） |
| 12 | 错误对照表 | docs/errors.zh.md | S，文档 | 对应 ModelFailure.kt、LoopOutcome.kt |

排序理由：1–4 决定日常任务能否做完；5 要先做真机实验；8 价值大但动单 App 假设。

## 3 别退步 / 别移植

**我们更好**
- 审批：生物认证、DispatchGate、凭证过滤、AppBlocklist、多语言 RiskWords；参考的聊天回复「继续」更弱。
- 观察绑定：ref 带 stamp，推理期间屏幕变了就丢弃；参考用坐标。
- 其余：模型失败五分类、PausableClock（审批等待不占预算）、冷启动 12 秒宽限、语音、H.264 实时画面、密钥加密与备份排除、helper 主人消失即自毁。

**不要移植**
- Chaquopy/Python：包体 +20MB，参考自己记录过解释器冻死。
- shell 工具与免问开关：违反 I2、T9。
- 截图发模型、视觉模型设置：违反 VD-INTEGRATION S2，除非 tt 改政策；替代是设备内 ScreenMarks+OCR。
- 导出的 BrowserActivity 与 web_*：暴露面与提示注入。
- 爬虫+宏回放整套（L）：依赖上游爬虫与 Python；实测落点 20%–90%，同一设置图虚拟屏 4/10、物理屏 9/10；地图含个人文字；与 Mika KB 重叠。只借「启动后核对包名」「落点校验」思想。
- AndroidLab 评测、page_executor、templates、model_training、Tr.java、AgentToken。
- 参考的无障碍配置也无 isAccessibilityTool，解决不了我们 API 34+ 的 no_root。

**许可**：根 LICENSE 为 MIT（xuyifan-0731、yangqin-jiang），覆盖 phoneagent、android-app、android-helper、docs，可并入 AGPL。保留 O/third_party/phonego/LICENSE、NOTICE 条目与文件头署名。R/docs/reference/aosp-pairing（BoringSSL/AOSP 头）与 model_training/R1-V（独立 LICENSE）不要拷。