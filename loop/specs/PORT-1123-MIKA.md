# PORT-1123：从 Mika 移植 4 个小修复（非 UI，纯逻辑 + 单测）

仓库：当前 worktree（从 pocket-agent-int 的 ui/walk-1120 分出）。参考源码（只读）：/Users/cc/code/esp32/refs/mika（Apache-2.0；可直接改写搬运，commit 信息里写 "Ported from Mika <sha> (Apache-2.0)"）。
看 diff：`git -C /Users/cc/code/esp32/refs/mika show <sha>`。

## 要做的 4 项（每项一个 commit）
1. **空白读屏重试一次**（Mika 2fa4e1a3 + 82b08529）：读到空/无根的节点树时，先短暂等待重试一次，再判"树不可用"；但系统明确报告窗口不可读（Mika 82b08529 那种情况）时不重试、直接按不可读处理。找我们的对应位置：agent/src/main/java/dev/pocketagent/agent/display/ocr/TreeQuality.kt、DisplayAgentStep.kt、OcrView.kt（先读懂我们的读屏流程，找到"树空 → 走 OCR/判不可用"的那一处）。不要改变 isAccessibilityTool / accessibilityDataSensitive 相关逻辑。
2. **麦克风检测跳过全零预热块**（Mika eff8d052）：进入通话/录音后硬件给的开头全零 PCM 块，不算"麦克风没声音/坏了"的证据。我们的对应：voice/src/main/java/dev/pocketagent/voice/Recorder.kt、AudioRecordFrames.kt、DuplexSession.kt、appui/.../voice/MicOwner.kt（找"麦克风无输入/静音检测"的逻辑；如果我们根本没有这种检测，就在报告里说明并跳过，不要新造功能）。
3. **语音回复串行化**（Mika 291cdda9）：上一条语音回复被打断、清理还没结束时，新回复必须等清理完成再开始，不能两段重叠播放或互相取消错对象。对应：voice/DuplexSession.kt、appui/.../voice/RealCallController.kt、VoiceCallService.kt。先写出能复现的测试（在改之前跑一下确认是红的，报告里贴红的输出），再修。没有这类竞态就说明并跳过。
4. 如果我们有"对每个条目执行 / 逐项滚动"的循环（类似 Mika EachRunner / do_each），按 40f8aa83 改成计条目尝试次数而不是滚动次数；没有就跳过。

## 规则
- 不改 UI（Compose 界面、strings 文案），不改发送/审批/DispatchGate/SendGuard 路径。
- 每项都要有单测；跑 `./gradlew :agent:testDebugUnitTest :voice:testDebugUnitTest :appui:testDebugUnitTest`（按改动模块），全绿才算完。
- 不读 m0/out/、m0/llm/results/、local.properties；不碰 esp32-phone-agent/exam/。
- 不 push。
- 完成后报告：每项 file:line、测试名、红→绿证据（第 3 项）、跳过的项及原因、commit sha。