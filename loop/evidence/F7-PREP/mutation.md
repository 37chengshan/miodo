# F7-PREP 变异验证记录

每条：撤掉对应修复 → 跑指定测试 → 记录变红的测试 → 恢复。命令统一
`ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew <target> --tests <class> -Pmiodo.unseeded`。

## TIME01（产品代码，只在一处：F3 adapter 的失败尝试计数）

| # | 撤回的修复 | 变异点 | 变红的测试 |
|---|---|---|---|
| 1 | 失败调用也记录 HTTP 尝试次数 | `attemptsOf` 的 `LlmError.Http -> e.attempts` 改成 `0` | `Time01SseBytesTest`: a5xxIsAServerErrorWithOneHttpAttempt |
| 2 | keepalive 不算首字 | `onText` 里 `mark()` 提到 `if (piece.isEmpty()) return` 之前 | `MikaChatModelTimingTest`: keepaliveAndEmptyPiecesDoNotStartTheClock |
| 3 | 连接超时可重试 | `RetryPolicy.transient` 的 `ModelError.Network -> false` | `Time01FaultMatrixTest`: aConnectTimeoutIsRetriedAndTheOwnerSeesTheRetry / aTimeoutThatKeepsHappeningEndsAsAModelFailureNotASilentPass / everyNamedConditionHasATransientVerdictThatMatchesTheMatrix（3 红） |
| 4 | 断流可重试、半截字不入历史 | `RetryPolicy.transient` 的 `ModelError.StreamCut -> false` | `Time01FaultMatrixTest`: aCutStreamIsRetriedAndThePartialTextNeverArrives / aCutStreamThatNeverRecoversIsAFailureNotAnAnswer / everyNamedConditionHasATransientVerdictThatMatchesTheMatrix（3 红） |

## 发现的真 bug（不是测试问题）

**#1**：`MikaChatModel.record` 在失败路径上永远写 `httpAttempts: 0`，因为只有成功的 `WireTurn` 带尝试次数。
真实后果是证据缺失而非行为错误：一个重试过两次才放弃的 5xx，在 `model-trace.jsonl` 里看起来像"一次请求都没发出去"，
"服务商挂了"和"我们根本没连上"分不开。修法是 `attemptsOf(LlmError)`：`LlmError.Http` 用它自己带的 `attempts`，
其余失败种类（超时、断流、TLS）传输层没有报告次数，按 1（至少发出过一次）记——不编造它没测到的数字。

## 关于 run-case.sh

`run-case.sh` 的判定逻辑用 `loop/f7/run-case.test.sh` 覆盖（18 条，含 PASS/FAIL/BLOCKED 的每条分支和参数契约），
不靠撤代码做变异：它是 shell，且每条分支的输入（采集到/缺失/终态）可以直接构造。见该脚本。

## 一次操作失误的记录

第 4 条变异撤销前，后台已经在跑全量 `:agent:testDebugUnitTest`，于是那轮把变异代码一起编译进去，
出现 10 个 `initializationError`/Mika 测试失败——那是**变异**造成的，不是本次改动。恢复后重跑全绿，见 `commands.log`。
教训写在这里而不是抹掉：变异期间不要有后台全量测试在跑。

## run-case.test.sh 发现的第二个 bug

假 serial（`no-such-device-xyz`）那一项跑了 2 分半才失败：脚本把传入的 serial 当成已连接，之后每个 `adb -s` 调用
各自等 adb 自己的连接超时。一个写错的 serial 因此看起来像"一台很慢的手机"，而不是"没连上"。

修法：选完 serial 立刻 `adb get-state`，不是 `device` 就以 **3**（NO-DEVICE）退出。修完后同一条命令 0.04 秒结束。

这条不是靠撤代码做变异，而是测试自己跑出来的——所以测试留在了仓库里。
