# 喵办循环测试与证据流程

候选与基线用同一套 fixture 和设备验收条件。单测、HTTP 假服务和录制回放均不请求真实模型。真机由协调端操作，运行前记下 APK 对应提交、设备、App 版本、模式、模型标识以及测试账号条件。

## 位点与分工

| Worker 任务 | 输入 | 验收 |
| --- | --- | --- |
| FLOW-01 单测 | MIKA-01 与本地 fake Clock、ChatClient、工具端口 | 主循环、提示、消息顺序、问答、首帧/空包、停止、授权与未知结果单测全绿。故意删掉已解析目标、打开重复执行或把 Timeout 当成功，相关回归用例失败。 |
| FLOW-02 记录回放 | FLOW-01 和脱敏 JSONL / 观察 fixture | 给定模型片段、树、工具结果和时钟，模型调用顺序、工具输入输出次数、同一 runId 和终态可重现。回放可以完全断网。 |
| FLOW-03 真机 | MIKA-04 候选 APK、FLOW-02 的用例 ID | 逐条执行下表，保存完整证据，分别报 PASS、FAIL、BLOCKED 或 UNVERIFIED。所有写操作测试使用自有沙盒或可恢复合成环境。 |

### Offline 门槛

```sh
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest :voice:testDebugUnitTest :appui:assembleDebug -Pmiodo.unseeded --offline
```

保留 Gradle stdout/stderr、退出码及各模块 JUnit XML。新增上游模块后附它的 `:mika-loop-core:test`。HTTP 用 MockWebServer 注入无字节、只有 role/心跳、半截工具 JSON、持续 reasoning 后正常返回、期末 usage、400/429/5xx。Fake client 重放每轮回复，Fake tool dispatch 接受与拒绝均产可比对结果。相同工具 ID 的已执行调用最多执行一次。拒绝/Stop/未知结果场景检查实际提交计数和运行状态，不能用最终文字代替。

Fixture 建议在 `agent/src/test/resources/replay/<case-id>/`，保存清洗后的 `request.jsonl`、`response.jsonl`、`observations.jsonl`、`actions.jsonl`、`expect.json`。每条保存 runId、turn、callId、相对时间和稳定的假 ref。同一输入同时跑基线和候选，报告差异及其对应 gate；录制过程累计出错的尝试也保留。模型转译无法保持 tool result ID 或重复指派动作时直接失败。

## vivo 用例和通过条件

| 用例 | 操作 | 通过条件 |
| --- | --- | --- |
| JD01 | 从干净京东首页发「在京东查一下价格：」，收到询问后只回「m6mini」。另测「打开京东查 m6mini 价格」。 | 目标和首轮包含京东、m6mini、搜索，trace 有搜索入口或候选 ref。明确原词先搜，首页没有无关的下滑/返回找商品，没有再次问要做什么。看到匹配结果后报告拿到的价格和来源；认为可能是 Mac mini M4 时说明推断及屏幕支持的价格。搜不到报告实际搜索结果，不编价格。 |
| VD01 | Auto 和全虚拟各跑「去设置看 Android 版本」。 | 应用在预期 display，批准的读取序列走一次；回答与系统界面截图逐字可对照。主屏不会出现虚拟屏画面递归。 |
| ASK01 | 用自有测试页给两账户/两选项，任务缺一个必须由用户回答的选择。另跑自由回复、取消和等待过期。 | 问题是模型原话气泡，选项紧接气泡，两种回答都进入同一 runId 下一条模型请求。等待期间无设备提交，过期和迟到点击不触发动作。审批界面仍使用独立安全通道。 |
| TIME01 | 用本机受控代理或设备侧合成模型，分别意义为空的 SSE 心跳、完全无字节和断半条工具参数。相同批次也跑持续 reasoning 的正常回复。 | 无有效输出约 15 秒被识别。从模型开始后 4 秒内有等待状态，可见重试或终止。按候选设定验证最多一次逻辑重试和单轮总等待上限，屏幕动作在完整结果前为零。持续有效输出情况下能正常完成。 |
| UI01 | + 菜单、附件发送、切两种 mode 和三种 effort、暗色、字体放大、系统减少动画、拖动小窗后折叠/展开和重开应用。 | 设置选择不关闭菜单，返回/点外面关闭，+ 显示配对警告。模型第一轮看见附件，后续无重复图片。选图预览可见。小窗点击仍可打开，拖动贴边并恢复位置。思考实时、结束可收起，减少动画直接展开。 |

TIME01 的具体限时以 candidate config 写进 manifest，超过门槛时保存实际值和原因。一次真机试验可测到负载与网络条件，不能替代 deterministic 故障用例。

## 证据目录

本地私有目录 `<evidence-root>/<YYYYMMDD-HHmmss>-<commit>/<device>/<case-id>/attempt-01/`。日志可能含私人会话或截图，保存在测试者可读目录。外发时仅使用脱敏合成证据。

- `manifest.json` 含基线或候选、完整 SHA、APK SHA、device/model/appVersions、时间与时区、mode、runId、观察/执行次数、各阶段时长和结果。
- `model-trace.jsonl` 与存在的 `model-trace.jsonl.1`。debug APK 用 `adb exec-out run-as dev.pocketagent.appui.proto cat files/model-trace.jsonl`，按 runId 对照时间。启动新用例前记录旧文件偏移或先归档，避免删掉原始记录。图片只记尺寸，使用合成测试数据。
- `logcat.txt` 用用例起止时间截取 `EngineSession`、`M0C`、任务服务相关行。若导出含私密文本，归档副本继续脱敏。保留时间起点、退出码和标记。
- `01-before.png`、`02-model-or-ask.png`、`03-result.png`，必要时加 `screen-tree.xml` 与 `screen-record.mp4`。用可信设备观测入口保留屏幕和时间关联。
- `results.md` 写实测值、预期值、丢失或未采集项目、重试次数以及最终 verdict。文件没有生成时记录原因，未采集计为 UNVERIFIED。

只有 JD01、VD01、ASK01、TIME01、UI01 以及离线授权矩阵全部通过，才将候选切为默认。真机里单个任务未复现时保留 trace 与 logcat 供复跑。


JD01 按 [Mika 移植方案](MIKA-PORT-PLAN.md) 的四道验收独立记结果。额外保留 `vdisplay-tree-before-filter.jsonl`、`vdisplay-tree-to-model.jsonl` 和主屏 dump，用同一观测 stamp 对齐，附各阶段节点计数和被过滤原因。主屏 screenshot 与 VDisplay snapshot 来自不同 display 时在 manifest 明确标识。
