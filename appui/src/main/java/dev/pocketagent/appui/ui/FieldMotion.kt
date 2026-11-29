package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/*
 * Every text field's feel (tt 2026-11-18: the cursor, the placeholder leaving on tap, the field answering the tap).
 * Within one frame of the tap the placeholder steps aside and a soft blue caret grows in; typing moves nothing but
 * the caret, which jumps (keyboard-driven motion is never animated) and stays solid while keys come; idle, it
 * breathes rather than flashes. A tap elsewhere in the text lets the caret glide there. Reduced motion: no glide,
 * no grow, no slide.
 *
 * The platform caret is replaced because Compose's blinks hard on/off and cannot be restyled; ours is drawn from
 * the field's own text layout and scroll, so it stays exact when the text scrolls.
 */

/**
 * A filled field's answer to focus: the grey fill lifts to the card colour and a blue ring fades in around it.
 * Colour only (no size change), so nothing around it moves.
 */
@Composable
fun Modifier.focusRing(focused: Boolean, shape: androidx.compose.ui.graphics.Shape): Modifier {
    val t = tint
    val k by animateFloatAsState(if (focused) 1f else 0f, Physics.quick(), label = "ring")
    val ground = androidx.compose.ui.graphics.lerp(t.fill, t.card, k)
    return this.clip(shape).background(ground, shape).border(1.5.dp, t.blue.copy(alpha = .55f * k), shape)
}

/** A text field with the app's caret and placeholder; [onFocus] lets the caller add its own feedback (label colour, ring). */
@Composable
fun SoftField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "",
    hintColor: Color = tint.tertiaryLabel,
    textStyle: TextStyle,
    singleLine: Boolean = true,
    maxLines: Int = 1,
    secret: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onFocus: (Boolean) -> Unit = {},
    /** The laid-out line count, each time it changes (the composer grows its button row from it). */
    onLines: (Int) -> Unit = {},
) {
    // A secret (an API key) lives in memory only: rememberTextFieldState is saveable, so a typed key went into the
    // saved-instance bundle in plain text (closeout review P1-6). Non-secret fields keep surviving recreation.
    val state = if (secret) remember { TextFieldState(value) } else rememberTextFieldState(value)
    val latest by rememberUpdatedState(value)
    val change by rememberUpdatedState(onValueChange)
    // Text put in from outside (a shortcut pill, "rename", a cap the caller applied): the caret goes to its end.
    // Only a value we did not just report counts as outside: the caller's echo of our own text arrives a frame
    // late, and treating it as new would overwrite the keys typed since (fast typing dropped letters).
    var reported by remember { mutableStateOf(value) }
    LaunchedEffect(value) { if (value != reported && state.text.toString() != value) { reported = value; state.setTextAndPlaceCursorAtEnd(value) } }
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect { if (it != latest) { reported = it; change(it) } } }
    SoftFieldCore(state, modifier, hint, hintColor, textStyle, singleLine, maxLines, secret, keyboardOptions, onFocus, onLines)
}

@Composable
private fun SoftFieldCore(
    state: TextFieldState, modifier: Modifier, hint: String, hintColor: Color, textStyle: TextStyle,
    singleLine: Boolean, maxLines: Int, secret: Boolean, keyboardOptions: KeyboardOptions, onFocus: (Boolean) -> Unit,
    onLines: (Int) -> Unit = {},
) {
    val t = tint
    val reduce = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val scroll = rememberScrollState()
    val empty = state.text.isEmpty()

    // The placeholder: gone the moment the field is tapped (tt), back when it is left empty.
    val hintK by animateFloatAsState(if (empty && !focused) 1f else 0f,
        Physics.quick(), label = "hint")

    // The caret: grows in on focus, glides only for taps, breathes when idle.
    val grow = remember { Animatable(0f) }
    val x = remember { Animatable(0f) }
    val y = remember { Animatable(0f) }
    var placed by remember { mutableStateOf(false) }
    /** True only while the caret glides to a tapped spot; otherwise it is drawn straight from the current layout. */
    var gliding by remember { mutableStateOf(false) }
    fun caretAt(l: TextLayoutResult): Offset {
        val r = l.getCursorRect(state.selection.start.coerceIn(0, l.layoutInput.text.length))
        return Offset(r.left - if (singleLine) scroll.value else 0, r.top - if (singleLine) 0 else scroll.value)
    }
    val blink = remember { Animatable(1f) }
    LaunchedEffect(focused) {
        if (focused) { if (reduce) grow.snapTo(1f) else { grow.snapTo(0f); grow.animateTo(1f, Physics.press()) } }
        else { grow.snapTo(0f); placed = false }
    }
    // Restart the breathing after every edit or caret move: solid while keys come, then a soft fade loop.
    LaunchedEffect(focused) {
        if (!focused) return@LaunchedEffect
        snapshotFlow { state.text.toString() to state.selection }.collectLatest {
            blink.snapTo(1f)
            delay(500) // ambient: the caret's breathing is a clock
            while (true) {
                // Reduced motion (or animations off): the plain on/off blink, timed by the clock, not an animator
                // (with the animator scale at 0 an animation ends at once and the caret vanished).
                if (reduce) { blink.snapTo(0f); delay(500); blink.snapTo(1f); delay(500) } // clock: reduced-motion caret blink
                else blink.animateTo(1f, keyframes { durationMillis = 1000; 1f at 380; 0f at 540 using LinearEasing; 0f at 840 }) // ambient: caret breathing
            }
        }
    }
    // Where the caret goes. A text change moves it instantly; a caret-only move (a tap) glides.
    var lastText by remember { mutableStateOf(state.text.toString()) }
    LaunchedEffect(layout, state.selection, focused, scroll.value) {
        val l = layout ?: return@LaunchedEffect
        if (!focused) return@LaunchedEffect
        val (tx, ty) = caretAt(l)
        val typed = state.text.toString() != lastText
        lastText = state.text.toString()
        if (!placed || typed || reduce || (tx == x.value && ty == y.value)) { gliding = false; x.snapTo(tx); y.snapTo(ty); placed = true }
        else {
            gliding = true
            // UIREVIEW P1-3: children of this effect, so a newer caret move cancels the older glide.
            kotlinx.coroutines.coroutineScope {
                launch { x.animateTo(tx, Physics.instant()) }
                launch { y.animateTo(ty, Physics.instant()) }
            }
            gliding = false
        }
    }

    BasicTextField(
        state = state,
        modifier = modifier.onFocusChanged { if (focused != it.isFocused) { focused = it.isFocused; onFocus(it.isFocused) } },
        textStyle = textStyle,
        keyboardOptions = keyboardOptions,
        lineLimits = if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(1, maxLines),
        onTextLayout = { get -> layout = get(); layout?.let { onLines(it.lineCount) } },
        cursorBrush = SolidColor(Color.Transparent),
        outputTransformation = if (secret) OutputTransformation { for (i in 0 until length) replace(i, i + 1, "•") } else null,
        scrollState = scroll,
        decorator = { inner ->
            Box(Modifier.drawWithContent {
                drawContent()
                val l = layout
                if (focused && l != null && state.selection.collapsed) {
                    val lineH = l.getCursorRect(state.selection.start.coerceIn(0, l.layoutInput.text.length)).height
                    val w = 2.dp.toPx()
                    val h = lineH * (.6f + .4f * grow.value)
                    // Typing: drawn from this frame's layout, so it never trails the letter just typed.
                    val at = if (gliding) Offset(x.value, y.value) else caretAt(l)
                    val top = at.y + (lineH - h) / 2f
                    drawRoundRect(t.blue.copy(alpha = blink.value * if (reduce) 1f else grow.value),
                        topLeft = Offset(at.x, top), size = Size(w, h), cornerRadius = CornerRadius(w / 2f, w / 2f))
                }
            }) {
                if (hint.isNotEmpty() && hintK > 0f) BasicText(hint, Modifier.graphicsLayer {
                    alpha = hintK
                    if (!reduce) translationX = (1f - hintK) * 6.dp.toPx()
                }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = textStyle.copy(color = hintColor))
                inner()
            }
        },
    )
}
