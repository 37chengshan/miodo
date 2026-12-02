package dev.pocketagent.appui.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.voice.MicOwner
import dev.pocketagent.voice.AsrError
import dev.pocketagent.voice.Recorder
import dev.pocketagent.voice.StreamingTranscriber
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sin

/** One recording bar's state; [VoiceBar] holds it and the UI only draws it. */
sealed interface BarPhase {
    /** Capturing: [elapsedMs] shown as m:ss, [level] 0..1 for the waveform. */
    data class Recording(val elapsedMs: Long, val level: Float) : BarPhase
    /** The recording ended; the engine is transcribing it. */
    data object Transcribing : BarPhase
    /** A short, readable reason; [needsSettings] when going to the system settings is the fix. */
    data class Failed(val reason: String, val needsSettings: Boolean = false) : BarPhase
}

/**
 * Variant A inline voice input card (reference video A):
 * expands smoothly inside the Composer's existing LiquidGlass capsule without altering resting UI.
 *
 * - Recording (`0:01–0:06`): `Listening...` (or live scramble-decoded streaming transcript) + `• 0:01` badge +
 *   bottom ASCII mountain wave with upward arcing glyph particles + `■` Stop button (and subtle `×` / `↑` actions).
 * - Transcribing (`0:07–0:08`): keeps partial text visible + `• thinking` badge + low simmering ASCII ridge + `•••` button.
 * - Failed: inline reason + Settings link + `×` dismiss.
 */
@Composable
fun AsciiRecordingCard(
    phase: BarPhase,
    partialText: String,
    level: () -> Float,
    onDelete: () -> Unit,
    onStop: () -> Unit,
    onSend: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    variant: VoiceWaveVariant = VoiceWaveVariant.Ascii,
) {
    val t = tint
    val barLabel = stringResource(R.string.voice_bar)

    when (phase) {
        is BarPhase.Recording -> {
            val elapsedA11y = stringResource(R.string.voice_bar_elapsed, barClock(phase.elapsedMs))
            AsciiVoiceStage(
                mode = AsciiStageMode.Listening,
                level = level,
                text = partialText,
                placeholder = stringResource(R.string.voice_stage_listening),
                statusBadge = {
                    VoiceStageBadge(
                        dotColor = VoiceStagePalette.BadgeDotLive,
                        text = barClock(phase.elapsedMs),
                        pulsing = true,
                        modifier = Modifier.clearAndSetSemantics { contentDescription = elapsedA11y },
                    )
                },
                leadingAction = {
                    BarAction(
                        glyph = Glyph.Cross,
                        label = stringResource(R.string.voice_bar_delete),
                        ground = VoiceStagePalette.SubButtonFill,
                        ink = VoiceStagePalette.SubButtonIcon,
                        size = 36.dp,
                        borderColor = VoiceStagePalette.SubButtonBorder,
                        onClick = onDelete,
                    )
                },
                trailingAction = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        BarAction(
                            glyph = Glyph.ArrowUp,
                            label = stringResource(R.string.voice_bar_send),
                            ground = VoiceStagePalette.SubButtonFill,
                            ink = VoiceStagePalette.SubButtonIcon,
                            size = 36.dp,
                            borderColor = VoiceStagePalette.SubButtonBorder,
                            onClick = onSend,
                        )
                        VoiceStageMorphButton(
                            buttonMode = VoiceMorphButtonMode.Stop,
                            label = stringResource(R.string.voice_bar_stop),
                            onClick = onStop,
                        )
                    }
                },
                modifier = modifier.semantics { contentDescription = barLabel },
                minHeight = 184.dp,
                variant = variant,
                useCharcoalSurface = true,
            )
        }
        BarPhase.Transcribing -> {
            AsciiVoiceStage(
                mode = AsciiStageMode.Thinking,
                level = { 0.24f },
                text = partialText,
                placeholder = stringResource(R.string.voice_bar_recognising),
                statusBadge = {
                    VoiceStageBadge(
                        dotColor = VoiceStagePalette.BadgeDotThinking,
                        text = stringResource(R.string.voice_stage_thinking),
                        pulsing = true,
                        livePolite = true,
                    )
                },
                leadingAction = {
                    BarAction(
                        glyph = Glyph.Cross,
                        label = stringResource(R.string.voice_bar_close),
                        ground = VoiceStagePalette.SubButtonFill,
                        ink = VoiceStagePalette.SubButtonIcon,
                        size = 36.dp,
                        borderColor = VoiceStagePalette.SubButtonBorder,
                        onClick = onDelete,
                    )
                },
                trailingAction = {
                    VoiceStageMorphButton(
                        buttonMode = VoiceMorphButtonMode.Thinking,
                        label = stringResource(R.string.voice_bar_recognising),
                        onClick = {},
                        enabled = false,
                    )
                },
                modifier = modifier.semantics { contentDescription = barLabel },
                minHeight = 184.dp,
                variant = variant,
                useCharcoalSurface = true,
            )
        }
        is BarPhase.Failed -> {
            val shape = RoundedCornerShape(VoiceStagePalette.CardCorner)
            Row(
                modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(VoiceStagePalette.CardBackground)
                    .border(0.75.dp, VoiceStagePalette.CardBorder, shape)
                    .heightIn(min = 76.dp)
                    .padding(horizontal = 12.dp, vertical = 12.dp)
                    .semantics(mergeDescendants = true) { contentDescription = barLabel },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                BarAction(
                    glyph = Glyph.Cross,
                    label = stringResource(R.string.voice_bar_close),
                    ground = VoiceStagePalette.SubButtonFill,
                    ink = VoiceStagePalette.SubButtonIcon,
                    size = 36.dp,
                    borderColor = VoiceStagePalette.SubButtonBorder,
                    enabled = true,
                    onClick = onDelete,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    BasicText(
                        phase.reason,
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = TextStyle(color = Color(0xFFFF6961), fontSize = IosType.footnote, fontWeight = FontWeight.Medium),
                    )
                    if (phase.needsSettings) {
                        VoiceSettingsPillButton(
                            label = stringResource(R.string.voice_bar_go_settings),
                            ground = VoiceStagePalette.ButtonFill,
                            ink = VoiceStagePalette.ButtonIcon,
                            border = VoiceStagePalette.ButtonBorder,
                            onClick = onSettings,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Classic compact single-row recording bar (kept intact for classic UI mode and L1 gate tests).
 */
@Composable
fun RecordingBar(
    phase: BarPhase,
    onDelete: () -> Unit,
    onStop: () -> Unit,
    onSend: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = tint
    val reduce = rememberReducedMotion()
    val recording = phase is BarPhase.Recording
    val barLabel = stringResource(R.string.voice_bar)
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp).semantics(mergeDescendants = true) { contentDescription = barLabel },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        BarAction(
            Glyph.Cross,
            stringResource(if (recording) R.string.voice_bar_delete else R.string.voice_bar_close),
            Color.Transparent,
            t.secondaryLabel,
            36.dp,
            enabled = true,
            onClick = onDelete,
        )
        when (phase) {
            is BarPhase.Recording -> {
                val dotAlpha = if (reduce) 1f else rememberInfiniteTransition(label = "recDot")
                    .animateFloat(0.35f, 1f, infiniteRepeatable(tween(800, easing = LinearEasing), RepeatMode.Reverse), label = "rd").value // ambient: recording dot
                val elapsed = stringResource(R.string.voice_bar_elapsed, barClock(phase.elapsedMs))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(6.dp).graphicsLayer { alpha = dotAlpha }.clip(CircleShape).background(t.red))
                    BasicText(
                        barClock(phase.elapsedMs),
                        Modifier.clearAndSetSemantics { contentDescription = elapsed },
                        style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                    )
                }
                Wave(1f, Modifier.weight(1f).padding(horizontal = Space.xs)) { phase.level }
                BarAction(Glyph.Stop, stringResource(R.string.voice_bar_stop), t.tertiaryFill, t.label, 34.dp, onClick = onStop)
                BarAction(Glyph.ArrowUp, stringResource(R.string.voice_bar_send), t.solid, t.onSolid, 40.dp, onClick = onSend)
            }
            BarPhase.Transcribing -> {
                val pulse = if (reduce) null else rememberInfiniteTransition(label = "transcribing")
                    .animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse), label = "t") // ambient: listening clock
                Wave(0.35f, Modifier.weight(1f).padding(horizontal = Space.xs)) { (pulse?.value ?: 0f) * 0.35f }
                BasicText(
                    stringResource(R.string.voice_bar_recognising),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium),
                )
            }
            is BarPhase.Failed -> {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(
                        phase.reason,
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = TextStyle(color = t.redInk, fontSize = IosType.footnote, fontWeight = FontWeight.Medium),
                    )
                    if (phase.needsSettings) {
                        VoiceSettingsPillButton(
                            label = stringResource(R.string.voice_bar_go_settings),
                            ground = t.blueSoft,
                            ink = t.blueText,
                            border = t.blue.copy(alpha = 0.24f),
                            onClick = onSettings,
                        )
                    }
                }
            }
        }
    }
}

/** Continuous dense waveform bars (Poki VoiceWaveform cadence) that read [level] in the draw phase only. */
@Composable
private fun Wave(scale: Float, modifier: Modifier, level: () -> Float) {
    val t = tint
    val reduce = rememberReducedMotion()
    val ph = if (reduce) null else rememberInfiniteTransition(label = "wave").animateFloat(
        0f, 6.2832f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "w", // ambient: waveform clock
    )
    val colour = if (scale > 0.9f) t.label else t.secondaryLabel.copy(alpha = .7f)
    val profile = remember { floatArrayOf(0.28f, 0.44f, 0.68f, 0.92f, 0.58f, 0.80f, 1.0f, 0.72f, 0.52f, 0.88f, 0.64f, 0.95f, 0.74f, 0.48f, 0.66f, 0.42f, 0.30f, 0.22f) }
    Box(modifier.height(24.dp).clearAndSetSemantics {}.drawBehind {
        val bw = 2.5.dp.toPx()
        val gap = 3.dp.toPx()
        val step = bw + gap
        val count = ((size.width + gap) / step).toInt().coerceIn(8, profile.size)
        val totalW = count * bw + (count - 1) * gap
        val startX = (size.width - totalW) / 2f
        val k = if (reduce) 0.4f else level().coerceIn(0.15f, 1f) * scale
        for (i in 0 until count) {
            val env = profile[i % profile.size]
            val wobble = if (ph == null) 1f else 0.72f + 0.28f * sin(ph.value + i * 0.85f)
            val h = (bw + (size.height - bw) * k * env * wobble).coerceAtLeast(bw)
            val edgeFade = when {
                i == 0 || i == count - 1 -> 0.45f
                i == 1 || i == count - 2 -> 0.72f
                else -> 1f
            }
            drawRoundRect(colour.copy(alpha = colour.alpha * edgeFade), Offset(startX + i * step, (size.height - h) / 2f), Size(bw, h), CornerRadius(bw / 2f))
        }
    })
}

@Composable
private fun VoiceSettingsPillButton(
    label: String,
    ground: Color,
    ink: Color,
    border: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(source, null, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier
                .pressableScale(source, shape = CircleShape)
                .clip(CircleShape)
                .background(ground)
                .border(0.5.dp, border, CircleShape)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            GlyphIcon(Glyph.Gear, ink, size = IconSize.small, weight = IconStroke.bold)
            BasicText(
                label,
                style = TextStyle(color = ink, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold),
            )
        }
    }
}

@Composable
internal fun BarAction(
    glyph: Glyph,
    label: String,
    ground: Color,
    ink: Color,
    size: androidx.compose.ui.unit.Dp,
    enabled: Boolean = true,
    borderColor: Color? = null,
    onClick: () -> Unit,
) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier.size(Space.x4).clip(CircleShape)
            .clickable(source, null, enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(size)
                .pressableScale(source, shape = CircleShape)
                .clip(CircleShape)
                .background(if (enabled) ground else t.tertiaryFill)
                .then(if (borderColor != null && enabled) Modifier.border(0.5.dp, borderColor, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(glyph, if (enabled) ink else t.tertiaryLabel, size = size * 0.46f, weight = IconStroke.bold)
        }
    }
}

internal fun barClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

private class Take(val lease: MicOwner.Lease) {
    var recorder: Recorder? = null
    var streamer: StreamingTranscriber? = null
    private val jobs = mutableListOf<Job>()
    fun own(job: Job) { jobs += job }
    fun end() {
        streamer?.stop()
        streamer = null
        jobs.forEach { it.cancel() }
        jobs.clear()
    }
}

class VoiceBarRunner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val recorder: () -> Recorder?,
    private val engine: suspend (ShortArray) -> String,
    private val onPhase: (BarPhase?) -> Unit,
    private val blocking: CoroutineDispatcher = Dispatchers.IO,
    private val streamerFactory: (() -> StreamingTranscriber?)? = null,
    private val onPartial: (String) -> Unit = {},
) {
    @Volatile private var take: Take? = null
    @Volatile private var last: BarPhase? = null
    @Volatile private var latestLevel: Float = 0f

    private val inFlight = java.util.Collections.synchronizedList(mutableListOf<kotlinx.coroutines.Job>())

    private fun track(block: suspend () -> Unit): kotlinx.coroutines.Job {
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                inFlight.removeAll { it === this || it.isCompleted }
            }
        }
        inFlight += job
        job.start()
        return job
    }

    val busy: Boolean get() = synchronized(inFlight) { inFlight.any { !it.isCompleted } }

    suspend fun awaitIdle() {
        while (true) {
            val pending = synchronized(inFlight) { inFlight.filter { !it.isCompleted } }
            if (pending.isEmpty()) return
            pending.forEach { runCatching { it.join() } }
        }
    }

    var draftBefore: String = ""
    var conversation: Any? = null

    val open: Boolean get() = last != null
    val capturing: Boolean get() = take != null

    /** High-frequency smoothed voice level (`0f..1f`), read directly during draw frames without recomposition. */
    fun currentLevel(): Float = latestLevel

    private fun report(p: BarPhase?, stillMine: Take? = take) {
        val accepted = synchronized(stateLock) {
            if (p != null && stillMine != null && take !== stillMine) return
            last = p
            if (p == null) latestLevel = 0f
            true
        }
        if (accepted) {
            if (p == null) onPartial("")
            onPhase(p)
        }
    }

    private val stateLock = Any()

    fun mayStart(): Boolean = take == null && MicOwner.shared.availableTo(MicOwner.Feature.Bar)

    fun start(): Boolean {
        if (take != null) return true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            report(BarPhase.Failed(context.getString(R.string.voice_bar_no_mic), needsSettings = true))
            return false
        }
        val lease = MicOwner.shared.acquire(MicOwner.Feature.Bar)
        if (lease == null) {
            report(BarPhase.Failed(context.getString(R.string.voice_bar_busy)))
            return false
        }
        val t = Take(lease).also { synchronized(stateLock) { take = it } }
        val r = runCatching { recorder() }.getOrNull()
        if (r == null) {
            synchronized(stateLock) { take = null }; MicOwner.shared.release(lease)
            report(BarPhase.Failed(context.getString(R.string.voice_bar_no_mic), needsSettings = false))
            return false
        }
        t.recorder = r
        val started = runCatching { r.start() }.getOrDefault(false)
        if (!started) {
            synchronized(stateLock) { take = null }; t.end()
            track { withContext(blocking) { runCatching { r.cancel() } }; MicOwner.shared.release(lease) }
            report(BarPhase.Failed(context.getString(R.string.voice_bar_no_mic), needsSettings = false))
            return false
        }
        onPartial("")
        t.own(scope.launch {
            r.level.collect { lvl ->
                if (take === t) latestLevel = lvl
            }
        })
        t.own(scope.launch {
            r.elapsedMs.collect { ms ->
                val lvl = r.level.value
                latestLevel = lvl
                if (last is BarPhase.Recording) report(BarPhase.Recording(ms, lvl), stillMine = t)
            }
        })
        val streamer = runCatching { streamerFactory?.invoke() }.getOrNull()
        if (streamer != null) {
            t.streamer = streamer
            streamer.start(
                totalSamplesHint = { ((r.elapsedMs.value * 16_000L) / 1000L).toInt() },
                snapshot = { maxSamples -> r.snapshot(maxSamples) },
            )
            t.own(scope.launch {
                streamer.partial.collect { partial ->
                    if (take === t && partial.isNotBlank()) {
                        onPartial(partial)
                    }
                }
            })
        }
        t.own(scope.launch { r.autoStopped.collect { if (it && take === t) finish(send = false) } })
        t.own(scope.launch {
            r.recording.collect { on ->
                if (!on && take === t && last is BarPhase.Recording && !r.autoStopped.value) finish(send = false, lost = true)
            }
        })
        t.own(scope.launch {
            kotlinx.coroutines.delay(MAX_DICTATION_MS) // clock: dictation limit
            if (take === t && last is BarPhase.Recording) finish(send = false)
        })
        report(BarPhase.Recording(0, 0f))
        return true
    }

    fun delete(onRestore: (String) -> Unit) {
        val t = synchronized(stateLock) { take.also { take = null } }
        report(null)
        if (t != null) teardown(t)
        onRestore(draftBefore)
    }

    fun finish(send: Boolean, onWords: (String, Boolean) -> Unit = { _, _ -> }, lost: Boolean = false) {
        val t = synchronized(stateLock) { take.also { take = null } } ?: return
        t.end()
        val r = t.recorder
        latestLevel = 0.2f
        report(BarPhase.Transcribing)
        track track@{
            val pcm = withContext(blocking) { runCatching { r?.stop() }.getOrNull() } ?: ShortArray(0)
            MicOwner.shared.release(t.lease)
            if (pcm.isEmpty()) {
                report(BarPhase.Failed(context.getString(if (lost) R.string.voice_bar_mic_lost else R.string.voice_bar_empty)))
                return@track
            }
            val text: String
            try {
                text = withContext(blocking) { engine(pcm) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                report(BarPhase.Failed(context.getString(reasonOf(e))))
                return@track
            }
            if (conversation != conversationNow()) { report(null); return@track }
            if (text.isBlank()) {
                report(BarPhase.Failed(context.getString(R.string.voice_bar_empty)))
                return@track
            }
            onPartial(text)
            onWords(text, send)
            report(null)
        }
    }

    fun abandon() {
        val t = synchronized(stateLock) { take.also { take = null } }
        report(null)
        if (t != null) teardown(t)
    }

    var conversationNow: () -> Any? = { conversation }

    private fun teardown(t: Take) {
        t.end()
        val r = t.recorder
        t.recorder = null
        track track@{
            withContext(blocking) { runCatching { r?.cancel() } }
            MicOwner.shared.release(t.lease)
        }
    }

    private fun reasonOf(e: Throwable): Int = when (e) {
        is AsrError.NotConfigured, is AsrError.ModelMissing -> R.string.voice_bar_no_engine
        is AsrError.BadKey -> R.string.voice_bar_bad_key
        is AsrError.Network -> R.string.voice_bar_network
        is AsrError.Timeout -> R.string.voice_bar_timeout
        is AsrError.TooLong -> R.string.voice_bar_too_long
        else -> R.string.voice_bar_failed_generic
    }

    companion object {
        const val MAX_DICTATION_MS = 60_000L
    }
}

@Stable
class VoiceBar(
    private val context: Context,
    private val scope: CoroutineScope,
    private val recorderFactory: () -> Recorder?,
    private val engine: suspend (ShortArray) -> String,
    private val onWords: (String, Boolean) -> Unit,
    private val currentDraft: () -> String,
    private val canSend: () -> Boolean,
    private val conversation: () -> Any? = { null },
    private val streamerFactory: (() -> StreamingTranscriber?)? = {
        StreamingTranscriber.forContext(context.applicationContext, scope)
    },
) {
    private val runner = VoiceBarRunner(
        context = context,
        scope = scope,
        recorder = recorderFactory,
        engine = engine,
        onPhase = { phase = it },
        streamerFactory = streamerFactory,
        onPartial = { partialText = it },
    ).also { it.conversationNow = conversation }

    var phase: BarPhase? by mutableStateOf(null)
    var partialText: String by mutableStateOf("")

    val open: Boolean get() = phase != null

    fun currentLevel(): Float = (phase as? BarPhase.Recording)?.level?.let { maxOf(it, runner.currentLevel()) }
        ?: runner.currentLevel()

    fun mayStart(): Boolean = runner.mayStart()

    fun startNeedsPermission(): Boolean {
        if (phase is BarPhase.Recording) return false
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return true
        runner.draftBefore = currentDraft()
        runner.conversation = conversation()
        runner.start()
        return false
    }

    fun startGranted() {
        if (phase is BarPhase.Recording) return
        runner.draftBefore = currentDraft()
        runner.conversation = conversation()
        runner.start()
    }

    fun stop(send: Boolean) = runner.finish(send, onWords = { text, sendNow -> onWords(text, sendNow) })

    fun delete(onRestore: (String) -> Unit = {}) = runner.delete { restored -> onRestore(restored) }

    fun denyReported() {
        val permanent = !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(
            (context as? android.app.Activity) ?: return,
            Manifest.permission.RECORD_AUDIO,
        )
        phase = BarPhase.Failed(context.getString(R.string.voice_bar_no_mic), needsSettings = permanent)
    }

    fun dismiss() = runner.delete { }

    fun openMicSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun abandon() = runner.abandon()
}

@Composable
fun VoiceStreamingPreview(partialText: String, modifier: Modifier = Modifier) {
    if (partialText.isBlank()) return
    val t = tint
    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = Space.m, vertical = Space.xs)
            .clip(RoundedCornerShape(Radius.row))
            .background(t.tertiaryFill)
            .padding(horizontal = Space.m, vertical = 6.dp),
    ) {
        BasicText(
            partialText,
            maxLines = 2,
            style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
        )
    }
}
