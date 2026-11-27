# 喵办 + 菜单与运行界面交付

分支 `37chengshan/miodo-plus-menu`，基线 `b7c5a797`。debug 模型回合记录单独提交为 `bceebc46`，已先交协调端用于 vivo 取证。

## 实现

| 项目 | 变更 |
| --- | --- |
| Debug 回合记录 | `ModelTrace.kt`、`LlmPlanner.kt`、`ModelDisplayPlanner.kt`、`EngineSession.kt` 和 `TurnListener`。计划和屏幕轮次共用 runId，记录请求消息、工具名、图片尺寸、回复、reasoning、工具参数、耗时和首输出时间。失败轮保留已收到的片段。记录在 app 私有目录并按 5 MiB 轮转。已知凭据、常见密钥字样和 URL query 脱敏。 |
| + 菜单 | `Composer.kt`、`Chat.kt`、`Motion.kt`、`Glyphs.kt`。真实会话显示 +，三个选择器复用照片、拍照和文档入口。模式和思考深度可在菜单里连续切换，配对状态与设置页同源，+ 上有琥珀提示。聊天上方只在活跃任务里显示当前屏幕。长按发送仍保留本次运行模式。 |
| 附件 | `OutgoingAttachments.kt` 把图片转为长边 ≤1600 的 JPEG q85，PDF 前四页各转 JPEG，文本最多取 64 KiB。通过 `RunOptions` 接入规划和首个屏幕请求，后续轮次保留文本、移除图片。用户行展示内存缩略图。排队中的附件字节留在当前进程，重开后无法恢复时会提示重新选择。配置已知仅支持文本或提供方明确拒绝图片时使用 notice。 |
| 思考深度 | `ThinkingDepth.kt`、`ModelConfigStore.kt`、`ProviderClients.kt`。默认 Deep。DeepSeek 官方与 Custom 路径按 low/medium/high 发送，Custom 遇明确的 400 字段拒绝后省略并记忆该端点。Gemini 现有 2.5 预算按档位变化，Anthropic 的请求形状沿用原实现。所有者可用「想深一点」等单句直接更新设置。 |
| 追问与任务卡 | `EngineSession.kt`、`WaitingForOwner.kt`、`OwnerCard.kt`、`TaskCard.kt`。模型问题进气泡，候选紧跟气泡，自由回复仍走输入框。选项绑定 waitKey，需要用户明确选择或输入。卡片按计划、思考和工具状态展示。真实提交的已完成、待核对、未完成和等待用户用独立状态。 |
| 思考展开 | `Thinking.kt` 为 live reasoning 保留固定高度并跟随文本，终态只保留一层展开动画。当前思考展开，旧回合可手动查看；减少动态效果时直接改变可见状态。 |
| 小窗拖动 | `LiveWindow.kt` 先观察视频层可能消费的触点，过 touch slop 才接管。外部 overlay 的 `DragFrame` 在触摸分发层接管，对原子控件发 Cancel，保留静止点击。松手贴边，并分别保存 app 内外的位置。 |
| 方向调整前的 a、b | 已解析计划目标与相关上一轮问答进入屏幕请求及检查点。故障请求沿用原内容重试，现有实现加了有效 SSE 输出的间隔检查，屏幕请求单次有 25 秒上限。Mika 方案接手后续循环替换与设备证据问题。 |

## Mika 移植与设备证据

- [MIKA-PORT-PLAN.md](MIKA-PORT-PLAN.md) 固定 Mika upstream、文件清单、适配接口、分步验收和许可署名。协调端 vivo trace 指出的四个问题均进入 JD01 的验收断言。
- [TEST-FLOW.md](TEST-FLOW.md) 定义离线 fixture、回放、JD01 / VD01 / ASK01 / TIME01 / UI01 和每个 attempt 的日志、截图、树、manifest 留存格式。
- vivo 上已采集 (bceebc46) 的京东故障链，由协调端完成。未核对本分支整包的 vivo 行为。Mika runtime 移植、双屏树差异适配和受控视觉接入属于后续 worker 实施，当前分支交付可派发方案。

## 离线验证

- 独立 trace 提交的 `ModelTraceTest` 和 `:appui:assembleDebug` 已通过。

五模块和 `:appui:assembleDebug` 均通过。测试覆盖了 RunOptions → EngineSession → 首轮图像、实际 `image_url`、后续轮移除图片、三档 effort 和 400 回退、owner 设置语句、心跳超时、+ 菜单不关闭、选择答案、小窗拖动、思考高度稳定和收起。

| 模块 | 用例总数 | 失败 | 跳过 |
| --- | ---: | ---: | ---: |
| `m0c-core` | 721 | 0 | 0 |
| `m0c-lib` | 348 | 0 | 0 |
| `agent` | 1613 | 0 | 1 |
| `appui` | 498 | 0 | 0 |
| `voice` | 260 | 0 | 0 |

整包 APK 为 `appui/build/outputs/apk/debug/appui-debug.apk`，SHA-256 为 `c490c39b0e36cf035f5a6215d9bf189a8dc7d17ce6f969d460887f83d4fed7a3`。完整命令与复现流程见 TEST-FLOW，最终 Gradle 输出见本地证据目录下的 `full-gradle-closeout.log`。

离线构建使用 `-Pmiodo.unseeded --offline`。测试使用假模型、MockWebServer 或回放，不请求真实模型。过程日志和 JUnit 结果本地保存在 `loop/evidence/2026-11-27-plus-menu-offline/`。
