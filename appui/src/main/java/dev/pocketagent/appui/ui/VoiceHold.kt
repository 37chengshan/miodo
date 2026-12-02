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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.voice.MicOwner
import dev.pocketagent.appui.voice.VoiceHoldRecorder
import dev.pocketagent.voice.Recorder
import dev.pocketagent.voice.Recorders
import dev.pocketagent.voice.StreamingTranscriber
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
 * Coordinates long-press voice capture using [VoiceHoldRecorder] (`MicOwner.Feature.Bar`
 * exclusivity), streams incremental live ASR words via [StreamingTranscriber], and resolves
 * directional swipe targets (send / cancel / keep into composer draft).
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
    private val streamerFactory: (() -> StreamingTranscriber?)? = {
        StreamingTranscriber.forContext(context.applicationContext, scope)
    },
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
    private var streamJob: Job? = null
    private var activeStreamer: StreamingTranscriber? = null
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
        streamJob?.cancel()
        activeStreamer?.stop()
        val streamer = runCatching { streamerFactory?.invoke() }.getOrNull()
        activeStreamer = streamer
        if (streamer != null) {
            streamer.start(
                totalSamplesHint = { ((elapsedMs * 16_000L) / 1000L).toInt() },
                snapshot = { max -> holdRecorder.snapshot(max) },
            )
            streamJob = scope.launch {
                streamer.partial.collect { partial ->
                    if (active && !transcribing && partial.isNotBlank()) {
                        liveTranscript = partial
                    }
                }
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
        streamJob?.cancel()
        streamJob = null
        activeStreamer?.stop()
        activeStreamer = null

        if (duration < VoiceHoldOverlay.MIN_HOLD_MS || chosenOutcome == VoiceSwipeOutcome.CancelLeft) {
            resetUiState()
            holdRecorder.cancel()
            return
        }

        transcribing = true
        scope.launch {
            try {
                val result = holdRecorder.stopAndTranscribe()
                val finalText = result.getOrNull()?.trim().orEmpty()
                // A partial transcript is a preview, never consent. When the final recognition failed or
                // heard nothing, the preview goes into the draft *for the owner to confirm* — a Send swipe
                // must not turn half a sentence into an Agent instruction.
                if (result.isFailure || finalText.isEmpty()) {
                    if (preview.isNotBlank()) onKeep(preview)
                    if (result.isFailure && preview.isBlank()) {
                        onError(result.exceptionOrNull()?.message.orEmpty())
                    }
                    return@launch
                }
                VoiceHoldOverlay.resolveRelease(
                    durationMs = duration,
                    outcome = chosenOutcome,
                    transcript = finalText,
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
        streamJob?.cancel()
        streamJob = null
        activeStreamer?.stop()
        activeStreamer = null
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
        variant: VoiceWaveVariant = VoiceWaveVariant.Ascii,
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
                transcribing = controller.transcribing,
                variant = variant,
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
        transcribing: Boolean = false,
        variant: VoiceWaveVariant = VoiceWaveVariant.Ascii,
    ) {
        if (!active) return
        val t = tint
        val reduce = rememberReducedMotion()
        val borderTint by animateColorAsState(
            when (outcome) {
                VoiceSwipeOutcome.CancelLeft -> Color(0xFFFF6961)
                VoiceSwipeOutcome.SendRight -> Color(0xFF64D2FF)
                else -> VoiceStagePalette.CardBorder
            },
            Physics.quick(),
            label = "vh-border",
        )
        val waveInk = when (outcome) {
            VoiceSwipeOutcome.CancelLeft -> Color(0xFFFF6961)
            VoiceSwipeOutcome.SendRight -> Color(0xFF70D7FF)
            else -> VoiceStagePalette.WaveInk
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = if (t.dark) 0.56f else 0.30f))))
                .navigationBarsPadding()
                .padding(horizontal = Space.l, vertical = Space.x3),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Space.s),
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
                    if (outcome == VoiceSwipeOutcome.SendRight || outcome == VoiceSwipeOutcome.CancelLeft) 1.02f else 1f,
                    Physics.pop(),
                    label = "vh-scale",
                )
                val hintRes = when (outcome) {
                    VoiceSwipeOutcome.SendRight -> R.string.voice_hold_hint_send
                    VoiceSwipeOutcome.CancelLeft -> R.string.voice_hold_hint_cancel
                    else -> R.string.voice_hold_hint_draft
                }
                val sec = (elapsedMs / 1000L).toInt().coerceAtLeast(0)
                val stageShape = RoundedCornerShape(VoiceStagePalette.CardCorner)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(stageShape)
                        .border(1.dp, borderTint, stageShape)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    AsciiVoiceStage(
                        mode = if (transcribing) AsciiStageMode.Thinking else AsciiStageMode.Listening,
                        level = { amplitude },
                        text = liveTranscript,
                        placeholder = stringResource(hintRes),
                        statusBadge = {
                            VoiceStageBadge(
                                dotColor = waveInk,
                                text = if (transcribing) {
                                    stringResource(R.string.voice_stage_thinking)
                                } else {
                                    "%d:%02d".format(sec / 60, sec % 60)
                                },
                                pulsing = true,
                            )
                        },
                        trailingAction = {
                            VoiceStageMorphButton(
                                buttonMode = if (transcribing) VoiceMorphButtonMode.Thinking else VoiceMorphButtonMode.Stop,
                                label = stringResource(R.string.voice_hold_send),
                                onClick = { onRelease(VoiceSwipeOutcome.SendRight, liveTranscript) },
                                enabled = !transcribing,
                            )
                        },
                        waveTintOverride = waveInk,
                        minHeight = 180.dp,
                        variant = variant,
                        useCharcoalSurface = true,
                    )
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
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GlyphIcon(glyph, ink, size = IconSize.medium, weight = IconStroke.bold)
        BasicText(label, style = TextStyle(color = ink, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
    }
}
