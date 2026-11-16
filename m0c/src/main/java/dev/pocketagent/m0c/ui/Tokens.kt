package dev.pocketagent.m0c.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Capsule design tokens (T5-UI, direction "悬浮球 + 核对清单", tt 2026-11-16).
 * One accent (blue) for the single primary action; semantic green = verified, red = stop / cannot verify.
 */
@Immutable
data class CapsuleColors(
    val card: Color,
    val rowFill: Color,
    val ink: Color,
    val sub: Color,
    val primary: Color,
    val onPrimary: Color,
    val neutralFill: Color,
    val verified: Color,
    val verifiedFill: Color,
    val danger: Color,
    val dangerFill: Color,
    val ball: Color,
    val onBall: Color,
    val ballArc: Color,
    val onBallDanger: Color,
    val scrim: Color,
)

val LightCapsule = CapsuleColors(
    card = Color(0xFFFFFFFF),
    rowFill = Color(0xFFF4F4F7),
    ink = Color(0xFF1C1C1E),
    sub = Color(0xFF63636B),
    primary = Color(0xFF0A66CC),
    onPrimary = Color(0xFFFFFFFF),
    neutralFill = Color(0xFFECECF0),
    verified = Color(0xFF1F7A36),
    verifiedFill = Color(0xFFE2F2E6),
    danger = Color(0xFFC0392B),
    dangerFill = Color(0xFFFCE8E6),
    ball = Color(0xFF1E1E22),
    onBall = Color(0xFFFFFFFF),
    ballArc = Color(0xFF7FB0FF),
    onBallDanger = Color(0xFFFF9A90),
    scrim = Color(0x29000000),
)

val DarkCapsule = CapsuleColors(
    card = Color(0xFF2A2A2E),
    rowFill = Color(0xFF34343A),
    ink = Color(0xFFF2F2F5),
    sub = Color(0xFFA9A9B2),
    primary = Color(0xFF4C9BFF),
    onPrimary = Color(0xFF07182E),
    neutralFill = Color(0xFF3C3C43),
    verified = Color(0xFF6FD08C),
    verifiedFill = Color(0xFF1F3A27),
    danger = Color(0xFFFF8A80),
    dangerFill = Color(0xFF462523),
    ball = Color(0xFF3A3A40),
    onBall = Color(0xFFFFFFFF),
    ballArc = Color(0xFF7FB0FF),
    onBallDanger = Color(0xFFFF9A90),
    scrim = Color(0x66000000),
)

object Space {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
}

object Size {
    val ball = 56.dp
    val touch = 48.dp
    val check = 24.dp
    val labelColumn = 56.dp
    val cardMaxWidth = 320.dp
    val bodyMaxHeight = 156.dp
    val cardRadius = 20.dp
    val rowRadius = 12.dp
}

object Type {
    val label = 13.sp
    val body = 15.sp
    val title = 17.sp
    val caption = 12.sp
}

object Motion {
    const val PRESS_MS = 120
    const val CARD_IN_MS = 200
    const val CARD_OUT_MS = 140
    const val ROW_STAGGER_MS = 40
    const val ROW_IN_MS = 180
    const val PRESS_SCALE = 0.97f
}

val LocalCapsuleColors = staticCompositionLocalOf { LightCapsule }
