# M01B 报告：实时画面（H.264）生产接线

工作区 `/tmp/pa-m01b`，分支 `wa/m01b-live-video`，基线 `d433290`（含 M12a）。任务要求的范围只做非 UI 接线：没有改
任何 Compose 界面；`LiveWindow`/`LiveOverlay` 本来就会 attach Surface。

## 1. 改了哪些文件

| 文件 | 改了什么 |
|---|---|
| `m0c-lib/src/main/helper/com/pocketagent/helper/Main.java` | `streamstop` 分支挪到 `stream` **之前**并 `continue`；`stream` 改为精确匹配（`stream` 或 `stream <port>`）；新增 `keyframe` 命令 → `Encoder.requestKeyframe()`（`MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME`），回 `KEYFRAME` |
| `m0c-lib/.../display/HelperProtocol.kt` | `Reply.KeyFrame`（`KEYFRAME`）与 `keyframeCommand()` |
| `m0c-lib/.../display/LeaseVirtualDisplayDevice.kt` | `requestKeyFrame(lease)`（发 `keyframe`，2 s 内等 `KEYFRAME`）；`sendStreamStop(lease)`（发 `streamstop`，不等回执）；`readReply` 跳过截帧留下的 `FRAME` 回包，避免误当命令答案 |
| `m0c-lib/.../display/LiveStreamReader.kt`（新） | 纯 JVM 帧解析：13 字节头（1 flags/4 length/8 pts，大端）、半包/跨 read 拼接、config 单独回调、key/normal 带 flags 回调、length ≤0 或 >4 MiB 关闭报错、EOF 干净结束、`stop()` 后不再回调 |
| `m0c-lib/.../display/MediaCodecVideoDecoder.kt`（新） | `video/avc` 解码器：`config()` 记 SPS/PPS；`configure()` 前有 config 就设 `csd-0`，运行中到达的 config 以 `BUFFER_FLAG_CODEC_CONFIG` 入队；`feed()` 非阻塞（无输入缓冲返回 false，由 channel latest-only 槽重试）；独立 drain 线程 `releaseOutputBuffer(render=true)`；`release()` 幂等并 join drain |
| `m0c-lib/.../display/LiveVideoChannel.kt` | `VideoDecoder.config(bytes)` 默认空实现；channel 记最新 config、新 surface attach 时 **先 config 再 configure** 并请求 keyframe，拿到关键帧前丢非关键帧；`awaitingKeyFrame` 在 key 被接受后清除 |
| `m0c-lib/.../display/M0cService.kt` | `startTaskStream` / `setTaskStreamFps` / `requestTaskKeyFrame` / `sendTaskStreamStop`（都用当前 `taskDevice`）；`recordLiveStream` 写 journal（不含屏幕内容） |
| `agent/.../display/DeviceLiveStream.kt` | `onFps` 回调：UI 的 `setFps` 同时下到 helper |
| `agent/.../display/LiveStreamWiring.kt`（新） | 纯逻辑的所有权闸门：只有 live run 能发布；新 run 开始先清旧流；失败/停止不发布；`end` 只清自己的那一张 |
| `agent/.../EngineSession.kt` | `TaskScreen.lease`；`liveStreamGate` + `streamWork`（helper 命令单车道）+ `LiveStreamHandle`；`startLiveStream`（startStream→socket→reader→channel→DeviceLiveStream→发布）；loop finally/Stop/close/reset/`ProtectedWindow` 停止；live 开关/帧率读 `app` prefs（与 UI 同 key）；删除无守卫的 `publishStream` |
| 测试 | `LiveStreamReaderTest`（新，5）；`EngineLiveStreamTest`（新，4）；`HelperProtocolTest` +1（命令分发顺序）+ KEYFRAME/命令断言；`LiveVideoChannelTest` +1（新 surface 先 config 后 keyframe 等待），latest-only 那条第 2/3 帧改为 key frame（M01b 会丢关键帧前的非 key 帧）；`LeaseVirtualDisplayDeviceTest` +1（keyframe 跳过陈旧 FRAME 回包） |

## 2. 生产流程

1. VD 建屏成功、`live_overlay` 开着（默认开）→ `startTaskStream(lease, live_fps)`；`startStream` 返回 loopback 端口。
2. 连 `127.0.0.1:port`（2 s 超时）→ `LiveStreamReader` 线程 → `LiveVideoChannel(MediaCodecVideoDecoder)` → `DeviceLiveStream`
   → `liveStreamGate.startFor(runId, ...)`。**只有 `activeRunId == runId` 才发布**；发生在 socket 打开期间就 Stop 的，不发布。
3. UI attach Surface → channel：`config`（已有的话）→ `configure` → `requestKeyFrame()`（helper `keyframe`）→ 等关键帧；
   config 帧到达后喂给解码器；非 key 帧在关键帧前丢弃。
4. 帧到 → `offer`（非阻塞）；解码器满 → latest-only 单槽 + `pump()`；`onFrame` 里 offer 后立即 pump 一次。
5. 帧率：UI 的 `LaunchedEffect(stream, fps)` → `LiveStream.setFps` → channel 本地 cap + `onFps` → helper `fps`（`streamWork` 单车道）。
6. 结束：loop finally / Stop / `close()` / reset / `ProtectedWindow` → `liveStreamGate.end(runId)` 立即清 UI；socket close、reader stop、
   channel.stop（释放 codec）、helper `streamstop`。reader EOF/错误同样走这条。旧 runId 的迟到发布被闸门拒绝。
7. 截图与视频：视频走独立 socket；命令通道只发 `stream`/`fps`/`streamstop`/`keyframe`，且经 `streamWork` 串行；
   `readReply` 跳过截帧的 `FRAME` 回包。截帧仍只在 `sessionLock` 内发命令、等文件，不等 stdout。

## 3. 失败要诚实

`startTaskStream` 返回 null 或 socket 连不上 → **不发布 liveStream**，`recordLiveStream("start-failed ...")`/`("connect-failed ...")`
写进 journal；任务继续走原路径（不把失败说成有画面）。

## 4. 测试与退出码

| 测试 | 覆盖 |
|---|---|
| `LiveStreamReaderTest.parsesFramesSplitAcrossReads` | 3 字节/read 跨越头与 payload 边界，config/key/normal 顺序、pts、flags、payload 全对 |
| `.configAndKeyFlagsAreKept` | config 只走 `onConfig`，不重复当画面；key bit 保留 |
| `.oversizeLengthClosesTheStream` | 4 MiB+1 → `Error(oversize_frame)` 且 input 关闭；负 length → `Error(bad_frame_header)` |
| `.eofEndsWithoutCallback` | 空流 → `Eof`，无帧回调，input 关闭 |
| `.stoppedReaderNeverCallsBack` | 读阻塞时 stop → 线程退出，无帧/config 回调 |
| `HelperProtocolTest.streamstopIsNotParsedAsStream` | Main.java 的命令分发顺序/精确匹配（等价于 helper 分发测试） |
| `LiveVideoChannelTest.newSurfaceGetsConfigThenWaitsForKeyFrame` | attach 请求 key；config 先于 configure；关键帧前非 key 丢弃；换 surface 重复 |
| `EngineLiveStreamTest.virtualRunPublishesStreamAndEndClearsIt` | 发布→结束清空 |
| `.staleRunStreamIsNeverPublished` | 旧 run 在 socket 打开后才完成 → 不发布；新 run 自己发布 |
| `.streamFailureKeepsStillFrames` | open 失败 → 不发布任何 stream，UI 仍走静图路径 |
| `.engineWiresTheStreamToTheLiveRunOnly` | 源码：startLiveStream/reader/decoder/adapter/gate/finally/Stop/ProtectedWindow 都在，且无无守卫的 `publishStream` |

定向退出码：

- `:m0c-lib:testDebugUnitTest --tests dev.pocketagent.m0c.display.LiveStreamReaderTest` → **EXIT=0**（5 tests）
- `:agent:testDebugUnitTest --tests ...LiveVideoChannelTest` → **EXIT=0**（13 tests）
- `--tests ...HelperProtocolTest` → **EXIT=0**（10 tests）
- `--tests ...LeaseVirtualDisplayDeviceTest` → **EXIT=0**（14 tests）
- `--tests ...EngineLiveStreamTest` → **EXIT=0**（4 tests）
- 模块全量：`:m0c-lib:testDebugUnitTest` → **EXIT=0**（197 tests）；`:agent:testDebugUnitTest` → **EXIT=0**（890 tests）；
  `:appui:testDebugUnitTest` → **EXIT=0**（386 tests）

### 4.1 变异

| 变异 | 红（退出码） | 改回后绿（退出码） |
|---|---|---|
| ① `streamstop` 分支挪回 `stream` 之后 | `HelperProtocolTest.streamstopIsNotParsedAsStream`，10 tests/1 failed，**EXIT=1** | **EXIT=0** |
| ② 去掉 `LiveStreamWiring.startFor/publishFor` 的 runId 守卫 | `EngineLiveStreamTest.staleRunStreamIsNeverPublished`，4 tests/1 failed，**EXIT=1** | **EXIT=0** |

### 4.2 四模块全量

`bash loop/tools/heavy.sh M01B`，四个 `--rerun-tasks` 一条命令：

`:m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest` →
**FOUR_EXIT=0**，**2088 tests / 0 failures / 0 errors**（m0c-core 615、m0c-lib 197、agent 890、appui 386）。

## 5. UI 该接哪个字段

不用改 Compose：`EngineSession.liveStream: StateFlow<LiveStream?>` 现在会真的出现（virtual run + 开关开）。
`LiveWindow` 已有的 `StreamView` 会 attach Surface、`LaunchedEffect(stream, fps)` 会调 `setFps`；这些都不需要动。

**一个既有缺口要说明**：本快照里 `publishFrame` 没有任何生产调用点（`liveFrame` 一直是 null）。所以如果 stream 启动失败，
小窗显示的是「等待画面」而不是静图——「失败继续用静图」需要另一条线把每步截图接进 `publishFrame`，不在 M01B 范围。

## 6. 没做完 / 不确定

1. **没有真机/模拟器**（spec 由主控在 5560 做）：MediaCodec 的实际 csd 处理与渲染没有跑过。风险最集中的是 `csd-0` 放合并的
   SPS+PPS：多数解码器接受 annex-B 两段，个别设备要求 `csd-0`=SPS、`csd-1`=PPS；真机腿要专门看首帧。
2. `keyframe` 的 2 s 回执是 best-effort：没回执时 channel 仍会等下一个 GOP 的关键帧（最多约 1 s），不会画出错帧。
3. `streamstop` 不等回执（Stop 路径不能被一个落后的 helper 拖住）；`teardownSession` 本来也会发。
4. 是否开流只看 `live_overlay` 偏好，不看小窗此刻是否可见（session 拿不到这个状态）。没人 attach Surface 时 helper 仍在编码、
   app 侧丢帧；这是电耗上的已知取舍，M12 的 A/B 计数器可量。
5. 敏感页：`FLAG_SECURE`/blank capture 走 M02 的 `ProtectedWindow` 进度立即停流；blocklist 应用本来就进不了任务。**例外**是
   不用 FLAG_SECURE 但含密码字段、且树可读的页面——loop 只对「无树页」做 OCR 敏感判定，这一条是残余风险，真机验证要看。
6. 帧率变更走 UI 的 `setFps` → helper `fps`；L1 只验证了 channel 的本地 cap 和适配调用，没有端到端测（需要 helper/设备）。
7. 旧 run 的 reader 线程在 socket close 后自行退出；`stopLiveStream` 幂等。没有 join 线程等待，避免 Stop 被 reader 阻塞。
8. 未改：Compose UI、帧率选项集合、素材、动画、减少动态效果。
