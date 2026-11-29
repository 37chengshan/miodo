/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/selfcheck/{SelfCheck,SelfCheckRunner}.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: the item list is this build's — the browser, the sandbox and app copies do not exist here
 * and are reported as skipped by design, never as passed. The ordering, the dependency-skip rule, the per-item
 * timeout and the 90-second total budget are Mika's; they are the part that makes a self-check trustworthy rather
 * than a list of green ticks.
 *
 * The judgement is kept out of the device port on purpose. A port method observes or performs; a `SelfCheckJudge`
 * function turns that fact into Passed/Partial/Failed/Skipped. That split is why every verdict below can be driven
 * by a fake in `m0c-core`'s JVM tests.
 */
package dev.pocketagent.selfcheck

import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One thing this phone must be able to do for the agent to work on it. */
enum class SelfCheck(val key: String, val timeoutMs: Long) {
    /** Real device facts and Mika's judgement: old Android or no path to phone control is a failure. */
    DEVICE("device", 5_000),

    /** Accessibility bound, notifications allowed, battery unrestricted. */
    PERMISSIONS("permissions", 5_000),

    /** The shell is reachable in ten seconds, and says who it runs as and how it got here. */
    HELPER("helper", 15_000),

    /** A virtual display exists, and on Android 14+ it has its own focus and is trusted. */
    VIRTUAL_DISPLAY("virtual display", 10_000),

    /** Our own target opens on that display, and Settings opens there too rather than on the owner's screen. */
    APP_LAUNCH("app launch", 20_000),

    /** The target's tree is readable with every expected control, and its frame is neither black nor a mirror. */
    SCREEN_READING("screen reading", 10_000),

    /** Tap, long press, both kinds of typing, scroll and back — each checked by its observable effect. */
    ACTIONS("actions", 20_000),

    /** For fifteen seconds, frames and the tree keep changing; a stall over three seconds fails. */
    STAYS_ALIVE("stays alive", 25_000),

    /** The planner model and endpoint the task loop will use, named, with one minimal reachability call. */
    MODEL("model", 12_000),

    /** The owner's top task did not change while any of the above ran. */
    MAIN_SCREEN("main screen", 5_000),

    /** This build has no browser; reported as skipped, not as a pass. */
    BROWSER("browser", 0),

    /** This build has no sandbox; reported as skipped, not as a pass. */
    SANDBOX("sandbox", 0),

    /** This build has no app copies; reported as skipped, not as a pass. */
    APP_COPIES("app copies", 0),
    ;

    /** The number the report shows, from 1. */
    val number: Int get() = ordinal + 1

    /** True for the three items this build deliberately does not run. */
    val byDesign: Boolean get() = this == BROWSER || this == SANDBOX || this == APP_COPIES

    /**
     * The items that must have passed for this one to mean anything.
     *
     * A failed dependency makes this item skipped **with the blocker named**, never failed: "the tap failed" and
     * "the tap could not be tried because the display never opened" send the owner to two different fixes.
     */
    val needs: List<SelfCheck>
        get() = when (this) {
            DEVICE, PERMISSIONS, MODEL, BROWSER, SANDBOX, APP_COPIES -> emptyList()
            HELPER -> listOf(DEVICE)
            VIRTUAL_DISPLAY -> listOf(HELPER)
            APP_LAUNCH -> listOf(PERMISSIONS, VIRTUAL_DISPLAY)
            SCREEN_READING -> listOf(APP_LAUNCH)
            ACTIONS -> listOf(SCREEN_READING)
            STAYS_ALIVE -> listOf(SCREEN_READING)
            MAIN_SCREEN -> listOf(VIRTUAL_DISPLAY)
        }
}

/** How one item ended. */
enum class CheckStatus {
    /** Not started yet. */
    Pending,

    /** Being performed right now. */
    Running,

    /** The phone can do this. */
    Passed,

    /** The phone can do this, but with a limitation the owner should know about. */
    Partial,

    /** The phone cannot do this, or the check itself could not be completed. */
    Failed,

    /** The check was not run: its dependency failed, its budget ran out, it is intentionally absent, or it was cancelled. */
    Skipped,
    ;

    /** Whether the capability is usable. A partial answer lets dependents run. */
    val passed: Boolean get() = this == Passed || this == Partial

    /** Whether this result will not change again. */
    val final: Boolean get() = this != Pending && this != Running
}

/** The one place the owner goes to clear a failed or partial item. */
enum class Fix(val zh: String, val en: String) {
    PhoneTooOld(
        "这台手机的 Android 低于 12，手机操作用不了",
        "This phone runs Android below 12; phone control is unavailable",
    ),
    NoWirelessDebugging(
        "系统里没有无线调试；改用电脑通过 USB 启动助手",
        "No wireless debugging in this ROM; start the helper from a computer over USB",
    ),
    NoDeveloperOptions(
        "系统里打不开开发者选项；这个环境没有操作手机内 App 的路",
        "Developer options are not available; this environment cannot control apps on the phone",
    ),
    TurnOnAccessibility(
        "设置 > 无障碍 > 已下载的应用：打开 Miodo 的无障碍服务",
        "Settings > Accessibility > Downloaded apps: turn on Miodo's service",
    ),
    RestartAccessibility(
        "无障碍开着但没连上：关掉再打开 Miodo 的无障碍服务",
        "Accessibility is enabled but not bound: turn Miodo's service off and on again",
    ),
    AllowNotifications(
        "通知被禁止：在系统设置里允许 Miodo 发通知",
        "Notifications are blocked: allow Miodo to post notifications in system settings",
    ),
    AllowBattery(
        "电池受限：把 Miodo 的电池优化设为“不受限制”",
        "Battery is restricted: set Miodo's battery usage to unrestricted",
    ),
    SetUpPhoneControl(
        "先把手机操作设置好：配对无线调试，并让助手连上",
        "Set up phone control first: pair wireless debugging and let the helper connect",
    ),
    CheckWirelessDebugging(
        "无线调试开着才找得到 adb 端口：打开它，或关掉再打开，保持同一 Wi-Fi",
        "Wireless debugging must be on so adbd has a port: turn it off and on again, on the same Wi-Fi",
    ),
    CheckPairing(
        "配对凭据坏了或没配过：重新配对无线调试",
        "The pairing credential is missing or unusable: pair wireless debugging again",
    ),
    DisplayFailed(
        "虚拟屏建不起来：检查无线调试与配对，再试一次",
        "The virtual display could not be created: check wireless debugging and pairing, then retry",
    ),
    FocusShared(
        "虚拟屏没有自己的焦点：Android 14 以下、或这块屏没拿到 FLAG_OWN_FOCUS / trusted 标志",
        "The virtual display has no focus of its own: below Android 14, or FLAG_OWN_FOCUS / trusted is missing",
    ),
    LaunchFailed(
        "目标页或系统设置没有开到这块虚拟屏的前面",
        "The target page or system Settings did not reach the front of this virtual display",
    ),
    SettingsOnMain(
        "系统设置开到了你的主屏上，而不是虚拟屏：这条必须修",
        "System Settings opened on your main screen instead of the virtual display; this must be fixed",
    ),
    SettingsInUse(
        "系统设置正在你的主屏上用着，这次没有去打开它",
        "System Settings is in use on your main screen, so this run did not open it",
    ),
    ReadFailed(
        "读不到目标页的控件树，或页面上少了自检要用的控件",
        "The target's tree is unreadable, or expected controls are missing",
    ),
    BlankFrames(
        "虚拟屏截出来是一片黑或一片空：这正是 vivo 上见过的坏画面",
        "The virtual display's frame is black or blank: this is the vivo failure this check exists for",
    ),
    WrongFrame(
        "虚拟屏截到的不是自检页：画面被镜像或来自别的屏幕",
        "The captured frame is not the self-check page: it is mirrored or belongs to another screen",
    ),
    ActionFailed(
        "点按、长按、打字、滚动或返回没有产生应有的效果",
        "Tap, long press, typing, scroll or back did not produce its observable effect",
    ),
    FramesStopped(
        "虚拟屏的画面或控件树过几秒就不动了",
        "The virtual display's frames or tree stopped changing after a few seconds",
    ),
    MainScreenChanged(
        "自检期间你主屏最上面的任务变了：自检不该碰它",
        "The top task on your main screen changed during the check; the check must never touch it",
    ),
    ModelNotConfigured(
        "还没有配置规划模型：到设置里填好模型与密钥",
        "No planner model is configured: fill in the model and key in settings",
    ),
    ModelNotEco(
        "规划模型不是配置的 eco 模型：确认这是你要用来跑任务的模型",
        "The planner is not the configured eco model: confirm this is the model tasks should use",
    ),
    ModelUnreachable(
        "规划模型连不上：检查网络、地址、密钥和额度",
        "The planner model is unreachable: check the network, address, key and credit",
    ),
    OutOfTime(
        "90 秒总预算用完了；前面的项已经给出了答案",
        "The 90-second budget ran out; the items above already gave their answers",
    ),
    TimedOut(
        "这一项超时了；后面的项照常跑",
        "This item timed out; the items after it still ran",
    ),
    Unknown(
        "这一项执行出错；报告里只有异常类型和短消息，没有堆栈",
        "This item raised an error; the report keeps only its type and short message, never a stack",
    ),
    Cancelled(
        "自检被取消了，后面的项没有跑",
        "The check was cancelled; the rest did not run",
    ),
    SkippedByDesign(
        "这个构建没有这项能力，所以如实跳过，不算通过",
        "This build does not have this capability, so it is skipped, never counted as passed",
    ),
}

/** One item's result. [detail] is a fact the owner can read; [fix] is what to do about a bad one. */
data class CheckResult(
    val check: SelfCheck,
    val status: CheckStatus = CheckStatus.Pending,
    val detail: String = "",
    val fix: Fix? = null,
    /** Which item blocked this one, when it was skipped for a dependency. */
    val blockedBy: SelfCheck? = null,
    val durationMs: Long = 0,
) {
    val passed: Boolean get() = status.passed
}

/** The whole run, as the UI draws it. */
data class SelfCheckState(
    val phase: Phase = Phase.Idle,
    val results: List<CheckResult> = SelfCheck.entries.map { CheckResult(it) },
    /** The device facts the DEVICE item judged, so the page can show them without probing again. */
    val facts: DeviceFacts? = null,
    val elapsedMs: Long = 0,
) {
    enum class Phase { Idle, Running, Done, Cancelled }

    fun of(check: SelfCheck): CheckResult = results[check.ordinal]

    val ended: Boolean get() = phase == Phase.Done || phase == Phase.Cancelled

    val passed: Int get() = results.count { it.status == CheckStatus.Passed }
    val partial: Int get() = results.count { it.status == CheckStatus.Partial }
    val failed: Int get() = results.count { it.status == CheckStatus.Failed }
    val skipped: Int get() = results.count { it.status == CheckStatus.Skipped }
    val finished: Int get() = results.count { it.status.final }
}

/**
 * What the runner needs from the device.
 *
 * Every method returns a typed fact or throws; a thrown error becomes that item's failure and the run continues.
 * The methods are **facts and actions**, not verdicts: [SelfCheckJudge] owns the rules, so a fake port can drive
 * every branch in a JVM test without a phone.
 *
 * Every action the device port performs must go through the same gate a real task does. A self-check that can tap
 * without passing the gate would be a second, untested input path — exactly the invariant the gate exists for.
 */
interface SelfCheckPort {
    fun deviceFacts(): DeviceFacts
    fun permissionFacts(): PermissionFacts
    fun helperFacts(): HelperFacts
    fun displayFacts(): DisplayFacts
    fun appLaunchFacts(): AppLaunchFacts
    fun screenReadingFacts(): ScreenReadingFacts
    fun actionFacts(): ActionFacts
    fun staysAliveFacts(): StaysAliveFacts
    fun modelFacts(): ModelFacts

    /** The owner's own screen's top activity, so the run can prove it never moved. */
    fun mainScreenTop(): String?

    /** Releases everything the port opened. Called once, on every way out, and must be idempotent. */
    fun release()
}

/**
 * Runs every [SelfCheck] in order.
 *
 * Blocking, deliberately: the caller gives it a thread and watches [SelfCheckSession]. Three rules make the report
 * mean something:
 *
 *  - an item whose dependency did not pass is **skipped with the blocker named**;
 *  - every item is bounded, and the run has a 90-second budget;
 *  - [SelfCheckPort.release] runs on every way out, including a throw.
 */
class SelfCheckRunner(
    private val port: SelfCheckPort,
    private val now: () -> Long = System::currentTimeMillis,
    private val budgetMs: Long = TOTAL_BUDGET_MS,
    /** Where each finished item goes, for a UI that draws progress as it happens. */
    private val onProgress: (SelfCheckState) -> Unit = {},
    /** One line per item for logcat; the session prefixes the tag. */
    private val onLine: (String) -> Unit = {},
) {
    @Volatile
    var state: SelfCheckState = SelfCheckState()
        private set

    private val started = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    /** Stops between items; the item in flight finishes or hits its own timeout. */
    fun cancel() {
        cancelled.set(true)
    }

    /** One instance runs once; a second call returns the finished state rather than running again. */
    fun run(): SelfCheckState {
        if (!started.compareAndSet(false, true)) return state
        val start = now()
        state = SelfCheckState(SelfCheckState.Phase.Running)
        publish()
        line("self-check start budget=${budgetMs / 1000}s")
        val mainAtStart = runCatching { port.mainScreenTop() }.getOrNull()
        try {
            for (check in SelfCheck.entries) {
                if (cancelled.get()) break
                runOne(check, start, mainAtStart)
            }
            finish(if (cancelled.get()) SelfCheckState.Phase.Cancelled else SelfCheckState.Phase.Done, start)
        } finally {
            runCatching { port.release() }
            publish()
        }
        line(
            "self-check ${state.phase.name.lowercase()} passed=${state.passed} partial=${state.partial} " +
                "failed=${state.failed} skipped=${state.skipped} elapsed=${state.elapsedMs / 1000}s",
        )
        return state
    }

    private fun runOne(check: SelfCheck, start: Long, mainAtStart: String?) {
        if (cancelled.get()) {
            set(CheckResult(check, CheckStatus.Skipped, "cancelled", Fix.Cancelled))
            return
        }
        if (check.byDesign) {
            set(CheckResult(check, CheckStatus.Skipped, "not part of this build; skipped by design", Fix.SkippedByDesign))
            return
        }
        val results = state.results
        check.needs.firstOrNull { !results[it.ordinal].passed }?.let { blocker ->
            val why = results[blocker.ordinal].status.name.lowercase()
            set(
                CheckResult(
                    check,
                    CheckStatus.Skipped,
                    "needs ${blocker.key} ($why)",
                    blockedBy = blocker,
                ),
            )
            return
        }
        val left = budgetMs - (now() - start)
        if (left <= 0) {
            set(CheckResult(check, CheckStatus.Skipped, "out of time", Fix.OutOfTime))
            return
        }
        set(CheckResult(check, CheckStatus.Running))
        val t0 = now()
        val limit = minOf(check.timeoutMs, left)
        val outcome = runBounded(check, limit) {
            runCatching { judge(check, mainAtStart) }.getOrElse { error ->
                JudgeOutcome(CheckStatus.Failed, describe(error), Fix.Unknown)
            }
        }
        set(
            CheckResult(
                check = check,
                status = outcome.status,
                detail = outcome.detail,
                fix = outcome.fix,
                durationMs = now() - t0,
            ),
        )
        state = state.copy(elapsedMs = now() - start)
    }

    private fun judge(check: SelfCheck, mainAtStart: String?): JudgeOutcome = when (check) {
        SelfCheck.DEVICE -> port.deviceFacts().also { facts -> state = state.copy(facts = facts) }.let(SelfCheckJudge::device)
        SelfCheck.PERMISSIONS -> SelfCheckJudge.permissions(port.permissionFacts())
        SelfCheck.HELPER -> SelfCheckJudge.helper(port.helperFacts())
        SelfCheck.VIRTUAL_DISPLAY -> SelfCheckJudge.display(port.displayFacts())
        SelfCheck.APP_LAUNCH -> SelfCheckJudge.appLaunch(port.appLaunchFacts())
        SelfCheck.SCREEN_READING -> SelfCheckJudge.screenReading(port.screenReadingFacts())
        SelfCheck.ACTIONS -> SelfCheckJudge.actions(port.actionFacts())
        SelfCheck.STAYS_ALIVE -> SelfCheckJudge.staysAlive(port.staysAliveFacts())
        SelfCheck.MODEL -> SelfCheckJudge.model(port.modelFacts())
        SelfCheck.MAIN_SCREEN -> SelfCheckJudge.mainScreen(mainAtStart, port.mainScreenTop())
        // byDesign items never reach here; the when is exhaustive so adding an item cannot silently skip this.
        SelfCheck.BROWSER, SelfCheck.SANDBOX, SelfCheck.APP_COPIES ->
            JudgeOutcome(CheckStatus.Skipped, "not part of this build; skipped by design", Fix.SkippedByDesign)
    }

    /**
     * Runs [body] on its own thread with [limitMs].
     *
     * A thread rather than an interrupt because a shell call blocked in a socket read does not answer `interrupt()`:
     * the run must give up on it and move on. A leaked blocked thread is better than a check that never finishes.
     */
    private fun runBounded(check: SelfCheck, limitMs: Long, body: () -> JudgeOutcome): JudgeOutcome {
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "selfcheck-${check.key}").apply { isDaemon = true } }
        return try {
            val future: Future<JudgeOutcome> = pool.submit<JudgeOutcome> { body() }
            future.get(limitMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            JudgeOutcome(CheckStatus.Failed, "timed out after ${limitMs} ms", Fix.TimedOut)
        } catch (e: Exception) {
            val cause = if (e is java.util.concurrent.ExecutionException) e.cause ?: e else e
            JudgeOutcome(CheckStatus.Failed, describe(cause), Fix.Unknown)
        } finally {
            pool.shutdownNow()
        }
    }

    /** Cancelled and not-yet-run items become skipped; a run never ends with a Pending row. */
    private fun finish(phase: SelfCheckState.Phase, start: Long) {
        val fixed = state.results.map { r ->
            if (r.status.final) r else r.copy(
                status = CheckStatus.Skipped,
                detail = "cancelled",
                fix = Fix.Cancelled,
            )
        }
        state = state.copy(phase = phase, results = fixed, elapsedMs = now() - start)
        publish()
    }

    private fun set(result: CheckResult) {
        state = state.copy(results = state.results.toMutableList().also { it[result.check.ordinal] = result })
        publish()
        if (!result.status.final) return
        line(
            "[${result.check.number}/${SelfCheck.entries.size}] ${result.check.key} " +
                "${result.status.name.lowercase()} (${result.durationMs} ms): ${result.detail}" +
                (result.fix?.let { " | fix: ${it.en}" } ?: ""),
        )
    }

    private fun publish() = runCatching { onProgress(state) }

    private fun line(text: String) = runCatching { onLine(text) }

    /**
     * A failure as the owner can act on: the exception's class and short message, never its stack. A report someone
     * reads on a phone is not the place for frames, and a stack in a shared text is the easiest way to leak a path.
     */
    private fun describe(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}"

    /** The report rendered through [SelfCheckReport]. */
    fun report(language: String = "zh"): String = SelfCheckReport.render(state, language)

    companion object {
        /** The whole run's budget. Per-item timeouts add up to more; normal runs finish well inside this. */
        const val TOTAL_BUDGET_MS = 90_000L

        /** The model a seeded task build is supposed to plan with; a different planner is called out by name. */
        const val EXPECTED_ECO_MODEL = "deepseek-v4.1-flash-eco"
    }
}
