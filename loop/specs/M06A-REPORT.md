# M06A 报告(视觉兜底核心,非 UI)

工作区 `/tmp/pa-m06a`,分支 `wa/m06a-vision`,基线 `e38dbd8`。只改了 agent 模块的非 UI 代码;没有 Compose 改动。

## 1. 交付了什么

| 文件 | 内容 |
|---|---|
| `vision/VisionFrame.kt` | `FrameRefusalKind`(NO_CAPTURE / NO_APPLICATION_WINDOW / BLOCKED_APP / SENSITIVE_FIELD / SECURE_CAPTURE / UNKNOWN_WINDOW / STALE / STAMP_MISMATCH / GEOMETRY_MISMATCH / LEASE_MISMATCH / DISABLED / TREE_SUFFICIENT / OCR_SUFFICIENT / NO_PROVIDER / BUDGET_EXHAUSTED / CANCELLED)、`FrameGeometry`、`BoundFrame(sample, stamp, leaseId, windowId, capturedAtMs, geometry, refusal)`、`FrameOutcome`、`ScreenEvidence`(显式的树质量,取代 W1e 的 `textLines.isEmpty()` 推断) |
| `agent/display/TextScreenFallback.kt` | 新增 `bound(observation, displayId, leaseId, capturedAtMs)`:**捕获失败 = `Refused(NO_CAPTURE)`**,不沿用 `lastFrame`;成功 = `Proven(BoundFrame)`;敏感字段/被拦 App/FLAG_SECURE/无 application window → 有类型的 `refusal`,且 `shareable=false`(本地 OCR 仍可读,上传路径拒绝);M01c 的 `onSample` 帧喂送保持 |
| `vision/VisionFallback.kt` | `locate(view, bound, wanted, evidence, observation, expectedLease, budget, expectedLabel?, cancelled?)`。顺序 = 规则:开关 → 证明过的帧 → `shareable` → lease/window/stamp/geometry/2 s 有效期 → 显式树质量(树有节点/OCR 已命中就不发)→ provider → 每步 2 次调用/每任务 2 次定位 → 取消。每次(含复看)重验;复看只上传裁剪图;`Outcome.Found` 只带点和框,不带字节 |
| `vision/VisionAnswer.kt`、`vision/VisionLocator.kt` | Mika 的 Locator 模式移植(Apache-2.0 头保留,改动写在文件头);新增 `cancel()`(look 与 confirm 之间检查)与 `confirm(image, box) -> ByteArray?`(只上传裁剪区);像素坐标、原始框中心、名字校验不变 |
| `vision/VisionPng.kt` | 画框/放大/压缩的 Android 实现(移植)。**尚未**作为 `VisionFallback.crop` 的生产参数接上(见 §5) |
| `vision/VisionAccess.kt` | 看图请求只从规划器快照(`ModelPair.settings` + `PlannerCredential`)构建;`ProviderPresets.byId(...).vision` 为 false 时 `NO_VISION_PROVIDER`;`VisionAsk` 的 `ChatRequest` 是纯文本 + PNG,无工具/无流。**没有任何 `SpeechCredential` 参数或构造**(类型即规则) |
| `vision/VisionConfirm.kt` | 视觉候选只能变成 `ActionParams.TapAt`;send/付款/凭据类(`EditorAction`、`SetText` 等)永不由候选确认,走现有 owner approval;未确认的候选不产生动作 |

## 2. 新增测试(oracle)

14 个,全部 L0/L1,无真实模型、无模拟器:

```
VisionFallbackTest
  emptyTreeAndEmptyOcrStillEligibleWhenFrameIsProven   空树+空 OCR+证明帧 → Found,look+confirm 两次
  unprovenFrameIsRefusedWithType                       无捕获/过期 → 对应枚举,且 0 次请求
  refusedPageIsTypedAndNeverSent                       敏感页 → SENSITIVE_FIELD,0 次请求
  treeWithNodesIsNotAPictureCase                       有节点 → TREE_SUFFICIENT,0 次请求
  budgetStopsASecondLocateInTheSameStep                第一步用满 2 次;第二步 BUDGET_EXHAUSTED
VisionWireTest
  refusedOrStaleFramesNeverReachHttpBody               拒绝/过期帧的 canary 字节不出现在任何被记录的请求里
SightTapTest
  cancelBetweenImageAndZoomSkipsSecondRequest          第一次 look 后取消 → 只有 1 次请求,Refused(CANCELLED)
  visionCandidateNeverConfirmsSend                     TapAt 可;EditorAction("send")/SetText 不可
VisionCredentialTest
  visionUsesPlannerSlotNeverVoice                      客户端由 planner key 构建,label 不含 key
  textOnlyProviderIsNeverOfferedAPicture               groq(vision=false) → NO_VISION_PROVIDER
  theVisionPathHasNoSpeechCredentialAtAll              源码级:无 SpeechCredential import/构造
FrameBindingTest
  captureFailureIsTypedAndNeverReusesThePreviousFrame  失败 = NO_CAPTURE,没有旧帧
  sensitivePageIsBoundLocallyButNotShareable           本地可读,不可上传
  noApplicationWindowIsUnattributableAndNotShareable   无 app window → shareable=false + 类型
```

定向:`./gradlew :agent:testDebugUnitTest --tests "dev.pocketagent.agent.vision.*"` → **EXIT=0, 14 tests / 0 failures**。

## 3. 变异(退出码)

| 变异 | 命令 | 退出码 | 红的测试 |
|---|---|---|---|
| ① 绕开 `shareable` 检查 | `:agent:testDebugUnitTest --tests "...VisionWireTest"` | **1** | `refusedOrStaleFramesNeverReachHttpBody` |
| ② 捕获失败沿用 `lastFrame` | `:agent:testDebugUnitTest --tests "...FrameBindingTest"` | **1** | `captureFailureIsTypedAndNeverReusesThePreviousFrame` |
| 恢复(两处都还原) | 定向全跑 | **0** | 14/14 绿 |

证据:`loop/specs/evidence/m06a-mutation-1-bypass-shareable.txt`、`m06a-mutation-2-last-frame-reuse.txt`、`m06a-vision-green.txt`。

## 4. 四模块全量

`bash loop/tools/heavy.sh M06A ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks`
→ **EXIT=0, BUILD SUCCESSFUL in 2m 46s**:**2169 tests / 0 failures**
(m0c-core 620、m0c-lib 197、agent 934、appui 418)。证据 `loop/specs/evidence/m06a-four-module.txt`。

第一次全量(20:18)红了一条**既有**的 `NoHardCodedCopyTest`:移植的 `VisionAnswer` 里 `是|对` 是模型回答的
词表字面量。按仓库既有做法加了行内 `// i18n-allow:` 说明(不是改测试),第二次全量绿。

## 5. 没做完 / 不确定(必须由主控知道)

1. **DisplayAgentLoop 的 VisionOnly 路径没有接**:spec §5 要求「真空树 + 真空 OCR 且帧可证明时用受限 VisionOnly view(只给 locate/ask_user/done)」。本轮交付的是 `bound` + `locate` 的完整判定/请求层,**没有**改 `DisplayAgentLoop`/`ModelDisplayPlanner`/`DisplayAgentStep` 去构造这个视图或新增 `locate` 工具。因此现有循环在没有树也没有 OCR 时仍然是 NO_VIEW;`VisionFallback` 目前在 App 里**没有调用者**。
2. **EngineSession 没有构造 `VisionAccess`/`VisionFallback`**:没有 `VisionAccess.android(context)` 之类的工厂,也没有把 `TextScreenFallback.bound` 的 `leaseId/capturedAtMs` 从运行时接进来。看图请求走规划器槽的保证在类型层成立,但生产代码还没有发出任何一次看图请求。
3. **生产裁剪未参数化**:`VisionPng.kt`(Android)已有画框/放大/压缩,但 `VisionFallback.crop` 目前由测试注入;接到运行时需要把 `BitmapFactory` 的调用放在 IO 线程并选定压缩上限(建议 1024 px / 1.5 MB,未定)。
4. **`expectedLabel` 的生产来源**未接:locate 已接受它并做名字校验;循环需要把「用户说的控件名/标签」传进来,这是 view/planner 的一部分。
5. 没有借模拟器/真机;没有调用任何真实模型。没有读/写 `local.properties`、`seed-model.properties`、`env.md` 或任何 key。

## 6. UI 该接的字段

本任务没有 UI 改动,也不新增 UI 可读字段。若之后要显示「正在看图」,应接 `VisionFallback.Outcome` 的类型(Refused/Skipped 原因)到现有 `RunProgress` 的 reason,无需新动画。
