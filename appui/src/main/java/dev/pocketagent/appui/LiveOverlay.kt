package dev.pocketagent.appui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.appui.glass.rememberReducedMotion
import androidx.compose.ui.graphics.Color
import dev.pocketagent.appui.ui.AppearancePrefs
import dev.pocketagent.appui.ui.MiodoTheme
import dev.pocketagent.appui.ui.ThemeMode
import dev.pocketagent.appui.ui.liveFormMotion
import dev.pocketagent.appui.ui.LiveCapsule
import dev.pocketagent.appui.ui.LiveMiniWindow
import dev.pocketagent.appui.ui.LiveStatus
import dev.pocketagent.appui.ui.Tint
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Asks the chat page to open the full-screen live viewer (the overlay was tapped from another app). */
object LiveRequests { val open = MutableStateFlow(false) }

/**
 * The live window when the owner leaves the app (VD-UI-ALIGN v1 C): the same mini window / capsule, drawn over other
 * apps, draggable, snapping to the nearer side. Shown only while a task runs on the agent's own screen (there is a
 * live picture), our screen is not showing, Android allows drawing over apps, and the owner has not turned it off.
 * Otherwise the task notification is the fallback. It sits on the owner's screen, never on the agent's display.
 */
class LiveOverlay(context: Context) {
    private val ctx = context.applicationContext
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private var view: DragFrame? = null
    private var owner: Owner? = null
    private var edgeAnimator: EdgeSpring? = null
    private var placed = false
    private val placement = ctx.getSharedPreferences("live_placement", Context.MODE_PRIVATE)
    /** Which side the owner last left it on; a resize (collapse/expand) keeps it against that side. */
    private var rightSide by mutableStateOf(placement.getBoolean("overlay_right", true))
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START; title = "Miodo live" }
    private val frame = MutableStateFlow<LiveFrame?>(null)
    private val stream = MutableStateFlow<dev.pocketagent.agent.LiveStream?>(null)
    private val status = MutableStateFlow(LiveStatus(null, false))

    private data class Overlaid(val ui: dev.pocketagent.agent.AgentUiState, val f: LiveFrame?, val inApp: Boolean, val held: dev.pocketagent.agent.AgentScreen?)
    private var closeScreen: () -> Unit = {}

    fun bind(session: AgentSession, shown: StateFlow<Boolean>) {
        closeScreen = { session.closeScreen() }
        MainScope().launch {
            // One combine carries the live pictures already sorted out, so a change of screen alone also closes the window.
            val pictures = combine(session.liveFrame, session.liveStream, session.screenStatus) { f, s, screen -> livePictures(f, s, screen.actual) }
            combine(session.state, pictures, shown, session.agentScreen) { ui, (f, s), inApp, held ->
                stream.value = s; Overlaid(ui, f, inApp, held)
            }.collect { (ui, f, inApp, held) ->
                val task = ui.rows.lastOrNull { it is Row.Task } as? Row.Task
                val live = (f != null || stream.value != null) && task != null && (task.state == TaskState.Running || task.state == TaskState.NeedsYou)
                // G6: a finished task that left its app open keeps a capsule up ("Notion 还开着"), closable from there.
                if (!live && held != null && !inApp && allowed()) {
                    frame.value = null
                    status.value = LiveStatus(null, needsYou = false, holding = held.label)
                    show(); return@collect
                }
                if (!live || inApp || !allowed()) { hide(); return@collect }
                frame.value = f
                status.value = LiveStatus(
                    step = (task!!.steps.lastOrNull { it.state != StepState.Done } ?: task.steps.lastOrNull())?.text,
                    needsYou = task.state == TaskState.NeedsYou || ui.waiting != null)
                show()
            }
        }
    }

    private fun allowed() = Settings.canDrawOverlays(ctx) && enabled(ctx)

    private fun show() {
        if (view != null) return
        val dm = ctx.resources.displayMetrics
        val edge = (12 * dm.density).roundToInt()
        // First time on the right, a little below the top; after that wherever the owner left it.
        if (!placed) { params.x = dm.widthPixels - ((112 + 20) * dm.density).roundToInt() - edge + (10 * dm.density).roundToInt(); params.y = (dm.heightPixels * placement.getFloat("overlay_y", .18f).coerceIn(0f, 1f)).roundToInt(); placed = true }
        val o = Owner().also { owner = it }
        val v = DragFrame(ctx)
        v.onDragStart = { edgeAnimator?.cancel(); edgeAnimator = null }
        v.onMove = { dx, dy ->
            params.x += dx; params.y = (params.y + dy).coerceIn(0, (dm.heightPixels - v.height).coerceAtLeast(0))
            runCatching { wm.updateViewLayout(v, params) }
        }
        v.onRelease = { vx ->
            // feel: the side is where the window would coast to (x + v·0.5 s), so a flick toward the far side crosses.
            rightSide = dev.pocketagent.appui.ui.Physics.project((params.x + v.width / 2).toFloat(), vx) > dm.widthPixels / 2
            placement.edit().putBoolean("overlay_right", rightSide)
                .putFloat("overlay_y", params.y.toFloat() / dm.heightPixels.coerceAtLeast(1)).apply()
            snapTo(v, if (rightSide) dm.widthPixels - v.width - edge else edge, vx)
        }
        v.onResize = { w, h ->
            if (!v.isDragging) {
                edgeAnimator?.cancel()
                edgeAnimator = null
                params.x = if (rightSide) dm.widthPixels - w - edge else edge
                params.y = params.y.coerceIn(0, (dm.heightPixels - h).coerceAtLeast(0))
                if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, params) }
            }
        }
        v.setViewTreeLifecycleOwner(o); v.setViewTreeSavedStateRegistryOwner(o)
        v.addView(ComposeView(ctx).apply {
            setContent {
                val look = remember { AppearancePrefs(ctx) }
                val systemDark = isSystemInDarkTheme()
                val dark = when (look.mode) {
                    ThemeMode.System -> systemDark
                    ThemeMode.Light -> false
                    ThemeMode.Dark -> true
                }
                val t = Tint(dark).let { base ->
                    base.copy(blue = Color(if (dark) look.accent.dark else look.accent.light))
                }
                MiodoTheme(dark = dark, tintOverride = t) {
                    val f by frame.collectAsState()
                    val s by status.collectAsState()
                    val st by stream.collectAsState()
                    OverlayBody(f, s, st, rightSide = rightSide, onOpen = ::openApp, onClose = { closeScreen() })
                }
            }
        })
        o.start()
        runCatching { wm.addView(v, params) }.onSuccess { view = v }.onFailure { o.stop(); owner = null }
    }

    private fun snapTo(v: android.view.View, x: Int, velocity: Float = 0f) {
        edgeAnimator?.cancel()
        edgeAnimator = null
        if (params.x == x) return
        if (!ValueAnimator.areAnimatorsEnabled()) {
            params.x = x
            if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, params) }
            return
        }
        edgeAnimator = EdgeSpring(params.x.toFloat(), velocity, x.toFloat()) { now ->
            if (v.isAttachedToWindow) {
                params.x = now.roundToInt()
                runCatching { wm.updateViewLayout(v, params) }
            }
        }.also { it.start() }
    }

    private fun hide() {
        edgeAnimator?.cancel()
        edgeAnimator = null
        view?.let { runCatching { wm.removeView(it) } }
        view = null
        owner?.stop(); owner = null
    }

    private fun openApp() {
        LiveRequests.open.value = true
        // FIX2: our own window belongs on the owner's display, never on a lease the loop is reading.
        val intent = Intent(ctx, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        val options = android.app.ActivityOptions.makeBasic().apply {
            setLaunchDisplayId(dev.pocketagent.agent.TargetLaunch.OWN_UI_DISPLAY)
        }
        runCatching { ctx.startActivity(intent, options.toBundle()) }
    }

    /** A window outside any activity still needs a lifecycle and saved state for Compose. */
    private class Owner : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry get() = saved.savedStateRegistry
        fun start() { saved.performRestore(null); registry.currentState = Lifecycle.State.RESUMED }
        fun stop() { registry.currentState = Lifecycle.State.DESTROYED }
    }

    companion object {
        private const val PREFS = "app"
        private const val KEY = "live_overlay"
        /** The owner's switch in Settings (on by default; Android's own "display over other apps" still applies). */
        fun enabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)
        fun setEnabled(ctx: Context, on: Boolean) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
    }
}

/**
 * Drags the whole overlay window by the finger's screen position. Compose's own drag reports positions relative to
 * the window, which moves under the finger, so the move is taken here, above Compose: past the touch slop the frame
 * takes the gesture, short touches still reach the buttons inside.
 */
internal class DragFrame(ctx: Context) : android.widget.FrameLayout(ctx) {
    var onMove: (Int, Int) -> Unit = { _, _ -> }
    /** Called with the release's horizontal speed, px/s. */
    var onRelease: (Float) -> Unit = {}
    private var tracker: android.view.VelocityTracker? = null
    var onDragStart: () -> Unit = {}
    var onResize: (Int, Int) -> Unit = { _, _ -> }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw != 0 && (w != oldw || h != oldh)) post { onResize(width, height) }
    }
    private val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f; private var downY = 0f; private var lastX = 0f; private var lastY = 0f
    var isDragging = false
        private set

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
        val action = e.actionMasked
        when (action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; lastX = downX; lastY = downY
                isDragging = false
                tracker?.recycle()
                tracker = android.view.VelocityTracker.obtain()
            }
            android.view.MotionEvent.ACTION_MOVE -> if (!isDragging && kotlin.math.hypot(e.rawX - downX, e.rawY - downY) > slop) {
                // Compose and the video view may disallow interception. Dispatch still sees the pointer
                // stream, so explicitly cancel the original child's tap once the gesture is a drag.
                android.view.MotionEvent.obtain(e).also { cancel ->
                    cancel.action = android.view.MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
                onDragStart()
                isDragging = true
            }
        }
        if (action != android.view.MotionEvent.ACTION_CANCEL) {
            android.view.MotionEvent.obtain(e).also { raw ->
                raw.setLocation(e.rawX, e.rawY)
                tracker?.addMovement(raw)
                raw.recycle()
            }
        }
        if (isDragging && action == android.view.MotionEvent.ACTION_MOVE) {
            onMove((e.rawX - lastX).roundToInt(), (e.rawY - lastY).roundToInt())
            lastX = e.rawX; lastY = e.rawY
            return true
        }
        if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
            val dragging = isDragging
            val velocity = tracker?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
            tracker?.recycle(); tracker = null
            isDragging = false
            if (dragging) {
                onRelease(if (action == android.view.MotionEvent.ACTION_UP) velocity else 0f)
                return true
            }
        }
        return super.dispatchTouchEvent(e) || action == android.view.MotionEvent.ACTION_DOWN
    }
}

@Composable
private fun OverlayBody(frame: LiveFrame?, status: LiveStatus, stream: dev.pocketagent.agent.LiveStream?, rightSide: Boolean, onOpen: () -> Unit, onClose: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val reduce = rememberReducedMotion()
    var collapsed by remember { mutableStateOf(false) }
    LaunchedEffect(status.needsYou) { if (status.needsYou) haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
    // Room for the shadow inside the window, which clips to its own bounds.
    // G6: nothing is running, the screen just holds an app: no picture to show, only the capsule that says so.
    if (status.holding != null) { Box(Modifier.padding(10.dp)) { LiveCapsule(status, onExpand = onOpen, onClose = onClose) }; return }
    Box(Modifier.padding(10.dp)) {
        val anchor = if (rightSide) androidx.compose.ui.Alignment.CenterEnd else androidx.compose.ui.Alignment.CenterStart
        AnimatedContent(collapsed, contentAlignment = anchor,
            transitionSpec = { liveFormMotion(reduce, rightSide) }, label = "overlayForm") { small ->
            val active = small == collapsed
            if (small) LiveCapsule(status, onExpand = { collapsed = false }, enabled = active)
            else LiveMiniWindow(frame, status, onOpen = onOpen, onCollapse = { collapsed = true },
                stream = if (active) stream else null, enabled = active)
        }
    }
}

/**
 * The overlay window's snap to its side, stepped on the display's frames: the same body as the in-app live window
 * (feel: m 1 · 3.6 Hz · ζ 0.9, stiffness 500), starting with the speed the finger let go at. A window outside any
 * activity has no Compose frame clock, so the spring is integrated here (semi-implicit Euler in 2 ms steps).
 */
private class EdgeSpring(private var x: Float, private var v: Float, private val target: Float, private val onFrame: (Float) -> Unit) :
    android.view.Choreographer.FrameCallback {
    private val k = 500f
    private val c = 2f * .9f * kotlin.math.sqrt(k)
    private var last = 0L
    private var running = false
    fun start() { running = true; android.view.Choreographer.getInstance().postFrameCallback(this) }
    fun cancel() { running = false; android.view.Choreographer.getInstance().removeFrameCallback(this) }
    override fun doFrame(now: Long) {
        if (!running) return
        var dt = if (last == 0L) 1f / 120f else ((now - last) / 1e9f).coerceIn(0f, 0.05f)
        last = now
        while (dt > 0f) {
            val h = minOf(dt, 0.002f)
            v += (-k * (x - target) - c * v) * h
            x += v * h
            dt -= h
        }
        if (kotlin.math.abs(x - target) < 0.5f && kotlin.math.abs(v) < 5f) { onFrame(target); running = false; return }
        onFrame(x)
        android.view.Choreographer.getInstance().postFrameCallback(this)
    }
}
/**
 * What the live window may show. A picture of the owner's own screen is never shown in a window on that same screen:
 * it would hold the window, which holds the picture, and so on without end (tt, vivo 11-23).
 */
internal fun livePictures(
    frame: LiveFrame?, stream: dev.pocketagent.agent.LiveStream?, actual: dev.pocketagent.agent.ScreenActual,
): Pair<LiveFrame?, dev.pocketagent.agent.LiveStream?> =
    if (actual == dev.pocketagent.agent.ScreenActual.Main) null to null else frame?.takeIf { it.displayId != android.view.Display.DEFAULT_DISPLAY } to stream

