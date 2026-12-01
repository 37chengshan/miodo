package dev.pocketagent.appui.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp

/**
 * Colours ported from Poki iOS `App/Theme.swift` (AGPL-3.0, JosssphZhou/poki): the same roles with the
 * same light/dark values. Blue belongs to the agent (task card while it has the phone, your bubble, links);
 * amber is your turn, green done, red a problem. iOS system semantic colours are spelled out here.
 * The brand hue lives only in [blue]/[blueText]/[blueSoft]/[portrait] so a palette swap is one place.
 */
@Immutable
data class Tint(
    val dark: Boolean,
    val blue: Color = Color(0xFF0177FD),
    val blueSoft: Color = if (dark) Color(0xFF0C2748) else Color(0xFFE6F1FF),
    val blueText: Color = if (dark) Color(0xFF4C9DFF) else Color(0xFF0177FD),
    val amber: Color = Color(0xFFFFB020),
    val amberSoft: Color = if (dark) Color(0xFF33270A) else Color(0xFFFFF4DC),
    val amberInk: Color = if (dark) Color(0xFFFFD280) else Color(0xFF7A4B00),
    val amberLine: Color = if (dark) Color(0xFF5C4410) else Color(0xFFF6DFAE),
    val green: Color = Color(0xFF1FB86A),
    val red: Color = if (dark) Color(0xFFF2555A) else Color(0xFFE5484D),
    val redSoft: Color = if (dark) Color(0xFF3A1215) else Color(0xFFFFEBEB),
    /** Red as *text*: the fill red above is ~3.4:1 on the light page, below 4.5:1 for 14 sp. */
    val redInk: Color = if (dark) Color(0xFFFF8A8E) else Color(0xFFB3261E),
    /** iOS .label / .secondaryLabel / .tertiaryLabel */
    val label: Color = if (dark) Color.White else Color.Black,
    val secondaryLabel: Color = if (dark) Color(0x99EBEBF5) else Color(0x993C3C43),
    val tertiaryLabel: Color = if (dark) Color(0x4DEBEBF5) else Color(0x4D3C3C43),
    /** Solid buttons (Allow, Done): ink in light, white in dark. */
    val solid: Color = if (dark) Color.White else Color.Black,
    val onSolid: Color = if (dark) Color.Black else Color.White,
    /** .secondarySystemBackground / .secondarySystemGroupedBackground / .tertiarySystemFill */
    val fill: Color = if (dark) Color(0xFF1C1C1E) else Color(0xFFF2F2F7),
    val card: Color = if (dark) Color(0xFF1C1C1E) else Color.White,
    val tertiaryFill: Color = if (dark) Color(0x3D767680) else Color(0x1F767680),
    val ring: Color = if (dark) Color.White.copy(alpha = 0.18f) else Color.Transparent,
    val blueShadow: Color = if (dark) Color.Transparent else Color(0xFF0177FD).copy(alpha = 0.22f),
    val page: Color = if (dark) Color(0xFF05070D) else Color(0xFFEDEFF3),
    val portrait: Color = if (dark) Color(0xFF0C2748) else Color(0xFFE3EEFF),
    val bubbleShadow: Color = if (dark) Color.Transparent else Color(0xFF11191C).copy(alpha = 0.05f),
    val homeSecondary: Color = if (dark) Color(0xFF8E959A) else Color(0xFF5F676C),
    val homePlaceholder: Color = if (dark) Color(0xFFC7CCD6) else Color(0xFF3D4549),
    /** .systemGray5, the hairline around a card. */
    val line: Color = if (dark) Color(0xFF2C2C2E) else Color(0xFFE5E5EA),
    val greetingInk: Color = if (dark) Color(0xFFF4F4F1) else Color(0xFF111110),
    val greetingSoft: Color = if (dark) Color(0xFF8D8D87) else Color(0xFF6F6F69),
)

val LocalTint = staticCompositionLocalOf { Tint(dark = false) }
val tint: Tint @Composable get() = LocalTint.current

/**
 * Canonical Miodo theme wrapper shared by production (`MainActivity`) and UI gate tests:
 * wires [LocalTint], [dev.pocketagent.appui.glass.LocalGlassPalette], and [dev.pocketagent.appui.glass.PressIndication]
 * together so dark/light surfaces and glass fallbacks can never drift between production and tests.
 */
@Composable
fun MiodoTheme(
    dark: Boolean,
    tintOverride: Tint? = null,
    content: @Composable () -> Unit,
) {
    val t = tintOverride ?: Tint(dark)
    androidx.compose.runtime.CompositionLocalProvider(
        LocalTint provides t,
        androidx.compose.foundation.LocalIndication provides dev.pocketagent.appui.glass.PressIndication,
        dev.pocketagent.appui.glass.LocalGlassPalette provides dev.pocketagent.appui.glass.GlassPalette(
            isDark = t.dark,
            card = t.card,
            ink = t.label,
            canvasGrouped = t.page,
            accent = t.blue,
            highlight = t.amber,
            tint = t.blueSoft,
        ),
        content = content,
    )
}

/** iOS Dynamic Type at the default size, in sp. */
object IosType {
    // D2 (11-29, UI-SYSTEM-1129 §2): one step up across the app. The 10–12 sp grey lines (card subtitles, setting
    // explanations, schedule meta) were hard to read and made screens look scattered. Reading text 16, secondary
    // 13–15, 12 only for time stamps and tiny labels.
    val body = 16.sp
    val subheadline = 15.sp
    val footnote = 13.sp
    val caption = 12.sp
    val caption2 = 11.sp
    val greeting = 24.sp
}

/**
 * The owner's accent on every brand role, not only the fill: link text, the soft wash, the portrait disc and the
 * card shadow follow it too (UIREVIEW3 R-5). Blue keeps Poki's exact values; the other hues mix the same way Poki's
 * blue does (a tenth over white in light, about a quarter over black in dark).
 */
fun Tint.withAccent(accent: Accent): Tint {
    val hue = Color(if (dark) accent.dark else accent.light)
    if (accent == Accent.Blue) return copy(blue = hue)
    val soft = if (dark) androidx.compose.ui.graphics.lerp(Color.Black, hue, .25f) else androidx.compose.ui.graphics.lerp(Color.White, hue, .1f)
    return copy(
        blue = hue, blueText = hue, blueSoft = soft, portrait = soft,
        blueShadow = if (dark) Color.Transparent else hue.copy(alpha = 0.22f),
    )
}
