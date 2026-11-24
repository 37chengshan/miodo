package dev.pocketagent.m0c.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/** Lifecycle + SavedState owner for a Compose tree that lives in a WindowManager window (no Activity). */
private class OverlayOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry

    fun start() {
        saved.performRestore(null)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun destroy() = registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
}

/**
 * The capsule window: TYPE_ACCESSIBILITY_OVERLAY, WRAP_CONTENT (it only covers what it draws),
 * docked to the right edge, vertically draggable by the ball.
 * Must be called on the main thread.
 */
class OverlayHost(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onAllow: () -> Unit,
    private val onDeny: () -> Unit,
    private val onStop: () -> Unit,
    private val onOpen: () -> Unit,
    /** Called when the set of placed buttons changes; read positions with [currentCenters]. */
    private val onButtons: (Set<CapsuleButton>) -> Unit,
) {
    val state = mutableStateOf<CapsuleState>(CapsuleState.Hidden)
    private var view: ComposeView? = null
    /** The language and light the window was built with; it is built again when either changes. */
    private var look: String? = null
    private fun lookNow(): Pair<Context, String> {
        val ctx = dev.pocketagent.m0c.AppLocale.context(context)
        val c = ctx.resources.configuration
        return ctx to c.locales.toLanguageTags() + (c.uiMode and Configuration.UI_MODE_NIGHT_MASK)
    }
    private var owner: OverlayOwner? = null
    private val coords = mutableMapOf<CapsuleButton, LayoutCoordinates>()
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        // Dock at the end edge of the current language direction, resolved to an absolute side.
        gravity = Gravity.TOP or Gravity.getAbsoluteGravity(Gravity.END, context.resources.configuration.layoutDirection)
        x = 0
        y = (context.resources.displayMetrics.heightPixels * 0.28f).toInt()
        title = TITLE
    }

    fun show(next: CapsuleState) {
        coords.clear()
        if (view != null && state.value is CapsuleState.Hidden && lookNow().second != look) destroy()
        if (next is CapsuleState.Review) liftForCard()
        state.value = next
        if (view == null) attach()
    }

    /** The task ended: say so for a moment (a tick or the reason), then go. */
    fun finish(ok: Boolean, text: String) {
        coords.clear()
        state.value = CapsuleState.Finished(ok, text)
        if (view == null) attach()
        val shown = state.value
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (state.value === shown) hide() }, FINISH_MS)
    }

    fun hide() {
        state.value = CapsuleState.Hidden
        coords.clear()
    }

    fun destroy() {
        view?.let { runCatching { windowManager.removeView(it) } }
        owner?.destroy()
        view = null
        owner = null
    }

    private fun attach() {
        val o = OverlayOwner().also { it.start() }
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val screenW = context.resources.displayMetrics.widthPixels
        val (words, now) = lookNow()
        look = now
        val v = ComposeView(words).apply {
            // Our own accessibility service must never observe (or query) its own capsule: querying our own
            // window from the service's main thread self-deadlocks with Compose answering on that same thread.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setViewTreeLifecycleOwner(o)
            setViewTreeSavedStateRegistryOwner(o)
            setContent {
                val density = LocalDensity.current
                val maxH = with(density) { (context.resources.displayMetrics.heightPixels - params.y - MIN_BOTTOM.dp.roundToPx()).toDp() }
                val maxCard = with(density) { (screenW - Size.ball.roundToPx() - (Space.s * 4).roundToPx()).toDp() }
                    .coerceAtMost(Size.cardMaxWidth)
                CompositionLocalProvider(LocalCapsuleColors provides if (dark) DarkCapsule else LightCapsule) {
                    Capsule(
                        state = state.value,
                        onAllow = onAllow,
                        onDeny = onDeny,
                        onStop = onStop,
                        onOpen = onOpen,
                        onButtonPlaced = ::placed,
                        onBallDrag = ::drag,
                        maxCardWidth = maxCard,
                        maxCardHeight = maxH,
                    )
                }
            }
        }
        runCatching { windowManager.addView(v, params) }
        view = v
        owner = o
    }

    private fun placed(button: CapsuleButton, c: LayoutCoordinates) {
        val isNew = button !in coords
        coords[button] = c
        if (isNew) onButtons(coords.keys.toSet())
    }

    /** Current on-screen centers (reads live transforms, so call after enter animations settle). */
    fun currentCenters(): Map<CapsuleButton, Pair<Int, Int>> {
        val v = view ?: return emptyMap()
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        return coords.filterValues { it.isAttached }.mapValues { (_, c) ->
            val b = c.boundsInWindow()
            (loc[0] + b.center.x).toInt() to (loc[1] + b.center.y).toInt()
        }
    }

    /** Keep at least MIN_CARD dp of room below the window top so the card is usable at large font scales. */
    private fun liftForCard() {
        val d = context.resources.displayMetrics.density
        val limit = (context.resources.displayMetrics.heightPixels - (MIN_CARD + MIN_BOTTOM) * d).toInt()
        if (params.y > limit) {
            params.y = limit.coerceAtLeast(0)
            view?.let { runCatching { windowManager.updateViewLayout(it, params) } }
        }
    }

    /**
     * While a gesture of ours is on its way the step bubble takes no touch, so a control under it gets the tap (Mika's
     * OverlayHost, Apache-2.0, does the same). The approval card never steps aside: what it covers is not to be pressed.
     * Returns whether it did.
     */
    fun letThrough(on: Boolean): Boolean {
        val v = view ?: return false
        if (on && (state.value is CapsuleState.Review || state.value is CapsuleState.Hidden)) return false
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val next = if (on) params.flags or flag else params.flags and flag.inv()
        if (next == params.flags) return on
        params.flags = next
        runCatching { windowManager.updateViewLayout(v, params) }
        return on
    }

    /**
     * Whether [window] is this capsule and is letting touches through right now.
     *
     * A window title is not an identity: any accessibility service can add an overlay titled like ours, and the
     * omission would then exclude *its* window from the hit test while leaving ours counted — a way to make the loop
     * act on a screen it cannot see. So the owner is checked too: the window's own package must be this app. The
     * rectangle stays as the last check, because it is what the exclusion actually needs to match.
     */
    fun lets(window: android.view.accessibility.AccessibilityWindowInfo): Boolean {
        val v = view ?: return false
        if (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0) return false
        if (window.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return false
        if (window.title?.toString() != TITLE) return false
        // Identity, not a name. The package is read from the window's root, and on some platforms/older paths our
        // own accessibility overlay's root is null — the earlier check then said "not ours", and a tap under the ball
        // was refused as occluded. The window id our view reports is the durable fact: it is the platform's own id
        // for this window, and it cannot be forged by another service the way a title or a rectangle can.
        //
        // `View#getAccessibilityWindowId` is hidden, so it is read reflectively; the public fallback is
        // `createAccessibilityNodeInfo().windowId`, which the platform fills with the same id. The package is only a
        // second opinion when an id is unavailable.
        if (viewWindowId() != window.id) {
            val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
            if (pkg != context.packageName) return false
        }
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        val at = android.graphics.Rect().also(window::getBoundsInScreen)
        return at == android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /**
     * The accessibility window id of our own view, or -1 when this build cannot say.
     *
     * Two sources, both the platform's own answer: the hidden `getAccessibilityWindowId` (exact, no allocation) and
     * the public `createAccessibilityNodeInfo().windowId` (allocates one node, always available since API 14). The
     * reflection result is cached: the id changes only when the window is recreated.
     */
    private fun viewWindowId(): Int {
        cachedWindowId?.let { return it }
        val current = view ?: return -1
        val fromHidden = runCatching {
            android.view.View::class.java.getMethod("getAccessibilityWindowId").invoke(current) as Int
        }.getOrNull()
        val id = fromHidden ?: runCatching {
            current.createAccessibilityNodeInfo()?.windowId ?: -1
        }.getOrDefault(-1)
        if (id > 0) cachedWindowId = id
        return id
    }

    @Volatile
    private var cachedWindowId: Int? = null

    private companion object {
        const val TITLE = "M0cCapsule"
        const val MIN_CARD = 420
        const val MIN_BOTTOM = 56
        const val FINISH_MS = 1800L
    }

    private fun drag(dy: Float) {
        val v = view ?: return
        val maxY = context.resources.displayMetrics.heightPixels - v.height
        params.y = (params.y + dy.toInt()).coerceIn(0, maxY.coerceAtLeast(0))
        runCatching { windowManager.updateViewLayout(v, params) }
    }
}
