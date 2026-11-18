# SETTEXT-VERIFY 报告 — 写入以后回读确认

工作目录 `/tmp/pa-stv`（branch `audit/settext-verify`，基于 `t10/integrate` `d66b207`，已含 OWNUI-HITTEST）。只动 `m0c-core`、`m0c-lib`，未碰 UI，未开模拟器。

## 问题（已修复）

`M0cService.setText` 只调 `ACTION_SET_TEXT`，返回 `true` 就算成功。WebView 与自定义 IME 控件会返回 `true` 但内容没变，引擎于是报告「已写入」，接着点发送，发出去的是空的或旧的内容。

## 做法

| 层 | 文件 | 内容 |
|---|---|---|
| 纯逻辑 | `m0c-core/engine/TextLanded.kt`（新） | `compare(expected, readBack) -> Landed / NotLanded`；`normalize()` 只做三件事：去首尾空白、统一行尾、去每行行尾空白。`recordedLength()` 明确只给长度 |
| 设备 | `M0cService.setTextVerified()` | `ACTION_SET_TEXT` → 回读判定 → 不一致且 API ≥ 33 时走 `AccessibilityInputConnection.commitText`（先全选）→ 再回读 → 仍是 `NotLanded` 就返回 `landed=false` |
| 注入 | `DeviceBackends` 的 `TextPreparation` 分支 | 用 `setTextVerified`；只在 `landed` 时才 `recordPhysicalEvent` 并报 `COMPLETED`；否则 `NOT_DISPATCHED/text_not_landed`，evidence 里带 `landed=false retried=… len=…` |
| 记录 | 同上 | recorder 只记 `accepted` / `landed` / `retried` / `readLength`，**不记文本** |

### 规范化为什么只有这三条

只吸收输入法合法引入的差异：首尾空白、行尾空白、`\r\n`。大小写、内部空格、标点都是用户的内容——自动纠错改了一个字就说明这条消息不是被批准的那条，必须判 `NotLanded`。这条取舍写进了 `TextLanded` 的注释和测试（`aChangedCharacterDidNotLand`）。

### 凭证框

不涉及：`sensitiveField` 在 `ApprovalEngine.submit()` 更早处就被 `reject("sensitive_field")` 拦下，走不到 `setText`，因此回读也不可能读到密码或验证码。

## 验收

`./gradlew :m0c-core:test`（162 个，含 26 条 scenario oracle）、`:m0c-lib:compileDebugKotlin`、`:appui:assembleDebug` 全部成功。

### 新增测试（11 个）

| 文件 | 覆盖 |
|---|---|
| `TextLandedTest`（9） | 完全一致；只差首尾空白；**IME 补了一个空格**；行尾统一（`\r\n`/`\r`/行尾空格）；**读回为空**；**读回是旧内容**；改了一个字符/大小写/内部空格不通过；`recordedLength` 只给长度；布尔捷径与 Verdict 一致 |
| `NotLandedWriteTest`（2） | 端到端：`text_not_landed` 原样到达引擎、不报 COMPLETED/DISPATCHED/UNKNOWN、0 次物理注入、journal 记下原因；且**写失败后引擎不会自己继续**（只有一个 actionId，状态 NEEDS_OWNER/HANDOFF） |

### 变异表（2 条，各变红后还原）

| 变异 | 变红的测试 |
|---|---|
| M1 比较改成 always-true | `anEmptyReadBackDidNotLand`、`theOldContentDidNotLand`、`aChangedCharacterDidNotLand`、`theBooleanShortcutAgreesWithTheVerdict` |
| M2 `normalize` 变成恒等（不吸空白） | `surroundingWhitespaceDoesNotCount`、`anImeAddingATrailingSpaceStillLanded`、`theBooleanShortcutAgreesWithTheVerdict` |

### 实现期踩到的两个 API 细节（记录备查）

1. `AccessibilityService.getInputMethod()?.currentInputConnection` 返回的是 **`InputMethod.AccessibilityInputConnection`**，不是 `android.view.inputmethod.InputConnection`——这是 API 33 给无障碍服务单独开的接口。
2. 它的 `commitText` 是 **三参数**版本：`commitText(CharSequence, int newCursorPosition, TextAttribute?)`，第三个传 `null`。两参数版本不存在（`javap` 查过 android-36/android-37 的 `android.jar`）。
3. `ACTION_SET_SELECTION` 的参数在 API 34 的 `Bundle.putInt` 上不可用（要求 index 参数），改用 `putIntArray` 传单元素数组。

## 未做

- 粘贴兜底：会冲掉用户剪贴板，spec 明确排除。
- 真机验证：`ACTION_SET_TEXT` 在 WebView 上的失败率、`AccessibilityInputConnection` 在真实输入法上的行为都要设备；JVM 侧只证明判定逻辑与「失败→不报成功→不继续」的链路。
