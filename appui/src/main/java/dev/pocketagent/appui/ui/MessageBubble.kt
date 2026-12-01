package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import dev.pocketagent.appui.R
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * F9 P1/P2: extracted from Chat.kt — message bubbles, entrance physics, attachments, and reply formatting.
 */

internal val GROUP_GAP = Space.xs
internal val BETWEEN_GROUPS = Space.l
/** 012 §3, solid: response 0.42 s → stiffness (2π / 0.42)² ≈ 224, damping 0.86. */
internal const val THREAD_STIFFNESS = 224f
/** A row is fully opaque once it has covered this share of its way in. */
private const val FADE_IN_SHARE = 0.32f
/** Radii on the 4 dp grid: outer corner, joined group corner, and tail. */
private val BUBBLE_R = 20.dp
private val JOIN_R = Radius.icon
private val TAIL_R = Space.xs

/** Who a row speaks for, for grouping: only bubbles group; a task card or a thought stands on its own. */
internal fun bubbleSide(row: Row): Boolean? = when (row) {
    is Row.User -> if (row.text.isNotBlank()) true else null
    is Row.Assistant -> false
    else -> null
}

/**
 * Your words rise into place: from 40 dp below, scale 0.9 → 1 on the rise spring (2.5 Hz, ζ 0.91),
 * faded in over the first third of the way. Reduced motion keeps only the fade.
 */
@Composable
internal fun Rising(id: Long, fresh: Boolean, content: @Composable () -> Unit) {
    val p = remember(id) { Animatable(if (fresh) 0f else 1f) }
    LaunchedEffect(id) { p.animateTo(1f, Physics.rise()) }
    val reduce = rememberReducedMotion()
    Box(Modifier.graphicsLayer {
        val k = p.value
        alpha = (k / FADE_IN_SHARE).coerceIn(0f, 1f)
        if (!reduce) {
            transformOrigin = TransformOrigin(1f, 1f)
            translationY = (1f - k) * 40.dp.toPx()
            scaleX = 0.9f + 0.1f * k
            scaleY = scaleX
        }
    }) { content() }
}

/**
 * A reply opens where the thinking was: from its top corner on the cat's side to its full size on
 * the smooth spring (1.8 Hz, ζ 1), faded in over the first third. Reduced motion keeps only the fade.
 */
@Composable
internal fun Dropping(id: Long, fresh: Boolean, content: @Composable () -> Unit) {
    val p = remember(id) { Animatable(if (fresh) 0f else 1f) }
    LaunchedEffect(id) { p.animateTo(1f, Physics.smooth()) }
    val reduce = rememberReducedMotion()
    Box(Modifier.graphicsLayer {
        val k = p.value
        alpha = (k / FADE_IN_SHARE).coerceIn(0f, 1f)
        if (!reduce) {
            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = 0.92f + 0.08f * k
            scaleY = scaleX
        }
    }) { content() }
}

/**
 * MessageBubble: yours in the brand blue with the small corner bottom-right, the agent's in a white bubble
 * with a soft shadow. Long press opens BubbleMenu with a bubble-shaped scrim hole.
 */
@Composable
internal fun Bubble(
    text: String,
    outgoing: Boolean,
    joinAbove: Boolean = false,
    joinBelow: Boolean = false,
    quote: Quote? = null,
    onReply: (() -> Unit)? = null,
    onQuoteTap: ((Long) -> Unit)? = null,
    highlighted: Boolean = false,
    /** The reply is still arriving: its unfinished Markdown tail is closed for drawing only. */
    streaming: Boolean = false,
    /** Ask the owner's sentence (this one, or the one this reply answered) again; null leaves it off the menu. */
    onAskAgain: (() -> Unit)? = null,
    /** Put the owner's own sentence back into the composer for editing and resending. */
    onEditAndResend: (() -> Unit)? = null,
    /** Save the prompt directly as a shortcut on the Home page. */
    onSaveAsShortcut: (() -> Unit)? = null,
) {
    val t = tint
    val near = if (joinAbove) JOIN_R else BUBBLE_R
    val nearBottom = if (joinBelow) JOIN_R else TAIL_R
    val topNear by animateDpAsState(near, Physics.quick(), label = "rTop")
    val bottomNear by animateDpAsState(nearBottom, Physics.quick(), label = "rBottom")
    val shape = if (outgoing) RoundedCornerShape(BUBBLE_R, topNear, bottomNear, BUBBLE_R)
    else RoundedCornerShape(topNear, BUBBLE_R, BUBBLE_R, bottomNear)
    val haptics = LocalHapticFeedback.current
    val clip = LocalClipboardManager.current
    var menu by remember { mutableStateOf(false) }
    val sink by animateFloatAsState(if (menu) 0.96f else 1f, spring(0.6f, 700f), label = "sink")
    val hl by animateFloatAsState(if (highlighted) 1f else 0f, if (highlighted) Physics.quick() else Physics.smooth(), label = "hl")
    var bubbleAt by remember { mutableStateOf<IntRect?>(null) }
    val densityNow = LocalDensity.current
    val dpPx: (Dp) -> Int = { with(densityNow) { it.roundToPx() } }
    val ctxNow = androidx.compose.ui.platform.LocalContext.current
    // UIAUDIT P0-4: "select text" opens the text in a selectable card; it used to reply instead.
    var selecting by remember { mutableStateOf(false) }
    if (selecting) androidx.compose.ui.window.Dialog(onDismissRequest = { selecting = false }) {
        // UIREVIEW a3: plain words (no Markdown marks) and a visible way out, for TalkBack too.
        Column(Modifier.clip(RoundedCornerShape(Radius.card)).background(tint.card)) {
            androidx.compose.foundation.text.selection.SelectionContainer {
                BasicText(dev.pocketagent.appui.markdown.MarkdownModel.toPlainText(text), Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp)
                    .heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                    style = TextStyle(color = tint.label, fontSize = IosType.body, lineHeight = IosType.body * 1.35f))
            }
            Box(Modifier.align(Alignment.End).padding(8.dp).heightIn(min = Space.x4).clip(RoundedCornerShape(Radius.image))
                .clickable(role = androidx.compose.ui.semantics.Role.Button) { selecting = false } // PressIndication ticks once
                .padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                BasicText(androidx.compose.ui.res.stringResource(dev.pocketagent.appui.R.string.select_text_done),
                    style = TextStyle(color = tint.blue, fontSize = IosType.body))
            }
        }
    }
    val actions = remember(text, onReply, onAskAgain, onEditAndResend, onSaveAsShortcut) {
        BubbleActions(
            reply = onReply,
            copy = {
                clip.setText(AnnotatedString(text))
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            },
            selectText = { selecting = true },
            editAndResend = if (outgoing) onEditAndResend else null,
            askAgain = onAskAgain,
            readAloud = if (outgoing) null else ({ ReadAloud.toggle(ctxNow, text) }),
            saveAsShortcut = if (outgoing) onSaveAsShortcut else null,
            share = {
                runCatching {
                    val i = android.content.Intent(android.content.Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(android.content.Intent.EXTRA_TEXT, text)
                    // UIAUDIT P0-4: the share row was dead (nothing ever set the launcher it called).
                    ctxNow.startActivity(android.content.Intent.createChooser(i, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            },
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start) {
        if (outgoing) Spacer(Modifier.width(60.dp))
        Box(Modifier.onGloballyPositioned { c ->
            val o = c.localToScreen(Offset.Zero)
            bubbleAt = IntRect(
                o.x.toInt(), o.y.toInt(), (o.x + c.size.width).toInt(), (o.y + c.size.height).toInt(),
            )
        }) {
            Box {
                MenuScrim(menu, BubbleMenu.sampleHoleBounds { bubbleAt }, cornerDp = BUBBLE_R.value, dark = t.dark) { menu = false }
                if (onReply != null || actions.copy != null) MenuPopup(
                    visible = menu,
                    onDismissRequest = { menu = false },
                    origin = TransformOrigin(if (outgoing) 1f else 0f, 0f),
                    positioner = positionedAt { anchor, window, _, popup ->
                        val b = bubbleAt
                        val left = b?.left ?: anchor.left
                        val right = b?.right ?: anchor.right
                        val top = b?.top ?: anchor.top
                        val bottom = b?.bottom ?: anchor.bottom
                        val edge = if (outgoing) right - popup.width else left
                        val x = edge.coerceIn(dpPx(MENU_EDGE), (window.width - popup.width - dpPx(MENU_EDGE)).coerceAtLeast(dpPx(MENU_EDGE)))
                        val under = bottom + dpPx(Space.s)
                        val y = if (under + popup.height <= window.height) under else (top - popup.height - dpPx(Space.s)).coerceAtLeast(0)
                        IntOffset(x, y)
                    },
                ) { BubbleMenu(actions, outgoing = outgoing, onDismiss = { menu = false }) }
                Column(horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
                    if (quote != null) {
                        Row(
                            Modifier.clip(RoundedCornerShape(Radius.icon))
                                .background(t.fill)
                                .then(if (onQuoteTap != null) Modifier.clickable(role = Role.Button) { onQuoteTap(quote.id) } else Modifier)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            GlyphIcon(Glyph.ArrowUp, t.blueText, Modifier.graphicsLayer { rotationZ = 180f }, size = IconSize.micro, weight = IconStroke.bold)
                            BasicText(
                                quote.excerpt,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
                            )
                        }
                        Spacer(Modifier.height(Space.xs))
                    }
                    Box {
                        val chrome = Modifier.graphicsLayer { scaleX = sink; scaleY = sink }
                            .semantics { if (outgoing || onReply != null) customActions = accessibilityActions(actions, { menu = false }, ctxNow) }
                            .combinedClickable(
                                remember { MutableInteractionSource() },
                                null,
                                onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true },
                                onClick = {},
                            )
                            .widthIn(max = if (outgoing) 320.dp else 600.dp)
                            // Grok reference (tt 11-29): the agent's reply is text on the page, no bubble; yours keeps its blue one.
                            // Grok reference (tt 11-29): your words on a quiet white bubble, the agent's straight on the page.
                            .then(if (outgoing) Modifier.clip(shape).background(t.card) else Modifier)
                            .then(if (hl > 0f) Modifier.background(t.blueSoft.copy(alpha = hl * .9f), shape) else Modifier)
                            .padding(horizontal = if (outgoing) 14.dp else 4.dp, vertical = if (outgoing) 10.dp else 2.dp)
                        // Figma A (tt 11-28): the agent's reply is Markdown — lists, tables, code, links; yours stays plain.
                        if (outgoing) BasicText(AnnotatedString(text), chrome,
                            style = TextStyle(color = t.greetingInk, fontSize = 17.sp, lineHeight = 26.sp))
                        else MarkdownReply(text, streaming, chrome, containerGround = t.page)
                    }
                }
            }
        }
    }
}


/** Photos sent with a message, over its bubble on the right: one large, or a row of squares. */
@Composable
internal fun OutgoingPictures(photos: List<OutgoingAttachment>) {
    val images by produceState(emptyList<ImageBitmap>(), photos) {
        value = withContext(Dispatchers.Default) {
            photos.take(6).mapNotNull { photo ->
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }
                android.graphics.BitmapFactory.decodeByteArray(photo.bytes, 0, photo.bytes.size, opts)?.asImageBitmap()
            }
        }
    }
    if (images.isNotEmpty()) Pictures(images)
}

@Composable
internal fun Pictures(pics: List<ImageBitmap>) {
    val shape = RoundedCornerShape(Radius.group)
    if (pics.size == 1) {
        val p = pics[0]
        Image(
            p,
            null,
            Modifier.widthIn(max = 220.dp).heightIn(max = 280.dp)
                .aspectRatio(p.width.toFloat() / p.height.coerceAtLeast(1))
                .clip(shape),
            contentScale = ContentScale.Crop,
        )
    } else Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        pics.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { thumb ->
                    Image(
                        thumb,
                        null,
                        Modifier.size(if (pics.size == 2) 112.dp else 72.dp).clip(shape),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
        }
    }
}

/**
 * The assistant's reply as shown: paired `**…**` becomes bold.
 * Copy uses the raw text, not this formatted AnnotatedString.
 */
@Deprecated("Superseded by MarkdownModel / MarkdownReply; retained for legacy ChatReplyFormatTest compatibility.")
internal fun formatAssistantText(raw: String): AnnotatedString =
    buildAnnotatedString {
        var i = 0
        while (i < raw.length) {
            val open = raw.indexOf("**", i)
            val close = if (open < 0) -1 else raw.indexOf("**", open + 2)
            val inner = if (close < 0) null else raw.substring(open + 2, close)
            if (open < 0 || close < 0 || inner.isNullOrBlank() || '\n' in inner) {
                if (open < 0 || close < 0) { append(raw.substring(i)); break }
                append(raw.substring(i, open + 2)); i = open + 2; continue
            }
            append(raw.substring(i, open))
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inner) }
            i = close + 2
        }
    }

/**
 * Under a finished reply (Figma A, tt 11-28): copy, read aloud, share, ask again — small glyphs, no labels; each says
 * what it does to a screen reader. Copy and share use the raw text; reading aloud speaks it without the Markdown marks.
 */
@Composable
internal fun ReplyActions(text: String, onAskAgain: (() -> Unit)?) {
    val t = tint
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // 48dp targets side by side (Gemini UI P1-8: at 36dp with 2dp between, a thumb on copy started reading aloud).
    // Pulled left so the first glyph lines up with the reply's text, not with its 48dp box.
    // F7 (11-29): Grok's row — one line of thin 20dp glyphs in the reading ink, so it belongs to the text above.
    Row(Modifier.offset(x = (-14).dp, y = (-6).dp)) {
        @Composable fun act(glyph: Glyph, label: Int, ink: androidx.compose.ui.graphics.Color = t.label.copy(alpha = .62f), run: () -> Unit) {
            val cd = stringResource(label)
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = cd, onClick = run)
                .semantics { contentDescription = cd }, contentAlignment = Alignment.Center) {
                GlyphIcon(glyph, ink, size = IconSize.regular, weight = IconStroke.thin)
            }
        }
        CopyMark(text, stringResource(R.string.bubble_copy), glyph = 20.dp)
        // Blue while this reply is being read; the same tap stops it.
        val reading = ReadAloud.speaking == text
        act(Glyph.Speaker, if (reading) R.string.reply_read_stop else R.string.reply_read_aloud, if (reading) t.blueText else t.label.copy(alpha = .62f)) { ReadAloud.toggle(ctx, text) }
        act(Glyph.Share, R.string.bubble_share) {
            runCatching {
                ctx.startActivity(android.content.Intent.createChooser(
                    android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, text), null,
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        if (onAskAgain != null) act(Glyph.Retry, R.string.reply_ask_again, run = onAskAgain)
    }
}

/** The phone's own text-to-speech, one engine for the app; a second tap on the same reply stops it. */
internal object ReadAloud {
    // The engine's start-up callback runs on a binder thread; the taps on the main thread (Gemini review P2-3).
    @Volatile private var tts: android.speech.tts.TextToSpeech? = null
    @Volatile private var ready = false
    /** What the owner last asked to hear; the engine's start-up callback reads this, not what was asked first. */
    @Volatile private var wanted: String? = null
    /** The reply being read now, for its button; null when silent. */
    var speaking by androidx.compose.runtime.mutableStateOf<String?>(null)
        private set
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun toggle(ctx: android.content.Context, raw: String) {
        val engine = tts
        if (engine != null && ready && engine.isSpeaking && wanted == raw) { stop(); return }
        wanted = raw
        if (engine != null) { if (ready) speak(engine, raw); return }
        var made: android.speech.tts.TextToSpeech? = null
        made = android.speech.tts.TextToSpeech(ctx.applicationContext) { status ->
            ready = status == android.speech.tts.TextToSpeech.SUCCESS
            // An engine that failed to start is dropped, so the next tap tries again instead of staying silent.
            if (!ready) { made?.shutdown(); if (tts === made) tts = null; main.post { speaking = null }; return@TextToSpeech }
            made?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { if (id == lastId) main.post { speaking = null } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { main.post { speaking = null } }
            })
            // Only the latest request, and only if nothing stopped it while the engine was starting.
            val now = wanted
            if (ready && now != null) made?.let { speak(it, now) }
        }
        tts = made
    }

    /** Silence: leaving the chat, the app going to the background, or a new conversation (closeout review). */
    fun stop() {
        wanted = null
        speaking = null
        if (ready) tts?.stop()
    }

    @Volatile private var lastId: String? = null
    private var serial = 0

    private fun speak(engine: android.speech.tts.TextToSpeech, raw: String) {
        val words = dev.pocketagent.appui.markdown.MarkdownModel.toPlainText(raw)
        // The engine refuses text past its limit; a long reply is queued in pieces cut at sentence ends where it can.
        val max = (android.speech.tts.TextToSpeech.getMaxSpeechInputLength() - 1).coerceAtLeast(200)
        val parts = chunks(words, max)
        // Ids unique per reading (R6): a late "done" from reply A must not clear B's speaking mark.
        val run = ++serial
        lastId = "reply-$run-${parts.lastIndex}"
        main.post { speaking = raw }
        parts.forEachIndexed { i, part ->
            engine.speak(part, if (i == 0) android.speech.tts.TextToSpeech.QUEUE_FLUSH else android.speech.tts.TextToSpeech.QUEUE_ADD, null, "reply-$run-$i")
        }
    }

    internal fun chunks(text: String, max: Int): List<String> {
        val out = ArrayList<String>()
        var rest = text
        while (rest.length > max) {
            val cut = rest.substring(0, max).let { head -> maxOf(head.lastIndexOfAny(charArrayOf('。', '！', '？', '.', '!', '?', '\n')) + 1, 0) }
                .takeIf { it > max / 2 } ?: max
            out += rest.substring(0, cut); rest = rest.substring(cut)
        }
        if (rest.isNotBlank()) out += rest
        return out
    }
}
