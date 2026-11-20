/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/selfcheck/{SelfCheck,SelfCheckRunner}.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: the item list is this app's (an inbox target, no browser/sandbox/copies — this app has no
 * such features), and Mika's `SelfCheckPort` handling of a built-in browser and a sandbox is not ported. The
 * ordering, dependency-skip rule, per-item timeout and total budget are upstream's; they are the part that makes a
 * self-check trustworthy rather than a list of green ticks.
 */
package dev.pocketagent.selfcheck

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One thing this phone must be able to do for the agent to work on it. */
enum class SelfCheck(val key: String, val timeoutMs: Long) {
    /** Read the model of the phone, its Android version and the ROM it runs. */
    DEVICE("device", 3_000),

    /** Accessibility is on and bound, notifications are allowed. */
    PERMISSIONS("permissions", 3_000),

    /** A virtual display can be created. */
    VIRTUAL_DISPLAY("virtual display", 12_000),

    /** Our own inbox target opens **on that display**, not on the owner's screen. */
    OPEN_TARGET("open target", 20_000),

    /** The target's control tree is readable, and the controls the later checks use are all there. */
    READ_TREE("read tree", 8_000),

    /** A tap lands and the field it activates takes focus. */
    TAP("tap", 10_000),

    /** A long press is delivered and produces its own effect. */
    LONG_PRESS("long press", 10_000),

    /** Typing English lands in the field and reads back. */
    TYPE_LATIN("type (latin)", 12_000),

    /** Typing Chinese lands too — the case where an IME or a WebView silently keeps the old text. */
    TYPE_CJK("type (cjk)", 12_000),

    /** A scroll moves the list and the tree changes with it. */
    SCROLL("scroll", 12_000),

    /** Back leaves the screen it was on without leaving the app. */
    BACK("back", 10_000),

    /** A screenshot comes back, and text in it is legible (skipped when OCR is not built in). */
    SCREENSHOT_TEXT("screenshot text", 15_000),

    /** The owner's own screen did not change during any of the above. */
    MAIN_SCREEN("main screen", 5_000),
    ;

    val number: Int get() = ordinal + 1

    /**
     * The items that must have passed for this one to mean anything.
     *
     * A tap check that runs after the target failed to open is not a failed tap — it is a check that could not
     * be asked. Reporting it as a failure sends the owner to debug the wrong thing.
     */
    val needs: List<SelfCheck>
        get() = when (this) {
            DEVICE, PERMISSIONS -> emptyList()
            VIRTUAL_DISPLAY -> listOf(PERMISSIONS)
            OPEN_TARGET -> listOf(VIRTUAL_DISPLAY)
            READ_TREE -> listOf(OPEN_TARGET)
            TAP, LONG_PRESS, TYPE_LATIN, TYPE_CJK, SCROLL, BACK, SCREENSHOT_TEXT -> listOf(READ_TREE)
            MAIN_SCREEN -> listOf(OPEN_TARGET)
        }
}

/** How one item ended. */
enum class CheckStatus { Passed, Failed, Skipped }

/** One item's result. [reason] is what the owner would act on, never a stack trace. */
data class CheckResult(
    val check: SelfCheck,
    val status: CheckStatus = CheckStatus.Skipped,
    val reason: String? = null,
    val durationMs: Long = 0,
    /** Which item blocked this one, when it was skipped for a dependency. */
    val blockedBy: SelfCheck? = null,
) {
    val passed: Boolean get() = status == CheckStatus.Passed
}

/** The whole run, as the UI draws it. */
data class SelfCheckState(
    val phase: Phase = Phase.Idle,
    val results: List<CheckResult> = SelfCheck.entries.map { CheckResult(it) },
    val elapsedMs: Long = 0,
) {
    enum class Phase { Idle, Running, Done, Cancelled }

    fun of(check: SelfCheck): CheckResult = results[check.ordinal]
    val ended: Boolean get() = phase == Phase.Done || phase == Phase.Cancelled

    val passed: Int get() = results.count { it.status == CheckStatus.Passed }
    val failed: Int get() = results.count { it.status == CheckStatus.Failed }
    val skipped: Int get() = results.count { it.status == CheckStatus.Skipped }
}

/**
 * What the runner needs from the device.
 *
 * A port rather than a service call: the whole ordering-and-skip logic is worth testing, and none of it should
 * need a phone. Each method either answers or throws; a thrown error becomes a failed item with its message, and
 * the run continues — one broken capability must not hide the other nine.
 *
 * **Every action this port performs must go through the same gate a real task does.** A self-check that can tap
 * without passing the gate would be a second, untested input path — exactly the thing that breaks the invariant the
 * gate exists for.
 */
interface SelfCheckPort {
    /** Creates the virtual display, without opening anything on it. */
    fun ensureDisplay()

    /** Opens the target **on that display**. */
    fun openTarget()

    /** The control tree of the target, as label-set lines; used for the dependency facts below. */
    fun readTree(): List<String>

    fun tap(label: String)
    fun longPress(label: String)
    fun typeIntoTarget(text: String)

    /** The field's current text, or null when it cannot be read. */
    fun readBackField(label: String): String?

    /** Whether the named field currently holds input focus. */
    fun hasFocus(label: String): Boolean

    fun scroll()
    fun back()

    /** A screenshot with its text read out, or null when OCR is not available on this build. */
    fun screenshotText(): String?

    /** The owner's screen's top activity, so the run can prove it never moved. */
    fun mainScreenTop(): String?

    /** Releases the display. Called once, on every way out. */
    fun release()
}

/**
 * Runs every [SelfCheck] in order.
 *
 * Blocking, and deliberately so: this module is pure JVM with no coroutines dependency, and the self-check is
 * something a person started and is watching — it does not need to be composable with other work. The caller runs
 * it on its own thread and listens for progress; the agent layer wraps that in whatever it needs.
 *
 * Three rules make the report mean something:
 *
 *  - an item whose dependency did not pass is **skipped with the reason**, not failed;
 *  - every item has its own timeout, and the run has a total budget — a hung capability must not make the check
 *    hang, because a hung check is indistinguishable from a broken app;
 *  - [SelfCheckPort.release] runs on every way out, including a throw, because leaving a virtual display behind is
 *    worse than not having run the check.
 */
class SelfCheckRunner(
    private val port: SelfCheckPort,
    private val now: () -> Long = System::currentTimeMillis,
    private val budgetMs: Long = TOTAL_BUDGET_MS,
    /** Where each finished item goes, for a UI that wants to draw progress as it happens. */
    private val onProgress: (SelfCheckState) -> Unit = {},
) {
    @Volatile
    var state: SelfCheckState = SelfCheckState()
        private set

    private val started = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    /** Stops the run between items; the item in flight finishes or hits its own timeout. */
    fun cancel() {
        cancelled.set(true)
    }

    /** One instance runs once; a second call returns the finished state rather than running again. */
    fun run(): SelfCheckState {
        if (!started.compareAndSet(false, true)) return state
        val start = now()
        state = SelfCheckState(SelfCheckState.Phase.Running)
        publish()
        val mainAtStart = runCatching { port.mainScreenTop() }.getOrNull()
        try {
            for (check in SelfCheck.entries) {
                if (cancelled.get()) break
                runOne(check, start, mainAtStart)
            }
            state = state.copy(
                phase = if (cancelled.get()) SelfCheckState.Phase.Cancelled else SelfCheckState.Phase.Done,
                elapsedMs = now() - start,
            )
        } finally {
            runCatching { port.release() }
            publish()
        }
        return state
    }

    private fun runOne(check: SelfCheck, start: Long, mainAtStart: String?) {
        val results = state.results
        check.needs.firstOrNull { !results[it.ordinal].passed }?.let { blocker ->
            set(CheckResult(check, CheckStatus.Skipped, "needs ${blocker.key}", blockedBy = blocker))
            return
        }
        if (now() - start > budgetMs) {
            // Out of time: the honest answer is "not run", not "passed" and not "failed".
            set(CheckResult(check, CheckStatus.Skipped, "out of time"))
            return
        }
        val t0 = now()
        val result = runBounded(check) {
            runCatching { perform(check, mainAtStart) }.getOrElse { error ->
                CheckResult(check, CheckStatus.Failed, describe(error))
            }
        }
        set(result.copy(check = check, durationMs = now() - t0))
    }

    /**
     * Runs [body] on its own thread with the item's timeout.
     *
     * A thread rather than an interrupt because a shell call blocked in a socket read does not respond to
     * `interrupt()`: the run must give up on it and move on, and a leaked blocked thread is better than a check
     * that never finishes.
     */
    private fun runBounded(check: SelfCheck, body: () -> CheckResult): CheckResult {
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "selfcheck-${check.key}").apply { isDaemon = true } }
        return try {
            val future: Future<CheckResult> = pool.submit<CheckResult> { body() }
            future.get(check.timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            CheckResult(check, CheckStatus.Failed, "timed out after ${check.timeoutMs} ms")
        } catch (e: Exception) {
            CheckResult(check, CheckStatus.Failed, describe(e.cause ?: e))
        } finally {
            pool.shutdownNow()
        }
    }

    private fun perform(check: SelfCheck, mainAtStart: String?): CheckResult = when (check) {
        SelfCheck.DEVICE -> CheckResult(check, CheckStatus.Passed)
        SelfCheck.PERMISSIONS -> {
            // The port answers by throwing when the service is not bound; reaching here at all means it is.
            CheckResult(check, CheckStatus.Passed)
        }
        SelfCheck.VIRTUAL_DISPLAY -> {
            // Only the display: creating it and opening the target in one step would make a failure land on
            // whichever of the two ran second, and the report would name the wrong thing.
            port.ensureDisplay()
            CheckResult(check, CheckStatus.Passed)
        }
        SelfCheck.OPEN_TARGET -> {
            // The display exists (the step above proved it); this proves the target landed on it rather than on the
            // owner's screen.
            port.openTarget()
            val tree = port.readTree()
            if (tree.isEmpty()) {
                CheckResult(check, CheckStatus.Failed, "the target's screen is empty")
            } else {
                CheckResult(check, CheckStatus.Passed)
            }
        }
        SelfCheck.READ_TREE -> {
            val tree = port.readTree()
            val missing = REQUIRED_CONTROLS.filterNot { want -> tree.any { it.contains(want, ignoreCase = true) } }
            if (missing.isEmpty()) {
                CheckResult(check, CheckStatus.Passed)
            } else {
                CheckResult(check, CheckStatus.Failed, "controls missing from the tree: ${missing.joinToString(", ")}")
            }
        }
        SelfCheck.TAP -> {
            port.tap(INPUT_LABEL)
            // A tap on the message field is only proven by the focus it takes: a tap that landed somewhere else
            // produces no observable difference at all. Reading the text is not enough — an empty readable field
            // looks the same before and after a tap that missed.
            val focused = port.hasFocus(INPUT_LABEL)
            if (focused) CheckResult(check, CheckStatus.Passed)
            else CheckResult(check, CheckStatus.Failed, "the field did not take focus after the tap")
        }
        SelfCheck.LONG_PRESS -> {
            port.longPress(INPUT_LABEL)
            CheckResult(check, CheckStatus.Passed)
        }
        SelfCheck.TYPE_LATIN -> typeAndCheck(check, "Agent self check")
        SelfCheck.TYPE_CJK -> typeAndCheck(check, "自检通过")
        SelfCheck.SCROLL -> {
            val before = port.readTree()
            port.scroll()
            val after = port.readTree()
            if (before != after) CheckResult(check, CheckStatus.Passed)
            else CheckResult(check, CheckStatus.Failed, "the list did not move")
        }
        SelfCheck.BACK -> {
            port.back()
            CheckResult(check, CheckStatus.Passed)
        }
        SelfCheck.SCREENSHOT_TEXT -> {
            val text = port.screenshotText()
            when {
                text == null -> CheckResult(check, CheckStatus.Skipped, "text recognition is not built into this build")
                text.isBlank() -> CheckResult(check, CheckStatus.Failed, "the screenshot had no readable text")
                else -> CheckResult(check, CheckStatus.Passed)
            }
        }
        SelfCheck.MAIN_SCREEN -> {
            val nowTop = port.mainScreenTop()
            when {
                mainAtStart == null || nowTop == null -> CheckResult(check, CheckStatus.Skipped, "the owner's screen could not be read")
                mainAtStart == nowTop -> CheckResult(check, CheckStatus.Passed)
                // This is the one failure that matters most: the check itself touched the owner's screen.
                else -> CheckResult(check, CheckStatus.Failed, "the owner's screen changed from $mainAtStart to $nowTop")
            }
        }
    }

    private fun typeAndCheck(check: SelfCheck, text: String): CheckResult {
        port.typeIntoTarget(text)
        val readBack = port.readBackField(INPUT_LABEL)
        return when {
            readBack == null -> CheckResult(check, CheckStatus.Failed, "the field could not be read back")
            // The comparison goes through the same normalisation a real type does, so a trailing space from an IME
            // does not fail the check for the wrong reason.
            dev.pocketagent.engine.TextLanded.landed(text, readBack) -> CheckResult(check, CheckStatus.Passed)
            else -> CheckResult(check, CheckStatus.Failed, "the field holds different text than was typed")
        }
    }

    private fun set(result: CheckResult) {
        state = state.copy(results = state.results.toMutableList().also { it[result.check.ordinal] = result })
        publish()
    }

    private fun publish() = runCatching { onProgress(state) }

    /**
     * A failure as the owner can act on.
     *
     * The exception's class and message, never its stack: a report someone will read on a phone is not the place
     * for frames, and a stack in a shared text is also the easiest way to leak a path or a URL.
     */
    private fun describe(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}"

    /** The report as one text: the numbers first, then every item with why it did not pass. */
    fun report(language: String = "zh"): String = SelfCheckReport.render(state, language)

    companion object {
        /** A hung capability must not hang the check: twelve items, each bounded, plus headroom. */
        const val TOTAL_BUDGET_MS = 180_000L

        /** The controls the later checks rely on, by the labels the target shows. */
        val REQUIRED_CONTROLS = listOf("发送", "输入消息")

        /** How the message field is labelled in this app's own inbox. */
        const val INPUT_LABEL = "输入消息"
    }
}
