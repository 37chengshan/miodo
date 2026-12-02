package dev.pocketagent.appui

import android.content.Context
import android.content.Intent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.ScreenActual
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.m0c.AppLocale
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.ui.CapsuleCallbacks
import dev.pocketagent.m0c.ui.CapsuleFollowUpMode
import dev.pocketagent.m0c.ui.CapsuleHostState
import dev.pocketagent.m0c.ui.CapsulePhase
import dev.pocketagent.m0c.ui.CapsuleStep
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Asks the chat page to open the full-screen live viewer (the overlay was tapped from another app). */
object LiveRequests { val open = MutableStateFlow(false) }

/**
 * Coordinates M2's unified accessibility capsule host ([M0cService.capsuleHost]) between virtual-display
 * ([LiveOverlay]) and main-screen ([MainScreenBall]) observers so state transitions never overwrite each other.
 */
/** A ball that only reports an ended task; the app itself shows that ending. */
internal fun leavesWhenOwnerReturns(phase: CapsulePhase): Boolean =
    phase == CapsulePhase.COMPLETED || phase == CapsulePhase.FAILED

internal object CapsuleHostCoordinator {
    enum class Source { None, Virtual, Main }

    @Volatile
    private var owner: Source = Source.None

    fun bind(session: AgentSession, openApp: () -> Unit) {
        val host = M0cService.instance?.capsuleHost ?: return
        host.bindCallbacks(
            object : CapsuleCallbacks {
                override fun onTogglePause() = session.stop()
                override fun onStop() = session.stop()
                override fun onHandBack() {
                    if (session.waitingForOwner.value != null) {
                        session.ownerHandled()
                    } else {
                        session.closeScreen()
                    }
                }
                override fun onSelectOption(optionId: String) {
                    when (optionId) {
                        "done" -> session.ownerHandled()
                        "finish" -> session.ownerFinished()
                        "skip" -> session.ownerSkipped()
                        "takeover" -> session.takeOver()
                        "stop" -> session.stop()
                    }
                }
                override fun onOpenApp() = openApp()
                override fun onCaptureScreenshot() {
                    val bmp = session.liveFrame.value?.image
                    val bytes = if (bmp != null && !bmp.isRecycled) {
                        java.io.ByteArrayOutputStream().use { out ->
                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                            out.toByteArray()
                        }
                    } else {
                        null
                    }
                    host.updateScreenshot(bytes)
                }
                override fun onSendFollowUp(text: String, mode: CapsuleFollowUpMode) {
                    val trimmed = text.trim()
                    if (trimmed.isEmpty()) return
                    if (mode == CapsuleFollowUpMode.STEER && session.steer(trimmed)) return
                    session.send(trimmed)
                }
            },
        )
    }

    fun publishRunning(
        source: Source,
        task: Row.Task,
        stepText: String,
        needsYou: Boolean,
    ) {
        owner = source
        val host = M0cService.instance?.capsuleHost ?: return
        val phase = if (needsYou) CapsulePhase.WAITING_OWNER else CapsulePhase.RUNNING
        val mappedSteps = task.steps.mapIndexed { idx, step ->
            CapsuleStep(
                title = step.text,
                done = step.state == StepState.Done,
                current = idx == task.steps.lastIndex && step.state != StepState.Done,
            )
        }
        host.publish(
            CapsuleHostState(
                phase = phase,
                taskTitle = task.title,
                currentAction = stepText,
                steps = mappedSteps,
                canHandBack = needsYou,
            ),
        )
    }

    fun publishFinish(source: Source, ok: Boolean, text: String) {
        if (owner != source && owner != Source.None) return
        owner = Source.None
        val host = M0cService.instance?.capsuleHost ?: return
        val phase = if (ok) CapsulePhase.COMPLETED else CapsulePhase.FAILED
        host.publish(CapsuleHostState(phase = phase, statusMessage = text))
        // U10 (tt 11-30): the ball said done / failed and then stayed over the owner's other apps for good — the
        // unified host never got the old capsule's "say it for a moment, then go", and the capsule's own finish is
        // skipped while the host shows. Same moment as the capsule; an opened card or a new task keeps it.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            val now = host.state.value
            if (owner == Source.None && now.phase == phase && now.statusMessage == text && !now.expanded) host.hide()
        }, FINISH_SHOWN_MS)
    }

    private const val FINISH_SHOWN_MS = 1_800L

    /**
     * U12 (vivo 12-01): the owner is back in the app, where the card already says how the task ended. A done / failed
     * ball still out — the 1.8 s exit above is skipped once it was opened — must not sit on the home or call page.
     * Only a finished ball: a running or waiting one belongs to its owner's rules.
     */
    fun ownerInApp() {
        if (owner != Source.None) return
        val host = M0cService.instance?.capsuleHost ?: return
        if (leavesWhenOwnerReturns(host.state.value.phase)) host.hide()
    }

    fun hide(source: Source) {
        if (owner != source && owner != Source.None) return
        owner = Source.None
        M0cService.instance?.capsuleHost?.hide()
    }
}

/**
 * Unified accessibility-overlay capsule binding for tasks running on a virtual display while the user leaves Miodo.
 *
 * Replaces the legacy `TYPE_APPLICATION_OVERLAY` WindowManager path (`SYSTEM_ALERT_WINDOW`) with M2's unified
 * `TYPE_ACCESSIBILITY_OVERLAY` host (`M0cService.instance?.capsuleHost` / `capsuleUi`), eliminating overlay permission friction.
 */
class LiveOverlay(context: Context) {
    private val ctx = context.applicationContext
    private var showingOnCapsule = false

    fun bind(session: AgentSession, shown: StateFlow<Boolean>) {
        MainScope().launch {
            val pictures = combine(session.liveFrame, session.liveStream, session.screenStatus) { f, s, screen ->
                livePictures(f, s, screen.actual)
            }
            combine(session.state, pictures, shown, session.agentScreen, session.screenStatus) { ui, (f, s), inApp, held, screen ->
                Triple(ui, (f != null || s != null), Triple(inApp, held, screen.actual))
            }.collect { (ui, hasPicture, meta) ->
                val (inApp, held, actual) = meta
                if (actual == ScreenActual.Main) {
                    // Main-screen tasks are bound via MainScreenBall to the same accessibility capsule host.
                    if (showingOnCapsule) {
                        showingOnCapsule = false
                        CapsuleHostCoordinator.hide(CapsuleHostCoordinator.Source.Virtual)
                        M0cService.instance?.capsuleUi?.hideStep()
                    }
                    return@collect
                }
                val service = M0cService.instance ?: return@collect
                val capsule = service.capsuleUi
                CapsuleHostCoordinator.bind(session, ::openApp)
                val localized = AppLocale.context(ctx)
                val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
                val active = task != null && (task.state == TaskState.Running || task.state == TaskState.NeedsYou || task.state == TaskState.YourTurn)
                val allowed = enabled(ctx) && !inApp

                when {
                    active && (hasPicture || actual == ScreenActual.Virtual) && allowed -> {
                        val needsYou = task.state == TaskState.NeedsYou || task.state == TaskState.YourTurn || ui.waiting != null
                        val stepText = if (needsYou) {
                            localized.getString(R.string.ball_needs_you)
                        } else {
                            (task.steps.lastOrNull { it.state != StepState.Done } ?: task.steps.lastOrNull())?.text
                                ?: task.title
                        }
                        showingOnCapsule = true
                        CapsuleHostCoordinator.publishRunning(CapsuleHostCoordinator.Source.Virtual, task, stepText, needsYou)
                        capsule.showStep(stepText, needsYou) { session.stop() }
                    }
                    !active && held != null && allowed -> {
                        showingOnCapsule = true
                        val holdingMsg = localized.getString(R.string.live_holding_app, held.label)
                        service.capsuleHost.publish(
                            CapsuleHostState(
                                phase = CapsulePhase.RUNNING,
                                taskTitle = held.label,
                                currentAction = holdingMsg,
                            ),
                        )
                        capsule.showStep(holdingMsg, needsYou = false) {
                            session.closeScreen()
                        }
                    }
                    showingOnCapsule && !inApp && task != null && !active -> {
                        showingOnCapsule = false
                        val ok = task.state == TaskState.Done
                        val msg = when (task.state) {
                            TaskState.Done -> localized.getString(R.string.ball_done)
                            TaskState.Stopped -> localized.getString(R.string.ball_stopped)
                            else -> localized.getString(R.string.ball_failed)
                        }
                        CapsuleHostCoordinator.publishFinish(CapsuleHostCoordinator.Source.Virtual, ok, msg)
                        capsule.finishStep(ok, msg)
                    }
                    showingOnCapsule -> {
                        showingOnCapsule = false
                        CapsuleHostCoordinator.hide(CapsuleHostCoordinator.Source.Virtual)
                        capsule.hideStep()
                    }
                }
            }
        }
    }

    private fun openApp() {
        LiveRequests.open.value = true
        val intent = Intent(ctx, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        runCatching { ctx.startActivity(intent) }
    }

    companion object {
        private const val PREFS = "app"
        private const val KEY = "live_overlay"
        /** Owner preference in Settings; unified accessibility overlay requires no SYSTEM_ALERT_WINDOW grant. */
        fun enabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)
        fun setEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
    }
}

/**
 * Touch-intercepting container retained for floating overlay/capsule host drag gestures (tested by `LiveOverlayDragTest`).
 */
internal class DragFrame(ctx: Context) : FrameLayout(ctx) {
    var onMove: (Int, Int) -> Unit = { _, _ -> }
    /** Called with the release's horizontal speed, px/s. */
    var onRelease: (Float) -> Unit = {}
    private var tracker: VelocityTracker? = null
    var onDragStart: () -> Unit = {}
    var onResize: (Int, Int) -> Unit = { _, _ -> }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw != 0 && (w != oldw || h != oldh)) post { onResize(width, height) }
    }
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    var isDragging = false
        private set

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX
                downY = e.rawY
                lastX = downX
                lastY = downY
                isDragging = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain()
            }
            MotionEvent.ACTION_MOVE -> if (!isDragging && hypot(e.rawX - downX, e.rawY - downY) > slop) {
                MotionEvent.obtain(e).also { cancel ->
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
                onDragStart()
                isDragging = true
            }
        }
        if (action != MotionEvent.ACTION_CANCEL) {
            MotionEvent.obtain(e).also { raw ->
                raw.setLocation(e.rawX, e.rawY)
                tracker?.addMovement(raw)
                raw.recycle()
            }
        }
        if (isDragging && action == MotionEvent.ACTION_MOVE) {
            onMove((e.rawX - lastX).roundToInt(), (e.rawY - lastY).roundToInt())
            lastX = e.rawX
            lastY = e.rawY
            return true
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            val dragging = isDragging
            val velocity = tracker?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
            tracker?.recycle()
            tracker = null
            isDragging = false
            if (dragging) {
                onRelease(if (action == MotionEvent.ACTION_UP) velocity else 0f)
                return true
            }
        }
        return super.dispatchTouchEvent(e) || action == MotionEvent.ACTION_DOWN
    }
}

/**
 * What the live window may show. A picture of the owner's own screen is never shown in a window on that same screen.
 */
internal fun livePictures(
    frame: LiveFrame?,
    stream: dev.pocketagent.agent.LiveStream?,
    actual: ScreenActual,
): Pair<LiveFrame?, dev.pocketagent.agent.LiveStream?> =
    if (actual == ScreenActual.Main) null to null
    else frame?.takeIf { it.displayId != android.view.Display.DEFAULT_DISPLAY } to stream
