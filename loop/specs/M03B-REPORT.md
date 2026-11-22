# M03b · 静音读原值间歇失败（OriginalUnknown）—— 报告

分支 `wa/m03b-mute`，工作区 `/tmp/pa-m03b`，基于 `a7b4fca`（spec 提交，代码基线 `5fd64be`）。只改 `m0c-lib` 的静音读路径和它的测试；没有碰任何 `@Composable` / `appui/ui/*`。

## 1. 根因：读的一次失败被当成「不知道原值」，而不是通道的一瞬间

先核对「共享 shell 通道串线」这个假设，结论是**不成立**：

- 产品的 shell 是 `M0cService.armOnce` 建的一个 `PairingShellTransport`（`M0cService.kt:1418`），
  `DeviceCare` 通过 `M0cService.instance?.shell()` 拿到它（`DeviceCare.kt:319`）。
- 但 `PairingShellTransport.exec` 每次调用都走 `AdbShell.shell(...)`（`PairingShellTransport.kt:48`），
  而 `AdbShell.shell` **每次新建一个 Socket + TLS 会话**（`AdbShell.kt:343`），只跑一条
  `shell,v2,raw:` 服务就关闭；两个并发 `exec` 之间没有共享的输入流、帧缓冲或 reader。
  proof 命令也在自己的连接上跑（`AdbShell.kt:529`，`28781cf` 修的就是「proof 与命令共用一条流 → 帧串线」，
  现在的结构已经不会再串）。
- 所以「多个调用者的回复串线」不是这次的原因，不需要给 `PairingShellTransport` 加锁；加锁只会降低并发，不改变
  每次调用一条新连接的事实。（辅助通道 `AdbShellTransport` 给 `exec`/`readFile`/`open` 包了一条锁，注释里的
  理由是 helper 会话的单线程契约；但它每次 `exec` 同样是新连接，锁只是串行化调用。）

真正会间歇失败的是一条**单次读**在通道繁忙时的两种结局：

1. adbd 在 VD/helper 启动的瞬间关闭了 service。`runService` 收到 `CLSE` 时按「正常结束」处理
   （`AdbShell.kt:514`），stdout 为空、退出码 -1；`PairingShellTransport.exec` 把空输出换成 `"exit=1"`
   （`PairingShellTransport.kt:50`，没有 `__pa_exit=` 标记）→ `ShellCommands.exitCode` 返回 null →
   `FailKind.Unparsable`。这也正是 spec 里「通道忙」的样子：命令行本身没有问题，只是这一问没被答上来。
2. 连接/握手/读超时抛出，`ShellAudio.exec` 的 `runCatching` 返回 null → `FailKind.NoTransport`。

两者都属于「这一问没得到答案」，而 app 的原模式并没有变。M03 的规则是读失败就**不写**，所以症状是
`OriginalUnknown` + 提示「可能会出声」而不是「静音失败」。修法是在读上补一次有界重试，写路径保持不动。

**没有做的事**：本轮没有真机/模拟器（spec 要求 L0/L1），所以 20:15/20:19 那两次的**具体** `FailKind` 仍未观测；
本次把 kind 写进日志后，下一次出现只看一行 logcat 就能分辨是 Unparsable 还是 NoTransport。
`finish`/`.ifEmpty { "exit=1" }` 把「空回复」映射成 Unparsable（而不是带标记的退出码）这件事也保留了原样：
改它会改变通道的回复形状，是通道级行为变更，本轮没有设备 oracle。

## 2. 改了什么

| 文件 | 改动 |
|---|---|
| `m0c-lib/.../care/Audio.kt` | `ShellAudio.readMode` 拆出 `readModeOnce`；第一次读返回 `Failed(Unparsable)` 或 `Failed(NoTransport)` 时**再问一次**（最多一次，无 sleep），其余（`ExitCode`/`Invalid`）直接返回。`AppMuter.Attempt` 增加 `failure: FailKind?`，读失败与写失败都带 kind；`mute outcome=` 日志行增加 `why=<FailKind>`（成功/非失败为 `why=-`），仍不打印命令输出 |
| `m0c-lib/src/test/.../care/AudioTest.kt` | `FakeAudio` 增加 `truncatedReads`（接下来 N 次读回复丢掉 `__pa_exit=` 标记）；新增 4 个测试（见下） |

重试的边界与安全规则：

- **只重试读**：`ShellAudio.readMode` 是唯一的重试点；`writeMode` 不重试。
- **读失败仍然不写**：`AppMuter.muteNow` 的 `AudioModeRead.Failed -> return Attempt(...)` 保持原样，
  所以「两次都读不到」= `OriginalUnknown` + 0 条 `appops set`。
- **有界**：每条读仍受 transport 自己的 10 s 预算约束，最坏是一问两答的时间，不循环、不 sleep。
- `ExitCode` 不重试：非 0 退出是平台给出的答案（spec 的 `exitCodeFailureIsNotRetriedIntoAWrite` 钉住），
  再问一次只会得到同一个答案；`Invalid` 是我们的输入不合法，重试没有意义。

## 3. 测试

新增（`m0c-lib/src/test/java/dev/pocketagent/m0c/care/AudioTest.kt`）：

| 测试 | 钉住的性质 |
|---|---|
| `transientUnparsableReadIsRetriedOnce` | 第一次读回复无 EXIT 标记 → 自动再读一次并拿到 `allow` → 正常静音；两次读都发生在第一次写之前，总 get=3（首读、重试、回读），set=1；账本记录原值 |
| `aRetriedReadThatAlsoCannotBeReadStillNeverWrites` | 连续两次读失败（截断）→ `OriginalUnknown`、get=2、**set=0**、账本/held 都为空（重试没有绕过「读不到就不写」） |
| `exitCodeFailureIsNotRetriedIntoAWrite` | 读退出非 0 → `OriginalUnknown`，**只问一次**（get=1），**不写**（set=0） |
| `aFailedReadIsLoggedWithItsKindAndNotItsOutput` | 失败日志行含 `why=ExitCode`，且不含命令输出（`appop not found` 不出现） |

定向运行：`:m0c-lib:testDebugUnitTest --tests "dev.pocketagent.m0c.care.AudioTest"` → **30 tests，EXIT=0**。

## 4. 变异（要求的两条）

| 变异 | 结果 |
|---|---|
| ① `ShellAudio.readMode` 去掉重试（只返回第一次结果） | **EXIT=1** — `transientUnparsableReadIsRetriedOnce FAILED`（`expected [Muted] but was [OriginalUnknown]`），`aRetriedReadThatAlsoCannotBeReadStillNeverWrites FAILED`（`expected 2 but was 1`） |
| ② `AppMuter.muteNow` 的 `Failed` 分支不返回，改成把失败当成「未设置」继续写 | **EXIT=1** — `unknownOriginalModeNeverIssuesSet FAILED`（`an unknown prior mode is never written over`），另有 `aReadThePlatformRefusesIsOriginalUnknownNotNoTransport`、`exitCodeFailureIsNotRetriedIntoAWrite`、`aFailedReadIsLoggedWithItsKindAndNotItsOutput`、`aRetriedReadThatAlsoCannotBeReadStillNeverWrites` 全红 |
| 改回后同一命令 | **EXIT=0**（30 tests） |

两次变异都只在工作区临时改、跑完立刻恢复（恢复用的原始文本在 `/tmp/m03b-audio-orig.kt`，最终 diff 里只有本报告的改动）。

## 5. 四模块全量（`heavy.sh M03B` 锁内，`--offline --rerun-tasks`）

| 模块 | 退出码 | 用例数 | failures/errors |
|---|---|---|---|
| `:m0c-core:test` | 0 | 620 | 0 / 0 |
| `:m0c-lib:testDebugUnitTest` | 0 | **201**（M03 时 197，+4 本单） | 0 / 0 |
| `:agent:testDebugUnitTest` | 0 | 921 | 0 / 0 |
| `:appui:testDebugUnitTest` | 0 | 418 | 0 / 0 |
| **合计** | **0** | **2160** | **0 / 0** |

日志 `/tmp/m03b-heavy/full.log` 中 `FAILED` 出现 0 次。

## 6. UI 该接的字段

本项不需要 UI 接线：文案（`agent_mute_failed`，中英）和 `MuteOutcome → TextKey` 的映射在 M03 已接好，
本次只改非 UI 的读/日志。新增的唯一可观察字段是 logcat 的 `why=<FailKind>`，供排障读取，不进聊天文案。

## 7. 没做完 / 不确定

- 20:15/20:19 两次失败的真实 `FailKind` 没有在设备上复现（本项不借模拟器/真机）；下一份带 `why=` 的日志才能定论。
- `PairingShellTransport.exec` 在空回复时用 `"exit=1"`（无标记）顶替，导致「通道关闭」和「命令失败」在看输出时
  都表现为 Unparsable；这是既有行为，本轮只按 Unparsable 重试，没有改通道的回复形状。
- 重试只覆盖一次；如果某次设备上连续两次都被关闭，仍会 `OriginalUnknown`（此时日志的 `why=` 会说明是 Unparsable）。
