package dev.pocketagent.agent.display

import dev.pocketagent.agent.TextKey
import dev.pocketagent.contracts.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * M02: what a running task is doing, or waiting for, in terms the task card can show.
 *
 * The loop already knows these phases; before this type they only reached the run record, which is read after the
 * run. The owner stared at a card with no line while a page with no accessibility tree sat there for 90 seconds
 * (vivo, 2026-11-20): the run was *working*, and the UI had nothing to say so.
 *
 * A progress event is deliberately **not** a sentence. [phase] and [reason] are wire values the UI projects onto
 * its own copy; an unknown reason is then a missing row, never a blank card with nothing to explain.
 *
 * [sinceMs] is when this phase+reason started (the run's injected clock), so a card can show "for 8 s" without its
 * own timer. [attempt] counts how many times this same phase+reason has been published since it last changed:
 * 1 on entry, 2 after the first throttled repeat.
 */
data class RunProgress(
    /** The run this event belongs to; a late event from a cancelled run must never touch a newer card. */
    val runId: String,
    val phase: RunPhase,
    /** Why the loop is waiting, when it is waiting. Null for a phase that is just doing something. */
    val reason: WaitReason? = null,
    /** The app the owner knows, not the package id: it is what the sentence says. */
    val app: String? = null,
    /** When this phase+reason started, on the run's clock. */
    val sinceMs: Long = 0L,
    /** 1 on entry; grows when the same phase+reason is republished after the throttle window. */
    val attempt: Int = 1,
)

/**
 * What the run is doing. The names are the loop's own, not sentences: copy lives in the resources.
 *
 * `Connecting` and `OpeningTarget` are produced before the loop runs (session side); the rest are the loop's. The
 * UI shows one line per phase, so "the card says what is happening" is one mapping rather than one per screen.
 */
enum class RunPhase {
    /** Finding the phone-control helper and getting the task's display ready. */
    Connecting,

    /** Creating the task's screen and launching the target on it. */
    OpeningTarget,

    /** The page is there but has nothing actionable yet (a list still filling in). */
    WaitingForContent,

    /** Reading the screen: the accessibility tree, or the picture when the tree cannot describe the page. */
    ReadingScreen,

    /** Asking the model what to do next. */
    Planning,

    /** Dispatching the chosen action through the gate. */
    Executing,

    /** Re-reading the screen to judge whether the action changed it. */
    Verifying,

    /** Backing out of a stall with a different approach. */
    Recovering,

    /** Waiting for the owner: an approval, an answer, or the phone to be unlocked. */
    AwaitingOwner,

    /** The run is over. Emitted once, on every way out. */
    Finished,
}

/**
 * Why the run is waiting. One sentence per reason lives in `res/values` and `res/values-en`, so a reason is never
 * shown as a log word (`NO_VIEW`, `elements=0`).
 *
 * Not every reason is emitted by every build yet: the enum is the vocabulary M02 fixes, and later work (M06 vision,
 * M07 cross-app, M08 drafts) fills in the ones it owns. The text test walks the whole enum so a missing translation
 * is a build failure rather than a blank line on a Chinese phone.
 */
enum class WaitReason {
    /** Wireless debugging is off, so the hidden screen cannot be created. */
    WirelessDebuggingOff,

    /** There is no window of the task's app on the display yet. */
    NoWindow,

    /** The page is drawn, but the tree has no actionable node yet (usually a list still loading). */
    ElementsMissing,

    /** The capture path could not produce a frame of the task's display. */
    ScreenshotUnavailable,

    /** The page blocks screenshots (FLAG_SECURE), so neither the tree nor the picture can be read. */
    ProtectedWindow,

    /** The model call has been running long enough that the card should say it is still thinking. */
    ModelSlow,

    /** Waiting for the owner to confirm a draft. */
    ConfirmDraft,

    /** Waiting for the owner to unlock the phone. */
    Unlock,

    /** The last action completed but the screen did not change. */
    NoEffect,

    /** The last action was dispatched but its outcome could not be verified, so it is not retried. */
    ResultUnknown,

    /** No hidden screen could be made, so the task runs on the owner's own screen. */
    MainDisplayFallback,

    /** M06b: the page has no tree and no readable text, and no usable vision provider exists to look at it. */
    VisionUnavailable,
}

/** The resource key for a wait reason. The mapping is exhaustive, so a new reason cannot ship without copy. */
val WaitReason.textKey: TextKey
    get() = when (this) {
        WaitReason.WirelessDebuggingOff -> TextKey.WaitWirelessDebuggingOff
        WaitReason.NoWindow -> TextKey.WaitNoWindow
        WaitReason.ElementsMissing -> TextKey.WaitElementsMissing
        WaitReason.ScreenshotUnavailable -> TextKey.WaitScreenshotUnavailable
        WaitReason.ProtectedWindow -> TextKey.WaitProtectedWindow
        WaitReason.ModelSlow -> TextKey.WaitModelSlow
        WaitReason.ConfirmDraft -> TextKey.WaitConfirmDraft
        WaitReason.Unlock -> TextKey.WaitUnlock
        WaitReason.NoEffect -> TextKey.WaitNoEffect
        WaitReason.ResultUnknown -> TextKey.WaitResultUnknown
        WaitReason.MainDisplayFallback -> TextKey.WaitMainDisplayFallback
        WaitReason.VisionUnavailable -> TextKey.WaitVisionUnavailable
        WaitReason.VisionUnavailable -> TextKey.WaitVisionUnavailable
    }

/** The resource name each reason's sentence must have. Exported for the copy test rather than duplicated there. */
val WaitReason.resourceName: String
    get() = when (this) {
        WaitReason.WirelessDebuggingOff -> "agent_wait_wireless_debugging_off"
        WaitReason.NoWindow -> "agent_wait_no_window"
        WaitReason.ElementsMissing -> "agent_wait_elements_missing"
        WaitReason.ScreenshotUnavailable -> "agent_wait_screenshot_unavailable"
        WaitReason.ProtectedWindow -> "agent_wait_protected_window"
        WaitReason.ModelSlow -> "agent_wait_model_slow"
        WaitReason.ConfirmDraft -> "agent_wait_confirm_draft"
        WaitReason.Unlock -> "agent_wait_unlock"
        WaitReason.NoEffect -> "agent_wait_no_effect"
        WaitReason.ResultUnknown -> "agent_wait_result_unknown"
        WaitReason.MainDisplayFallback -> "agent_wait_main_display_fallback"
        WaitReason.VisionUnavailable -> "agent_wait_vision_unavailable"
    }

/**
 * The one place progress is throttled.
 *
 * The UI rule: **the same phase+reason is published at most once a second; a reason change is immediate.** Without
 * the throttle a screen that takes a second to load would publish the same line every iteration, and the card would
 * animate while saying nothing new. Without the immediate change, "reading the screen" → "the capture failed"
 * would wait a second before the owner learned why nothing moves.
 *
 * [emit] may be called from the loop's own thread or from a slow-watch timer. It must be quick and must not call
 * back into [post]: [EngineSession][dev.pocketagent.agent.EngineSession] posts to Main, and a test collects into a
 * list.
 */
internal class RunProgressReporter(
    private val runId: String,
    private val app: String?,
    private val clock: Clock,
    private val timers: CoroutineScope,
    private val emit: (RunProgress) -> Unit,
    private val throttleMs: Long = 1_000L,
) {
    private val lock = Any()
    private var current: RunProgress? = null

    /** When the last event was actually published; the throttle measures against this, not against `sinceMs`. */
    private var publishedAt: Long = Long.MIN_VALUE / 2

    /** Publishes [phase]/[reason], unless the same pair was published less than [throttleMs] ago. */
    fun post(phase: RunPhase, reason: WaitReason? = null) {
        val now = clock.now()
        synchronized(lock) {
            val previous = current
            val same = previous != null && previous.phase == phase && previous.reason == reason
            if (same && now - publishedAt < throttleMs) return
            val next = RunProgress(
                runId = runId,
                phase = phase,
                reason = reason,
                app = app,
                sinceMs = if (same) previous.sinceMs else now,
                attempt = if (same) previous.attempt + 1 else 1,
            )
            current = next
            publishedAt = now
            emit(next)
        }
    }

    /**
     * Starts a one-shot timer: if the run is **still** in [still]/[stillReason] after [afterMs], publish
     * [report]/[reportReason]. Returns a handle that cancels the timer.
     *
     * Used for the two waits that are only visible by *duration*: a model call that has not answered yet
     * ([WaitReason.ModelSlow]) and a gate call that has become a wait for a person. The timer is on the shared
     * default dispatcher, not the loop's single thread, because the loop thread is inside a blocking model or gate
     * call while this needs to fire — a coroutine on the loop's own dispatcher would only wake after the answer,
     * which is exactly the moment the notice would be wrong.
     */
    fun slowAfter(
        afterMs: Long,
        still: RunPhase,
        stillReason: WaitReason?,
        report: RunPhase,
        reportReason: WaitReason? = null,
    ): () -> Unit {
        val job = timers.launch {
            delay(afterMs)
            val unchanged = synchronized(lock) {
                val at = current
                at != null && at.phase == still && at.reason == stillReason
            }
            if (unchanged) post(report, reportReason)
        }
        return { job.cancel() }
    }

    /** The run is over: one final event. Not throttled — a phase change is always immediate. */
    fun finish() = post(RunPhase.Finished)
}
