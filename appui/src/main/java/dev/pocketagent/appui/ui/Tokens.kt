package dev.pocketagent.appui.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * App tokens (T10). Palette is taken from the mascot: rose (brand accent), sage (success / leaf),
 * cream (paper). One accent only; danger is semantic red. Every text pair is >= 4.5:1
 * (checked with ui-37-design color_ramp.py). Dynamic color is deliberately not used.
 */
@Immutable
data class AppColors(
    val bg: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val ink: Color,
    val sub: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val success: Color,
    val danger: Color,
    val line: Color,
    val bubbleUser: Color,
    val onBubbleUser: Color,
)

val LightColors = AppColors(
    bg = Color(0xFFFBF7F2), surface = Color(0xFFFFFFFF), surfaceAlt = Color(0xFFF3EDE6),
    ink = Color(0xFF2B2A2E), sub = Color(0xFF6B6670),
    accent = Color(0xFFB83A6A), onAccent = Color(0xFFFFFFFF), accentSoft = Color(0x1FB83A6A),
    success = Color(0xFF3F6B47), danger = Color(0xFFB3261E), line = Color(0x1A2B2A2E),
    bubbleUser = Color(0xFFB83A6A), onBubbleUser = Color(0xFFFFFFFF),
)

val DarkColors = AppColors(
    bg = Color(0xFF1E1C20), surface = Color(0xFF29262C), surfaceAlt = Color(0xFF332F36),
    ink = Color(0xFFEDE8EF), sub = Color(0xFFA9A3AD),
    accent = Color(0xFFF28DB2), onAccent = Color(0xFF1E1C20), accentSoft = Color(0x29F28DB2),
    success = Color(0xFF8FC79A), danger = Color(0xFFF2B8B5), line = Color(0x1FEDE8EF),
    bubbleUser = Color(0xFFF28DB2), onBubbleUser = Color(0xFF1E1C20),
)

val LocalAppColors = staticCompositionLocalOf { LightColors }

object Space { val xs = 4.dp; val s = 8.dp; val m = 12.dp; val l = 16.dp; val xl = 24.dp; val xxl = 32.dp }
object Radius { val card = 20.dp; val bubble = 18.dp; val pill = 999.dp }
object Size { val touch = 48.dp; val composer = 52.dp; val mascotHome = 220.dp; val mascotBar = 40.dp; val maxContent = 640.dp }
object Type { val caption = 12.sp; val body = 15.sp; val title = 17.sp; val greeting = 24.sp }

/** Motion tokens: recipes from ui-37-design motion-recipes (ease-out for enter, short press feedback). */
object Motion {
    const val PRESS_MS = 120
    const val PRESS_SCALE = 0.97f
    const val BLOCK_IN_MS = 220
    const val CARD_IN_MS = 240
    const val CARD_OUT_MS = 160
    const val MORPH_MS = 180
    const val HOME_TO_CHAT_MS = 360
    const val STEP_STAGGER_MS = 50
}
