# M03 · 静音：观测、校验、恢复 + 人话文案 —— 报告

分支 `wa/m03-mute`，基于 `5bfd51d`。只做 M03（非 UI），没有碰任何 `@Composable` / `appui/ui/*`。

## 1. 改了什么

| 文件 | 改动 |
|---|---|
| `m0c-lib/.../care/Audio.kt` | `FailKind` / `AudioModeRead` / `AudioWrite` / `MuteOutcome` 五个类型；`ShellAudio` 重写为 `readMode(pkg,user)` / `writeMode(pkg,user,mode)` / `writeVerified(...)`；`AppMuter` 改成「读原模式 → 记账 → 写 → 回读」四步并只上报 `MuteOutcome`；`MuteRecovery` 的恢复也走回读校验 |
| `m0c-lib/.../care/DeviceCare.kt` | `forRun(onMuteFailed)` → `forRun(onMuteOutcome: (MuteOutcome, String) -> Unit)`；muter 的 `log` 接到 logcat `M0C`（`mute outcome=… pkg=… exit=…`） |
| `agent/.../EngineSession.kt` | 文案由 `MuteCopy.key(outcome)` 决定：只有失败类才说一句；主屏同包的跳过不再说话 |
| `agent/.../MuteCopy.kt`（新） | `MuteOutcome → TextKey?`：`Muted`/`SkippedOwnerUsing` → null，四种失败 → `TextKey.MuteFailed` |
| `agent/.../Texts.kt` | `TextKey.MuteFailed` 的文档换成新文案语义；新增 `TextKey.resourceName()`（一条命名规则，两处测试共用） |
| `agent/.../FixedTexts.kt` | 测试用的固定英文换成 `Couldn't mute … — it may make sound.` |
| `agent/src/main/res/values/strings.xml` | `agent_mute_failed` → `暂时没法把「%1$s」静音，它可能会出声` |
| `agent/src/main/res/values-en/strings.xml` | `agent_mute_failed` → `Couldn't mute %1$s — it may make sound.` |
| `agent/src/test/.../NoHardCodedCopyTest.kt` | 改用共享的 `TextKey.resourceName()`（删掉本地重复实现） |

### 行为（与 spec 逐条对照）

1. `ShellAudio.readMode(pkg, user): AudioModeRead`，三种答案：`Explicit(mode)` / `Unset` / `Failed(kind)`，
   `FailKind = NoTransport | ExitCode | Unparsable | Invalid`。命令形态不变：`appops get --user N <pkg> PLAY_AUDIO`。
2. AppMuter：①读原模式 → 失败则**不 set**（`NoTransport`/`OriginalUnknown`）；读成功先 `ledger.put` 再写；
   ②`set` 后回读，回读不是写入的那个 muted 模式 → `Unverified`；回读若**成功**且仍不是 deny，账本条目删除
   （app 没被静音，留着只会在将来覆盖别人刚设的模式）；回读**无法进行**时保留账本（app 可能已经静音，
   下次启动必须能还回去）；③恢复写回原模式**并回读**，失败保留账本（`MuteRecovery` 进程重启后重试）；
   ④主人屏同包 → `SkippedOwnerUsing`，不写、不提示。全局媒体音量不动（没有任何音量代码）。
3. 文案：失败类统一主文案，`Muted` 与 `SkippedOwnerUsing` 不出提示。原来生成「我没能把它静音（设置）…」
   的是 `EngineSession` 的 `onMuteFailed → say(TextKey.MuteFailed, appLabel)`，已换成 `MuteCopy` +
   `TextKey.MuteFailed`（`say(...)` 是非 Compose 的行），中文串按 spec 原句。
4. 日志/journal：每次尝试一行 `mute outcome=<枚举名> pkg=<key> exit=<退出码|->`，不记屏幕内容。

### 一处与 spec 字面不一致，需要主控确认

spec 写「**回读不是 ignore → Unverified**」。本仓库与上游 Mika（`ShellService.kt:1306`）写入的都是
`deny` 不是 `ignore`：header 记录的理由是 `ignore` 只压低声音、app 仍持音频焦点会抢走主人正在听的音源。
若按字面「回读必须是 ignore」，那么写 `deny` 之后永远 Unverified，全部静音都会报失败——与 oracle 里
`twoProfilesRestoreTheirOwnModes` 等「静音成功」的前提矛盾。因此实现为「**回读必须等于我们写下的那个
模式**」（常量 `AppMuter.MUTE_MODE = "deny"`），`zeroExitWithUnchangedAppOpIsUnverified` 断言的是
「退出 0 但 op 没变（仍 allow）→ Unverified」，两种情况都覆盖。若主控确实要把写入模式改成 `ignore`，
改一行常量 + 回读期望即可，测试不用动。

## 2. 测试

新增/改名（`m0c-lib/src/test/java/dev/pocketagent/m0c/care/AudioTest.kt`）：

| 测试（oracle 名） | 钉住的性质 |
|---|---|
| `zeroExitWithUnchangedAppOpIsUnverified` | 伪造「退出 0 但 op 不动」的平台（`ignoreWrites`）→ Unverified、不留账本、不进 held |
| `unknownOriginalModeNeverIssuesSet` | 无通道读不到原模式 → `NoTransport`，**一条 set 命令都没发** |
| `aReadThePlatformRefusesIsOriginalUnknownNotNoTransport` | 通道在、read 退出非 0 → `OriginalUnknown`（与无通道分开） |
| `twoProfilesRestoreTheirOwnModes` | user 0 与 user 10 同包各自静音，写回各自原模式（`allow` / `ignore`），并用 `--user 0` / `--user 10` 各自写入 |
| `ledgerSurvivesRestartAndRestores` | 进程里 muter 静音后「进程死掉」，新 `MuteRecovery` 从同一个文件恢复并回读校验 |
| `ownerUsingSamePackageIsSkippedSilently` | 主人屏同包 → `SkippedOwnerUsing`，不 set、不提示、账本空 |
| `aWriteWhoseReadBackCannotBeMadeKeepsItsRecord` | 写完通道断 → Unverified 但账本保留、进 held（下次启动能还） |
| `aRestoreThatReadsBackAsUnsetStillCounts` | `allow` 回读成 unset（真机已知行为）仍算恢复成功 |
| `everyAttemptIsLoggedWithItsOutcomeAndExitCode` | 每次尝试一行、含 outcome 与 exit；已静音的第二次打开不再记录 |

另有 `agent/src/test/.../MuteTextsTest.kt`：

| 测试 | 钉住的性质 |
|---|---|
| `everyFailureOutcomeHasChineseAndEnglish` | 除 `Muted`/`SkippedOwnerUsing` 外每个 outcome 都有文案 key，且 `values`/`values-en` 都存在、都带 `%1$s`；两个静默 outcome 没有 key |
| `theFailureSentenceSaysWhatMayHappenAndNeverHowItIsDone` | 中英文原句（含「可能会出声」/ "may make sound"），且不出现 `PLAY_AUDIO`/`appops` 这类机制词 |

### 退出码

| 运行 | 退出码 |
|---|---|
| `:m0c-lib:testDebugUnitTest --tests "*AudioTest*"`（26 tests） | 0 |
| `:agent:testDebugUnitTest --tests "*MuteTextsTest*" --tests "*NoHardCodedCopyTest*"`（2 + 2） | 0 |
| 四模块全量（`bash loop/tools/heavy.sh M03 …`，`--rerun-tasks`） | **0**（agent 860 / appui 362 / m0c-core 609 / m0c-lib 192，共 2023 tests，0 failures，0 errors） |

## 3. 变异（要求的两条）

| 变异 | 结果 |
|---|---|
| ① `Audio.MuteMode` 的 `muteNow` 里把回读判断换成 `if (true)`（set 退出 0 即成功） | **exit=1**，`AudioTest > zeroExitWithUnchangedAppOpIsUnverified FAILED` |
| ② `AppMuter.restoreNow` 的 `writeVerified(pkg, user, …)` 改成 `writeVerified(pkg, 0, …)` | **exit=1**，`AudioTest > twoProfilesRestoreTheirOwnModes FAILED` |
| 改回后同一命令 | **exit=0**（两条都重跑过） |

## 4. UI 该接的字段（主控来接）

- **文案不用新接**：失败文案走现有 `Row.Assistant`（`EngineSession` 里 `say(texts.text(MuteCopy.key(outcome), appLabel)`）。
  UI 只需要保证 `TextKey.MuteFailed` 显示路径不变；中英资源已就位。
- **本次 run 仍可能静音的包**：`RunCare.mutedApps()`（`Set<String>`，包含「回读失败但账本保留」的包）。
- **跨进程待恢复**：`DeviceCare.recoverMutedApps()` 返回 `List<String>`（还没恢复成功的 key，可显示
  「这些 App 可能还没声音」）。
- **设置页开关**：现有 `DeviceCare.muteEnabled`（boolean）不变。

## 5. 没做 / 不确定

- **设备腿没跑**（本项只要 L0/L1，且 spec 禁止用模拟器/真机）：真机上 `PLAY_AUDIO: deny` 的
  实际回读、vivo 的 OEM 行为、静音后是否真的没声音，都要等 L2/L4。`allow` 回读成 unset 这条是按仓库
  header 的既有记录实现的，没有在本轮用真机重新验证。
- **vivo「既可能失败也可能不知道成没成」的根因**没有归因：本轮只是把「不知道」变成可区分的
  `NoTransport / Refused / Unverified / OriginalUnknown` 并写进日志；要等拿到 vivo 的
  `mute outcome=… exit=…` 行才能确定它属于哪一类。
- **主控口头怀疑过的 LiveStream 通道**：本轮没有改 LiveStream，`ShellAudio` 走的是一次性
  `transport.exec`（`DeviceCare.kt:154`），两者不同通道。
- **`MuteOutcome` 没有进 UI 状态流**：只到 EngineSession 的回调与 logcat；如果设置页想显示「最近一次
  静音结果」，需要主控在 `RunCare` 上加一个 `StateFlow`（本项未做，避免超出非 UI 范围）。
