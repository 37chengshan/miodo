# MODE-CONTRACT-1124（会话 B 交付给主控 + 会话 A 的接口契约）

状态：已实现并由单测固定。改这个文件里的任何一条 = 两边一起改，别只改一边。

## 1. 三种 RunMode 的语义（tt 定）

| 模式 | 隐藏屏可用 | 隐藏屏不可用 |
|---|---|---|
| **Auto** | 在虚拟屏上跑 | **先问，再决定**：`DegradeNotice(asksMain = true)`，等 `answerDegrade(true/false)`；同意才在主屏跑，拒绝则任务结束并说明原因。**不再**因为"聊天可见"就直接打开主屏。 |
| **VirtualOnly** | 在虚拟屏上跑 | **绝不动主屏**：`DegradeNotice(asksMain = false, cause = …)`，任务以 `HandedBack` 结束。 |
| **Foreground** | — | 直接主屏（本来就是主人的选择），不提问。 |

关键改动：删掉 `SayThenOpen`。以前"聊天在前台"时直接把设置页拉到人脸上，聊天里那句话异步发出，常常压根没出现（AUTO-STALL）。现在"要不要动主屏"是**一个问题**，不是一句事后通知。

## 2. 数据模型

```kotlin
enum class DegradeCause {
    NOT_PAIRED,          // 没有配对/没有 shell
    DISCONNECTED,        // 配对过，但通道当前断
    CREATE_FAILED,       // shell 有，虚拟屏没建起来
    ESCAPED_TO_MAIN,     // 已经降级到主屏（运行中发生）
    APP_CLOSED_BY_SYSTEM,// 目标 App 被系统关掉
    NO_PICTURE,          // 有屏但拿不到画面（悬浮窗无内容）
}

enum class ScreenReadiness { Ready, NotPaired, Disconnected, Failed }
enum class ScreenActual { Virtual, Main, None }

data class ScreenStatus(
    val mode: RunMode,
    val readiness: ScreenReadiness,
    val actual: ScreenActual,
)

data class DegradeNotice(
    val runId: String,
    val cause: DegradeCause,
    val appLabel: String,
    /** true = Auto 正在请求主人的许可去用主屏；false = 已定（VirtualOnly 结束 / 已降级） */
    val asksMain: Boolean,
)
```

`AgentSession` 新增（都有默认实现，旧 fake 不受影响）：

```kotlin
val screenStatus: StateFlow<ScreenStatus>   // 总是有一个值；没任务时 actual = None
val degrade: StateFlow<DegradeNotice?>      // 非空 = 有一张待处理/待读的降级卡
fun answerDegrade(allowMain: Boolean)       // Auto 提问的回答；其它情况是 no-op
```

`FakeAgentSession` 同步实现（可供预览/测试驱动）。

## 3. 不变量

1. **降级不再写进消息流**。`TextKey.VirtualFellBack` 不再出现在 `say`/`sayNow`；原因只经 `degrade`
   与任务的 `Row.Task.reason`（第 2 节 H14）表达。
2. **`asksMain = true` 只有一个来源**：Auto + 隐藏屏不可用。回答之前任务不前进（预算冻结，和 W2a 的等待一样）。
3. **`answerDegrade(false)` 结束任务**，不偷偷在主屏跑；`answerDegrade(true)` 之后才 `actual = Main`。
4. **运行中降级**（虚拟屏在中途消失）走同一条 `degrade` 通道，`cause = ESCAPED_TO_MAIN`。
5. `screenStatus` 在任务开始前是 `ScreenStatus(mode, readiness, None)`；结束/失败后回到 `None`，
   只保留 `readiness`（下次还要用）。
6. `VirtualOnly` 的降级**永远** `asksMain = false`。

## 4. 谁读它

- 主控（UI）：`screenStatus` 画模式徽标；`degrade` 非空时弹卡（`asksMain` 决定是"是否用主屏"还是"为什么没跑"）。
- 会话 A：读 `degrade`、`answerDegrade` 即可，不必再解释文案。

## 5. 对照参考

- 现有实现：`agent/src/main/java/dev/pocketagent/agent/RunOptions.kt`（`afterVirtualFailure`/`fallbackDecision`）、
  `EngineSession.kt:startTaskDisplay/fellBackToOwnerScreen/confirmOpenOnOwnerScreen`。
- Mika：`core/src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenSession.kt`（"窗口不可读不是瞬时空树"的同一条
  思路：**状态要说清楚，不要用一句聊天盖过去**）。
