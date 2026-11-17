package dev.pocketagent.appui.ui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.kyant.backdrop.Backdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Chrome
import dev.pocketagent.appui.glass.Chrome.chromeEdge
import dev.pocketagent.appui.glass.liquidGlass
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * The message field, following the iOS composer's behaviour (Poki `ChatView` composer, `Attachments.swift`,
 * AGPL-3.0; the field itself is written fresh here): one glass sheet holds +, the words and the one button
 * that talks / sends / stops — the buttons inside are plain fills, no glass on glass. Controls stay on the
 * bottom edge while the words grow upward, at most 6 lines, then scroll. + adds photos, a camera photo or
 * files (pictures, PDF, txt / md / json); at most 6 go with one message, shown as a strip over the field.
 */

data class Attachment(val uri: Uri?, val kind: Kind, val name: String, val thumb: ImageBitmap?) {
    enum class Kind { Photo, Pdf, Text }
}

private const val MOST = 6

private suspend fun readAttachment(ctx: android.content.Context, uri: Uri): Attachment? = withContext(Dispatchers.IO) {
    val type = ctx.contentResolver.getType(uri).orEmpty()
    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    runCatching {
        when {
            type.startsWith("image/") -> {
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                    val s = 240f / maxOf(info.size.width, info.size.height); d.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
                }
                Attachment(uri, Attachment.Kind.Photo, name, bmp.asImageBitmap())
            }
            type == "application/pdf" -> ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
                PdfRenderer(fd).use { r -> r.openPage(0).use { p ->
                    val b = Bitmap.createBitmap(180, (180f * p.height / p.width).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    b.eraseColor(android.graphics.Color.WHITE); p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    Attachment(uri, Attachment.Kind.Pdf, name, b.asImageBitmap()) } }
            }
            else -> Attachment(uri, Attachment.Kind.Text, name, null)
        }
    }.getOrNull()
}

@Composable
fun Composer(
    draft: String, onDraft: (String) -> Unit, busy: Boolean, backdrop: Backdrop,
    attachments: List<Attachment>, onAttach: (List<Attachment>) -> Unit, onRemove: (Attachment) -> Unit,
    send: () -> Unit, stop: () -> Unit, talk: () -> Unit,
) {
    val t = tint
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var pending by remember { mutableStateOf<List<Uri>>(emptyList()) }
    LaunchedEffect(pending) { if (pending.isNotEmpty()) { onAttach(pending.mapNotNull { readAttachment(ctx, it) }); pending = emptyList() } }
    val room = (MOST - attachments.size).coerceAtLeast(1)
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(maxOf(2, room))) { pending = it.take(room) }
    var cameraOpen by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(problem) { if (problem != null) { kotlinx.coroutines.delay(2600); problem = null } }
    InAppCamera(cameraOpen, onClose = { cameraOpen = false },
        onShot = { f, thumb -> onAttach(listOf(Attachment(Uri.fromFile(f), Attachment.Kind.Photo, f.name, thumb))) },
        onAlbum = { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onError = { problem = it })
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { pending = it.take(room) }
    var menu by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AnimatedVisibility(problem != null, enter = fadeIn(), exit = fadeOut()) {
            BasicText(problem.orEmpty(), Modifier.padding(horizontal = 16.dp), style = TextStyle(color = t.red, fontSize = IosType.footnote))
        }
        AnimatedVisibility(attachments.isNotEmpty(), enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                attachments.forEach { a -> AttachmentTile(a) { onRemove(a) } }
            }
        }
        val radius = 28.dp // (44 + 2 x 6) / 2: a pill on one line
        val sheet = RoundedCornerShape(radius)
        Row(
            Modifier.fillMaxWidth()
                .liquidGlass(backdrop, sheet, film = if (t.dark) Color.White.copy(alpha = .04f) else Color.White.copy(alpha = .55f), rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, interactive = false, lensHeight = Chrome.softLensHeight, lensAmount = Chrome.softLensAmount)
                .chromeEdge(sheet).flowingEdge(sheet, t.dark, t.blue, when { busy -> EdgeLight.Run; typing -> EdgeLight.Breathe; else -> EdgeLight.Off }).padding(6.dp),
            verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Plus: a plain fill (label at 12 % / 16 % dark), no glass on glass.
            Box {
                Box(Modifier.size(44.dp).clip(CircleShape).background(t.label.copy(alpha = if (t.dark) .16f else .12f))
                    .clickable(enabled = attachments.size < MOST, role = Role.Button) { menu = true }
                    .semantics { contentDescription = ctx.getString(R.string.cd_add) }, contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.Plus, t.label, size = 20.dp)
                }
                if (menu) PlusMenu(onDismiss = { menu = false },
                    photos = { menu = false; photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    camera = { menu = false; cameraOpen = true },
                    files = { menu = false; files.launch(arrayOf("image/*", "application/pdf", "text/plain", "text/markdown", "application/json")) })
            }
            Box(Modifier.weight(1f).heightIn(min = 44.dp).padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                if (draft.isEmpty()) BasicText(if (attachments.isEmpty()) stringResource(R.string.composer_hint, agentName()) else stringResource(R.string.composer_hint_add), maxLines = 1,
                    style = TextStyle(color = t.homePlaceholder, fontSize = IosType.body))
                BasicTextField(draft, onDraft, Modifier.fillMaxWidth().heightIn(max = 140.dp).onFocusChanged { typing = it.isFocused }, maxLines = 6,
                    textStyle = TextStyle(color = t.label, fontSize = IosType.body, lineHeight = IosType.body * 1.25f), cursorBrush = SolidColor(t.blue))
            }
            val canSend = draft.isNotBlank() || attachments.isNotEmpty()
            val mode = when { busy -> 2; canSend -> 1; else -> 0 }
            val source = remember { MutableInteractionSource() }
            val ground by animateColorAsState(if (mode == 2) t.solid else t.blue, tween(180), label = "btn")
            Box(Modifier.size(44.dp).pressableScale(source, shape = CircleShape).clip(CircleShape).background(ground)
                .clickable(source, null, role = Role.Button) { when (mode) { 1 -> { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); send() }; 2 -> stop(); else -> talk() } }
                .semantics { contentDescription = ctx.getString(when (mode) { 2 -> R.string.cd_stop; 1 -> R.string.cd_send; else -> R.string.cd_talk }) },
                contentAlignment = Alignment.Center) {
                AnimatedContent(mode, transitionSpec = { (fadeIn(tween(120)) + scaleIn(spring(0.7f, 600f), 0.6f)) togetherWith fadeOut(tween(90)) }, label = "glyph") { m ->
                    when (m) { 2 -> GlyphIcon(Glyph.Stop, t.onSolid, size = 20.dp); 1 -> GlyphIcon(Glyph.ArrowUp, Color.White, size = 18.dp, weight = 2.5.dp); else -> GlyphIcon(Glyph.Wave, Color.White, size = 20.dp) }
                }
            }
        }
    }
}

@Composable
private fun AttachmentTile(a: Attachment, remove: () -> Unit) {
    val t = tint
    Box {
        val shape = RoundedCornerShape(12.dp)
        if (a.thumb != null) Image(a.thumb, a.name, Modifier.size(64.dp).clip(shape), contentScale = ContentScale.Crop)
        else Column(Modifier.height(64.dp).widthIn(min = 96.dp, max = 160.dp).clip(shape).background(t.fill).padding(10.dp), verticalArrangement = Arrangement.Center) {
            BasicText(a.name, maxLines = 1, style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
            BasicText(a.kind.name.lowercase(), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption))
        }
        Box(Modifier.align(Alignment.TopEnd).offset(6.dp, (-6).dp).size(22.dp).clip(CircleShape).background(t.solid.copy(alpha = .75f)).clickable(role = Role.Button, onClick = remove)
            .semantics { contentDescription = "remove" }, contentAlignment = Alignment.Center) { GlyphIcon(Glyph.Cross, t.onSolid, size = 10.dp, weight = 1.6.dp) }
    }
}

/** The plus menu: Photos, Take Photo, Files — opening upward from the button, in that order. */
@Composable
private fun PlusMenu(onDismiss: () -> Unit, photos: () -> Unit, camera: () -> Unit, files: () -> Unit) {
    val t = tint
    val gap = with(androidx.compose.ui.platform.LocalDensity.current) { 8.dp.roundToPx() }
    Popup(popupPositionProvider = object : androidx.compose.ui.window.PopupPositionProvider {
        override fun calculatePosition(anchorBounds: androidx.compose.ui.unit.IntRect, windowSize: androidx.compose.ui.unit.IntSize, layoutDirection: androidx.compose.ui.unit.LayoutDirection, popupContentSize: androidx.compose.ui.unit.IntSize) =
            IntOffset(anchorBounds.left, (anchorBounds.top - popupContentSize.height - gap).coerceAtLeast(0))
    }, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Column(Modifier.width(220.dp).clip(RoundedCornerShape(22.dp)).background(if (t.dark) Color(0xFF2C2C2E) else Color.White.copy(alpha = .97f)).padding(vertical = 6.dp)) {
            listOf(R.string.plus_photos to photos, R.string.plus_camera to camera, R.string.plus_files to files).forEach { (label, go) ->
                BasicText(stringResource(label), Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = go).padding(horizontal = 18.dp, vertical = 13.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.body))
            }
        }
    }
}

/** What the field's edge light does: nothing, breathe in place (typing), or run round (a task at work). */
enum class EdgeLight { Off, Breathe, Run }

/**
 * A faint light on the field's edge (tt 2026-11-17): it runs round only while a task is at work (one turn every
 * 7 s); while the owner is typing it holds still at the top left and breathes, brighter and dimmer; otherwise
 * it is gone. A soft arc of blue to white about a quarter of the way round, with a softer glow inside the
 * edge. It fades between states. With reduced motion it neither turns nor breathes.
 */
@Composable
fun Modifier.flowingEdge(shape: androidx.compose.ui.graphics.Shape, dark: Boolean, accent: Color, mode: EdgeLight): Modifier {
    val reduce = rememberReducedMotion()
    val shown by animateFloatAsState(if (mode == EdgeLight.Off) 0f else 1f, tween(if (mode == EdgeLight.Off) 260 else 360), label = "edgeShown")
    val loop = rememberInfiniteTransition(label = "edge")
    val turn by loop.animateFloat(0f, 360f, infiniteRepeatable(tween(7000, easing = LinearEasing)), label = "turn")
    val breath by loop.animateFloat(0.35f, 1f, infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breath")
    // Where the light sits when it stops: the angle it had, so Run -> Breathe does not jump.
    var rest by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(mode) { if (mode != EdgeLight.Run) rest = if (reduce) 0f else turn }
    val a = if (dark) 0.50f else 0.60f
    val colors = intArrayOf(
        android.graphics.Color.TRANSPARENT,
        accent.copy(alpha = a).toArgb(),
        Color(0xFF8EC5FF).copy(alpha = a).toArgb(),
        Color.White.copy(alpha = a * 0.9f).toArgb(),
        android.graphics.Color.TRANSPARENT,
        android.graphics.Color.TRANSPARENT,
    )
    val stops = floatArrayOf(0f, 0.10f, 0.17f, 0.23f, 0.32f, 1f)
    return this.drawWithCache {
        val path = androidx.compose.ui.graphics.Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
        val cx = size.width / 2f; val cy = size.height / 2f
        val shader = android.graphics.SweepGradient(cx, cy, colors, stops)
        val matrix = android.graphics.Matrix()
        val brush = androidx.compose.ui.graphics.ShaderBrush(shader)
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx())
        // The soft light inside the edge: a wide stroke clipped to the field, so it glows inward only.
        val glow = androidx.compose.ui.graphics.drawscope.Stroke(10.dp.toPx())
        onDrawWithContent {
            drawContent()
            if (shown <= 0f) return@onDrawWithContent
            val angle = when { mode == EdgeLight.Run && !reduce -> turn; else -> rest } + 200f
            val level = shown * if (mode == EdgeLight.Breathe && !reduce) breath else 1f
            matrix.setRotate(angle, cx, cy)
            shader.setLocalMatrix(matrix)
            clipPath(path) { drawPath(path, brush, alpha = 0.28f * level, style = glow) }
            drawPath(path, brush, alpha = level, style = stroke)
        }
    }
}
