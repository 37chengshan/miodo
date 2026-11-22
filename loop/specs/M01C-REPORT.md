# M01C 报告(实时窗口的静帧,非 UI)

分支 `wa/m01c-live-frame`(worktree `/tmp/pa-m01c`)。报告日期 2026-11-21。
本报告描述的是**静帧链路**;视频链路见 M01B 报告。

## 1. 做了什么

| 位置 | 改动 |
|---|---|
| `LeaseVirtualDisplayDevice.captureAnyPng` + `M0cService.captureTaskFrameAny` | 建屏时第一张图的捕获。`captureAnyPng` 接受**任意完整 PNG**(包括 OCR 路径因 8 KiB 地板而拒绝的空白小图),2 s 短超时;帧命令/读文件/清理与 OCR 共用一套,不复制。 |
| `LiveFrameDecoder` | helper PNG -> `Bitmap`,长边封顶 720,`inSampleSize` 先降 2 的幂,再精确缩放;不涉及 key。 |
| `LiveFramePublisher` | 静帧发布器:只认本 run、只认虚拟屏;`shareable=false` **在解码之前**清窗口并返回;解码后二次校验 run 归属;只接受 `COMPLETED` 的坐标点按做红圈;`displayId` 随帧。run 结束/Stop/close/reset/takeOver/敏感页都清。 |
| `TextScreenFallback.onSample` | OCR 每次捕获判帧后把同一个 `FrameSample` 交给静帧通道;**被拒绝的帧也送**(作为"清窗口"指令),不加第二张截图。 |
| `DisplayRun.onAction` | 引擎报告 `COMPLETED` 后才回调;点按坐标随下一次静帧画圈,节点点按不带圈。 |
| `EngineSession` | `liveFrames.begin(virtual = screen.lease != null)`;虚拟屏在 `run.run` **之前**抓第一张(2 s 上限);OCR 兜底接 `onSample`(主屏 run 传 null,永不镜像);finally/Stop/close/reset/takeOver/`ProtectedWindow` 清静帧。 |

这些代码路径都在 agent/m0c-lib 的非 UI 层;没有 Compose 改动。

## 2. 规则(为什么是这个顺序)

1. **敏感页先判再发**:`shareable` 在解码前就拦下,并且清掉已有帧。把"先发后判"当实现的是一样的泄漏,
   只是泄漏发生在判定之前。
2. **不发第二张图**:静帧复用 OCR 兜底已经拍的那一帧(同一 `capture` 的字节),所以没有额外截图、没有额外功耗。
3. **第一张在 launch 前**:建屏后、打开目标前抓一次,窗口不必等第一步才出现;此时是空/桌面,不可能是敏感页。
   代价是任务开始前最多 2 s 的捕获等待(有界)。
4. **主屏 run 永不显示静帧**:`onSample=null` 且 `virtual=false`,主屏上跑的任务没有任何静帧通道。
5. **点按圈只画在已完成的点上**:`ActionParams.TapAt` 且 `TaskState.COMPLETED`;分数坐标用显示宽高换算,
   和缩图无关。点偏移比点不到更糟,所以没有"猜元素中心"的第二条路径。

## 3. 测试

新增 9 个(8 appui + 1 agent 设备层):

```
appui/live/EngineLiveFrameTest
  stepCapturePublishesFrame                 帧序列/displayId/tap 分数/一次解码
  firstFrameArrivesBeforeFirstStep         第一帧无圈且 seq=1;源码顺序:抓帧在 run.run 前
  runEndAndStopClearFrame                  end 发 null;源码:finally 与 Stop 都 end
  protectedOrSensitivePageIsNeverPublished  shareable=false: 不解码、不发帧、清旧帧
  staleRunFrameIsNeverPublished            旧 run 的晚到帧不能发进新 run
  mainScreenRunPublishesNothing            主屏 run 没有任何帧
  frameIsDownscaledTo720                   1080x2400 -> 长边 720、比例保持
  engineWiresFramesOnlyForVirtualRuns      接线点都在(不等于行为,作为接线防回归)
agent/display/LeaseVirtualDisplayDeviceTest
  theLiveFirstFrameAcceptsASmallBlankPng   100 字节完整 PNG 被静帧捕获接受(OCR 地板仍拒绝它)
```

全量四模块(heavy 锁内,`--offline --rerun-tasks`):**2124 tests / 0 failures**
(m0c-core 620、m0c-lib 197、agent 909、appui 398)。证据 `loop/specs/evidence/m01c-four-module-results.txt`。

### 变异

| 变异 | 结果 |
|---|---|
| ① 把 `shareable` 的拦截移到发布之后 | `protectedOrSensitivePageIsNeverPublished` FAILED |
| ② 去掉 `publishStep` 的两处 run 归属校验 | `staleRunFrameIsNeverPublished` FAILED |
| 恢复 | 8/8 绿 |

证据 `loop/specs/evidence/m01c-mutation-1-publish-before-refusal.txt`、`m01c-mutation-2-drop-run-guard.txt`、`m01c-frame-green.txt`。

## 4. 未做/边界

- **UI 浮窗门控不在本分支**:`EngineSession.frameFlow` 已喂帧;浮窗本体(`LiveWindow`)在别的群(commit
  `2a9be85` "shows when the run has a picture or a video stream"),本分支没有,UI 由主控合并时接。这里的交付物是
  "有帧可给"和"什么时候绝不给"。
- **真机 e2e 未跑**:本轮没有借模拟器;首帧在真机上的实际耗时与 `captureAnyPng` 的稳定性只有设备测试的替身证据。
- **敏感页黑名单**:本轮沿用 `textFallback.protected`(FLAG_SECURE + 本 App 敏感页)这一个判定源;没有新建第二套
  黑名单(两套迟早会分歧,分歧的样子就是泄漏)。密码/支付页的"绝不外发"由 `shareable=false` 保证,且这条判定在
  OCR 兜底里已有独立测试。
- 不读、未碰 `appui/seed-model.properties`、`local.properties`、任何 key;没 push。
