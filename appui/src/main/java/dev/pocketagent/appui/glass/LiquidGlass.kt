// Template from ui-37-design/templates/liquid-glass (extracted from 今日小票 xiaopiao, 2026-11-16).
// Change the package, then map GlassPalette to your theme once (see README.md §映射). Needs io.github.kyant0:backdrop:2.0.0.
package dev.pocketagent.appui.glass

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.geometry.isSpecified

/**
 * The one liquid-glass recipe. Every glass surface in the app —
 * tab bar capsules, the ⊕, segmented thumbs, pills, toasts, sheets, drawers — is drawn by [liquidGlass],
 * so glass never drifts into five slightly different recipes again.
 *
 * What the sample is, in order of drawing:
 * 1. Colour grading and a hair of blur — the page behind comes through clear, a touch richer.
 * 2. `lens` — bends the backdrop across the pane, the way a real thick pane would. This is the "liquid".
 * 3. `Highlight` rim — the lit edge that says “glass” rather than “frosted card”.
 * 4. A film over the surface for text contrast.
 * 5. **A finger light** ([GlassLight]): a soft additive glow that follows the touch, plus a small swell and
 *    a 3D tilt towards the finger, springing back with a little overshoot. No drop shadow — depth comes
 *    from the light and the rim, so a pressed control reads as pressed into the page rather than lifted off it.
 *
 * [backdrop] must record a *sibling* of this element (a page's list, never a parent that contains this
 * element); null draws the opaque fallback, so callers never need two code paths.
 */
// ── The tuned recipe (2026-11-11, ported from the landing page's GlassSurface) ───────────────────────────
// App 的玻璃是毛玻璃，landing 的才是对的。The landing pane is *clear*: backdrop blur 0.25px, a
// white film of 0.08, contrast 1.2 / brightness 1.05 / saturate 1.1, and a displacement map that bends the page
// across the whole pane. "Liquid" is the bending, never the blur — both earlier attempts tuned blur and film
// (0.55 film + blur = frosted card; 0.16 film + 3dp blur with only a thin edge bevel = a plain hole in the page;
// 0.30 film + 22dp blur = frosted again). So: almost no blur, a film thin enough to be a tint, and a lens deep
// enough at the edge that rows passing underneath are visibly bent there, while the centre stays sharp.
// Text-bearing panels (drawer, toast, grouped cards) still pass their own heavier film: those are reading
// surfaces, not controls.

/** Film over the glass in light mode: a tint, not a cover. */
private const val GlassFilmLight = 0.10f
/** Film in dark mode. */
private const val GlassFilmDark = 0.08f
/** Just enough to take the pixel edge off what the lens bends. Anything more reads as frosted. */
private val GlassBlur = 1.5.dp
/**
 * Depth of the lens band at the edge (capped at half the pane). The centre stays flat and sharp: bending a small
 * round button all the way to its centre smeared the text under it into blobs, which read as blur again.
 */
private val GlassLensHeight = 16.dp
/** How far the lens bends the backdrop. */
private val GlassLensAmount = 30.dp
/** Backdrop grading, the landing's `contrast(1.2) brightness(1.05) saturate(1.1)` plus a little vibrancy. */
private const val GlassContrast = 1.15f
/**
 * Light anchors the contrast at white (0.5 − 0.5·1.15 − 0.075 = −0.15, so 1.0 stays 1.0). The old +0.03 pivoted
 * at mid-grey and clipped every light tone: #F2F2F7 page, white cards and soft gradients all came out one flat
 * white, so the pane only "saw" dark text . Dark keeps +0.03 —
 * it lifts the blacks a hair and nothing in a dark page sits near white.
 */
private const val GlassBrightnessLight = 0.0f
private const val GlassBrightnessDark = 0.03f
private const val GlassSaturation = 1.35f
/** Rim edge shadow alpha in light mode: a hair firmer so the pane has an edge on white. */
private const val GlassRimLight = 0.14f
/** Rim edge shadow alpha in dark mode. */
private const val GlassRimDark = 0.30f
/** The lit edge: a little wider than the library default (0.5dp) so glass reads as glass, not a card. */
private val GlassHighlight = Highlight(width = 1.dp, blurRadius = 0.5.dp, alpha = 1f)

/**
 * The one chrome material for the bars, the AI composer and their round buttons . Light = a flat white pill on the grey page with only a faint ambient halo; dark = a raised
 * grey pill with a hairline. At rest it is a plain control; the lens is what turns it into glass over content.
 */
object Chrome {
    /** Softer lens for the chat chrome (tt 2026-11-17: the field's glass read too strong, worse in dark). */
    val softLensHeight = 10.dp
    val softLensAmount = 12.dp
    /**
     * Thin on purpose — the glass must still read over content . The backdrop
     * grade no longer blows the grey page to white , so
     * the film alone keeps the pill a step lighter than the page while card edges and gradients still come through.
     */
    private val isDark: Boolean @Composable get() = glassPalette.isDark || dev.pocketagent.appui.ui.LocalTint.current.dark
    // tt 11-23: the chrome over the chat is xiaopiao's tuned glass, unchanged (messages now scroll under it).
    // tt 11-30: 0.82 (prod-1130) turned the pill into a white card and hid the glass. Back to a tint: contrast on an
    // empty page comes from the backdrop grade (light brightness 0 lifts the #EDEFF3 page under the pane to white),
    // so text scrolling underneath still shows through and bends at the lens.
    val film: Color @Composable get() = if (isDark) Color(0xFF2C2C2E).copy(alpha = 0.36f) else Color.White.copy(alpha = 0.30f)
    /** The lit inner edge every chrome capsule had before (invisible on white, reads as glass over content). */
    val innerRim: Color @Composable get() = Color.White.copy(alpha = if (isDark) 0.22f else 0.55f)
    /** Ambient halo colour ([liquidGlass]'s rim) — light only; dark separates by its hairline instead. */
    // tt 11-30: no halo — it read as a grey ring around the composer and the bar buttons. The hairline is the edge.
    val halo: Color @Composable get() = Color.Transparent
    val haloRadius: Dp @Composable get() = 0.dp
    /** Hairline micro-border on both light and dark glass surfaces for clear separation. */
    @Composable
    fun Modifier.chromeEdge(shape: Shape): Modifier =
        if (isDark) this.border(0.5.dp, Color.White.copy(alpha = 0.14f), shape)
        else this.border(0.5.dp, Color.Black.copy(alpha = 0.06f), shape)
}

@Composable
fun Modifier.liquidGlass(
    backdrop: Backdrop?,
    shape: Shape,
    film: Color = glassPalette.card.copy(alpha = if (glassPalette.isDark) GlassFilmDark else GlassFilmLight),
    rim: Color = Color.Black.copy(alpha = if (glassPalette.isDark) GlassRimDark else GlassRimLight),
    blur: Dp = GlassBlur,
    lensHeight: Dp = GlassLensHeight,
    lensAmount: Dp = GlassLensAmount,
    /** The lens bends the backdrop. Turn it off when the backdrop is text that must not move. */
    lens: Boolean = true,
    /** Colour fringing at the bevel. Only the hero ⊕ earns it. */
    chromatic: Boolean = false,
    /** A bright inner edge, for glass that sits proud of the page (the accent ⊕). */
    innerRim: Color? = null,
    /** Floating separation. Selection controls keep 0: their depth is the rim and the finger light. */
    shadow: Dp = 0.dp,
    /** The bright rim along the edge that makes it read as glass rather than a frosted card. */
    highlight: Highlight? = GlassHighlight,
    fallback: Color = Color.Unspecified,
    /**
     * Every glass surface reacts to a finger by default: a light follows the touch, the surface swells a
     * touch and tilts towards it. Panels that are only looked at (a drawer, a toast) pass [interactive] =
     * false. A parent that already tracks the whole bar (the tab bar) passes its own light with
     * [track] = false and [origin] set to this element's top-left.
     */
    interactive: Boolean = true,
    /** Share one light between siblings (the tab bar's capsules). */
    light: GlassLight? = null,
    /** Whether this element listens for its own finger. False when [light] belongs to a parent. */
    track: Boolean = true,
    /** This element's top-left inside the [light] coordinate space (only used when [track] is false). */
    origin: () -> Offset = { Offset.Zero },
    /** How much the surface grows while pressed (1 = none). */
    swell: Float = 1.03f,
    /** How far it tilts in 3D towards the finger, in degrees. */
    maxTilt: Float = 6f,
): Modifier {
    val dark = glassPalette.isDark || dev.pocketagent.appui.ui.LocalTint.current.dark
    // Below API 31 or when shaders are disabled (e.g. JVM Robolectric gate shots), draw a dark/light
    // translucent fallback with a subtle hairline instead of falling back to a hard white block.
    if (backdrop == null || !Shaders.enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        val surface = when {
            fallback != Color.Unspecified -> fallback
            dark -> Color(0xD91C1C1E)
            else -> Color(0xF0FFFFFF)
        }
        val edge = if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.06f)
        return this.clip(shape).background(surface).border(0.5.dp, edge, shape)
    }
    // API 31–32: blur works but there is no lens, so a clear pane is just a hole in the page. Frost it instead.
    val noLens = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
    val film = if (noLens) film.copy(alpha = maxOf(film.alpha, NoLensFilm)) else film
    val blur = if (noLens) maxOf(blur, NoLensBlur) else blur
    val reduced = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val own = rememberGlassLight()
    val active = light ?: if (interactive) own else null
    val tracked = if (active != null && track) {
        this.pointerInput(active) { trackGlassLight(active, scope) }
    } else this
    return tracked.drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        effects = {
            colorControls(brightness = if (dark) GlassBrightnessDark else GlassBrightnessLight, contrast = GlassContrast, saturation = GlassSaturation)
            blur(blur.toPx())
            if (lens) {
                // The lens may not be deeper than half the pane, or the two sides fold over each other.
                val depth = minOf(lensHeight.toPx(), size.minDimension / 2f)
                lens(depth, lensAmount.toPx() * depth / lensHeight.toPx(), chromaticAberration = chromatic)
            }
        },
        highlight = { highlight },
        shadow = { Shadow(radius = shadow, color = rim) },
        innerShadow = { InnerShadow(radius = if (innerRim != null) 6.dp else 0.dp, color = innerRim ?: Color.Transparent) },
        layerBlock = {
            if (active != null && !reduced) pressLayer(active, origin(), swell, maxTilt)
        },
        onDrawSurface = {
            // Flat film, no top-lit / bottom-shaded gradient: that gradient was the 「阴影感」 on white
            // . Depth comes from the lens over content.
            drawRect(film)
        },
        onDrawFront = { active?.draw(this, origin()) },
    )
}

/**
 * Swell + 3D tilt + lift, driven by how lit this element is. Only the element under the finger moves, so a
 * bar with several capsules lights one of them rather than all of them. `cameraDistance` keeps the lens
 * from stretching like a rubber sheet when it tilts.
 */
private fun androidx.compose.ui.graphics.GraphicsLayerScope.pressLayer(
    light: GlassLight,
    origin: Offset,
    swell: Float,
    maxTilt: Float,
) {
    val k = light.strength
    if (k <= 0.002f || !light.at.isSpecified) return
    val local = light.at - origin
    // Outside this element (with a little slack) it stays still.
    val slack = 8.dp.toPx()
    if (local.x < -slack || local.y < -slack || local.x > size.width + slack || local.y > size.height + slack) return
    val nx = if (size.width > 1f) ((local.x / size.width) - 0.5f) * 2f else 0f
    val ny = if (size.height > 1f) ((local.y / size.height) - 0.5f) * 2f else 0f
    val e = k.coerceIn(0f, 1.15f)
    // Big panels (the login form) tilt less: 6° on a 450dp slab swings its edge ~20dp and the refracted
    // backdrop visibly slips under it. Controls up to [TiltFullSize] keep the full tilt.
    val full = TiltFullSize.toPx()
    val fitX = (full / size.width.coerceAtLeast(1f)).coerceAtMost(1f).let { it * it }
    val fitY = (full / size.height.coerceAtLeast(1f)).coerceAtMost(1f).let { it * it }
    // Pressed at the right edge: that edge leans away from the finger, the way a soft slab would.
    rotationY = nx * maxTilt * e * fitX
    rotationX = -ny * maxTilt * e * fitY
    rotationZ = nx * maxTilt * 0.25f * e * fitX * fitY
    cameraDistance = 14f * density
    // The swell never grows an edge by more than a few dp, whatever the size.
    val grow = ((swell - 1f) * e).coerceAtMost(MaxSwell.toPx() / maxOf(size.width, size.height, 1f))
    val s = 1f + grow
    scaleX = s
    scaleY = s
    translationY = -0.8.dp.toPx() * e
}

/**
 * Where the last finger is on a glass surface (in that surface's coordinates) and how lit it is (0..1,
 * briefly above 1 on the way in — that overshoot is the elasticity). One instance per glass surface, or
 * one per bar whose capsules share it.
 */
class GlassLight {
    var at by mutableStateOf(Offset.Unspecified)
    internal val glow = Animatable(0f)
    val strength: Float get() = glow.value

    /** Additive radial light at the finger, drawn on top of a glass element whose top-left is [origin]. */
    fun draw(scope: DrawScope, origin: Offset) = with(scope) {
        val k = glow.value
        if (k < 0.01f || !at.isSpecified) return
        val c = at - origin
        // Finger-sized on big panels: sized to the whole element it flooded a login form white.
        val r = (size.height.coerceAtLeast(size.width * 0.35f) * 1.3f).coerceAtMost(MaxLightRadius.toPx())
        // Big panels get a much softer light: full strength on a 450dp form read as a white flash .
        val fit = (TiltFullSize.toPx() / maxOf(size.width, size.height, 1f)).coerceAtMost(1f)
        val a = k * fit * fit
        drawCircle(
            Brush.radialGradient(
                0f to Color.White.copy(alpha = 0.50f * a), 0.45f to Color.White.copy(alpha = 0.18f * a), 1f to Color.Transparent,
                center = c, radius = r,
            ),
            radius = r, center = c, blendMode = androidx.compose.ui.graphics.BlendMode.Plus,
        )
    }
}

/** API 31–32 (blur, no lens): film and blur floors so the pane reads as frosted glass, not a hole. Unverified on device. */
private const val NoLensFilm = 0.62f
private val NoLensBlur = 14.dp

private val TiltFullSize = 280.dp
private val MaxSwell = 4.dp
private val MaxLightRadius = 140.dp

@Composable
fun rememberGlassLight(): GlassLight = remember { GlassLight() }

/**
 * Follows the finger: the light comes on fast with a springy overshoot (that is the “微微凸出一点点有点弹性”
 * part), tracks the touch while it is held, and fades slowly on release. Watched on the **Initial** pass and
 * never consumed, so buttons under the glass still get their clicks.
 */
suspend fun PointerInputScope.trackGlassLight(light: GlassLight, scope: CoroutineScope) {
    val host = scope
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        light.at = down.position
        host.launch { light.glow.animateTo(1f, spring(dampingRatio = 0.42f, stiffness = 1200f)) }
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            light.at = change.position
            if (change.changedToUpIgnoreConsumed()) break
        }
        host.launch { light.glow.animateTo(0f, spring(dampingRatio = 0.62f, stiffness = 320f)) }
    }
}

