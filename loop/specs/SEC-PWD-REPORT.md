# SEC-PWD 报告 — 密码与验证码输入框：拒绝写入 + 观测脱敏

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
