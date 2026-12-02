package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.LiveStream
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.mascot.MascotState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/*
 * VD mode's live window (tt 2026-11-18, loop/specs/VD-UI-ALIGN.md v1): the agent's screen as a floating window the
 * owner can drag anywhere, collapse into a capsule (the cat + progress) and open full screen. It turns amber and
 * ticks once when the task needs the owner. The same window is drawn inside the app (this file) and, later, as a
 * system overlay when the owner leaves the app.
 */

/** What the floating window shows besides the picture. */
/** [holding]: the app a finished task left open on the agent's screen (G6); the capsule then says so and can close it. */
data class LiveStatus(val step: String?, val needsYou: Boolean, val holding: String? = null)

/** The window's own width when open; the height follows the picture (a phone is about 9:20). */
private val WINDOW_WIDTH = 112.dp
private val EDGE = 12.dp

internal fun AnimatedContentTransitionScope<Boolean>.liveFormMotion(reduced: Boolean, rightSide: Boolean): ContentTransform {
    if (reduced) return (EnterTransition.None togetherWith ExitTransition.None).using(null)
    val origin = TransformOrigin(if (rightSide) 1f else 0f, 0.5f)
    return (fadeIn(Physics.quick()) + scaleIn(Physics.pop(), initialScale = .96f, transformOrigin = origin)) togetherWith
        (fadeOut(Physics.quick()) + scaleOut(Physics.quick(), targetScale = .96f, transformOrigin = origin))
}

/**
 * The floating live window over the page. [topInset]/[bottomInset] keep it off the header and the message field.
 * The window remembers where the owner put it and snaps to the nearer side when let go.
 */
@Composable
fun FloatingLive(
    frame: LiveFrame?,
    stream: LiveStream?,
    status: LiveStatus,
    onOpen: () -> Unit,
    topInset: androidx.compose.ui.unit.Dp,
    bottomInset: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    /** The keyboard is up: there is no room for a picture beside the task card, so only the capsule is shown. */
    compact: Boolean = false,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val placement = remember(context) { context.getSharedPreferences("live_placement", android.content.Context.MODE_PRIVATE) }
    val reduce = rememberReducedMotion()
    val haptics = LocalHapticFeedback.current
    // At large text sizes the open window would sit on the task card's words: it starts as the capsule there.
    val fontScale = LocalDensity.current.fontScale
    var collapsed by rememberSaveable { mutableStateOf(fontScale >= 1.5f) }
    // Ticks once each time the task starts needing the owner.
    LaunchedEffect(status.needsYou) { if (status.needsYou) haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val area = with(density) { androidx.compose.ui.geometry.Size(maxWidth.toPx(), maxHeight.toPx()) }
        val edge = with(density) { EDGE.toPx() }
        val top = with(density) { topInset.toPx() } + edge
        val bottomLimit = area.height - with(density) { bottomInset.toPx() } - edge
        var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
        // Where the owner left it, as fractions so a rotation keeps it on the same side.
        var rightSide by rememberSaveable { mutableStateOf(placement.getBoolean("in_app_right", true)) }
        // Starts low on the right, beside the task card it pictures (the newest rows), not over what was just said.
        var yFraction by rememberSaveable { mutableStateOf(placement.getFloat("in_app_y", 1f).coerceIn(0f, 1f)) }
        val scope = rememberCoroutineScope()
        // Fractions keep the anchored edge fixed even while the capsule and video window are changing size.
        val pos = remember { Animatable(Offset(if (rightSide) 1f else 0f, yFraction), Offset.VectorConverter) }
        var dragging by remember { mutableStateOf(false) }
        // feel: the window is a body on a 3.6 Hz spring (ζ 0.9, so a throw lands with a 0.2 % settle against its side).
        // A release keeps its own speed and the side is chosen by where it would coast (Physics.project), not by where the
        // finger let go, so a flick toward the far side crosses even from a short throw.
        val snapStiffness = 500f
        val snapRatio = .9f
        val tracker = remember { androidx.compose.ui.input.pointer.util.VelocityTracker() }
        var throwV by remember { mutableStateOf(Offset.Zero) }
        LaunchedEffect(rightSide, yFraction, dragging, reduce, status.needsYou) {
            if (dragging || status.needsYou) return@LaunchedEffect
            val target = Offset(if (rightSide) 1f else 0f, yFraction)
            val v = throwV; throwV = Offset.Zero
            if (reduce) pos.snapTo(target) else pos.animateTo(target, spring(snapRatio, snapStiffness, visibilityThreshold = Offset(.001f, .001f)), v)
        }
        fun horizontalSpan() = (area.width - 2 * edge - size.width).coerceAtLeast(0f)
        fun verticalSpan() = (bottomLimit - top - size.height).coerceAtLeast(0f)
        fun settleDrag() {
            val raw = tracker.calculateVelocity()
            val v = Offset(raw.x / horizontalSpan().coerceAtLeast(1f), raw.y / verticalSpan().coerceAtLeast(1f))
            rightSide = Physics.project(pos.value.x, v.x) > .5f
            yFraction = Physics.project(pos.value.y, v.y).coerceIn(0f, 1f)
            placement.edit().putBoolean("in_app_right", rightSide).putFloat("in_app_y", yFraction).apply()
            throwV = v
            dragging = false
        }
        if (!status.needsYou) Box(
            Modifier
                .offset {
                    val x = edge + horizontalSpan() * pos.value.x.coerceIn(0f, 1f)
                    val y = top + verticalSpan() * pos.value.y.coerceIn(0f, 1f)
                    IntOffset(x.roundToInt(), y.roundToInt())
                }
                .graphicsLayer { alpha = if (size.width > 0) 1f else 0f }
                .onSizeChanged { size = it }
                .pointerInput(area, top, bottomLimit) {
                    // The embedded TextureView can take the main pass. Track on the initial pass and
                    // consume only after touch slop so a stationary tap still opens the viewer.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        var displacement = Offset.Zero
                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    if (dragging) change.consume()
                                    break
                                }
                                var delta = change.positionChange()
                                if (!dragging) {
                                    displacement += delta
                                    if (displacement.getDistance() <= viewConfiguration.touchSlop) continue
                                    delta = displacement
                                    dragging = true
                                    tracker.resetTracking()
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) { pos.stop() }
                                }
                                change.consume()
                                tracker.addPosition(change.uptimeMillis, change.position +
                                    Offset(pos.value.x * horizontalSpan(), pos.value.y * verticalSpan()))
                                val x = pos.value.x + delta.x / horizontalSpan().coerceAtLeast(1f)
                                val y = pos.value.y + delta.y / verticalSpan().coerceAtLeast(1f)
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    pos.snapTo(Offset(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f)))
                                }
                            }
                        } finally {
                            if (dragging) settleDrag()
                        }
                    }
                },
        ) {
            val anchor = if (rightSide) Alignment.CenterEnd else Alignment.CenterStart
            // U18: keep the floating preview as a compact capsule until a real non-blank frame or video
            // frame has rendered, so an empty pale virtual-display frame never covers the task card.
            var streamReady by remember(stream) { mutableStateOf(false) }
            val hasPicture = frame != null || streamReady
            val smallForm = collapsed || compact || !hasPicture
            Box(contentAlignment = anchor) {
                if (smallForm && !collapsed && !compact && stream != null && !streamReady) {
                    // Attach a tiny invisible probe view so the decoder receives a surface and can signal
                    // the moment the first non-blank app frame arrives.
                    key(stream) {
                        StreamView(
                            stream = stream,
                            modifier = Modifier.size(24.dp, 48.dp).graphicsLayer { alpha = 0f },
                            skipBlankFrames = true,
                            onPainted = { if (!streamReady) streamReady = true },
                        )
                    }
                }
                AnimatedContent(smallForm, contentAlignment = anchor,
                    transitionSpec = { liveFormMotion(reduce, rightSide) }, label = "liveForm") { small ->
                    val active = size.width > 0 && small == smallForm
                    // In the app the task card says the step; the words here only covered it (5560, 11-24).
                    if (small) LiveCapsule(status.copy(step = null), onExpand = {
                        if (compact || !hasPicture) onOpen() else collapsed = false
                    }, enabled = active)
                    else LiveMiniWindow(frame, status, onOpen = onOpen, onCollapse = { collapsed = true },
                        stream = if (active) stream else null, caption = false, enabled = active)
                }
            }
        }
    }
}

/** The open form: the picture, a Live badge, the current step, a collapse button. */
@Composable
internal fun LiveMiniWindow(frame: LiveFrame?, status: LiveStatus, onOpen: () -> Unit, onCollapse: () -> Unit, stream: LiveStream? = null, caption: Boolean = true, enabled: Boolean = true) {
    val t = tint
    val shape = RoundedCornerShape(Radius.choice)
    val ring = if (status.needsYou) t.amber else if (t.dark) Color.White.copy(alpha = .14f) else Color.Black.copy(alpha = .08f)
    val openLabel = stringResource(R.string.live_open)
    val needs = stringResource(R.string.live_needs_you)
    // While the agent has the phone, a brand-blue light runs round the window's edge (tt 11-28: operation motion);
    // amber when it needs the owner (the ring above), still when it is only holding a finished app or motion is reduced.
    val flowing = !status.needsYou && status.holding == null && !rememberReducedMotion()
    val edge = if (flowing) rememberInfiniteTransition(label = "edge").animateFloat(0f, 1f,
        infiniteRepeatable(tween(2400, easing = LinearEasing)), label = "p") else null // ambient: the agent is acting
    val edgeColor = t.blue
    Box(
        Modifier.width(WINDOW_WIDTH)
            .shadow(16.dp, shape, ambientColor = Color.Black.copy(alpha = .18f), spotColor = Color.Black.copy(alpha = .18f))
            .clip(shape).background(Color(0xFF111214))
            .border(if (status.needsYou) 2.dp else 0.5.dp, ring, shape)
            .drawWithContent {
                drawContent()
                val p = edge?.value ?: return@drawWithContent
                drawOutline(shape.createOutline(size, layoutDirection, this), edgeBrush(edgeColor, p, center), style = Stroke(3.dp.toPx()))
            }
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = openLabel, onClick = onOpen)
            .semantics { contentDescription = openLabel; if (status.needsYou) stateDescription = needs },
    ) {
        FramePicture(frame, Modifier.fillMaxWidth().aspectRatio(frameAspect(frame, stream)), stream = stream)
        // A soft scrim at the bottom so the step line reads over any screen. In the app the task card already says
        // the step, so the window there is only the picture.
        if (caption) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .72f))))
            .padding(start = 8.dp, end = 8.dp, top = 18.dp, bottom = 7.dp)) {
            BasicText(if (status.needsYou) needs else status.step.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = if (status.needsYou) t.amber else Color.White, fontSize = IosType.caption, fontWeight = FontWeight.Medium, lineHeight = IosType.caption * 1.25f))
        }
        LiveBadge(Modifier.align(Alignment.TopStart).padding(6.dp), amber = status.needsYou)
        // Collapse: a small mark, a full 48 dp target in the corner.
        val collapse = stringResource(R.string.live_collapse)
        Box(Modifier.align(Alignment.TopEnd).size(48.dp).clickable(enabled = enabled, role = Role.Button, onClickLabel = collapse, onClick = onCollapse)
            .semantics { contentDescription = collapse }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(22.dp).clip(CircleShape).background(Color.Black.copy(alpha = .45f)), contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.Minus, Color.White, size = IconSize.micro, weight = IconStroke.bold)
            }
        }
    }
}

/** A comet of [c] round the edge at loop position [p]: a bright head, a fading tail, a faint glow everywhere else. */
internal fun edgeBrush(c: Color, p: Float, center: Offset): Brush {
    val n = 36
    val stops = Array(n + 1) { i ->
        val f = i / n.toFloat()
        val v = ((f - p) % 1f + 1f) % 1f
        f to c.copy(alpha = 0.18f + 0.82f * v * v * v)
    }
    return Brush.sweepGradient(*stops, center = center)
}

/** The collapsed form: the cat and how far it is, amber when it needs the owner. */
@Composable
internal fun LiveCapsule(status: LiveStatus, onExpand: () -> Unit, enabled: Boolean = true, onClose: (() -> Unit)? = null) {
    val t = tint
    val expand = stringResource(R.string.live_expand)
    val needs = stringResource(R.string.live_needs_you)
    val label = when {
        status.needsYou -> needs
        status.holding != null -> stringResource(R.string.live_holding, status.holding)
        else -> status.step
    }
    Row(
        Modifier.height(48.dp)
            .shadow(14.dp, CircleShape, ambientColor = Color.Black.copy(alpha = .16f), spotColor = Color.Black.copy(alpha = .16f))
            .clip(CircleShape).background(if (status.needsYou) t.amberSoft else t.card)
            .border(if (status.needsYou) 1.5.dp else 0.5.dp, if (status.needsYou) t.amber else if (t.dark) Color.White.copy(alpha = .12f) else Color.Black.copy(alpha = .06f), CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = expand, onClick = onExpand)
            .semantics { contentDescription = expand; if (status.needsYou) stateDescription = needs }
            .padding(start = 6.dp, end = if (onClose != null || label == null) 6.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(if (status.needsYou) t.amberSoft else t.blueSoft), contentAlignment = Alignment.TopCenter) {
            // Still: this overlay already runs a hardware decoder for the live stream; the mascot must not compete with it.
            MascotBust(if (status.needsYou) MascotState.Waiting else MascotState.PhoneUse, 36.dp, still = true)
        }
        // What it is doing, not "2/3": the plan is a guess that its own actions replace, so the count ran 1/3, 2/2, 3/3.
        if (label != null) BasicText(label, Modifier.widthIn(max = 168.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = if (status.needsYou) t.amberInk else t.label, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"))
        if (onClose != null) {
            val close = stringResource(R.string.live_close_screen)
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClickLabel = close, onClick = onClose)
                .semantics { contentDescription = close }, contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.micro, weight = IconStroke.thin)
            }
        }
    }
}

/** The small "Live" mark: a breathing dot and the word. */
@Composable
private fun LiveBadge(modifier: Modifier, amber: Boolean) {
    val t = tint
    val reduce = rememberReducedMotion()
    val beat = if (reduce) 1f else rememberInfiniteTransition(label = "live").animateFloat(.35f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse), label = "dot").value // ambient: live dot
    Row(modifier.clip(CircleShape).background(Color.Black.copy(alpha = .5f)).padding(5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(6.dp).graphicsLayer { alpha = beat }.clip(CircleShape).background(if (amber) t.amber else Color(0xFFFF4D4F)))
    }
}

/** Width over height of the agent's screen; a phone's 9:20 before the first picture arrives. */
fun frameAspect(frame: LiveFrame?, stream: LiveStream? = null): Float =
    (stream?.let { it.width.toFloat() / it.height.coerceAtLeast(1) } ?: frame?.image?.let { it.width.toFloat() / it.height.coerceAtLeast(1) })?.coerceIn(.3f, 1.5f) ?: (9f / 20f)

/** The video: a TextureView (it clips and scales with Compose, unlike a SurfaceView) whose Surface the stream draws on. */
@Composable
private fun StreamView(stream: LiveStream, modifier: Modifier, skipBlankFrames: Boolean = false, onPainted: () -> Unit = {}) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val fps by dev.pocketagent.appui.ui.LiveFpsPref.current.collectAsState()
    LaunchedEffect(Unit) { dev.pocketagent.appui.ui.LiveFpsPref.load(ctx) }
    LaunchedEffect(stream, fps) { stream.setFps(fps) }
    var surface by remember { mutableStateOf<android.view.Surface?>(null) }
    // The listener is made once with the view; a new stream (and its own "painted" flag) must still be reached.
    val paintedNow by androidx.compose.runtime.rememberUpdatedState(onPainted)
    val filterBlank by androidx.compose.runtime.rememberUpdatedState(skipBlankFrames)
    var reportedPainted by remember(stream) { mutableStateOf(false) }
    DisposableEffect(stream, surface) {
        val s = surface
        if (s != null) stream.attach(s)
        onDispose { if (s != null) stream.detach(s) }
    }
    androidx.compose.ui.viewinterop.AndroidView(factory = { c ->
        android.view.TextureView(c).apply {
            isOpaque = false
            val tv = this
            surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) { surface = android.view.Surface(st) }
                override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean { surface?.let { stream.detach(it); it.release() }; surface = null; return true }
                override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {
                    if (reportedPainted) {
                        paintedNow()
                        return
                    }
                    if (filterBlank) {
                        val blank = runCatching {
                            val sample = tv.getBitmap(24, 48) ?: return@runCatching false
                            try {
                                dev.pocketagent.agent.display.LiveFrameDecoder.isBlankScreen(sample)
                            } finally {
                                sample.recycle()
                            }
                        }.getOrDefault(false)
                        if (blank) return
                    }
                    reportedPainted = true
                    paintedNow()
                }
            }
        }
    }, modifier)
}

/**
 * The picture itself, with a blue ring where the agent last tapped: the ring grows and fades once per new picture,
 * so the owner sees what was pressed.
 */
@Composable
fun FramePicture(frame: LiveFrame?, modifier: Modifier = Modifier, showTap: Boolean = true, stream: LiveStream? = null) {
    val t = tint
    val reduce = rememberReducedMotion()
    Box(modifier.background(Color(0xFF111214)), contentAlignment = Alignment.Center) {
        // The surface stays attached while only the placeholder fades after a decoded frame reaches the view.
        var painted by remember(stream) { mutableStateOf(false) }
        if (stream != null) key(stream) {
            StreamView(stream, Modifier.fillMaxSize(), skipBlankFrames = true, onPainted = { if (!painted) painted = true })
        }
        val placeholder by animateFloatAsState(if (painted) 0f else 1f,
            if (reduce || !painted) snap() else Physics.quick(), label = "livePlaceholder")
        if (!painted || placeholder > 0f) Box(
            Modifier.matchParentSize().graphicsLayer { alpha = if (painted) placeholder else 1f }
                .background(Color(0xFF111214)),
            contentAlignment = Alignment.Center,
        ) {
            if (frame == null) {
                BasicText(stringResource(R.string.live_waiting_frame), Modifier.padding(8.dp),
                    style = TextStyle(color = Color.White.copy(alpha = .6f), fontSize = IosType.caption))
            } else {
                val image = remember(frame.seq) { frame.image.asImageBitmap() }
                Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
        val tap = frame?.tap
        if (showTap && tap != null) {
            val k = remember(frame.seq) { Animatable(if (reduce) 1f else 0f) }
            LaunchedEffect(frame.seq) { if (!reduce) k.animateTo(1f, Physics.smooth()) }
            Canvas(Modifier.fillMaxSize()) {
                val c = Offset(size.width * tap.x, size.height * tap.y)
                val small = size.minDimension * .035f
                val big = size.minDimension * .11f
                val p = k.value
                drawCircle(t.blue.copy(alpha = .9f * (1f - p * .6f)), radius = small, center = c)
                drawCircle(t.blue.copy(alpha = 1f - p), radius = small + (big - small) * p, center = c, style = Stroke(size.minDimension * .012f))
                drawCircle(Color.White.copy(alpha = .9f * (1f - p * .6f)), radius = small, center = c, style = Stroke(size.minDimension * .006f))
            }
        }
    }
}

/**
 * Full screen: the agent's screen to look at closely (pinch to zoom, drag to pan, double tap for 2.5×), what it is
 * doing now, and the owner's two moves — stop, or take over (the app moves to the owner's screen).
 */
@Composable
fun LiveViewer(
    frame: LiveFrame?,
    stream: LiveStream?,
    app: String,
    status: LiveStatus,
    onClose: () -> Unit,
    onStop: () -> Unit,
    onTakeOver: (() -> Unit)?,
    onReview: () -> Unit,
) {
    val t = tint
    val ground = Color(0xFF0B0C0E)
    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var frameSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    // P1-10: the zoomed picture can be dragged only as far as its own edges, never off into the dark.
    val zoom = rememberTransformableState { z, p, _ ->
        scale = (scale * z).coerceIn(1f, 4f)
        val maxX = frameSize.width * (scale - 1f) / 2f
        val maxY = frameSize.height * (scale - 1f) / 2f
        pan = if (scale <= 1f) Offset.Zero else (pan + p).let { Offset(it.x.coerceIn(-maxX, maxX), it.y.coerceIn(-maxY, maxY)) }
    }
    Column(Modifier.fillMaxSize().background(ground).systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            val close = stringResource(R.string.live_close)
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = close, onClick = onClose)
                .semantics { contentDescription = close }, contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.ArrowDown, Color.White, size = IconSize.medium, weight = IconStroke.regular)
            }
            BasicText(stringResource(R.string.live_title, app), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = Color.White, fontSize = IosType.body, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
            LiveBadge(Modifier.padding(end = 12.dp), amber = status.needsYou)
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = Space.xl, vertical = Space.s), contentAlignment = Alignment.Center) {
            FramePicture(frame, stream = stream, modifier =
                Modifier.fillMaxHeight().aspectRatio(frameAspect(frame, stream), matchHeightConstraintsFirst = true)
                    .clip(RoundedCornerShape(Radius.card))
                    .onSizeChanged { frameSize = it }
                    .graphicsLayer { scaleX = scale; scaleY = scale; translationX = pan.x; translationY = pan.y }
                    .transformable(zoom)
                    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; pan = Offset.Zero } else scale = 2.5f }) })
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = Space.xl).padding(bottom = Space.l), verticalArrangement = Arrangement.spacedBy(Space.m)) {
            if (status.needsYou) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(t.amber.copy(alpha = .16f)).padding(start = Space.m, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    BasicText(stringResource(R.string.live_needs_you), Modifier.weight(1f), style = TextStyle(color = t.amber, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                    BasicText(stringResource(R.string.live_go_confirm), Modifier.heightIn(min = 40.dp).clip(CircleShape).background(t.amber)
                        .clickable(role = Role.Button, onClick = onReview).padding(horizontal = Space.l, vertical = 10.dp),
                        style = TextStyle(color = Color.Black, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                }
            } else if (!status.step.isNullOrBlank()) {
                BasicText(status.step, maxLines = 2, overflow = TextOverflow.Ellipsis, style = TextStyle(color = Color.White.copy(alpha = .9f), fontSize = IosType.subheadline))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                dev.pocketagent.appui.ui.kit.MiodoButton(
                    text = stringResource(R.string.cd_stop),
                    leadingIcon = dev.pocketagent.appui.ui.Glyph.Stop,
                    onClick = onStop,
                    modifier = Modifier.weight(1f).height(50.dp),
                    shape = CircleShape,
                    groundOverride = Color.White.copy(alpha = .08f),
                    inkOverride = t.red,
                )
                if (onTakeOver != null) dev.pocketagent.appui.ui.kit.MiodoButton(
                    text = stringResource(R.string.live_takeover),
                    leadingIcon = dev.pocketagent.appui.ui.Glyph.Hand,
                    onClick = onTakeOver,
                    modifier = Modifier.weight(1f).height(50.dp),
                    shape = CircleShape,
                    groundOverride = Color.White,
                    inkOverride = Color.Black,
                )
            }
        }
    }
}
