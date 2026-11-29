package dev.pocketagent.appui.ui

import kotlinx.coroutines.flow.first
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/*
 * The in-app camera, ported from xiaopiao's InAppCamera (tt's own app, tt 2026-11-17: 拍照的动画就用 xiaopiao 那个):
 * a dark card over the lower half that slides up from the bottom (critically damped spring, no overshoot) and back
 * down — no dim over the page, nothing grows out of the tapped control. Tapping above the card closes it. The
 * shutter flashes white, the shot freezes on the card, then the card slides away and the photo lands in the strip.
 * The preview fades in only once frames arrive (before that it is black, then blown white). The photo stays on
 * this phone. Scanner mode, overlays and FLAG_SECURE from the original are left out: nothing here uses them.
 */

@Composable
fun InAppCamera(open: Boolean, onClose: () -> Unit, onShot: (File, ImageBitmap?) -> Unit, onAlbum: () -> Unit, onError: (String) -> Unit) {
    if (!open) return
    val context = LocalContext.current
    var granted by remember { mutableStateOf(hasCamera(context)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        if (!ok) { onClose(); onError(context.getString(R.string.camera_denied)) }
    }
    LaunchedEffect(Unit) { if (!granted) permission.launch(Manifest.permission.CAMERA) }
    if (!granted) return

    Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false)) {
        val view = LocalView.current
        val dark = tint.dark
        DisposableEffect(view) {
            dialogWindowOf(view)?.apply {
                setDimAmount(0f)
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setBackgroundDrawableResource(android.R.color.transparent)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                // The dialog's own system bars would paint black over the page's: keep them clear, icons as the page has them.
                addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                attributes = attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
                isStatusBarContrastEnforced = false; isNavigationBarContrastEnforced = false
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(this, false)
                @Suppress("DEPRECATION") run { statusBarColor = android.graphics.Color.TRANSPARENT; navigationBarColor = android.graphics.Color.TRANSPARENT }
                androidx.core.view.WindowCompat.getInsetsController(this, view).isAppearanceLightStatusBars = !dark
            }
            onDispose { }
        }
        CameraCard(onClose, onShot, onAlbum, onError)
    }
}

@Composable
private fun CameraCard(onClose: () -> Unit, onShot: (File, ImageBitmap?) -> Unit, onAlbum: () -> Unit, onError: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val slide = remember { Animatable(0f) }  // 0 = below the screen, 1 = in place
    val flash = remember { Animatable(0f) }
    val live = remember { Animatable(0f) }
    var streaming by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var shot by remember { mutableStateOf<ImageBitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    val capture = remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build() }

    LaunchedEffect(Unit) { slide.animateTo(1f, Physics.page()) }
    // The picture comes up once the sheet has nearly arrived (gated on its position, not a timer).
    LaunchedEffect(streaming) { if (streaming) { androidx.compose.runtime.snapshotFlow { slide.value }.first { it > .9f }; live.animateTo(1f, Physics.quick()) } }

    fun close(then: () -> Unit = {}) {
        if (closing) return
        closing = true
        scope.launch { slide.animateTo(0f, Physics.page()); onClose(); then() }
    }
    BackHandler { close() }

    fun takePhoto() {
        if (busy || closing) return
        busy = true
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        scope.launch { flash.snapTo(0.6f); flash.animateTo(0f, Physics.quick()) }
        val file = File(File(context.cacheDir, "chat").apply { mkdirs() }, "shot-${System.currentTimeMillis()}.jpg")
        capture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    scope.launch { val thumb = thumbnail(file, 900); shot = thumb; close { onShot(file, thumb) } }
                }
                override fun onError(exception: ImageCaptureException) { busy = false; file.delete(); onError(context.getString(R.string.camera_failed)) }
            })
    }

    Box(Modifier.fillMaxSize()) {
        // Nothing over the page: the area above the card only listens for a tap to close.
        Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { close() })
        Box(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(8.dp).fillMaxWidth().fillMaxHeight(0.52f)
                .graphicsLayer { translationY = (1f - slide.value) * (size.height + 64.dp.toPx()); shape = RoundedCornerShape(Radius.card); clip = true }
                .background(Color(0xFF0E0E10))
                .clickable(remember { MutableInteractionSource() }, null) {},
        ) {
            AndroidView(
                // COMPATIBLE = TextureView: it follows the card's slide, clip and fade; a SurfaceView ignores them.
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = if (shot != null) 0f else live.value },
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE; scaleType = PreviewView.ScaleType.FILL_CENTER }
                    previewView.previewStreamState.observe(lifecycleOwner) { streaming = it == PreviewView.StreamState.STREAMING }
                    val future = ProcessCameraProvider.getInstance(ctx)
                    future.addListener({
                        val provider = future.get()
                        val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                        runCatching { provider.unbindAll(); provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture) }
                            .onFailure { onError(ctx.getString(R.string.camera_unavailable)); close() }
                    }, ContextCompat.getMainExecutor(ctx))
                    previewView
                },
                onRelease = { runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() } },
            )
            shot?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = flash.value }.background(Color.White))
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundKey(context.getString(R.string.camera_close), { close() }) { GlyphIcon(Glyph.Cross, Color.White, size = IconSize.medium) }
                Spacer(Modifier.weight(1f))
                val source = remember { MutableInteractionSource() }
                Box(Modifier.size(76.dp).pressableScale(source, shape = CircleShape, haptic = false) /* P2: takePhoto() gives the one Confirm */.clip(CircleShape).border(4.dp, Color.White, CircleShape).padding(7.dp)
                    .clip(CircleShape).background(Color.White).clickable(source, null, role = Role.Button) { takePhoto() }
                    .semantics { contentDescription = context.getString(R.string.plus_camera) })
                Spacer(Modifier.weight(1f))
                RoundKey(context.getString(R.string.plus_photos), { close { onAlbum() } }) { PhotosGlyph() }
            }
        }
    }
}

@Composable
private fun RoundKey(label: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Box(Modifier.size(Space.x4).pressableScale(source, shape = CircleShape).clip(CircleShape).background(Color.White.copy(alpha = 0.16f))
        .clickable(source, null, role = Role.Button, onClick = onClick).semantics { contentDescription = label }, contentAlignment = Alignment.Center) { icon() }
}

/** A small picture frame with a mountain, for "choose from photos". */
@Composable
private fun PhotosGlyph() {
    androidx.compose.foundation.Canvas(Modifier.size(20.dp)) {
        val s = 1.8.dp.toPx(); val w = size.width
        val st = androidx.compose.ui.graphics.drawscope.Stroke(s, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
        drawRoundRect(Color.White, topLeft = androidx.compose.ui.geometry.Offset(w * .08f, w * .16f), size = androidx.compose.ui.geometry.Size(w * .84f, w * .68f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .14f), style = st)
        val p = androidx.compose.ui.graphics.Path().apply { moveTo(w * .14f, w * .76f); lineTo(w * .40f, w * .48f); lineTo(w * .58f, w * .64f); lineTo(w * .70f, w * .54f); lineTo(w * .86f, w * .72f) }
        drawPath(p, Color.White, style = st)
        drawCircle(Color.White, w * .07f, androidx.compose.ui.geometry.Offset(w * .68f, w * .34f))
    }
}

private fun hasCamera(context: Context) = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun dialogWindowOf(view: View): android.view.Window? {
    var v: Any? = view
    while (v != null) { if (v is DialogWindowProvider) return v.window; v = (v as? View)?.parent }
    return null
}

/** A display-sized bitmap with the photo's EXIF rotation applied (ImageDecoder does it). */
suspend fun thumbnail(file: File, maxSide: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
            val k = maxSide.toFloat() / maxOf(info.size.width, info.size.height)
            if (k < 1f) d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
        }.asImageBitmap()
    }.getOrNull()
}
