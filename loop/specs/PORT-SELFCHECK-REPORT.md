# PORT-SELFCHECK 报告（W5e）

分支 `port/selfcheck`，基线 `t10/integrate 745a420`。

## 1. 兼容性自检

`m0c-core/.../selfcheck/SelfCheck.kt`，Mika selfcheck 的**顺序 / 依赖跳过 / 单项超时 / 总预算**照搬，项目清单
换成这个 App 真正有的能力（没有浏览器、沙箱、分身，所以那几项不搬）。

| # | 项 | 依赖 | 判据 |
|---|---|---|---|
| 1 | device | — | 读到适配信息 |
| 2 | permissions | — | 无障碍已绑定 |
| 3 | virtual display | permissions | 能建屏 |
| 4 | open target | virtual display | 靶页在**我们那块屏**上，且控件树非空 |
| 5 | read tree | open target | 「发送」「输入消息」都在 |
| 6 | tap | read tree | 点消息框后它**拿到焦点** |
| 7 | long press | read tree | 送达 |
| 8 | type (latin) | read tree | 读回一致 |
| 9 | type (cjk) | read tree | 读回一致 |
| 10 | scroll | read tree | 控件树变了 |
| 11 | back | read tree | 送达 |
| 12 | screenshot text | read tree | **没有 OCR 就是 skipped**，不是 fail |
| 13 | main screen | open target | 主屏顶层从头到尾没变 |

### 三个让报告有意义的规则

1. **依赖没过的项是 skipped 且写明等谁**，不是 failed。「点按失败」和「因为靶页没打开所以没试」要把主人送去
   两个不同的修法。
2. **每项有自己的超时，整次有总预算**。挂住的检查与坏掉的 App 无法区分，所以单项绝不能让整次挂住。
   实测方式：测试里让 `tap` 睡 30 秒，该项记 `timed out`，后面照跑。
3. **`release()` 在每条出路都跑**（含异常）。留下一个虚拟屏比没跑自检更糟。

### 两处自查发现的真问题

- **`VIRTUAL_DISPLAY` 一开始顺手调了 `openTarget()`**，于是「建屏失败」会记在 `OPEN_TARGET` 头上，报告指错地方。
  拆成 `ensureDisplay()` 与 `openTarget()` 两个端口方法，失败就落在真正失败的那一项。
- **`TAP` 原本用「读回框里的字非 null」当焦点证据** —— 空的可读框在点之前和点之后一模一样，于是点歪了也算过。
  端口加 `hasFocus(label)`，用真正的焦点信号。

### 全部动作走 DispatchGate

`SelfCheckPort` 的每个动作方法都是「经同一道闸门执行」的约定；实现方（设备层）必须复用任务的提交路径。
一个能绕过闸门点按的自检，会是第二条没人测过的输入通路 —— 正是闸门存在的理由。**这一点写在接口注释里**。

### 给 UI 的接口

```kotlin
val runner = SelfCheckRunner(port, onProgress = { state -> /* 步骤 StateFlow 的更新点 */ })
runner.run()          // 阻塞，调用方放自己的线程
runner.cancel()       // 两道项之间停
runner.state          // SelfCheckState：phase / results / elapsedMs / passed / failed / skipped
runner.report("zh")   // 最终报告文本
```

`SelfCheckState` 已经是不可变快照，包成 `StateFlow` 只是一行；`onProgress` 每完成一项回调一次。

## 2. 脱敏（Redactor）

`m0c-core/.../diagnostics/Redactor.kt`。**规则：拿不准就抹。** 报告是要发给别人的东西，一个漏掉的密钥不可挽回
—— 主人没有任何办法知道它泄了。

覆盖：`sk-ant-` / `sk-proj-` / `sk-` / `AIza` / `AQ.` / `ghp_` 等 GitHub token / Slack / GitLab / 裸 32 位 hex；
`Bearer …`；URL query（**先抹整段 query，再把 `key=***` 这个名字恢复**）；手机号（含 `+86`、`-`、空格分隔）；
座机；邮箱；验证码（中英）；银行卡；JWT。

顺序是按「最长最具体优先」排的：`sk-ant-` 必须在 `sk-` 之前，且一次吃掉整个 token —— **抹一半的密钥仍是密钥**。

一处自查：URL query 的两条规则顺序写反了，宽规则把 `key=***` 吞成了 `?***`，读者就不知道是哪个参数出错。
改成先占位、抹完整段、再恢复具名占位。

## 3. 诊断包

`m0c-core/.../diagnostics/Diagnostics.kt`。**从传进来的事实构建，不由它自己去探测**：每个探测都需要服务、shell
或权限，而一个自己去探测的收集器没法测 —— 而这里恰恰最需要能测，因为报告是绝不能泄漏的那个产物。

内容：App 版本、设备型号 / ROM / Android 版本 / ABI / 屏幕、无障碍状态、通知、配对状态与有无钥匙、能否建屏及
原因、最近 N 次运行摘要（步数、结局、用时、token、切换次数）、最近错误。

- **运行摘要不含时间线**：报告不是数据导出。
- **token 总量在有任何一次调用没报用量时显示「用量未知」**，而不是一个偏低的数。
- **`chatBody()` 恒返回 null**：把「报告永不含聊天正文」写成一个有名字的函数，而不是一句注释 —— 将来有人
  想知道报告带不带消息正文时，有一个地方可以指。
- **不自动上传**：输出是字符串，发不发是主人自己的动作。
- 脱敏在**最终字符串上跑一次**：字段旁边的 mask 调用是迟早会有人忘记加的那种代码。

## 4. 测试（26 条）

`SelfCheckTest`（14）：健康机全过且零 fail / 零 skip；display 必被释放；建屏失败让依赖项 skipped 且**各自写明等谁**；
缺控件时 read tree 失败并点名缺的是哪个；点按没拿到焦点算失败；中英打字都核对（且中文项真的打了中文）；
打字没落地失败；滚动没动失败；没 OCR 是 skipped；主屏被自己改动是最严重失败；**挂住 30 秒的项超时且后面照跑**；
同一实例第二次 run 不重跑；报告以计数开头、每个 skip 写明原因；英文报告不含中文。

`RedactorTest`（12）：六种密钥形状 + 裸 hex；Bearer 保留 "Bearer" 字样；`?key=***` 保留参数名；其它 query 整段抹掉；
手机号四种写法；邮箱；验证码中英；银行卡与 JWT；**普通诊断文本（模型名、版本号、503）原样不动** —— 过度脱敏会让
报告失去用处。

## 5. 验收

四模块 `--rerun-tasks`，真实退出码 **EXIT=0**：**1520 tests / 0 failures**
（m0c-core 384、m0c-lib 138、agent 671、appui 327）。本轮新增 26 条。

又一次 `EXIT=1` 是 Gradle daemon 被外部停掉（`stop command received`，别的 worker 的构建），日志里没有 FAILED，
重跑即绿。
