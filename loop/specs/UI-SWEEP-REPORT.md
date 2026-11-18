# UI-SWEEP 报告（W2，交接给主控）

**状态：已停止。** tt 2026-11-18 定：所有前端由主控做，worker 不再改 UI。
本报告只交出**已发现的问题**与截图路径；已动过的两个 UI 文件按指示打成了 WIP commit（`WIP UI-SWEEP (handed to main)`），主控可保留、改写或丢弃。

环境：emulator-5556，release 包（mascot 资源已从 `pocket-agent-int` 拷入 worktree，仍被 gitignore）。
截图全部在 `/tmp/bcd/sweep-*.png`（不进 git）。

---

## 1. 已修（WIP commit 内，供主控评审）

| # | 问题 | 位置 | 截图 |
|---|---|---|---|
| **S1** | **设置页少三行**（语音对话 / 快捷句 / 外观）。intent 直开 `--es page settings` 时正常，但**从抽屉齿轮进入时不渲染**——三行的 `value` 参数里写了 `remember { XxxPrefs(ctx) }`，读 SharedPreferences 发生在组合期，复用的页面会跳过。已把读取提到行外（`val callVoice = remember { … }`）。修后抽屉进入 20 行齐全。 | `Settings.kt` 那三行 | 修前 `sweep-light-settings.png` / 修后 `sweep-*` 见下 |
| **S2** | **遮罩孔比气泡大 1–2dp**，用户气泡外多一道没压暗的浅边（像发光）。洞改为向气泡内缩 1px，只可能更小、不会更宽。 | `Motion.kt` `scrimHole()` | `sweep-f3-dim4.png`（FIX3 时） |
| **S3** | 像素脚本缺「边缘外 3dp 必须压暗」取样点（主控要求）。已加 `--rim-dp`，不达标即 FAIL。 | `loop/tools/hole_pixels.py` | — |

---

## 2. 未修，交给主控（有大有小）

| # | 页面 | 现象 | 位置（推测） | 截图 |
|---|---|---|---|---|
| **S4** | 首页 **2× 字号** | 提醒条「Accessibility is off, so I can't use the phone for you yet」与右侧「Set up」**重叠**：「Set up」被压成两行（"Set" / "up"）并盖在正文上 | `Setup.kt:258` `IssueNotice`（Row 里正文 `weight` 与按钮没有最小间距，2× 下按钮被挤） | `sweep-x2-home.png` |
| **S5** | 首页 **2× 字号** | 「语音对话」入口只剩一个电话图标、**没有圆形底**，看起来像压在空白上；`VoiceCallEntry` 的 48dp 圆底在 2× 下被压缩到只剩图标 | `VoiceCallEntry.kt` / `Composer.kt`（`entryAbove` 分支） | `sweep-x2-home.png` |
| **S6** | 首页 | 首次启动后问候行让 `started=true`，**快捷句跑马灯不出现**；`--es skipWelcome true` 的空对话首页只能看到问候，看不到快捷句。需要确认是设计（问候优先）还是缺陷 | `Chat.kt` `home = !ui.started` | `sweep-light-home.png` |
| **S7** | 截图流程 | `--es page settings` 与 `--es step N` 同时存在时，step 会先把流程推进到 M0 Inbox（测试 App），`page` 不生效。**不是 UI 缺陷**，但会让后续自动化截图误导 | `MainActivity.kt:106,151` | `sweep-light-confirm.png` |
| **S8** | 构建 | `:appui:assembleRelease` 命中缓存时**不重新打包资源**（首次装的是旧包，设置页新字符串缺失）。`--rerun-tasks` 才正确。建议主控的截图脚本固定加 `--rerun-tasks`，或至少先比对 APK 时间戳 | `appui/build.gradle.kts`（缓存配置） | — |

---

## 3. 已看过的页面（截图清单）

| 文件 | 内容 | 结论 |
|---|---|---|
| `sweep-light-welcome.png` | 欢迎页（浅） | 正常：灰底、黑按钮、无裁切 |
| `sweep-light-home.png` | 首页（浅，问候） | 见 **S6**（无快捷句） |
| `sweep-light-chat1.png` / `chat4` | 对话页（浅，1 轮 / 任务卡） | 正常 |
| `sweep-light-confirm.png` | step 5 | 到了 M0 Inbox，见 **S7** |
| `sweep-light-drawer.png` | 抽屉（浅） | 正常 |
| `sweep-light-settings.png` / `sweep-light-settings2.png` | 设置（浅，修前） | 见 **S1** |
| `sweep-dark-home.png` / `dark-chat1` / `dark-settings` | 暗色三页 | 正常（液态玻璃、无白底白字） |
| `sweep-en-home.png` / `en-chat1` / `en-settings.png` / `en2-settings.png` | 英文三页 | 正常，无漏翻 |
| `sweep-x2-home.png` / `x2-chat1` / `x2-drawer` | 2× 字号 | 见 **S4**、**S5** |
| `sweep-light-appearance.png` | 外观页（浅） | 正常：预览 + 主题 + 5 主题色 + 3 档头像 |

**未覆盖**（停手时还没抓）：录音条（录音中 / 失败）、语音对话面板五态、设置子页（模型 / 快捷句 / 语音输入 / 语音对话 / 关于）、云端首次说明、英文 2× 组合、首页 1 行 / 3 行、长按菜单四变体。

---

## 4. 交接说明

- WIP commit 里只有 **S1 / S2 / S3** 的改动；S4–S8 未动代码。
- `MuseGateTest` 同步改了 S2 的两条断言（洞内缩 1px），`:appui` 全绿。
- 若要丢弃：`git revert <WIP sha>` 即可，三条改动互不依赖。
