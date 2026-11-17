// Template from ui-37-design/templates/liquid-glass (extracted from 今日小票 xiaopiao, 2026-11-16).
// Change the package, then map GlassPalette to your theme once (see README.md §映射). Needs io.github.kyant0:backdrop:2.0.0.
package dev.pocketagent.appui.glass

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * The only theme surface the glass kit reads. Provide it once at the root, from your own tokens:
 *
 *     CompositionLocalProvider(LocalGlassPalette provides GlassPalette(
 *         isDark = dark, card = Tokens.Card, ink = Tokens.Ink, canvasGrouped = Tokens.CanvasGrouped,
 *         accent = Tokens.Accent, highlight = Tokens.Highlight, tint = Tokens.Info,
 *     )) { App() }
 *
 * Every alpha (film, rim, veil) is derived from these, so the kit never hard-codes a brand colour.
 */
@Immutable
data class GlassPalette(
    val isDark: Boolean,
    /** Opaque surface colour: film base and the no-glass fallback. */
    val card: Color,
    /** Primary text colour: the press veil is a few % of it. */
    val ink: Color,
    /** Grouped page background under [GlassGround]. */
    val canvasGrouped: Color,
    /** The one interactive colour. */
    val accent: Color,
    /** Warm emphasis colour (second blob of the ground). */
    val highlight: Color,
    /** Secondary tint (third blob). */
    val tint: Color,
)

/** Apple-ish defaults so a preview renders before the app maps its own tokens. */
val LocalGlassPalette = staticCompositionLocalOf {
    GlassPalette(
        isDark = false, card = Color.White, ink = Color(0xFF1D1D1F), canvasGrouped = Color(0xFFF5F5F7),
        accent = Color(0xFF0071E3), highlight = Color(0xFFFFC93C), tint = Color(0xFF5AC8FA),
    )
}

internal val glassPalette: GlassPalette @Composable get() = LocalGlassPalette.current

/** False only in JVM UI-gate tests (Robolectric cannot compile our AGSL): glass draws its opaque fallback, the mesh light is skipped. */
object Shaders { @Volatile var enabled = true }

/**
 * True when the user turned system animations off (animator duration scale == 0). One process-wide observer, not
 * one per caller: a list of glass rows each registering its own observer was measurable jank.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val resolver = LocalContext.current.applicationContext.contentResolver
    SideEffect { ReducedMotionSetting.start(resolver) }
    return ReducedMotionSetting.reduced || LocalCovered.current
}

/** True while another page fully covers this one: everything that moves on its own holds still (no frames spent off screen). */
val LocalCovered = compositionLocalOf { false }

private object ReducedMotionSetting {
    private val state = mutableStateOf(false)
    private var started = false
    val reduced: Boolean get() = state.value

    fun start(resolver: ContentResolver) {
        if (started) return
        started = true
        state.value = read(resolver)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { state.value = read(resolver) }
        }
        runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        }
    }

    private fun read(resolver: ContentResolver): Boolean =
        runCatching { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
}
