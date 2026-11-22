# M06B 报告(视觉兜底接线)

工作区 `/tmp/pa-m06b`,分支 `wa/m06b-vision-wire`,基线 `63b8092`(含 M06a 合入 40a3796)。只改 agent 模块的非 UI 代码。

## 1. 接了什么

| 位置 | 改动 |
|---|---|
| `DisplayAgentLoop` | 树与 OCR **都**为空、且 `TextScreenFallback.bound` 返回 `Proven && shareable` 时,构造 `DisplayPlanningView.fromVision`(无 nodes/textLines);`treeOrOcr` 有内容时完全不碰视觉。`vision` 不可用 / 帧被拒 / 不可证 → 保持 NO_VIEW,并发 `WaitReason.VisionUnavailable`。**VisionOnly view 不参与 stall 的 empty-page 签名**(否则一次 locate 会被自己报成 STRANDED) |
| `DisplayAgentStep` | `DisplayTool.Locate(wanted, label)`;VisionOnly view 的 `plan` 只走 `VisionPlanner.nextVision`;Found → `VisionConfirm.tapFor` → `ActionParams.TapAt` → **同一个 submitter/DispatchGate**;Refused(BUDGET_EXHAUSTED) → 提示模型 ask/finish,其他 Refused → NO_VIEW;NotFound/Unavailable → 一次 nudge |
| `ModelDisplayPlanner` | `VISION_TOOLS` 只有 `locate` / `done` / `ask_user`;`nextVision` 的系统前缀不变,视觉说明只追加在 user 段(不升 prompt version);`locate` 的 `label` 直达 `expectedLabel` |
| `ModelPrompts.displayLoopVision` | 视觉段提示词(模型提示,不进 UI 文案);预算说明 |
| `EngineSession` | `visionFor(clock)`:现有 `ModelPair`(`PlannerCredential`)+ `ProviderPresets.vision` → `VisionAccess` → `VisionFallback`;整图/裁剪走 `VisionPng`;`leaseId = screen.lease?.leaseId`、`capturedAtMs = loopClock.now()`;主屏 run 没有 lease、也不会有视觉 |
| `VisionFallback` | 新增 `available()`(provider 解析结果) |
| `VisionPng` / `VisionCropPlan` | 整图降采样到长边 1024、PNG 字节上限 1.5 MB(超了按 0.85 缩小);复看只上传 `frame+zoom` 裁剪区。纯数值部分在 `VisionCropPlan` |
| `RunProgress` / Texts | `WaitReason.VisionUnavailable` → `TextKey.WaitVisionUnavailable`,中英 strings 都加了(UI 主控接) |

## 2. 新增测试

```
DisplayAgentLoopVisionTest
  emptyTreeAndOcrWithProvenFrameOffersOnlyLocateAskDone   VISION_TOOLS == [locate, done, ask_user];look+confirm 两次;
                                                          只走 nextVision,不碰 tree/OCR planner
  treeOrOcrPresentMakesZeroVisionRequests                 有树页:0 次视觉、0 次 bound
  refusedFrameStaysNoView                                 帧被拒 → HandedBack,0 请求、0 点击
  locateCandidateGoesThroughDispatchGate                  Found → TapAt(200,300) 出现在 gate.submissions
VisionAccessTest
  presetWithoutVisionIsUnavailableNotVoiceFallback        groq(vision=false) → NO_VISION_PROVIDER,client 未构建
  theAccessHasNoSpeechCredentialPath                      源码级:无 SpeechCredential import/构造
VisionCropTest
  longEdgeAndByteCapsHold                                 1080x2400→461x1024;landscape 1024x576;1.5 MB;quality 阶梯
```

定向:`:agent:testDebugUnitTest --tests "...Vision*"` → **EXIT=0**(4+2+1=7 tests)。

## 3. 变异

| 变异 | 退出码 | 红的测试 |
|---|---|---|
| ① 有树时也走视觉(`if (vision != null)`) | **1** | `treeOrOcrPresentMakesZeroVisionRequests` |
| ② 候选绕过 DispatchGate(直接构造 FlowResult) | **1** | `locateCandidateGoesThroughDispatchGate` |
| 恢复 | **0** | 7/7 绿 |

证据:`loop/specs/evidence/m06b-mutation-1-tree-still-vision.txt`、`m06b-mutation-2-candidate-bypasses-gate.txt`、`m06b-green.txt`。

## 4. 四模块全量

`bash loop/tools/heavy.sh M06B ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest --offline --rerun-tasks`
→ **EXIT=0, BUILD SUCCESSFUL in 2m 52s**:**2177 tests / 0 failures**
(m0c-core 620、m0c-lib 197、agent 942、appui 418)。证据 `loop/specs/evidence/m06b-four-module.txt`。

第一次全量(20:5x)红在 **appui** 的 `AgentLocaleGateTest > theTerminalKeysResolveInBothLanguages`:新增的
`FixedTexts.WaitVisionUnavailable` 与英文资源措辞不一致(`cannot/is not` vs `can't/isn't`)。FixedTexts 是英文资源的
无 Android 镜像,已改成逐字一致;与代码逻辑无关,也没有改测试断言。第二次全量见上面的证据文件。

## 5. UI 该接的字段

- `RunProgress.reason = WaitReason.VisionUnavailable` 已接到 `TextKey.WaitVisionUnavailable`;卡片按现有 `reason.textKey` 渲染即可,文案在 `agent/src/main/res/values{,-en}/strings.xml`。
- 无需新动画/新 Compose 状态。

## 6. 没做完 / 不确定

1. **owner 开关未接**:`vision_fallback` 的设置读取不在本分支(M06a 也没有搬 `VisionPref`),`EngineSession.visionFor` 目前 `enabled = { true }`(tt 11-20 默认开)。设置任务接一个 live read 即可,接口已是 `() -> Boolean`。
2. **Android 编码段未在 JVM 证明**:`VisionCropPlan` 的 1024/1.5 MB/收缩顺序有测试;`BitmapFactory`+`Bitmap.compress` 的真实字节数要设备腿(主控 5560)验证。PNG 无 quality 参数,所以字节阶梯是尺寸;若将来改 JPEG,`VisionCropPlan.qualities` 已按「先尺寸再质量」写好顺序。
3. **provider 调用不可中断**:`VisionAsk.ask` 是阻塞调用,stop 只能等它返回(单次 20 s 上限);`cancel` 检查覆盖 look 与 confirm 之间(有测试),不覆盖阻塞中的那次 HTTP。
4. **`locate` 的名字校验只在模型给出 `seen` 时生效**(M06a 的既有规则);没给 `seen` 时结果 `unverified`,点完看效果。
5. 没借模拟器/真机、没调真实模型;没读/写任何 key 或 `local.properties`/`seed-model.properties`/`env.md`;没 push。
