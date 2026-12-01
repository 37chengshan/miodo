package dev.pocketagent.appui.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.voice.MicOwner
import dev.pocketagent.appui.voice.VoiceHoldRecorder
import dev.pocketagent.voice.Recorder
import dev.pocketagent.voice.Recorders
import dev.pocketagent.voice.VoiceInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Swipe release sector resolved by press-and-hold voice gesture. */
enum class VoiceSwipeOutcome {
    None,
    SendRight,
    CancelLeft,
    KeepToInput,
}

/**
 * Coordinates long-press voice capture using M4's [VoiceHoldRecorder] (`MicOwner.Feature.Bar`
 * exclusivity) and resolves directional swipe targets (send / cancel / keep into composer draft).
 */
@Stable
class VoiceHoldController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val micOwner: MicOwner = MicOwner.shared,
    private val recorderFactory: () -> Recorder? = { Recorders.create() },
    private val voiceInputFactory: () -> VoiceInput = { VoiceInput(context.applicationContext) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val holdRecorder: VoiceHoldRecorder = VoiceHoldRecorder(
        context = context.applicationContext,
        scope = scope,
        micOwner = micOwner,
        recorderFactory = recorderFactory,
        transcribe = { pcm -> voiceInputFactory().transcribe(pcm).text },
    ),
) {
    var active by mutableStateOf(false)
        private set
    var liveTranscript by mutableStateOf("")
        private set
    var outcome by mutableStateOf(VoiceSwipeOutcome.None)
        private set
    var elapsedMs by mutableLongStateOf(0L)
        private set
    var amplitude by mutableFloatStateOf(0f)
        private set
    var transcribing by mutableStateOf(false)
        private set

    private var tickerJob: Job? = null
    private var startedAtMs: Long = 0L

    fun hasMicPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun canStart(): Boolean = hasMicPermission() && holdRecorder.canStart()

    fun updatePreviewTranscript(partial: String) {
        liveTranscript = partial
    }

    fun start(): Boolean {
        if (active) return false
        if (!hasMicPermission()) return false
        if (!holdRecorder.start()) return false
        startedAtMs = clock()
        elapsedMs = 0L
        amplitude = 0f
        liveTranscript = ""
        outcome = VoiceSwipeOutcome.KeepToInput
        transcribing = false
        active = true
        vibrateTick()

        tickerJob?.cancel()
        tickerJob = scope.launch {
            combine(holdRecorder.elapsedMs, holdRecorder.level) { ms, lvl -> ms to lvl }
                .collect { (ms, lvl) ->
                    elapsedMs = maxOf(ms, (clock() - startedAtMs).coerceAtLeast(0L))
                    amplitude = lvl.coerceIn(0f, 1f)
                }
        }
        return true
    }

    fun updateDrag(offsetXPx: Float, offsetYPx: Float, density: Float) {
        if (!active) return
        val safeDensity = density.coerceAtLeast(0.5f)
        val dxDp = offsetXPx / safeDensity
        val dyDp = offsetYPx / safeDensity
        val next = VoiceHoldOverlay.resolveOutcome(dxDp = dxDp, dyDp = dyDp)
        if (next != outcome) {
            outcome = next
            vibrateTick()
        }
    }

    fun finish(
        onSend: (String) -> Unit,
        onKeep: (String) -> Unit = {},
        onError: (String) -> Unit = {},
        overrideOutcome: VoiceSwipeOutcome? = null,
    ) {
        if (!active) return
        val duration = (clock() - startedAtMs).coerceAtLeast(elapsedMs)
        val chosenOutcome = overrideOutcome ?: outcome
        val preview = liveTranscript
        tickerJob?.cancel()
        tickerJob = null

        if (duration < VoiceHoldOverlay.MIN_HOLD_MS || chosenOutcome == VoiceSwipeOutcome.CancelLeft) {
            resetUiState()
            holdRecorder.cancel()
            return
        }

        transcribing = true
        scope.launch {
            try {
                val result = holdRecorder.stopAndTranscribe()
                val text = result.getOrNull()?.trim().orEmpty().ifBlank { preview }
                if (result.isFailure && text.isBlank()) {
                    onError(result.exceptionOrNull()?.message.orEmpty())
                    return@launch
                }
                VoiceHoldOverlay.resolveRelease(
                    durationMs = duration,
                    outcome = chosenOutcome,
                    transcript = text,
                    onSend = onSend,
                    onKeep = onKeep,
                    onError = onError,
                )
            } finally {
                resetUiState()
            }
        }
    }

    fun cancel() {
        if (!active) return
        tickerJob?.cancel()
        tickerJob = null
        resetUiState()
        holdRecorder.cancel()
    }

    private fun resetUiState() {
        active = false
        transcribing = false
        amplitude = 0f
        elapsedMs = 0L
        outcome = VoiceSwipeOutcome.None
    }

    private fun vibrateTick() {
        runCatching {
            val vibrator = context.getSystemService(Vibrator::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(15L)
            }
        }
    }
}

/** Optional composition local allowing `Composer` to trigger press-and-hold overlay capture. */
val LocalVoiceHoldController = staticCompositionLocalOf<VoiceHoldController?> { null }

/** Attaches press-and-hold drag gesture tracking onto any microphone trigger button. */
@Composable
fun Modifier.voiceHoldGesture(
    controller: VoiceHoldController?,
    enabled: Boolean = true,
    onSend: (String) -> Unit = {},
    onKeep: (String) -> Unit = {},
    onError: (String) -> Unit = {},
): Modifier {
    if (controller == null || !enabled) return this
    val density = LocalDensity.current.density
    var totalDx = 0f
    var totalDy = 0f
    return pointerInput(controller) {
        detectDragGesturesAfterLongPress(
            onDragStart = {
                totalDx = 0f
                totalDy = 0f
                controller.start()
            },
            onDragEnd = {
                controller.finish(onSend = onSend, onKeep = onKeep, onError = onError)
            },
            onDragCancel = { controller.cancel() },
            onDrag = { change, dragAmount ->
                change.consume()
                totalDx += dragAmount.x
                totalDy += dragAmount.y
                controller.updateDrag(totalDx, totalDy, density)
            },
        )
    }
}

/**
 * Press-and-hold voice overlay (adapted from Mika `VoiceHold.kt`), supporting:
 * - Swipe left to cancel (`CancelLeft`)
 * - Swipe right or up+right to send immediately (`SendRight`)
 * - Release in place to keep transcript in the composer field (`KeepToInput`)
 * - Silent ignore for ultra-short accidental taps (< 150ms)
 */
object VoiceHoldOverlay {
    const val MIN_HOLD_MS = 150L
    const val SWIPE_CANCEL_DP = -72f
    const val SWIPE_SEND_RIGHT_DP = 72f
    const val SWIPE_SEND_UP_DP = -64f

    fun resolveOutcome(dxDp: Float, dyDp: Float): VoiceSwipeOutcome = when {
        dxDp <= SWIPE_CANCEL_DP -> VoiceSwipeOutcome.CancelLeft
        dxDp >= SWIPE_SEND_RIGHT_DP -> VoiceSwipeOutcome.SendRight
        dyDp <= SWIPE_SEND_UP_DP && dxDp > (SWIPE_CANCEL_DP * 0.45f) -> VoiceSwipeOutcome.SendRight
        else -> VoiceSwipeOutcome.KeepToInput
    }

    fun resolveRelease(
        durationMs: Long,
        outcome: VoiceSwipeOutcome,
        transcript: String,
        onSend: (String) -> Unit,
        onKeep: (String) -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        if (durationMs < MIN_HOLD_MS) return
        when (outcome) {
            VoiceSwipeOutcome.CancelLeft, VoiceSwipeOutcome.None -> return
            VoiceSwipeOutcome.SendRight -> {
                val cleaned = transcript.trim()
                if (cleaned.isNotEmpty()) onSend(cleaned) else onError("")
            }
            VoiceSwipeOutcome.KeepToInput -> {
                val cleaned = transcript.trim()
                if (cleaned.isNotEmpty()) onKeep(cleaned)
            }
        }
    }

    @Composable
    operator fun invoke(
        controller: VoiceHoldController,
        onSend: (String) -> Unit,
        onKeep: (String) -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        if (!controller.active) return
        Popup(
            alignment = Alignment.BottomCenter,
            onDismissRequest = { controller.cancel() },
            properties = PopupProperties(focusable = true, usePlatformDefaultWidth = false, clippingEnabled = false),
        ) {
            VoiceHoldOverlay(
                active = controller.active,
                liveTranscript = controller.liveTranscript,
                outcome = controller.outcome,
                onRelease = { chosen, text ->
                    controller.finish(
                        onSend = onSend,
                        onKeep = { out -> onKeep(out.ifBlank { text }) },
                        onError = onError,
                        overrideOutcome = chosen,
                    )
                },
                amplitude = controller.amplitude,
                elapsedMs = controller.elapsedMs,
            )
        }
    }

    @Composable
    operator fun invoke(
        active: Boolean,
        liveTranscript: String,
        outcome: VoiceSwipeOutcome = VoiceSwipeOutcome.None,
        onRelease: (VoiceSwipeOutcome, String) -> Unit,
        amplitude: Float = 0.5f,
        elapsedMs: Long = 0L,
    ) {
        if (!active) return
        val t = tint
        val reduce = rememberReducedMotion()
        val bubbleBg by animateColorAsState(
            when (outcome) {
                VoiceSwipeOutcome.CancelLeft -> t.red
                VoiceSwipeOutcome.SendRight -> t.blue
                else -> t.card
            },
            Physics.quick(),
            label = "vh-bg",
        )
        val bubbleInk = if (outcome == VoiceSwipeOutcome.CancelLeft || outcome == VoiceSwipeOutcome.SendRight) Color.White else t.label

        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = if (t.dark) 0.56f else 0.28f))))
                .navigationBarsPadding()
                .padding(horizontal = Space.xl, vertical = Space.x3),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.l),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Space.m),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HoldZonePill(
                        glyph = Glyph.Cross,
                        label = stringResource(R.string.voice_hold_cancel),
                        active = outcome == VoiceSwipeOutcome.CancelLeft,
                        activeBg = t.red,
                        reduce = reduce,
                        modifier = Modifier.testTag("voice_hold_cancel_zone").clickable(role = Role.Button) {
                            onRelease(VoiceSwipeOutcome.CancelLeft, liveTranscript)
                        },
                    )
                    HoldZonePill(
                        glyph = Glyph.ArrowUp,
                        label = stringResource(R.string.voice_hold_send),
                        active = outcome == VoiceSwipeOutcome.SendRight,
                        activeBg = t.blue,
                        reduce = reduce,
                        modifier = Modifier.testTag("voice_hold_send_zone").clickable(role = Role.Button) {
                            onRelease(VoiceSwipeOutcome.SendRight, liveTranscript)
                        },
                    )
                }

                val scale by animateFloatAsState(
                    if (outcome == VoiceSwipeOutcome.SendRight || outcome == VoiceSwipeOutcome.CancelLeft) 1.04f else 1f,
                    Physics.pop(),
                    label = "vh-scale",
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(RoundedCornerShape(Radius.card))
                        .background(bubbleBg)
                        .border(0.5.dp, t.line.copy(alpha = 0.4f), RoundedCornerShape(Radius.card))
                        .padding(horizontal = Space.xl, vertical = Space.l)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    val sec = (elapsedMs / 1000L).toInt()
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        Box(
                            Modifier
                                .size(width = 64.dp, height = 22.dp)
                                .drawBehind {
                                    val bars = 6
                                    val bw = 4.dp.toPx()
                                    val gap = (size.width - bw * bars) / (bars - 1)
                                    val k = amplitude.coerceIn(0.15f, 1f)
                                    for (i in 0 until bars) {
                                        val h = (bw + (size.height - bw) * k * (0.5f + 0.5f * ((i % 3) / 2f))).coerceAtLeast(bw)
                                        drawRoundRect(
                                            color = bubbleInk,
                                            topLeft = Offset(i * (bw + gap), (size.height - h) / 2f),
                                            size = Size(bw, h),
                                            cornerRadius = CornerRadius(bw / 2f),
                                        )
                                    }
                                },
                        )
                        BasicText(
                            "%d:%02d".format(sec / 60, sec % 60),
                            style = TextStyle(color = bubbleInk.copy(alpha = 0.85f), fontSize = IosType.footnote, fontWeight = FontWeight.Medium),
                        )
                    }
                    if (liveTranscript.isNotBlank()) {
                        BasicText(
                            liveTranscript,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = bubbleInk, fontSize = IosType.body, textAlign = TextAlign.Center),
                        )
                    } else {
                        val hintRes = when (outcome) {
                            VoiceSwipeOutcome.SendRight -> R.string.voice_hold_hint_send
                            VoiceSwipeOutcome.CancelLeft -> R.string.voice_hold_hint_cancel
                            else -> R.string.voice_hold_hint_draft
                        }
                        BasicText(
                            stringResource(hintRes),
                            style = TextStyle(color = bubbleInk.copy(alpha = 0.88f), fontSize = IosType.subheadline, textAlign = TextAlign.Center),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HoldZonePill(
    glyph: Glyph,
    label: String,
    active: Boolean,
    activeBg: Color,
    reduce: Boolean,
    modifier: Modifier = Modifier,
) {
    val t = tint
    val scale by animateFloatAsState(if (active && !reduce) 1.1f else 1f, Physics.pop(), label = "vh-pill")
    val bg by animateColorAsState(if (active) activeBg else t.card.copy(alpha = 0.92f), Physics.quick(), label = "vh-pill-bg")
    val ink = if (active) Color.White else t.label
    Row(
        modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(CircleShape)
            .background(bg)
            .border(0.5.dp, t.line.copy(alpha = 0.5f), CircleShape)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GlyphIcon(glyph, ink, size = IconSize.medium, weight = IconStroke.bold)
        BasicText(label, style = TextStyle(color = ink, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
    }
}
