# AUDIT-E：首页和对话页的渲染性能（E1–E6）

主控：Claude。执行：worker W2。分支 `audit/e-perf`，工作区 **/tmp/pa-e**（只在这里改，用绝对路径）。
来源：loop/specs/AUDIT-2026-11-17.md 的 E 节。真机（vivo，120Hz）首页 GPU 50th 是 18ms，预算是 8.3ms。

## 禁区
- 不读密钥文件，不读 local.properties，/Users/cc/code/esp32/refs/ 下的文件一律不读。
- **不改任何视觉效果**：颜色、尺寸、文案、动效曲线和时长都不动。只改「怎么画」，不改「画成什么样」。凡是会让画面变样的改动（比如跑马灯份数变了导致可见内容不同），都先在报告里写清楚，主控来定。
- 模拟器只用 emulator-5556。用之前先 `/Users/cc/code/pocket-agent-int/loop/tools/emu.sh lease 5556 W2`，用完 release。5560 是主控的，不要碰。

## 要做的（每一项都给出前后数据）
- **E1** 快捷词条跑马灯：每行按视口宽度算需要几份（通常是 2 份），不要固定 3 份；加 clipToBounds；胶囊上的玻璃关掉 interactive（不需要随手指形变）。
- **E2** HomeBackdrop 的 mesh：重绘间隔从 33ms 改成 66ms；每帧要用的数组和对象复用，不在帧循环里分配。
- **E3** 猫猫逐帧播放：不可见时（抽屉关着、被页面盖住、滚出屏幕）停止解码；抽屉底部的头像改用静态帧。
- **E4** 动画值放到 draw 和 layout 阶段去读：飞行头像、抽屉位移等用 `Modifier.graphicsLayer { }`、`offset { }` 这类 lambda 形式，不在组合阶段读 State。用 Layout Inspector 的重组计数，或者自己加 debug 计数器来证明。
- **E5** 输入框的流光边：别再每帧 clipPath，改用 DstIn 遮罩（或者等价做法），帧率限制到 30fps。
- **E6** Readiness 轮询：合并成一个来源（StateFlow），在 onResume 和收到系统广播时刷新，不再每秒轮询；全 app 只有一处在检查。

## 怎么测
- `./gradlew :appui:assembleRelease --offline` 装 release 包（不可调试，数据才有代表性）：
  `adb -s emulator-5556 shell am start -S -n dev.pocketagent.appui.proto/dev.pocketagent.appui.MainActivity --ez fake true --ez skipWelcome true`
  等 14 秒，执行 `dumpsys gfxinfo dev.pocketagent.appui.proto reset`，再等 5 秒，读 Total frames、Janky、50th、90th、99th，以及 GPU 50th、GPU 90th。每个数字跑 3 次取中位数。
- 主控在硬件 GPU 模拟器（debug 包）上测的基线：5 秒 293 帧、Janky 4.8%、50th 25ms、GPU 50th 18ms。你先在 5556 上用 release 包测出**自己的基线**，然后每改完一项测一次。
- 额外测两个场景：对话页（`--es step 4`）静止 5 秒；抽屉打开着静止 5 秒（这个场景的猫猫解码应该接近 0）。

## 验收
- 构建和现有测试全绿（以退出码为准）。
- 报告写到 /tmp/pa-e/loop/specs/AUDIT-E-REPORT.md：每一项一行，列出改了哪些文件和行（file:line），前后数据对比（中位数），以及可能影响视觉的地方。
- 首页 GPU 50th 至少降 30%，否则在报告里解释瓶颈在哪里。
- 在分支上 commit，不要 push。主控会看前后截图核对视觉没变。
