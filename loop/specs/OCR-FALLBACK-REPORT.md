# VD-PROD-A — 树描述不了的页面，从画面读

分支 `vd/ocr-fallback`，基线 `3dc4c2d`，已合 `t10/integrate` 的 `8a21aa5` 与 `0c0ce65`（saved routes / routines）。

## 合并说明（8a21aa5）

进 `DisplayAgentLoop` 的两套机制和新代码共存，冲突都是「两边各加了东西」，不是语义打架：

| 冲突文件 | 怎么解的 |
|---|---|
| `ModelDisplayPlanner.kt` | 保留 B 的 `knowledge` 参数 **和** 我的 `TextScreenPlanner`；`nextFromText` 同样把 `knowledge` 传进 system prompt |
| `ModelPrompts.kt` | 保留 `displayLoopTextScreen`（我的）与 `plannerSystem(language, knowledge, memory)`（B 的） |
| `DisplayRun.kt` | 三个参数并存：`textFallback`（我）、`deviceGate`（W1d）、`waitForOwner`（W2a） |
| `EngineSession.kt` | `replayPlan` 优先于 B 的 `plannerInput`（replay 不该问模型要路由）；`textFallbackFor` 与 B 的 `modelDisplayPlanner(pkg)` 都在 |
| `ModelDisplayPlannerTest.kt` | 工具表合并：`tap_text` + B 的 `scroll_to`/`wait_until` |
| `LeaseVirtualDisplayDeviceTest.kt` | FakeTransport 同时答 `stat`（我的文件轮询）和 `am start`/`dumpsys`（W1c 的启动校验） |
| `strings.xml` / `values-en` / `NOTICE` | 两侧条目全保留，无重复 key |

第二次合并（`0c0ce65`，saved routes / 记录回放 / stale ledger）无冲突：它没碰观察层，进的是 `m0c-core/routines`、`m0c-lib/routines`、`selfcheck` 这些新目录，以及 `AgentTypes`/`EngineSession` 的 plan 结构（自动合并）。

语义上最需要想清楚的是 **STRANDED**：B 的 W2a 让 run 可以「等人」，而我的规则是「无树页面不参与 STRANDED 判定」。两者方向一致——等人和无树页都不该被当成卡死；B 的 `PausableClock` 把等人的时间排除出预算，我的改动把无树页的重复读排除出 identical 计数，互不覆盖。树视图的 STRANDED 语义原样保留。

## 做了什么

Android 14 会给某些页面打上 `accessibilityDataSensitive`：它们的 window 不向「不是无障碍工具」的服务交出根节点。这时树不是「空」，而是**不存在**——`vd-observe ... capture=wNNN=no_root`。在拿到这件事之前，loop 的答案是「我读不了 xxx 的屏幕」，而用户明明看得见页面。

声明自己是无障碍工具能解决，但那会让这个 App 变成全机的屏幕阅读器，用户没有要求这个。所以走画面。这是 Mika 的路子（`wangzan101/Mika`，Apache-2.0，commit `6408516c`），也是 tt 定的。

分四块：

1. **移植 Mika 的判断规则**（`agent/.../display/ocr/`）：哪些识别行可信、阅读顺序、树到底描述了多少屏（`adequate`/`partial`/`unusable`）、一行文字如何挂到树上某个控件。阈值原样保留——那是 Mika 测出来的。坐标改成像素，因为 `TapAt` 手势吃像素，转两次就多两处 round 出错。
2. **设备端识别**（`m0c-lib/.../ScreenOcr.kt`）：ML Kit，**bundled 模型**（不是 Play services 那套），因为这些手机不保证有 Play services；Mika 出于同样理由做了同样选择。识别器失败抛异常，「画面没有字」返回空列表——两者答案不同。
3. **循环接缝**：树给不出视图时，loop 去问画面。`TextScreenPlanner` 是**新接口**而不是改签名，所以每个既有 planner（含所有测试与回放）仍是合法的一参 lambda；planner 读不了文字时就没有 fallback，行为与以前完全一致。
4. **帧的契约**（`FrameSample`）：字节、尺寸，以及**能不能外发**。用户的例外（支付/密码/系统认证页、blocklist 包、敏感字段、平色帧）在一处判定，因为重新推导的判断会漂移，代价是把支付页发给模型。这同时是 W1e（视觉定位）要接的口。

三件刻意不做的事：

- 不把结果叫树。视图没有节点也没有 ref，所以没有任何东西能被 ref 点，模型也不能声称自己「语义点击」了画面上的一个词。
- 不自造坐标。`TapText` 只给**行号**，点来自那一行自己的 bounds；不存在的行号返回 `InvalidRef`，不会点到别处。
- 不重试读不了的屏。抓到一整帧一个颜色就是 FLAG_SECURE，交回 `PROTECTED_SCREEN`——用户来做，并带一句说明为什么，因为只说「读不了」会让人重试一个不可能成功的事。

## 设备验证（5560，Android 14，`emulator-5560`）

只用 replayPlanner，没有模型、没有 key。证据见 `a-ocr-fallback.txt` 与 `shots/a-ocr-noroot-*.png`。

| 观察 | 证据 |
|---|---|
| 树读不到这一页 | `vd-observe display=19 ... 19:[w469=-/1] capture=w469=no_root` |
| 画面抓到了 | `frame-ok ... bytes=119349`（空白帧 4.4 KB；门槛 8 KB） |
| 设备上认出 15 行 | `ocr-fallback outcome=readable lines=15 quality=adequate lines=个 \| Internet \| T-Mobile \| 3G \| Wi-Fi \| AndroidWifi \| Connected \| …` |
| 三次复现 | 07:45:47 / 07:46:00 / 07:46:19 |
| 截图就是那一页 | `shots/a-ocr-noroot-page.png`（1080x2400，119304 B） |

## 这一轮在真机上挖出来的四个缺陷（都已修）

任务只要 OCR，但 OCR 依赖截图，而截图一直是坏的——没人真机验过。

1. **helper 的 stdout 在启动后就废了**。启动时打的 `OK` 送到了，之后什么都不送——心跳不送，`FRAME` 不送——而 PNG 每次都写出来了。旧代码等的正是那行 `FRAME`，所以**App 里所有 step 截图都是坏的**。改成等文件：先删旧图、下命令、等文件不再增长、≥8 KB、结尾有 PNG 的 IEND。写被拒也不再放弃等待——helper 的 stdin 窗口在它忙着上一条命令时会满，而帧照样会出现（实测晚了 37 秒）。
2. **PNG 在「读 stdin 的循环」里压缩**，所以写一帧的时候下一条命令被拒（`write refused: 0x45545257`）。压缩挪到 frame 线程。
3. **位图在锁外被读**，而 ImageReader 在锁内回收它。
4. **平色判定采样 96 个点**（8x12 栅格）。白色设置页只撞到背景和分隔线，于是可读的页面被当成 FLAG_SECURE 拒了。改成 2400 个点、丢低位（渐变不算细节）、需要超过两种颜色。

另有一处 loop 语义修正：STRANDED（「屏幕没变化」）只对**树视图**成立。无树页的画面天然每次都一样，把它算进去会把一个只是在等模型回话的 run 判成卡死（5560 上实测：Wi-Fi 页两次 OCR 之后被判 STRANDED）。现在这种页面不参与该判定，真正的死循环由 turn 预算兜住。

## 验证

- 四模块 `--rerun-tasks`：**1156 tests，0 failures**（agent 566 / appui 313 / m0c-core 218 / m0c-lib 59），真实 `exit=0`。
- 变异：**8/8 被抓住**——点击点取行中心、缺行阈值、敏感字段拒发、blocklist 拒发、编造行号被拒、精确行优先于包含行、text 视图不参与 STRANDED、低置信度噪声过滤。
- appui 之前 `--offline` 缺 `androidx.appcompat:1.6.1` 的 metadata（`main` 上同样失败），联网拉过一次依赖后离线也通。

## 没做完 / 不确定

- **`tapText` 的点击闭环没有在设备上跑到最后**。截图、识别、行列表、行号→坐标的映射都有测试覆盖，replay 也实现了 `TextScreenPlanner`；但 5560 在那一轮里每次都在第三步之前把 run 结束了（`STRANDED`，上面第 5 条），修好之后设备变慢到 adb 读日志都要几分钟，没能再跑一轮拿到 `gesture-enqueue` 落在 `AndroidWifi` 行中心的证据。这是**未验证**，不是已验证失败。
- 首次截图可能是空白帧（4.4 KB）：显示刚建好还没画。现在被 8 KB 门槛挡掉并重试，但「等多久算画好了」只有一个下限，没有真正的首帧信号。
- ML Kit bundled 模型让 APK 大了不少（text-recognition + text-recognition-chinese）。这是有意的取舍，若在意体积可以改成按需下载，但那会引入第一次使用时的网络依赖。
