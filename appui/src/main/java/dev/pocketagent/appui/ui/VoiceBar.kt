package dev.pocketagent.appui.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalContext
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
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.voice.AsrError
import dev.pocketagent.voice.Recorder
import dev.pocketagent.voice.VoiceInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.sin

/*
 * Voice input: the message field turns into a recording bar in place (VOICE-UI, Muse style) — same height, same
 * place, so nothing jumps. Delete · elapsed · waveform · stop · send.
 *
 * Two separate features live here and in the voice call panel, on purpose (tt 2026-11-18): this bar transcribes
 * what you say into the draft, the call panel holds a full spoken conversation. They must never both hold the
 * microphone: [VoiceMic] is the one owner, and whichever is open disables the other's entry.
 */

/** One recording bar's state, owned by [VoiceBarState]; the UI only draws it. */
sealed interface BarPhase {
    /** Capturing: [elapsedMs] shown as m:ss, [level] 0..1 for the waveform. */
    data class Recording(val elapsedMs: Long, val level: Float) : BarPhase
    /** The recording ended; the engine is transcribing it. */
    data object Transcribing : BarPhase
    /** A short, readable reason; [needsSettings] when going to the system settings is the fix. */
    data class Failed(val reason: String, val needsSettings: Boolean = false) : BarPhase
}

/**
 * Who holds the microphone. One process-wide flag, because there is one microphone: the recording bar and the
 * voice call must not both stream. The entry that is not open is disabled, with the reason attached.
 */
object VoiceMic {
    enum class Owner { None, Bar, Call }
    private val state = mutableStateOf(Owner.None)
    val owner: Owner get() = state.value

    fun take(owner: Owner): Boolean {
        if (state.value != Owner.None && state.value != owner) return false
        state.value = owner
        return true
    }

    fun release(owner: Owner) { if (state.value == owner) state.value = Owner.None }

    /** The microphone is held by someone else, and by whom. */
    fun heldByOther(me: Owner): Owner? = state.value.takeIf { it != Owner.None && it != me }
}

/** Where the recording bar is in its life, and what it does with the words when it gets them. */
@Stable
class VoiceBarState(private val scope: CoroutineScope) {
    var phase by mutableStateOf<BarPhase?>(null)
    /** Set by the caller before starting: what to do with the transcript. */
    var onWords: ((String) -> Unit)? = null

    val open: Boolean get() = phase != null
}

/**
 * The bar itself. It replaces the field (same 44 dp row), so the composer's height does not change.
 *
 * [recorder] is started by the caller (it owns the permission flow); this draws what it reports and calls
 * [onDelete] / [onStop] / [onSend]. All of them end the capture — only the caller knows whether to send.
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
    // 44 dp: exactly the field row, so turning into the bar never moves anything above it.
    val barLabel = stringResource(R.string.voice_bar)
    Row(
        modifier.fillMaxWidth().height(44.dp).semantics(mergeDescendants = true) { contentDescription = barLabel },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Delete: throws the recording away and puts the old draft back (the caller kept it).
        BarAction(Glyph.Cross, stringResource(R.string.voice_bar_delete), t.tertiaryFill, t.label, 36.dp, enabled = recording, onClick = onDelete)
        when (phase) {
            is BarPhase.Recording -> {
                val elapsed = stringResource(R.string.voice_bar_elapsed, barClock(phase.elapsedMs))
                BasicText(
                    barClock(phase.elapsedMs),
                    Modifier.clearAndSetSemantics { contentDescription = elapsed },
                    style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium),
                )
                Wave(phase.level, 1f, Modifier.weight(1f))
                BarAction(Glyph.Stop, stringResource(R.string.voice_bar_stop), t.solid, t.onSolid, 36.dp, onClick = onStop)
                BarAction(Glyph.ArrowUp, stringResource(R.string.voice_bar_send), t.blue, Color.White, 36.dp, onClick = onSend)
            }
            BarPhase.Transcribing -> {
                val ph = rememberInfiniteTransition(label = "transcribing").animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse), label = "t")
                Wave(ph.value * 0.35f, 0.35f, Modifier.weight(1f), still = reduce)
                BasicText(stringResource(R.string.voice_bar_recognising), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
            }
            is BarPhase.Failed -> {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(phase.reason, maxLines = 2, style = TextStyle(color = t.red, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
                    if (phase.needsSettings) {
                        BasicText(stringResource(R.string.voice_bar_go_settings), Modifier.clickable(role = Role.Button, onClick = onSettings),
                            style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold))
                    }
                }
            }
        }
    }
}

/** 5–24 bars that follow the sound; drawn only (no animation frames when [still]). */
@Composable
fun Wave(level: Float, /* 0..1 */ scale: Float, modifier: Modifier, still: Boolean = false) {
    val t = tint
    val reduce = rememberReducedMotion() || still
    val bars = 5
    val ph = rememberInfiniteTransition(label = "wave").animateFloat(0f, 6.2832f, infiniteRepeatable(tween(800, easing = LinearEasing)), label = "w")
    val colour = if (scale > 0.9f) t.blue else t.secondaryLabel.copy(alpha = .7f)
    Box(modifier.height(20.dp).clearAndSetSemantics {}.drawBehind {
        val bw = 4.dp.toPx()
        val gap = (size.width - bw * bars) / (bars - 1).coerceAtLeast(1)
        val k = level.coerceIn(0f, 1f) * scale
        for (i in 0 until bars) {
            val wobble = if (reduce) 1f else 0.55f + 0.45f * sin(ph.value + i * 1.15f)
            val h = (bw + (size.height - bw) * k * wobble * (if (i == 2) 1f else if (i == 1 || i == 3) .78f else .5f)).coerceAtLeast(bw)
            drawRoundRect(colour, Offset(i * (bw + gap), (size.height - h) / 2f), Size(bw, h), CornerRadius(bw / 2f))
        }
    })
}

@Composable
private fun BarAction(glyph: Glyph, label: String, ground: Color, ink: Color, size: androidx.compose.ui.unit.Dp, enabled: Boolean = true, onClick: () -> Unit) {
    val t = tint
    Box(Modifier.size(size).clip(CircleShape).background(if (enabled) ground else t.tertiaryFill)
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        GlyphIcon(glyph, if (enabled) ink else t.tertiaryLabel, size = size * 0.46f, weight = 2.3.dp)
    }
}

internal fun barClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

/**
 * Runs one recording bar: permission, recorder, engine, and the merge into the draft. Kept out of the composable
 * so the gate tests can drive it without a microphone.
 *
 * Phase changes go through [report], which is also the only place that tracks [open]; the UI reads the phase it
 * is given, so there is one source of truth.
 */
class VoiceBarRunner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val recorder: () -> Recorder?,
    private val engine: suspend (ShortArray) -> String,
    private val onPhase: (BarPhase?) -> Unit,
) {
    private var rec: Recorder? = null
    private var last: BarPhase? = null

    /** What the draft was before the bar opened; Delete puts it back. */
    var draftBefore: String = ""

    val open: Boolean get() = last != null

    private fun report(p: BarPhase?) { last = p; onPhase(p) }

    /** Start capturing. False (with a reason already reported) when the microphone is taken or will not open. */
    fun start(): Boolean {
        if (!VoiceMic.take(VoiceMic.Owner.Bar)) {
            report(BarPhase.Failed(context.getString(R.string.voice_bar_busy)))
            return false
        }
        val r = recorder()
        if (r == null || !r.start()) {
            VoiceMic.release(VoiceMic.Owner.Bar)
            report(BarPhase.Failed(context.getString(R.string.voice_bar_no_mic), needsSettings = true))
            return false
        }
        rec = r
        report(BarPhase.Recording(0, 0f))
        scope.launch {
            r.elapsedMs.collect { ms ->
                if (last is BarPhase.Recording) report(BarPhase.Recording(ms, r.level.value))
            }
        }
        // The recorder stops itself at the cap; say so and keep the samples for a retry or a send.
        scope.launch {
            r.autoStopped.collect { stopped ->
                if (stopped && last is BarPhase.Recording) report(BarPhase.Failed(context.getString(R.string.voice_bar_limit)))
            }
        }
        return true
    }

    /** Delete: throw the samples away and put [draftBefore] back. */
    fun delete(onRestore: (String) -> Unit) {
        rec?.cancel(); rec = null
        VoiceMic.release(VoiceMic.Owner.Bar)
        report(null)
        onRestore(draftBefore)
    }

    /** Stop, transcribe, hand the words (and whether the owner asked to send) back. */
    fun finish(send: Boolean, onWords: (String, Boolean) -> Unit) {
        val r = rec ?: return
        rec = null
        val pcm = r.stop()
        report(BarPhase.Transcribing)
        scope.launch {
            val text: String
            try {
                text = engine(pcm)
            } catch (e: Throwable) {
                VoiceMic.release(VoiceMic.Owner.Bar)
                report(BarPhase.Failed(context.getString(reasonOf(e))))
                return@launch
            }
            VoiceMic.release(VoiceMic.Owner.Bar)
            if (text.isBlank()) {
                report(BarPhase.Failed(context.getString(R.string.voice_bar_empty)))
                return@launch
            }
            onWords(text, send)
            report(null)
        }
    }

    /** The bar is going away with the page (the chat was left, or the call took over). */
    fun abandon() {
        rec?.cancel(); rec = null
        VoiceMic.release(VoiceMic.Owner.Bar)
        report(null)
    }

    private fun reasonOf(e: Throwable): Int = when (e) {
        is AsrError.NotConfigured, is AsrError.ModelMissing -> R.string.voice_bar_no_engine
        is AsrError.BadKey -> R.string.voice_bar_bad_key
        is AsrError.Network -> R.string.voice_bar_network
        is AsrError.Timeout -> R.string.voice_bar_timeout
        is AsrError.TooLong -> R.string.voice_bar_too_long
        else -> R.string.voice_bar_failed_generic
    }
}

/**
 * The composer's handle on voice input. It owns the [VoiceBarRunner], the microphone permission (including the
 * "denied for good" case, which only the system settings can undo), and the merge into the draft.
 *
 * The composer only reads [phase] and calls [start] / [stop] / [delete]; nothing here touches the audio stack
 * directly, so the gate tests can substitute a [Recorder] and an engine.
 */
@Stable
class VoiceBar(
    private val context: Context,
    private val scope: CoroutineScope,
    private val recorderFactory: () -> Recorder?,
    private val engine: suspend (ShortArray) -> String,
    /** Puts the final words into the draft (appended, never replacing what was typed). */
    private val onDraft: (String) -> Unit,
    /** Sends the draft once the words are in; only the "send" button passes true. */
    private val onSendNow: () -> Unit,
    /** Reads the draft so Delete can put it back. */
    private val currentDraft: () -> String,
) {
    private val runner = VoiceBarRunner(context, scope, recorderFactory, engine) { phase -> this.phase = phase }

    var phase: BarPhase? by mutableStateOf(null)

    /** True while the bar owns the composer row (capturing, transcribing or showing a reason). */
    val open: Boolean get() = phase != null

    /** Begins recording, asking for the microphone first when needed. */
    fun start() {
        if (phase is BarPhase.Recording) return
        runner.draftBefore = currentDraft()
        runner.start()
    }

    fun stop(send: Boolean) = runner.finish(send) { words, sendNow ->
        onDraft(mergeDraft(currentDraft(), words))
        if (sendNow) onSendNow()
    }

    fun delete(onRestore: (String) -> Unit = {}) = runner.delete { restored -> onRestore(restored) }

    /** The permission was refused for good: only the system settings can give it back. */
    fun openMicSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** The page is going away (or the call took over): release the microphone without sending. */
    fun abandon() = runner.abandon()
}
