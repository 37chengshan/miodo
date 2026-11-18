# SETTEXT-VERIFY 报告 — 写入以后回读确认

> FIX1：IME 兜底整段删除（两个硬伤 + 它本来就是死代码），见文末。

工作目录 `/tmp/pa-stv`（branch `audit/settext-verify`，基于 `t10/integrate` `d66b207`，已含 OWNUI-HITTEST）。只动 `m0c-core`、`m0c-lib`，未碰 UI，未开模拟器。

## 问题（已修复）

`M0cService.setText` 只调 `ACTION_SET_TEXT`，返回 `true` 就算成功。WebView 与自定义 IME 控件会返回 `true` 但内容没变，引擎于是报告「已写入」，接着点发送，发出去的是空的或旧的内容。

## 做法

| 层 | 文件 | 内容 |
|---|---|---|
| 纯逻辑 | `m0c-core/engine/TextLanded.kt`（新） | `compare(expected, readBack) -> Landed / NotLanded`；`normalize()` 只做三件事：去首尾空白、统一行尾、去每行行尾空白。`recordedLength()` 明确只给长度 |
| 设备 | `M0cService.setTextVerified()` | `ACTION_SET_TEXT` → `refresh()` 后回读 → 用 `TextLanded` 判定 → 不一致就返回 `landed=false`（无兜底，见 FIX1） |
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

## FIX1：删掉 IME 兜底（两处硬伤 + 它根本跑不到）

### 1【bug】选区 Bundle 写错，会把输入框写乱

`ACTION_ARGUMENT_SELECTION_START_INT` / `END_INT` 本身就是 **String key**，值要用 `putInt(key, 0)` / `putInt(key, end)`。我写成了 `putIntArray`，`performAction` 会忽略它——选区没设上，`commitText` 就接在光标后面，旧内容 + 新内容，把用户的输入框写乱。虽然之后仍判 `NotLanded`、不会发送，但框里已经留下垃圾。

**根因是我自己的误判**：当时 `commitText(text, 1)` 报 "No value passed for parameter 'p2'"（其实是三参数 `commitText(CharSequence, int, TextAttribute?)`），我把错误归到了相邻的 `putInt` 并改成 `putIntArray`。查证：`putInt(String, int)` 存在，声明在 **`BaseBundle`** 上（`Bundle` 继承），所以只 `javap Bundle` 看不到——这是我当初没查清就问错方向。代码里那句错注释也已删除。

### 2【死代码】`getInputMethod()` 永远是 null

它只有在服务配置声明 `flagInputMethodEditor` 时才非 null。实际配置（`accessibility_service_config.xml:5`）是：

```
android:accessibilityFlags="flagDefault|flagRetrieveInteractiveWindows|flagReportViewIds"
```

没有该 flag，所以那段兜底**从来没有执行过**。

### 决定：删掉兜底，只保留回读

按建议选「删掉」。理由：

- 加 `flagInputMethodEditor` 会让服务收到一批输入法相关回调（`onComputeInsets`/`onStartInput`/`onFinishInput`/`onUpdateSelection` 等），对当前的观测与注入路径没有用处，却扩大了需要验证的面；e2e 与 Android 15+ 的注入行为也要重新评估。
- 保留下来的能力是「写完回读校验」，失败就 `text_not_landed` 交给用户自己填——这是诚实的失败，而不是一条跑不到的第二路径。
- 真遇到 WebView 写不进去再加，那时也应当在真机上验证过 `commitText` 的行为再引入。

删掉的连带改动：`TextWrite.retried` 字段、recorder 的 `retried` 字段、evidence 里的 `retried=…`，以及 `commitThroughInputConnection()` 整个函数。

### 保留的验证

- `:m0c-core` 162 个测试全绿（`TextLandedTest` 9 个 + `NotLandedWriteTest` 2 个不变，只同步了 evidence 字符串）。
- `:m0c-lib:compileDebugKotlin`、`:appui:assembleDebug` 通过。
- 变异 M1（比较恒真）/ M2（normalize 恒等）仍各自变红——兜底删掉不影响它们，因为判据本来就在 `TextLanded`。
