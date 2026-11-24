# a14：5560 单 app 无画面 —— 证据与定因

分支 `fix/vd-frames-1123`（已合 int `e0abf8cf`）。只读调查 + 修复 ①。未碰 5560/真机；用 5554 复现。

## 结论一句话

**① 是我们的 bug，已修（`readReply` 把上一条命令遗留的 `NOFRAME` 当成答案）。**
② 是它的后果加超时预算，不是独立 bug。③ 在日志里**没有崩溃证据**，`helper-reap killed=true` 是主动回收。
④ `Did not find frame` 来自模拟器的 SurfaceFlinger/FrameEvents（pid 4656 helper 的 EGL 渲染），不是我们的代码。
部署修复后 ① 应消失；② 会退回到真正“还没画”的情况，仍有 2 s / 5 s 上限。

## 逐条

### ① `live-stream start failed … port=null`

- 进程：`3893` = `dev.pocketagent.appui.proto`（我们的 app）；`4656` = `app_process … com.pocketagent.helper.Main`（helper）。
- 日志：`scrv3/log1.txt:5869` `W/EngineSession(3893): live-stream start failed … port=null`；
  `scrv4/log1.txt:5696` 同样。两次都紧跟在 `CCodec … allocate(c2.android.avc.encoder)`（`scrv3:5867`）之后 **12 ms**。
- 代码：`agent/.../EngineSession.kt:2274` `startLiveStream` → `m0c-lib/.../M0cService.kt:1830` `startTaskStream`
  → `m0c-lib/.../LeaseVirtualDisplayDevice.kt:479 startStream`。
- **根因**（`LeaseVirtualDisplayDevice.kt:626 readReply`）：它只跳过 `Heartbeat`/`Note`/`Frame`。截图路径
  （`captureThrough` / `recapturePreviewPng`）**只等文件、从不读回复**，于是 helper 的 `NOFRAME` 或 `FRAME …`
  留在同一 `ShellSession` 的缓冲里。`startStream` 先发 `fps`（`:485`）并 `readReply(5s)`（`:487`）——读到的正是
  遗留的 `NOFRAME`，`15 s` 的 `stream` 回复读取（`:489`）随即拿到前一条命令真正的 `FPS n`，`as? Streaming` 失败
  立即返回 `null`。所以是 **12 ms 拒绝，而不是等 15 s 超时**。
- 为什么 staged（多 app）路径没事：`scro1`/`scrm2` 的日志里 **0 次** `file_never_appeared`（没有遗留 `NOFRAME`），
  流正常（`scro1:8954 stats offered=312 decoded=205`）。差别是**单 app 路径在同一个 lease 上先做了首帧截图**
  （`EngineSession.kt:2529 captureTaskFrameAny`，2 s 超时）再 `startLiveStream`（`:2587`），把 `NOFRAME` 留在缓冲里。
- 修：`:640` 跳过 `NoFrame`（它永远不是 `fps`/`stream`/`stop` 的答案）。测试 `ReadReplyStaleAnswerTest`（6 条），
  变异「不跳过 NOFRAME」→ 4 条红。5554 实测同序输出 `NOFRAME / FPS 5 / STREAMING 45325 fps=15`。

### ② `frame-refused why=file_never_appeared`

- 进程：`3893`；helper `4656`。日志 `scrv3/log1.txt:5082`、`scrv4:5048`，均为 `polls=9`。
- 代码：`LeaseVirtualDisplayDevice.kt:431`（判定）、`:387`（轮询）、`:463 OCR_CAPTURE_TIMEOUT_MS = 5_000`、
  `:454 MAX_FRAME_POLLS = 320`；调用点 `EngineSession.kt:2529` 的首帧走 `M0cService.kt:1809 captureTaskFrameAny`
  默认 `timeoutMs = 2_000`。
- **`polls=9` 对应 2 s，不是 5 s**：首帧那条（`captureTaskFrameAny`）2 s / 约 250 ms 一次 ≈ 8–9 次。所以日志里这条
  是**活窗口首帧**的超时，不是 OCR 等待。
- 白等多久：首帧 2 s；OCR 路径每次最多 5 s（`OcrBudget.waitMs`），且发生在「树读不到」时才走。空虚拟屏在
  5554 上实测 helper 回 `NOFRAME`（`frame` 命令），即该 AVD 的虚拟屏不产帧——与 5560 不同（5560 的 helper 在
  `EGL_emulation` 里持续绘制）。5560 上仍图没出来，与 ① 同源：缓冲错位后 helper 的 `frame` 回复被流命令吃掉，
  但**文件写入不受影响**，所以 ① 修复后仍图应能出现；若 5560 仍空，则是该屏真的没画。
- 也会拖慢任务：每次 `outcome=no_capture` 花 2 s（首帧）或 5 s（OCR），并计入 run 的时间预算。

### ③ 「释放时 app_process 崩溃」

- **日志里没有崩溃**：`scrv3`/`scrv4` 中 `tombstone|Fatal signal|Abort message|signal 11|signal 6` 计数 **0**。
- 真实存在的是 `scrv3:4285` `M0C: helper-reap killed=true remaining=0`——那是我们主动回收 helper 的记录
  （`M0cService` 的 reap 路径），不是崩溃。
- 释放顺序（`LeaseVirtualDisplayDevice.kt:594 teardownSession`）：`streamstop` → `stop` → 等 `RELEASED`（最多 2 s）→
  `close()`。顺序正确，先停编码器再停 helper。
- 因此 ③ 按现有证据**判为主动回收**，不修。若主控手上另有 tombstone 文件（`/data/tombstones/`），需要单独取。

### ④ `FrameEvents: Did not find frame`（345 / 342 次）

- 进程：`4656`（helper 自己的 `EGL_emulation` 渲染），不是我们的 app。
- 这是模拟器 Goldfish/ANGLE 在 Surface 交换时找不到 buffer 的告警，属于**模拟器图形栈**；helper 仍在绘制
  （`EGL_emulation app_time_stats ...`），只是 ImageReader 没拿到帧。与我们的代码无关，也无法在 app 侧修。

## 对照参考

| 参考 | file:line | 做法 |
|---|---|---|
| Mika (Apache-2.0) | `ShellService.kt:247-283` | 启动用 `startActivityAsUser` + `setLaunchDisplayId`；失败退 `am start`。本节未涉及 |
| PhoneGo (MIT) | `phoneagent/devices/virtual.py`（`frame_state`） | 帧状态由 helper 报，不在 app 侧从缓冲里猜回复 |

## 验证

- `ReadReplyStaleAnswerTest` 6 条；变异（删 `NoFrame` 跳过）红 4 条。
- 5554 实测：helper 输出 `NOFRAME / FPS 5 / STREAMING 45325 fps=15`（同序，证明回复序列本身正常）。
- 四模块全绿：`m0c-core 711 / m0c-lib 320 / agent 1453（1 skip）/ appui 478`，0 fail。
- 未验证：5560 上修复后的实际流（需主控重跑同一单 app 任务）。

## 没做 / 原因

- 不改 ③：没有崩溃证据，改释放顺序只会引入风险。
- 不改 ④：模拟器图形栈告警。
- 没在 5560/真机上跑：按任务要求不碰。
