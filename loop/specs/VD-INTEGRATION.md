# VD-INTEGRATION：把 PhoneGo 模式接进喵办（草案 v0，主控 2026-11-18）

> 状态：草案，交 GPT（Codex）审查完善 + 出代码骨架。证据：loop/specs/VD-SPIKE.md（API 34 模拟器全部通过）。

## 目标（tt 定）
一句话 → 喵办在**看不见的虚拟屏**上操作真实 App（先：微信给 tt 小号发一句话；设置里查 Wi-Fi），聊天里有 **live frame 实时画面** + 每一步一行步骤（看得见，不是黑盒）；不能上虚拟屏的 App 用 **hands-off**（主屏，现有路径）。敏感动作（发送/支付/提交）照旧：按节点 + 审批 + 解锁 + 只发一次。

## 不变量（不许破）
- I1 敏感动作只走无障碍节点路径（ApprovalEngine → DispatchGate → 语义 ACTION_CLICK / SetText 回读），**永远不经 shell input**。
- I2 shell 只做：建/关虚拟屏、`am start --display N`、截 live frame、非敏感手势（滑动、返回、坐标点击仅当 SensitivityRules=NONE）。
- I3 hit-test、own-UI、blocklist、凭证字段 在虚拟屏上照样生效（按 display 取窗口）。
- I4 单 APK；helper 从源码构建；不读不传 local.properties / key。
- I5 失败即关闭：拿不到 display / 节点 / 窗口 → 不派发，交回用户。

## 分层
| 层 | 内容 | 来源 | 谁做 |
|---|---|---|---|
| S1 shell 通道 | 无线调试配对（读系统弹窗配对码）、TLS adb 连本机 adbd、mDNS/端口扫描、密钥存 App 私有目录、健康检查与重连 | 搬 PhoneGo pairing/、AdbShell、MdnsAdbFinder、AdbPortScanner、PairingService（MIT，NOTICE 两行版权） | worker |
| S2 虚拟屏 helper | android-helper/Main.java 源码进新模块，gradle 任务 javac+d8 → assets；push 到 /data/local/tmp 用 app_process 起；stdin 协议（frame/stop）；launch 用 `am start --display`（helper 自带 launch 在 API 34 失败） | 搬 PhoneGo | worker |
| S3 引擎按 display | contracts 加 displayId（ActionTarget / Observation.Window / Element）；captureAppWindows、captureOcclusionWindows、resolveNode 用 windowsOnAllDisplays[displayId]；HitTest 按 display；own-UI 判定按 display；hands-off = display 0 走原路径 | 改我们的 m0c-core / m0c-lib | worker |
| S4 通用 agent 循环 | 读屏 → 序列化（Element 列表 → 文本，带 ref；参考 m0/llm/tree_agg.py --agg）→ 模型 tool call（open_app(pkg) / tap(ref) / type(ref,text) / scroll(ref?,dir) / back / wait / done(answer) / ask_user(question)）→ ApprovalEngine.submit → 等稳定 → 循环；步数上限、卡住检测（参考 PhoneGo phoneagent/core/agent.py 的 settle、budget、stranded）；取代 ScriptedPlan 和「只认 M0 Inbox」的规划器 | 我们写（Kotlin） | worker |
| S5 UI | live frame（任务卡里的小画面，点开放大，约 2 fps）、步骤行实时追加、接管（把任务移到主屏）、首次配对引导、hands-off 开关、语音入口照 iOS（删电话按钮） | 主控 | 主控 |

## 里程碑
- M-A 骨架：S1–S4 的接口 + Fake 实现 + 单测能编译能跑（这一轮交 GPT）。
- M-B 模拟器：host adb 代替配对，S2+S3+S4 跑「设置里查 Wi-Fi」+ M0 Inbox 发送（审批一次、只发一次）。
- M-C 真机（tt 在场）：配对、API 37 建屏、微信上虚拟屏、虚拟屏上输入；微信给小号发一句。
- M-D 后续：maps/宏回放（PhoneGo 的 App 地图），不在本轮。

## 已知风险
- API 37 / OriginOS 可能收紧 DisplayManagerGlobal 反射或 `am start --display` 权限。
- 无线调试需要 Wi-Fi，重启/换网后要重连；首次要用户开开发者选项。
- 部分 App 拒绝虚拟屏（PhoneGo：淘宝、京东）→ hands-off。
- 虚拟屏上输入法：SetText 走无障碍（spike 未验）。
