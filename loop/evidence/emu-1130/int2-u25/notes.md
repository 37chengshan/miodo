# U25 / U21 / U22 / U23 / U13 / U19 设备证据（int2, 2026-12-02）

设备：win-gpu AVD `miodo_pixel7`（API 36，emulator-5554），debug 包（vivo-int 头 = 见最后），主屏模式（VD 链路断了，见末尾限制）。
每个 run 由 `F:\dev\miodo-build\int2\run-task.ps1` 启动：`am start ... --es draft <任务> --ez autoSend true --es engine mika --es runMode main`，每 5–10 s 截屏，logcat 全量保存。

## 改前 / 改后

| 项 | 改前 | 改后 |
|---|---|---|
| U25 卡片操作 | `before-u25-jd-end.png`（t4-jd-v2：三个不同尺寸按钮、原因说两遍、英文） | `after-u22-u24-jd-card.png`（最终：折叠、原因一次 15sp、重来/过程 同高、1 个实心；无“继续”因为无 checkpoint） |
| U25 降级卡 | （无旧图） | `u25-claude-degrade-card.png`（图标+≤4字、1 个实心） |
| U25 完成卡 | `before-u21-u25-lz7-end.png`（旧：展开、英文 View process、1 step） | `after-u21-u25-lz8-card.png`（用时 1:19 · 做了 3 步；只留“过程”；绿 ✓） |
| U21 步数 | `before-u21-u25-lz7-end.png`（lz7：卡片 1 步，实际 13 次工具） | `after-u21-card-steps-gate.png`（Compose：用时 1:12 · 做了 13 步）；设备 lz8=3 tools→3 步，搜索=4 tools→4 步 |
| U22 停止键/Thinking | `before-u21-u25-lz7-end.png`（结束卡上仍有 Thinking 行；灰 ■ 像停止键） | `after-u21-u25-lz8-card.png` / `after-u22-u24-jd-card.png`（无 Thinking；完成绿 ✓、失败红 ✕；输入区不是停止键） |
| U23 宽表格 | `before-u23-search-end.png`（search1：5 列表格右列被截断） | `after-u23-search-card.png` + `after-u23-search-table.png`（一张表按行堆叠：M4 / M6 两块，价格/跑分/来源换行，不截断） |
| U13 旁白 | t4-jd-v2 截图里失败卡片下方挂着模型边做边说的句子 | lz8/JD/搜索最终 run：卡片下只有最终答复；工具轮的旁白在 run 内被丢弃（EngineSession.dropStreamedReply） |
| U19 灰块缩略图 | vivo 12-01 `capture-vivo-tasks/tasks/wechat/shots/9-result-card.png`（灰块） | 代码/单测：End 后保留最后一帧、纯黑帧不发布；AVD 当前 VD 断链，主屏 run 不产生帧，无法在模拟器再现 |

## 计时（模拟器，最终包）

| 任务 | 结果 | 用时（mika-end totalMs） | 工具数 | 卡片 |
|---|---|---|---|---|
| lz8 设置·字体大小 | ✅ done | 69.1 s（LLM 46.5 s） | 3 | 做了 3 步 |
| JD Mac mini 比价（未安装） | ❌ failed（end_not_done） | 16.8 s | 1 | 原因透传（U24） |
| 搜索 Mac mini M4/M6 Geekbench | ✅ done | 44.4 s（LLM 32.2 s） | 4 | 做了 4 步；对比表按行堆叠（U23） |

基线对照：lz8 12-02 35.9 s（本机 fresh install 后首轮 LLM 较慢，46.5 s）；search1 12-02 28.8 s。

## 限制

- VD/无线调试链路断开（`adb-port reason=wireless_debugging_off`，T4）：本轮全部 main 模式，`LiveFramePublisher` 对主屏 run 不发布帧，所以 U19 的“保留最后一帧”无法在 AVD 上截图；用单测 `EngineLiveFrameTest#runEndKeepsTheLastFrameForTheCardAndTheNextRunClearsIt`、`#aBlankCaptureNeverReplacesTheFrame` 和 vivo 改前图说明。
- 模拟器被 agy② 两次覆盖安装（t10 release，签名不同），本目录的 run 均在重新 uninstall/install 的 debug 包上完成；数据被清、seed 由 app 启动时重建。

## 整合包（进行中，被 tt 玩游戏暂停）

- HEAD `4f61675d` = agy① 329d3cd2 + agy② 2bab844b 合入 vivo-int；唯一冲突 `LiveFramePublisher.kt` 已解：采用 agy② 的可注入 `isBlank`（LiveFrameDecoder.isBlankScreen，含纯色/黑屏，<24px 不判空），保留本线的 end 后留最后一帧与新 run begin 清帧。
- 整合包全量 WSL 单测：mika 1584/0，agent 2636 fail 1（已知环境差异 WireClientTest#aDroppedConnectionIsTruncated），appui 844/0。
- 整合 debug APK：`F:\dev\miodo-build\int2\miodo\appui\build\outputs\apk\debug\appui-debug-int-final.apk`（4f61675d，13:49:51 生成）。带 seed 的 release 包未完成：Windows 侧被要求暂停。
- U11 首页键盘冒烟：安装整合 APK 后冷启动 MainActivity，`dumpsys input_method` → `mInputShown=false`（通过）。
- 待恢复后：打 `-Pmiodo.seed=true :appui:assembleRelease`，模拟器冒烟 U11 分享替换草稿 / 语音键与发送键、lz8 + 搜索核心任务，然后整包交给 tt 上 vivo。

## 整合包最终结果（2026-12-02 08:40 UTC）

- HEAD `4f61675d`（agy① 329d3cd2 + agy② 2bab844b 合入 vivo-int）。
- 全量 WSL 单测：mika 1584/0，agent 2636 fail 1（已知环境差异 WireClientTest#aDroppedConnectionIsTruncated），appui 844/0。
- R8 守卫：`:appui:assembleRelease` 的 `verifyReleaseHasNoSeedKey`（-Pmiodo.seed=true 放行）与 `verifyReleaseReflectionNames` 均通过（构建 exit 0）。
- 个人 release（带 seed，统一测试签名 46acce13…）：
  `F:\dev\miodo-build\int2\miodo\appui\build\outputs\apk\release\appui-release-seed-final.apk`
  size 70,051,281；SHA-256 A27D1D08…965B；versionName 0.0.1-t10 / versionCode 1；与 vivo 现有 t10 签名一致，可覆盖安装。
- 整合 debug：`...\debug\appui-debug-int-final.apk`，size 123,567,888，SHA-256 D040F0FD…4B37。
- seed 主模型与看图均为 `deepseek-v4.1-flash-eco`（seed-model.properties 与 release APK 内字符串检查）。
- 冒烟（整合 debug）：U11 首页键盘 mInputShown=false；分享 OLD→NEW 后输入框只剩 NEW；uiautomator 显示三个独立控件 Talk / Voice call / Send。lz8 `Done in 0:26 · 3 steps`（mika-end 26 s），答案 100%（第 2 档/共 7 档）。JD 失败卡 `Retry + Steps`、原因透传、无“继续”。搜索 `Done in 0:32 · 4 steps`，表格（机型/单核/多核/来源）正常。Drawer 打开/关闭无崩溃。
- 冒烟（release，R8）：冷启动无 FATAL/NoSuchField；用 eco 跑真实任务 `ending=done totalMs=58467`（58.5 s，7 tools），卡片 `Done in 0:59 · 7 steps`，无崩溃。
- U18 空白帧过滤在模拟器上仍无法复现（VD 无线调试链路断开，主屏 run 不产生帧）；以 agy② 的 `LiveFrameDecoderTest`/`EngineLiveFrameTest` 及他们的设备证据为准。
