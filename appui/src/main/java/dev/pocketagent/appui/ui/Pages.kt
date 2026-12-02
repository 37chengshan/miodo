package dev.pocketagent.appui.ui

import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import kotlin.math.roundToInt
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.togetherWith
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.glass.pressableScale

/*
 * The grouped-list kit every settings and setup page is made of (iOS inset grouped style): a compact bar
 * with a back chevron and a centred title, white cards on the page colour, 48dp rows, hairlines inset to
 * the text. One radius (16), one row height, two text colours.
 */

@Composable
fun GroupedPage(title: String, onBack: (() -> Unit)?, action: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val t = tint
    if (onBack != null) BackHandler(onBack = onBack)
    val backLabel = androidx.compose.ui.res.stringResource(dev.pocketagent.appui.R.string.cd_back)
    Column(Modifier.fillMaxSize().background(t.page).statusBarsPadding()) {
        Box(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp)) {
            if (onBack != null) Box(
                Modifier.align(Alignment.CenterStart).size(Space.x4).clip(CircleShape).clickable(role = Role.Button, onClick = onBack)
                    .semantics { contentDescription = backLabel },
                contentAlignment = Alignment.Center,
            ) { GlyphIcon(Glyph.Back, t.blueText, size = IconSize.regular, weight = IconStroke.bold) }
            BasicText(title, Modifier.align(Alignment.Center).padding(horizontal = 56.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = t.label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold))
            if (action != null) Box(Modifier.align(Alignment.CenterEnd)) { action() }
        }
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 32.dp),
            content = content,
        )
    }
}

/**
 * The page is a body on a spring (feel skill, "smooth, quick" blend: m 1 · 2.4 Hz · ζ 1 → stiffness 227).
 * 2.4 Hz: a page is big; it should read as sliding, not snapping, and settles in about 390 ms like iOS's push.
 * ζ 1: a page edge that overshoots and comes back would show the page under it, so it arrives without overshoot.
 */
internal fun <T> pushSpring(threshold: T? = null) = Physics.page(threshold)

/**
 * iOS push navigation between full pages (tt 11-23: the settings sub-pages crossfaded and the drawer showed through).
 *
 * Forward: the new page slides in over the whole width from the right edge, on top; the page under it drifts a
 * third to the left and dims a little. Back is the exact mirror, the leaving page staying on top. Every page is
 * opaque ([background]), so nothing underneath ever shows through, and nothing fades. [forward] tells a push from
 * a pop. Reduced motion: a straight cut.
 */
@Composable
fun <T> PushContent(target: T, forward: Boolean, modifier: Modifier = Modifier, background: Color = tint.page, label: String = "push", content: @Composable (T) -> Unit) {
    val reduce = dev.pocketagent.appui.glass.rememberReducedMotion()
    val fwd by androidx.compose.runtime.rememberUpdatedState(forward)
    androidx.compose.animation.AnimatedContent(target, modifier, transitionSpec = {
        if (reduce) return@AnimatedContent (androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None)
        val move = pushSpring(androidx.compose.ui.unit.IntOffset(1, 1))
        val t = if (fwd) androidx.compose.animation.slideInHorizontally(move) { it } togetherWith androidx.compose.animation.slideOutHorizontally(move) { -it / 3 }
            else androidx.compose.animation.slideInHorizontally(move) { -it / 3 } togetherWith androidx.compose.animation.slideOutHorizontally(move) { it }
        // The page that moves the full width is always the one on top.
        t.targetContentZIndex = if (fwd) 1f else -1f
        t using null
    }, label = label) { page ->
        // The page underneath (leaving on a push, arriving on a pop) is the one that dims.
        val dim = transition.animateFloat(label = "pushDim", transitionSpec = { pushSpring(0.001f) }) { s ->
            when (s) {
                androidx.compose.animation.EnterExitState.Visible -> 0f
                androidx.compose.animation.EnterExitState.PreEnter -> if (fwd) 0f else 0.10f
                androidx.compose.animation.EnterExitState.PostExit -> if (fwd) 0.10f else 0f
            }
        }
        // The page on its way out is still composed for the length of the slide; a screen reader must not land on it.
        val leaving = transition.targetState == androidx.compose.animation.EnterExitState.PostExit
        Box(Modifier.fillMaxSize().background(background)
            .then(if (leaving) Modifier.semantics { hideFromAccessibility() } else Modifier)
            .drawWithContent {
                drawContent()
                val k = dim.value
                if (k > 0f) drawRect(Color.Black.copy(alpha = k))
            }) { content(page) }
    }
}

/** A titled card of rows; the footer is the one place for a sentence of explanation. */
@Composable
fun Section(header: String? = null, footer: String? = null, rows: @Composable ColumnScope.() -> Unit) {
    val t = tint
    Spacer(Modifier.height(if (header != null) Space.xl else Space.m))
    if (header != null) BasicText(header, Modifier.padding(start = Space.l, bottom = 6.dp),
        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.group)).background(t.card), content = rows)
    if (footer != null) BasicText(footer, Modifier.padding(start = Space.l, end = Space.l, top = 6.dp),
        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 17.sp))
}

/**
 * One row: title (and an optional line under it) on the left, a value or [trailing] on the right,
 * a chevron when it opens something. [last] drops the hairline.
 */
@Composable
fun SettingRow(
    title: String,
    value: String? = null,
    sub: String? = null,
    valueColor: Color? = null,
    titleColor: Color? = null,
    last: Boolean = false,
    chevron: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    /** The value may give way to a one-line title (a long model name); otherwise a value that fits stays whole. */
    valueYields: Boolean = false,
    /** F9: a small tinted tile in front of the title (Poki's SettingsIcon); ignored when [leading] is given. */
    icon: Glyph? = null,
    iconTone: IconTone = IconTone.Blue,
    onClick: (() -> Unit)? = null,
) {
    val t = tint
    val lead: (@Composable () -> Unit)? = leading ?: icon?.let { g -> { SettingIcon(g, iconTone) } }
    val src = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val view = androidx.compose.ui.platform.LocalView.current
    // tt 11-23: no grey row any more. While held only the row's own words and marks fade (as an iOS text button
    // does); the card behind them never changes colour.
    // The same crisp spring as every press (PressFX): words fade under the finger and come back without a timer.
    val ink by androidx.compose.animation.core.animateFloatAsState(if (pressed) .45f else 1f, Physics.press(), label = "row")
    Column(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(src, null, role = Role.Button) { dev.pocketagent.appui.glass.tick(view); onClick() } else Modifier)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).graphicsLayer { alpha = ink }.padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (lead != null) { lead(); Spacer(Modifier.width(Space.m)) }
            // A model name as the value (Gemini UI P0-4): a long status line under the title took the width the name
            // needed ("deepseek-v4.1-…" at 1x). Such a row reads title and name on one line, the status on its own
            // line under both — and at large text title → name → status.
            val subUnder = valueYields && sub != null
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TitleValue(
                    Modifier.fillMaxWidth(),
                    valueYields = valueYields,
                    title = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            BasicText(title, style = TextStyle(color = titleColor ?: t.label, fontSize = IosType.body))
                            if (sub != null && !subUnder) BasicText(sub, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 16.sp))
                        }
                    },
                    value = value?.let { v ->
                        {
                            BasicText(v, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = valueColor ?: t.secondaryLabel, fontSize = IosType.body))
                        }
                    },
                )
                if (subUnder) BasicText(sub!!, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 16.sp))
            }
            trailing?.invoke()
            if (chevron && onClick != null) GlyphIcon(Glyph.Chevron, t.tertiaryLabel, Modifier.padding(start = 4.dp), size = IconSize.small, weight = IconStroke.regular)
        }
        // The hairline starts under the title, past the picture (44) or the icon tile (28) and its gap.
        if (!last) Box(Modifier.padding(start = when { leading != null -> 60.dp; icon != null -> Space.l + SettingIconSize + Space.m; else -> Space.l }).fillMaxWidth().height(0.5.dp).background(t.line))
    }
}

/** What an icon tile says: Miodo's own (blue), needs you (amber), or plain housekeeping (grey). */
enum class IconTone { Blue, Amber, Gray }

private val SettingIconSize = 28.dp

/** Poki's settings icon: a 28dp rounded tile in a soft tint with the glyph in the tint's ink. */
@Composable
fun SettingIcon(glyph: Glyph, tone: IconTone = IconTone.Blue) {
    val t = tint
    val (bg, ink) = when (tone) {
        IconTone.Blue -> t.blueSoft to t.blueText
        IconTone.Amber -> t.amberSoft to t.amberInk
        IconTone.Gray -> t.tertiaryFill to t.secondaryLabel
    }
    Box(Modifier.size(SettingIconSize).clip(RoundedCornerShape(Radius.icon)).background(bg), contentAlignment = Alignment.Center) {
        GlyphIcon(glyph, ink, size = IconSize.medium, weight = IconStroke.regular)
    }
}

/**
 * The title and the value of a [SettingRow], side by side.
 *
 * The title keeps at least its longest word on one line; the value gets what is left (never more than 180dp) and
 * ellipsizes. A plain Row with a capped value broke "Appearance" into "Appearanc / e" at 2x font.
 */
@Composable
private fun TitleValue(modifier: Modifier, title: @Composable () -> Unit, value: (@Composable () -> Unit)?, valueYields: Boolean = false) {
    androidx.compose.ui.layout.Layout(
        contents = listOf(title, value ?: {}),
        modifier = modifier,
    ) { (titles, values), c ->
        val gap = 12.dp.roundToPx()
        val tm = titles.first()
        val vm = values.firstOrNull()
        val vp = vm?.let {
            // 11-22: "Model & key" broke in two beside a long model name. Both whole when they fit; a short value (a
            // status such as "Disconnected") stays whole and the title wraps; a long one (a model name) yields to a
            // one-line title of up to 60 % of the row. The title always keeps its longest word.
            val titleLine = tm.maxIntrinsicWidth(c.maxHeight)
            val titleMin = tm.minIntrinsicWidth(c.maxHeight)
            val valueNat = it.maxIntrinsicWidth(c.maxHeight)
            // Only a value that yields is held to 180dp; another may use the room the title's wrapping leaves.
            val valueFull = if (valueYields) minOf(valueNat, 180.dp.roundToPx()) else valueNat
            // 11-22 (OCR): only a value that is allowed to yield (the model name) gives way to the title; any other
            // value that fits beside the title's longest word stays whole ("Fingerprint or screen lock").
            val titleW = when {
                titleLine + gap + valueFull <= c.maxWidth -> titleLine
                valueYields -> maxOf(minOf(titleLine, c.maxWidth * 3 / 5), titleMin)
                titleMin + gap + valueFull <= c.maxWidth -> c.maxWidth - gap - valueFull
                else -> titleMin
            }
            val room = c.maxWidth - titleW - gap
            val cap = (if (valueYields) minOf(180.dp.roundToPx(), room) else room).coerceAtLeast(0)
            // Large text (2x on a phone): beside the title the value would be cut to a few letters ("deepse…"), so it
            // goes under the title at the row's full width instead.
            // And a title that would wrap beside a value that keeps its place (a model id beside "Main model" broke
            // mid-word at 2x, Gemini UI P0-5): with large text, wrapping the title is worse than one more line.
            if (fontScale >= 1.3f && (cap < minOf(valueNat, 140.dp.roundToPx()) || (!valueYields && titleW < titleLine))) null to it.measure(androidx.compose.ui.unit.Constraints(maxWidth = c.maxWidth))
            else it.measure(androidx.compose.ui.unit.Constraints(maxWidth = cap)) to null
        }
        val under = vp?.second
        if (under != null) {
            val tp = tm.measure(c.copy(minWidth = 0))
            val space = 2.dp.roundToPx()
            val h = (tp.height + space + under.height).coerceIn(c.minHeight, c.maxHeight)
            return@Layout layout(c.maxWidth, h) {
                tp.place(0, 0)
                under.place(0, tp.height + space)
            }
        }
        val vp1 = vp?.first
        val valueW = vp1?.let { it.width + gap } ?: 0
        val tp = tm.measure(c.copy(minWidth = 0, maxWidth = (c.maxWidth - valueW).coerceAtLeast(0)))
        val h = maxOf(tp.height, vp1?.height ?: 0).coerceIn(c.minHeight, c.maxHeight)
        layout(c.maxWidth, h) {
            tp.place(0, (h - tp.height) / 2)
            vp1?.place(c.maxWidth - vp1.width, (h - vp1.height) / 2)
        }
    }
}

/** A filled capsule for the one main action of a page. */
@Composable
fun MainButton(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, icon: Glyph = Glyph.Check, onClick: () -> Unit) {
    val t = tint
    val src = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box(
        modifier.fillMaxWidth().heightIn(min = 50.dp).pressableScale(src, shape = CircleShape, haptic = false).clip(CircleShape)
            .background(if (enabled) t.solid else t.tertiaryFill)
            .clickable(src, null, enabled = enabled, role = Role.Button) { haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        val ink = if (enabled) t.onSolid else t.secondaryLabel
        // No text-only buttons: every main action carries its Lucide mark beside the word.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            GlyphIcon(icon, ink, size = IconSize.small, weight = IconStroke.bold)
            BasicText(label, style = TextStyle(color = ink, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
        }
    }
}

/**
 * One question, two answers, drawn with the app's own cards and buttons (no Material dialog): used
 * before a running task would be replaced (AUDIT B9). [onConfirm] is the destructive branch, so it
 * is the secondary button; leaving the task alone is the big one.
 */
@Composable
fun ConfirmCard(
    title: String,
    body: String,
    confirm: String,
    cancel: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val t = tint
    androidx.compose.ui.window.Dialog(onDismissRequest = onCancel) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(t.card).padding(Space.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(title, style = TextStyle(color = t.label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold))
            Spacer(Modifier.height(8.dp))
            BasicText(body, style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, lineHeight = 20.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center))
            Spacer(Modifier.height(18.dp))
            MainButton(cancel, icon = Glyph.Cross, onClick = onCancel)
            Spacer(Modifier.height(8.dp))
            dev.pocketagent.appui.ui.kit.MiodoButton(
                text = confirm,
                onClick = onConfirm,
                leadingIcon = Glyph.Check,
                modifier = Modifier.fillMaxWidth(),
                style = dev.pocketagent.appui.ui.kit.MiodoButtonStyle.Destructive,
                shape = CircleShape,
            )
        }
    }
}

/** A small round status mark: green tick when done, amber dot when it still needs you. */
@Composable
fun StatusMark(ok: Boolean) {
    val t = tint
    Box(Modifier.size(22.dp).clip(CircleShape).background(if (ok) t.green else t.amberSoft), contentAlignment = Alignment.Center) {
        if (ok) GlyphIcon(Glyph.Check, Color.White, size = IconSize.small, weight = IconStroke.bold)
        else Box(Modifier.size(8.dp).clip(CircleShape).background(t.amber))
    }
}

/**
 * The small on/off mark the settings rows use (a filled pill, no platform Switch so it matches the cards).
 * AUDIT-G: it can be its own button too ([onClickLabel] names what tapping does, for TalkBack).
 */
@Composable
fun SwitchDot(on: Boolean, onClickLabel: String? = null, onClick: (() -> Unit)? = null) {
    val t = tint
    // UIAUDIT P1-5: the knob slides and the track fades instead of jumping. (The size stays 44 x 26: a 44 dp tall
    // target made every row with a switch taller; the row itself is the bigger target where it has one.)
    val k by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0f, Physics.press(), label = "switch")
    val track by androidx.compose.animation.animateColorAsState(if (on) t.green else t.tertiaryFill, Physics.quick(), label = "track")
    Box(
        Modifier.size(width = 44.dp, height = 26.dp).clip(RoundedCornerShape(Radius.image))
            .background(track)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button) { onClick() }
                .semantics { if (onClickLabel != null) { contentDescription = onClickLabel; stateDescription = if (on) "on" else "off" } } else Modifier)
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset((18.dp.toPx() * k).roundToInt(), 0) }
            .size(20.dp).clip(CircleShape).background(if (on) t.card else t.card.copy(alpha = .9f)))
    }
}
