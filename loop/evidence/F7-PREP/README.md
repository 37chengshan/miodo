# F7-PREP · 设备门禁的离线半边

基线：集成分支 `68056a18`（`37chengshan/mika-port`，含 F2）。分支 `37chengshan/f7-prep`。
设备本身仍归主控；这里交付的是让每次真机跑得快、证据齐的三件东西。

## 1. `loop/f7/run-case.sh <CASE> <mode> [serial]`

一条命令跑完一个用例并留下完整证据目录。**不装任何 APK**（假定喵办已装），不读、不打印任何密钥。

- 用**已有的 debug 入口**启动一次运行：`am start … MainActivity --ez skipWelcome true --ez autoSend true --es draft <那句话>`，
  需要无模型 key 时用 `--es replayPlanner`（E2E 早就有的路径，本次没有新增产品入口）。
- 拉 TEST-FLOW 点名的全部 artifact 到 `loop/evidence/F7/<case>/<timestamp>/`：
  `model-trace.jsonl`（含 `.1`，并按起始偏移切出 `model-trace.slice.jsonl`）、F2 的 `observe-trace.jsonl`（同样切）、
  `journal.jsonl`、`probe.txt`、`runs/`、`logcat.txt`（按用例起止过滤 `EngineSession|M0C|M0cService|TaskService|FATAL`）、
  `01-before.png`、`03-result.png`、`screen-tree.xml`。
- `manifest.json`：commit、APK 版本、设备型号/Android 版本、mode、起始时间与时区、原话、终态、
  采集到的与**缺失的** artifact、首字延迟、整个 run 的墙钟时长。
- `results.md`：实测值 + 缺失项 + verdict。
- **缺失的 artifact 永远是 BLOCKED，不是 PASS**；真跑失败是 FAIL；没开跑（如模型未配置）也是 BLOCKED 且写明原因。

退出码：0 PASS / 2 BLOCKED 或 FAIL / 3 无可用设备 / 4 参数错 / 5 启动失败。

**传进来的 serial 不存在时立即以 3 退出**：脚本先 `adb get-state` 探一次，而不是让每个后续 adb 调用各自等连接超时
——那样一个写错的 serial 看起来像一台很慢的手机，而不是"没连上"。这条是 `run-case.test.sh` 发现的：它用的假 serial
把整个测试卡了 2 分半。

### 在已连的模拟器上实测过

`emulator-5554` 上装了旧的 `proto`（没有 F2 的 trace），所以两次运行都正确地报了 **BLOCKED**：

| 命令 | 终态 | verdict | 原因 |
|---|---|---|---|
| `run-case.sh flow01 main emulator-5554` | none | BLOCKED | `plan-failed kind=UNCONFIGURED cause=PlannerUnavailable why=LLM not configured` |
| `run-case.sh time01 main emulator-5554` | Failed | FAIL | replay planner 跑起来了，旧的 APK 在 replay 路径上失败 |

第一条同时验证了两件事：脚本不会把"没配上模型"当成没通过，也不会干等 5 分钟（它在 logcat 里看到 `plan-failed` 就停，
7 秒结束）。这两次的目录保留在 `loop/evidence/F7/` 作为脚本自身的证据。

### 为什么日志要先清空

`adb logcat` 默认带设备上留着的旧日志。不清就会把上一轮（或上一个用例）的 `plan-failed` 当成本次的，于是"没跑起来"
被读成"跑起来了"。脚本在启动前 `logcat -c`，所以切片里的每一行都属于这次。

## 2. TIME01 故障矩阵（JVM，假模型）

两半：

- `mika-loop-core/.../agent/Time01FaultMatrixTest.kt`（15 条）：真实 Mika 循环 + 假模型，六种故障各覆盖
  **用户可见结果**和**运行记录**——连接超时（重试且卡片有 retry 行）、只发 keepalive 不算作答、慢首字（正常完成，
  记录真实 latency）、断流（重试，半截字不入历史）、5xx 后成功（恰好一次重试）、4xx 不重试，以及三种取消
  （调用中、退避中、流式中：停止后不再发请求，终态 Cancelled 而不是 Failed）。
- `agent/.../mika/Time01SseBytesTest.kt`（3 条）：真实 SSE 字节走真实 OkHttp 客户端和真实 F3 adapter，
  证明**分类**对：keepalive 注释不算首字、空 `choices: []` usage 块不算首字、5xx 是 `Server` 错误且尝试次数在行上。

## 3. EVAL01 题库登记

- `loop/f7/eval-pool.md`：128 题逐类判定（可映射 72 / BLOCKED 49 / 延期 7）、分池（48 tune / 24 holdout）、
  小筛集与 holdout 冻结规则。
- `loop/f7/eval-check.py`：把 Mika 自己的分池规则固化成可重跑检查（每题有 partition、holdout 25–35% 且每目录都有、
  skills 配对同池、memory session 同池、write 有 marker 且被核对、第三方 App 必须声明 `installed:`、
  花钱的不可逆题必须 `signedIn:` + note）。跑在固定 Mika checkout 上：

```
tasks: 128
mappable: 72 (tune 48, holdout 24)
blocked by a missing third-party app: 49
delayed by a real account: 7
holdout overall: 41/128
ok
```

登记表里的每个数字都来自这个输出，不是手抄。

## 测试

| 目标 | 结果 |
|---|---|
| `:mika-loop-core:test` | 见 `commands.log`（本次新增 15 条） |
| `:agent:testDebugUnitTest` | 见 `commands.log`（本次新增 3 条） |
| `loop/f7/run-case.test.sh` | 18 条全过（PASS/FAIL/BLOCKED 每条分支 + 参数契约） |

## 没做的

- **没有真机跑 JD01/VD01/ASK01/UI01**：那是主控的事（FULL-PLAN §6 D5/D7 明确"tt 手机"）。脚本和证据目录已就绪。
- **没有把 128 题复制进本仓库**：理由见 `eval-pool.md` §5（会和上游分叉，且题目带账号前置说明）。
- **没有改 `EngineSession`/`DisplayRun`/`appui/ui`**：任务明确划走（F5 在改）。

## 目录里保留的那份样本证据

`loop/evidence/F7/time01/20261127-190518/` 是脚本自己在模拟器上跑出来的，保留是为了让读者看到
manifest/results 的真实形状（PNG 和完整 logcat 没有进仓库；这次运行的过滤切片本身是空的，在 `results.md` 的
missing 里如实列着，所以也没有提交一个空文件充数）。保留的是 `manifest.json`、`results.md`、`probe.txt`、
`screen-tree.xml`。这是**脚本的**证据，不是候选的评测结果——旧 APK 上那次是 FAIL，
原因写在它的 `results.md` 里。
