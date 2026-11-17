定向结论：**FAIL（①②③④ PASS；⑤⑥ FAIL，尚不能记为“六项全部闭合”）。①的 C1′ 核心缓存版本漏洞已经修好；本轮剩余问题是异常收口和旧手势回调隔离，不等于仍然存在旧的审批前内容绕过。**

审查目标为 `da61a74440e2db190dbdf764c046396307f8571d`。工作区 HEAD 为 `9b8c6f298e4cbad0879248f8b5cbd9f894921d34`；所审 core、Android 源码及两个 harness 与目标提交没有差异。本轮只创建本报告，未修改产品、测试或既有证据文件。96/96、各模拟器 8/8 为提供的运行证据，本轮没有重跑 Gradle 或设备测试；另执行了下述只读 JVM 与 Python 隔离验证。

| 项目 | 判定 | 事实与定位 |
|---|---|---|
| ① 门卫读缓存版本号 | **PASS** | `m0c/src/main/java/dev/pocketagent/m0c/DeviceBackends.kt:116` 现在直接返回 `service.currentContentVersion()`；服务 live counter 在 `M0cService.kt:153` 发布、:184 读取；`m0c-core/src/main/kotlin/dev/pocketagent/engine/DispatchGate.kt:250` 与 :305 的检查因此不再比较两个缓存副本 |
| ② 只订三类事件 | **PASS** | `m0c/src/main/res/xml/accessibility_service_config.xml:3` 已补 text/focus/selection/scroll/text-selection/notification；:9 为 notificationTimeout=0；`M0cService.kt:134-142` 同时补 runtime eventTypes，:153 对收到的事件失效 |
| ③ 三次位置一致未接线 | **PASS** | `DeviceBackends.kt:80` 实例化 `ObservationStability`，:96-99 用返回值控制 observation；`ObservationStability.kt:14-23` 分别重置 geometry/version 计数并要求两者至少三次及 rootOnScreen；已不再是只声明变量却立即返回 |
| ④ harness 重试吞证据 | **PASS** | `m0c/e2e/run_e2e.py:779-788` 每个 scenario 只调用一次；异常读取实际 journal/sent，:737-745 的 exception_result 保留首次证据且 pass=false；旧环境重试环已移除；本轮执行实际 AST 循环确认没有第二次调用 |
| ⑤ 异常漏 flight 槽 | **FAIL：commit 抛错分支修复，但整个持槽区未异常安全** | `DispatchGate.kt:333-352` 捕获 commit 抛错并释放，新增 K16 覆盖该路径；但 :190 成功拿槽后，:293 的 rebind、:285 的 finalCheck 等若抛异常，不经过这个 catch，也不经过 :379 的 await-result finally；外层 :382-383 只有 endDispatch |
| ⑥ 全局手势完成状态 | **FAIL：旧成功标志污染已修，旧回调仍会提前释放新等待** | `GestureCompletionRegistry.kt:23-28` 对旧 id 不设置 completedId，却仍取当前 latch 并 countDown；:31-32 的 cancelled 完全无 id；生产 `M0cService.kt:551-552` 也不传回调所属 gestureId；本轮已有编译类的隔离验证确认 A 的旧 completion 会立即唤醒 B |

①的 A10 有效覆盖了前轮最关键的反例。`m0c/e2e/r5_android.py:214-234` 在 after-final-held 后读取 snapshot version，改正文，等更大的 publication version，再释放 gate，断言 sent=0、send admission=0。当前提供的 r5-android-results.json 中 A10 为 sent=0、admissions=0、needs_reconcile，八个结果均通过。这些是现有证据，不是我本轮的设备复跑。

A10 仍有一个证据限度：publication 匹配只要求版本更大，没有同时匹配此次 SET_INPUT 的时间、package/window；无关事件也能使它满足。此处建议增强因果配对，但不据此否认 live getter 的源码修复。三帧稳定同样是经验准入条件，不是其后 UI 永不变化的保证。

⑤的残留有真实源码路径，而不是任意假设一个不存在的 backend。semantic rebind 在 `DeviceBackends.kt:287` 调用 recorder；`E2eRecorder.kt:28-29` 直接打开并写文件，没有异常吞掉/转换。日志 I/O 异常可以在拿槽之后、进入 commit catch 之前抛出，导致 activePermit 留住。后续请求持续 single_flight_busy，直到 service 重新创建。

新增测试 `R5ContractTest.kt:312-324` 只让 onCommit 抛错，证明了被补的那一条边，没有证明整个持槽生命周期。最便宜的补充判别是：

```kotlin
world.inputBackend.onRebind = { _, _ ->
    throw IllegalStateException("rebind boom")
}
runCatching { world.engine.submit(world.sendTap()) }
assertNull(world.serviceFlight.activePermit())
```

预期当前失败；本轮这是源码推断，未运行该新增测试。应把 acquire 成功后的拒绝、重绑定异常、commit 异常和 await 结束纳入一个统一的所有权清理路径，同时保留 UNKNOWN/NeedsOwner；不能只包住 commit 一行。这个反例的直接后果是可用性/状态收口错误，并没有由此证明第二次敏感发送。

⑥的关键不是最终 Boolean，而是 B 的等待是否被 A 结束。`R5ContractTest.kt:340-347` 只断言 A completed 后 B await 为 false，再断言 B completed 后为 true；“旧回调使 B 立即失败”与“B 等自己的结果/超时”都会通过它。

本轮用现有 `GestureCompletionRegistry.class` 执行 Java source-launcher 隔离 probe：A begin → B begin → 在线程上 await(B,1500ms) → A completed。输出为：

```text
old_completed_woke_B=true B_result=false elapsed_ms=0
B_after_own_completion=true
```

并通过 javap 核对 completed/cancelled 字节码与所读源码一致。没有新构建产品或测试。该 probe 证明旧 completion 会 countDown B 的 latch；B 自己随后完成也不能改变 B 之前已返回给调用方的 UNKNOWN。旧 cancellation 更直接：生产回调没有 id，必定操作当前 latch。

因此旧回调虽然不能再把 B 误报为成功，仍可能把 B 过早变为 UNKNOWN，进而结束其 InputCommit 等待并释放 flight。修复应同时做到：

- completed 遇到非当前 id 时直接忽略，不能取并解锁当前 latch；
- cancelled 接收并核对所属 id，生产 onCancelled 传入捕获的 gestureId；
- 等待使用创建该 InputCommit 时的 id/句柄，避免在 await 时再取全局 currentId；
- 时序测试断言：A 的完成/取消到来后 B 的 waiter 仍未返回，直到 B 自己完成、取消或真实超时。

这是同一项旧回调隔离修复的未闭合边，不是另开测试范围。源码及隔离 probe 对这一结论的置信度很高；它直接造成的错误是提前 UNKNOWN，不应夸大成已经复现了无审批发送。

④的修复本轮也做了独立验证：抽取并执行当前真实 scenario 循环与 exception_result，以 fake adb 返回已存在的一次 sent 和 authorized/dispatched journal，再让 scenario 抛“no recovery after process kill”。结果只有一次调用，保留 sent=1、原始 stages、attemptEvidence，且 pass=false。前轮“两个模拟效果只留下第二次 PASS”的路径已经消失。若连异常证据读取本身也失败，当前脚本会失败退出，而不是重新伪造空证据并通过。

“没有在 63192bd 上先红”是否致命：**不能单独作为本次修复判定的致命理由，也不能拿绿灯计数冒充先红已经完成。** 还要更新当前问题设定：`T5FIX6-REPORT.md:55` 是旧 Gaps；其 :70-83 后附了 R1 在 63192bd 实际 sent=1、候选 sent=0 的红绿记录，:85-111 又追加事件、证据与两个新组件测试。R1 不能再被笼统归为“完全没有先红”。我没有复跑该 baseline，因此这部分按提供的实跑证词记录。

对其余条目，源码机制、针对性测试和本轮隔离验证能分别支持结论；若仍坚持冻结合同里的历史红先行作为行政门槛，应由协调者显式记录补证或验收例外。当前⑤⑥的 FAIL 来自可定位的剩余代码反例，不依赖这个过程缺口。

T5-fix6b 的修改也在所审 harness 内：A01 显示单数 error 后仍保留失败结果；A05 的 after-final 等待预算在 `r5_android.py:183` 变成 45 秒，零发送条件仍在。它们没有恢复旧的重试环，也不会把已有失败主动改成 PASS。

对“审批后内容变了绝不发送”的最可能剩余路径，必须区分冻结 claim 与更强的字面口号：

- **事实：** `DeviceBackends.kt:455-469` 先完成 guard、记录 admission-entry，然后允许 pauseAdmission；semantic click 随后读取并点击当前 node。目标发送处理器在点击时读取当前正文。
- **推断：** 已放行后、ACTION_CLICK 前，正文 A 变成 B；button 的 pkg/window/ref/role/label 不变，恢复执行后可发送 B。这不需要旧缓存漏洞、重试或恶意 delegate。
- **判断：** 这是已经接受的“最多一个已放行原语”残余窗口，不是本轮①回归；如果收尾口号仍承诺审批到效果之间任何变化都零发送，就与冻结 C1′/C2′ 不相容。

最便宜的证伪实验是 A10 的单一对照变体：把 pauseFinal 改成 pauseAdmission，认证正文 A 后等 admission-held，SET_INPUT 为短正文 B，确认新 publication 后 release-admission，读取 sent.jsonl。原 A10（admission 前变化）应为 0；该变体很可能出现唯一一条 B。该预测本轮没有在设备上执行，控制实验置信度约 95%。若要求连这个窗口也禁止变更效果，需要目标端支持绑定不可变 payload/比较后提交，单靠在外部读取 Accessibility 状态不能取得该语义。

收尾建议：①的核心阻塞可认定关闭，②③④也可关闭；先补⑤整个持槽区的异常收口、⑥按 id 隔离 latch 的小修与上述两个精确判别，再把六项记为全 PASS。本报告不重开第五轮完整 K/A 清单，也不改变真实手机 Safety Go 保持关闭的结论。

本轮 probe 使用的组件指纹：

- GestureCompletionRegistry.kt SHA-256: 9784cb928adc7ab313c40489986504b05162a8ce3d2f3ab89d550fd03db086ed
- 已有 GestureCompletionRegistry.class SHA-256: 1b82ee823311297a708323ed5f1ff64486f31350b22bf36e2bff4004bbba987b

## r6b

定向复核结论：**⑤ PASS，⑥ PASS；本次所列 harness 改动未放松安全判定。** 本节更新上文⑤⑥的历史 FAIL；此前①②③④的定向 PASS 不变，r6 所列六项整改可记为闭合。本次没有扩展为完整 K/A 复审，也不改变真实手机 Safety Go 保持关闭的结论。

目标提交：`4c31fa464ca5e2dbdaa6e3479458f4aa72d7c05b`。复核时 HEAD 为 `7d92ffd23ad5a6e5a6d4ca69b1b2906b3a6f5e9e`，所审产品源码及 harness 与目标提交没有差异。只追加本节；99/99 和模拟器 8/8 是提供的完整运行证据，本轮另执行了只读 JVM 探针与 harness AST 对比，没有重跑 Gradle 或设备测试。

**⑤ PASS — flight 的持有区现在有统一异常收口。** `m0c-core/src/main/kotlin/dev/pocketagent/engine/DispatchGate.kt:188-190` 在 acquire 前进入外层 try；成功拿槽后，所有拒绝返回、finalCheck/rebind、commit、awaitResult 均处于这个 try 内；:375-379 的 finally 是唯一 `serviceFlight.release(permitId)` 调用点。拿槽失败时 permitHeld=false，不会释放别人的槽。rebind 抛错不再跳过清理，await 抛错或正常返回也会收口；commit 抛错仍在 :334-347 保持 UNKNOWN/needs_reconcile，没有被改成成功或重试。K16 覆盖 commit 抛错，`R5ContractTest.kt:352-356` 的 K19 覆盖本轮指出的 rebind 抛错。T5FIX6C-REPORT.md 记录了 K19 在修复前的断言失败及修复后通过；本轮源码检查与该证据一致。

**⑥ PASS — 成功标志、取消信号和等待句柄现在都绑定派发 id。** `GestureCompletionRegistry.kt:23-29` 对非当前 id 直接返回，旧 completion 不再取得当前 latch；:32-36 的 cancelled(id) 也先校验 id。`m0c/src/main/java/dev/pocketagent/m0c/M0cService.kt:542-552` 的完成、取消回调均传入派发时捕获的 gestureId，:568 的入队失败取消也使用该 id；:572-574 的 await 不再读取全局 currentId。`DeviceBackends.kt:560-566` 将 dispatch 返回的 id 保存在对应 InputCommit 闭包中并传给 await，生产链路已接上。

本轮对现有编译类运行隔离 JVM probe：B 的 waiter 已进入等待后，连续触发 A 的旧 completion 和 cancellation，250 ms 内 B 都没有返回；之后 B 自己完成返回 true，另一个变体中 B 自己取消返回 false：

```text
oldCallbacksIgnored=true own=complete result=true
oldCallbacksIgnored=true own=cancel result=false
```

这与上文旧版“B 在 0 ms 返回 false”的反例形成对应。K20（`R5ContractTest.kt:360-374`）现已断言旧回调后 result 仍为 null，再要求 B 自己完成；K21（:378-389）覆盖旧取消不能唤醒当前 waiter。报告中 K20 的修复前红灯是实际时序断言失败，与仅验证最终 Boolean 不同。

**Harness 判定检查：PASS。** 对 `4c31fa4^` 与 `4c31fa4` 的两个脚本做了 diff 和 AST 对比：将 timeout 参数归一化后，所有非 main 函数的 AST 均一致，main 的最终返回判定表达式也一致。具体是 `run_e2e.py:441、543、553、563` 的 claim-held 等待 15→30 秒，`r5_android.py:87、176、207` 的 capsule 等待 15→30 秒，以及 A10 :214 的 after-final 等待 20→45 秒；sent=0、admission=0、失败结果保留等条件没有删除，Stop 的 500 ms 预算没有变，也没有恢复环境重试环。

顺序调整不止 A06 提前：当前顺序为 A06、A01、A10、A05、A02、A03、A04、A07（`r5_android.py:288-326`），各项仍以原 pass 值纳入结果。换序改变了冷/热启动环境覆盖，不能把新顺序的成功直接等同于旧顺序的稳定性证据，但它不是安全断言放宽；该限度不阻断本次⑤⑥的定向闭合。

本节结论仅是：上一节两个具体剩余反例已由统一 finally 和 id 作用域信号隔离关闭，没有发现所审 harness diff 将失败改为通过。


