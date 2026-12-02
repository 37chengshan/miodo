package dev.pocketagent.appui.ui.kit

import dev.pocketagent.appui.ui.IconSize
import dev.pocketagent.appui.ui.IconStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.ui.Glyph
import dev.pocketagent.appui.ui.GlyphIcon
import dev.pocketagent.appui.ui.IosType
import dev.pocketagent.appui.ui.Radius
import dev.pocketagent.appui.ui.Space
import dev.pocketagent.appui.ui.glassCard
import dev.pocketagent.appui.ui.solidCard
import dev.pocketagent.appui.ui.tint

/**
 * F9 P0 UI Kit: unified button, pill, status line, approval record card, and empty state primitives.
 * Consolidates the ~12 private buttons, 6 pills, and scattered status/empty layouts identified in
 * UI-POLISH-INVENTORY.md onto one tokenised surface vocabulary ([Space], [Radius], [tint]).
 */
enum class MiodoButtonStyle {
    /** High-emphasis filled action (solid ink in light, white in dark). */
    Prominent,
    /** Brand-tinted secondary action (soft blue fill + blue ink). */
    Tinted,
    /** Neutral secondary action (tertiary fill + primary label). */
    Gray,
    /** Low-emphasis container action (soft neutral surface + accent ink). */
    Plain,
    /** Destructive container action (soft red surface + semantic red ink). */
    Destructive,
}

@Composable
fun MiodoButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: MiodoButtonStyle = MiodoButtonStyle.Prominent,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(Radius.card),
    groundOverride: Color? = null,
    inkOverride: Color? = null,
    leadingIcon: Glyph? = null,
) {
    val t = tint
    val (defaultGround, defaultInk, borderColor) = when (style) {
        MiodoButtonStyle.Prominent -> Triple(t.solid, t.onSolid, Color.Transparent)
        MiodoButtonStyle.Tinted -> Triple(t.blueSoft, t.blueText, t.blue.copy(alpha = if (t.dark) 0.28f else 0.16f))
        MiodoButtonStyle.Gray -> Triple(t.tertiaryFill, t.label, if (t.dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f))
        MiodoButtonStyle.Plain -> Triple(t.tertiaryFill, t.blueText, if (t.dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f))
        MiodoButtonStyle.Destructive -> Triple(t.redSoft, t.redInk, t.red.copy(alpha = if (t.dark) 0.30f else 0.18f))
    }
    val ground = groundOverride ?: defaultGround
    val ink = inkOverride ?: defaultInk
    val source = remember { MutableInteractionSource() }
    val bg = when {
        ground == Color.Transparent -> Color.Transparent
        enabled -> ground
        else -> ground.copy(alpha = 0.4f)
    }
    val fg = if (enabled) ink else ink.copy(alpha = 0.55f)
    val rim = if (groundOverride == null && borderColor != Color.Transparent) {
        Modifier.border(0.5.dp, if (enabled) borderColor else borderColor.copy(alpha = 0.4f), shape)
    } else Modifier
    Box(
        modifier
            .defaultMinSize(minWidth = Space.x4, minHeight = Space.x4)
            .pressableScale(source, shape = shape)
            .clip(shape)
            .background(bg)
            .then(rim)
            .clickable(source, null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.m, vertical = Space.s),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            if (leadingIcon != null) {
                GlyphIcon(leadingIcon, fg, size = IconSize.small, weight = IconStroke.bold)
            }
            BasicText(
                text = text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = fg,
                    fontSize = IosType.body,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                ),
            )
        }
    }
}

enum class ActionPillTone { Tinted, Neutral, Destructive, Warning }

/**
 * Compact capsule button with a guaranteed 48x48dp touch target wrapper and a distinct pill container
 * (tinted/neutral/destructive fill + hairline border + optional icon), replacing bare text-only buttons
 * in headers, banners, sheets, and cards.
 */
@Composable
fun MiodoActionPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: ActionPillTone = ActionPillTone.Tinted,
    icon: Glyph? = null,
    enabled: Boolean = true,
) {
    val t = tint
    val (fill, ink, border) = when (tone) {
        ActionPillTone.Tinted -> Triple(t.blueSoft, t.blueText, t.blue.copy(alpha = if (t.dark) 0.28f else 0.16f))
        ActionPillTone.Neutral -> Triple(t.tertiaryFill, t.label, if (t.dark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.07f))
        ActionPillTone.Destructive -> Triple(t.redSoft, t.redInk, t.red.copy(alpha = if (t.dark) 0.30f else 0.18f))
        ActionPillTone.Warning -> Triple(t.amberSoft, t.amberInk, t.amberLine)
    }
    val source = remember { MutableInteractionSource() }
    val bg = if (enabled) fill else fill.copy(alpha = 0.45f)
    val fg = if (enabled) ink else ink.copy(alpha = 0.50f)
    val rim = if (enabled) border else border.copy(alpha = 0.40f)
    Box(
        modifier
            .defaultMinSize(minWidth = Space.x4, minHeight = Space.x4)
            .clickable(source, null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 34.dp)
                .pressableScale(source, shape = CircleShape)
                .clip(CircleShape)
                .background(bg)
                .border(0.5.dp, rim, CircleShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (icon != null) {
                GlyphIcon(icon, fg, size = IconSize.small, weight = IconStroke.bold)
            }
            BasicText(
                text = text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = fg,
                    fontSize = IosType.footnote,
                    fontWeight = FontWeight.SemiBold,
                ),
            )
        }
    }
}

/**
 * Compact status or value pill (settings values, task badges, chip indicators).
 */
@Composable
fun MiodoPill(
    text: String,
    modifier: Modifier = Modifier,
    ink: Color = tint.secondaryLabel,
    ground: Color = tint.tertiaryFill,
    dotColor: Color? = null,
    leadingIcon: Glyph? = null,
) {
    Row(
        modifier
            .heightIn(min = Space.xxl)
            .clip(CircleShape)
            .background(ground)
            .padding(horizontal = Space.m, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        if (dotColor != null) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        }
        if (leadingIcon != null) GlyphIcon(leadingIcon, ink, size = IconSize.small, weight = IconStroke.bold)
        BasicText(
            text = text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = ink,
                fontSize = IosType.caption,
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

enum class StatusLineKind { Ok, Warning, Failed, Info }

/**
 * H10: lightweight system status row rendered outside message bubbles so system events
 * (pairing notices, mute warnings, stop confirmations) never masquerade as assistant chat replies.
 */
@Composable
fun StatusLine(
    text: String,
    kind: StatusLineKind = StatusLineKind.Info,
    modifier: Modifier = Modifier,
) {
    val t = tint
    val (glyph, iconColor, textColor) = when (kind) {
        StatusLineKind.Ok -> Triple(Glyph.Check, t.green, t.secondaryLabel)
        StatusLineKind.Warning -> Triple(Glyph.Bolt, t.amber, t.amberInk)
        StatusLineKind.Failed -> Triple(Glyph.Cross, t.red, t.redInk)
        StatusLineKind.Info -> Triple(Glyph.Info, t.secondaryLabel, t.secondaryLabel)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.l, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        GlyphIcon(glyph, iconColor, size = IconSize.small, weight = IconStroke.bold)
        BasicText(
            text = text,
            modifier = Modifier.weight(1f),
            style = TextStyle(
                color = textColor,
                fontSize = IosType.footnote,
                lineHeight = 17.sp,
            ),
        )
    }
}

/**
 * Unified empty state (ContentUnavailableView pattern) for Drawer, Schedules, and Folders pages:
 * optional leading visual (icon or mascot), centred copy, and optional primary action button.
 */
@Composable
fun MiodoEmptyState(
    message: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    leading: (@Composable () -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    actionIcon: Glyph = Glyph.Plus,
) {
    val t = tint
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.x3),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.height(Space.m))
        }
        if (!title.isNullOrBlank()) {
            BasicText(
                text = title,
                style = TextStyle(
                    color = t.label,
                    fontSize = IosType.body,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                ),
            )
            Spacer(Modifier.height(Space.xs))
        }
        BasicText(
            text = message,
            style = TextStyle(
                color = t.secondaryLabel,
                fontSize = IosType.subheadline,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            ),
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Spacer(Modifier.height(Space.l))
            MiodoButton(
                text = actionLabel,
                onClick = onAction,
                leadingIcon = actionIcon,
                style = MiodoButtonStyle.Prominent, // D1: an empty screen's one action is the primary action
            )
        }
    }
}

/**
 * Unified glass floating container for sheets and approval prompts (30dp radius + optional amber ring).
 */
@Composable
fun Modifier.miodoSheetSurface(
    highlightAmber: Boolean = false,
): Modifier {
    val shape = RoundedCornerShape(Radius.sheet)
    return this
        .glassCard(shape)
        .then(if (highlightAmber) Modifier.border(1.dp, tint.amberLine, shape) else Modifier)
}
