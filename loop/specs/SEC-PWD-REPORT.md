# SEC-PWD 报告 — 密码与验证码输入框：拒绝写入 + 观测脱敏

> FIX1 的三处收紧已落实，见文末；顺手删掉了词表里的笔误「口水码」。FIX2（`sensitiveField` 不被 role 削弱）见最后一段。

工作目录 `/tmp/pa-sec`（branch `audit/sec-pwd`，基于 `t10/integrate` `ce6273b`）。只动 `m0c-core`、`m0c-lib`；未碰 `agent` 生产代码、未碰 UI、未开模拟器。

## 问题（已修复）

| # | 缺口 | 现状 |
|---|---|---|
| 1 | 观测层把密码框明文存进 `Element.value`，会进 observation、日志、模型输入 | 现在 `value = null`，并带 `sensitiveField = true` |
| 2 | `SensitivityRules.classify` 对 `SetText` 返回 `NONE`，引擎不做任何敏感判断 | 新增 `SENSITIVE_FIELD`，在 `submit()` 里直接 `reject`，**不产生审批** |
| 3 | `DispatchGate` 只做 `resolveNode`，没有任何密码判断 | 新增闸门级拒绝（最后一道，审批也绕不过） |
| 4 | 没有验证码识别 | 纯函数 `CredentialFields`，中英文 + autofillHints + inputType |

## 改动

| 文件 | 改动 |
|---|---|
| `contracts/Observation.kt` | `Element` 新增 `sensitiveField`（不是建议位，带两条不变式：value 必为 null、引擎拒绝写入） |
| `engine/CredentialFields.kt`（新） | 纯函数：`isPassword()` / `isOtp()` / `isCredentialField()`。中文 hint、英文 hint（分隔符与大小写不敏感）、resource-id、`autofillHints`（`oneTimeCode` / `smsOTPCode`）、`inputType` variation |
| `engine/SensitivityRules.kt` | 新增 `SENSITIVE_FIELD`；`classify()` 对 `SetText` 先判凭据字段；新增 `isCredentialTarget()`（OR 后端标志与本地规则） |
| `engine/ApprovalEngine.kt` | `submit()` 遇 `SENSITIVE_FIELD` → `reject("sensitive_field")`，无审批分支；未审批路径的 commit 复检也把"半路变成密码框"变成 `NOT_DISPATCHED/sensitive_field` |
| `engine/DispatchGate.kt` | `dispatch()` 开头 `credentialRefusal()`：即使有合法 approval 也拒绝，并记 journal |
| `m0c-lib/M0cService.kt` | 认字段在**读取文本之前**；凭据字段 `value=null`、label 只留 hint、`sensitiveField=true`；`aggregateChildText()` 跳过密码子节点（否则密码会从父节点 label 漏出） |

`AccessibilityNodeInfo` 不暴露 `autofillHints`（那是 `View` 的），所以 Android 端传的是它拿得到的三个信号：`isPassword`、hint、viewId、inputType。规则仍接受 `autofillHints`，供有该能力的后端使用。

## 验收

`./gradlew :m0c-core:test`（含 26 条既有 scenario oracle）、`:m0c-lib:compileDebugKotlin`、`:appui:assembleDebug`、`:agent:compileDebugKotlin` 全部成功。

### 新增测试（13 个）

| 文件 | 覆盖 |
|---|---|
| `CredentialFieldsTest`（5） | 密码框（flag / inputType / 中文 hint）、OTP（autofillHints `oneTimeCode`+`smsOTPCode`）、OTP（中文 hint「验证码」）、**普通框不受影响**（含 "Zip code" 负例）、分隔符/大小写 |
| `SensitiveElementMaskingTest`（4） | 观测投影：密码框无 value、OTP 无 value、普通框保留 value、仅靠 inputType 识别的 OTP 也脱敏 |
| `SensitiveFieldGateTest`（4） | 端到端：密码框 SetText → `REJECTED/sensitive_field`、**0 次 dispatch、0 次 prepare、0 次审批**、journal 里没有原文；审批绕不过；普通框仍可写；半路变密码框被拦 |
| `DispatchGateCredentialTest`（2） | 直接打闸门（绕过引擎早判），证明它自己也会拒绝；普通框仍放行 |

### 变异表（7 条，每条实测变红后还原）

| 变异 | 变红的测试 |
|---|---|
| M1 去掉引擎的 `SENSITIVE_FIELD` 早判 | `setTextIntoAPasswordFieldIsRejectedWithoutDispatching` |
| M2 去掉闸门的 `credentialRefusal` | `theGateRefusesCredentialFieldsOnItsOwn` |
| M3 `classify()` 忽略凭据字段 | `aFieldThatBecomesACredentialAtCommitIsCancelled` |
| M4 删掉中文词「验证码」 | `anOtpBoxWithAChineseHintIsACredentialField` |
| M5 忽略 `autofillHints` | `anOtpBoxRecognizedByItsAutofillHintIsACredentialField` |
| M6 投影保留 value | `aPasswordFieldCarriesNoText`、`anOtpFieldCarriesNoText`、`anOtpRecognizedOnlyByItsInputTypeStillLosesItsText` |
| M7 不设 `sensitiveField` | 同上三条 |

M2 起初存活——因为引擎在闸门之前就拒绝了，`submit()` 永远走不到那道检查。为此新增 `DispatchGateCredentialTest` **直接调用闸门**（同模块 `internal` 可见），让这层防御性代码也有测试护着，而不是一段没人走、删掉也没人发现的分支。

## 有意为之 / 未做

- **拒绝，不给审批**：用户想填密码就自己填。`SENSITIVE_FIELD` 在 `submit()` 里直接 `reject`，没有任何「审批通过就放行」的分支。
- **宁可多判**：规则是 OR，任一信号命中即视为凭据字段。误判的代价是 agent 不在那里打字（用户自己打），漏判的代价是明文进了模型。
- 银行/钱包 App 黑名单、粘贴兜底：spec 明确列为「不做」。
- `m0c-lib` 的节点读取本身无法在 JVM 跑（要 `AccessibilityService`），所以观测层测试固定的是它与 `M0cService` 相同的投影，而不是节点 API 本身；真机验证仍待有设备时做。

## FIX1：三处收紧

| # | 问题 | 改法 | 变红的测试 |
|---|---|---|---|
| 1 | 【误伤】`isCredentialTarget` 把 `element.label` 当 hint 匹配词表。编辑框的 `label` 就是它的**内容**——草稿里写了 "please send the verification email"，之后往这个普通聊天框写字就会被拒；M0 Inbox 的 e2e 也受影响 | 闸门只认后端分类：`element.sensitiveField \|\| element.sensitive`。词表匹配只在后端用真实 hint / viewId / inputType 做一次 | `anOrdinaryFieldWhoseTextMentionsACodeIsStillWritable`（内容含 "verification" 和「验证码」两种）、`theGateRefusesCredentialFieldsOnItsOwn`（`sensitiveField=true` 仍拒） |
| 2 | 【子串误伤】squash 后 `otp` 命中 `footprint`/`hotpot`、`pwd` 命中任意含 pwd 的长串 | ≤4 字母短词（`otp`/`totp`/`smsotp`/`2fa`/`mfa`/`pwd`）改为整 token 比较：先按非字母数字切分，再按 camelCase 边界拆。长词与中文保持子串匹配 | `aShortWordMustBeItsOwnToken`、`theTokenSplitterSeesCamelCaseAndSeparators` |
| 3 | 【泄漏】`aggregateChildText` 只跳过 `child.isPassword`，OTP 子节点的数字仍会被拼进父容器 label | 抽出 `M0cService.isCredentialNode()`，元素投影与父节点聚合**共用**同一个判断（flag + hint + viewId + inputType） | `anOtpChildNeverReachesTheParentLabel` |
| — | 词表笔误 | 删除「口水码」 | — |

新增变异（3 条，各变红后还原）：

| 变异 | 变红的测试 |
|---|---|
| M8 闸门重新把 `label` 当 hint 匹配 | `anOrdinaryFieldWhoseTextMentionsACodeIsStillWritable` |
| M9 短词退回子串匹配 | `aShortWordMustBeItsOwnToken` |
| M10 父节点聚合只认 `isPassword` | `anOtpChildNeverReachesTheParentLabel` |

两点如实记录：
- M8 第一次**存活**，因为测试夹具把内容放在 `value`，而真实投影里编辑框的 `label` 才是内容（`actualText ?: hint`）。夹具改成与 `M0cService` 相同的形状后 M8 才变红——这说明测试此前没有复现真实数据形状，是夹具的缺陷，不是代码的。
- M10 第一版写成把期望改成 `assertTrue`，那只是改断言不是变异，不会红；改成 `assertFalse`（真正模拟"只认 flag"的后果）后才变红。

## FIX2：`sensitiveField` 必须先于 role 判断

`isCredentialTarget` 原先先判 `role != EDIT_TEXT → return false`，再判 `sensitiveField`。WebView 输入框或自定义控件可能被识别成 BUTTON/OTHER，那一行会让后端的显式判定白白失效。

改成：

```kotlin
if (element.sensitiveField) return true                    // 显式判定，任何 role 都算
if (element.role != ElementRole.EDIT_TEXT) return false    // 只有弱信号才要求是编辑框
return element.sensitive
```

`sensitive`（裸密码 flag）是弱信号，保留 EDIT_TEXT 前提是合理的；`sensitiveField` 是后端看过真实 hint/viewId/inputType 后给出的结论，不该被 role 猜测推翻。

| 测试 | 断言 |
|---|---|
| `aCredentialFieldIsRefusedEvenWhenItsRoleIsNotAnEditor` | `sensitiveField=true` 且 role 为 BUTTON / OTHER / TEXT 三种情况下，SetText 都得到 `sensitive_field` 且 0 次物理注入 |

变异 M11（把 role 判断调回前面）→ 该测试变红，已还原。

（另记一次自己的错：这条测试第一版把 message 写在第一个参数位，JUnit 的签名是 `(expected, actual, message)`，于是打印出 "expected: <sensitive_field must be refused…>" 的假失败。已改。）
