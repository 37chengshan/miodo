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
     * For one screenshot: make the capsule invisible on screen, then bring it back.
     *
     * VD-1124 F4: the accessibility screenshot of display 0 is a picture of what the owner sees, and the capsule is
     * ours — a picture of their screen with our ball on it would be read as part of the page (and uploaded as such if
     * a vision model is asked). Hiding the *view* is the only way with `takeScreenshot`: the API offers no exclusion
     * list. The ball's own touch state is untouched, so the owner's next tap still works.
     *
     * Always restorable, and never open-ended: [restore] is idempotent and the caller arms a timeout, so a crash in
     * the capture path can never leave the owner without their ball. A card in Review keeps showing — it is what the
     * owner must answer — and the caller skips the picture in that case instead (see canHideForScreenshot).
     */
    fun hideForScreenshot(): Boolean {
        val v = view ?: return false
        if (state.value is CapsuleState.Review) return false
        synchronized(screenshotLock) {
            if (hiddenForScreenshot) return true
            val before = v.visibility
            visibilityBeforeScreenshot = before
            v.visibility = android.view.View.INVISIBLE
            hiddenForScreenshot = true
        }
        runCatching { windowManager.updateViewLayout(v, params) }
        return true
    }

    /** Undo [hideForScreenshot]. Safe to call whether or not it hid anything. */
    fun restoreAfterScreenshot() {
        val v = view
        synchronized(screenshotLock) {
            if (!hiddenForScreenshot) return
            hiddenForScreenshot = false
            if (v != null) runCatching { v.visibility = visibilityBeforeScreenshot }
            visibilityBeforeScreenshot = android.view.View.VISIBLE
        }
        if (v != null) runCatching { windowManager.updateViewLayout(v, params) }
    }

    private val screenshotLock = Any()
    private var hiddenForScreenshot = false
    private var visibilityBeforeScreenshot = android.view.View.VISIBLE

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
        val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
        if (pkg != context.packageName) return false
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        val at = android.graphics.Rect().also(window::getBoundsInScreen)
        return at == android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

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
