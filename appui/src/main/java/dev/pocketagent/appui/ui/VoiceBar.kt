package dev.pocketagent.appui.ui

import androidx.compose.runtime.Stable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import dev.pocketagent.appui.voice.MicOwner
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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.graphicsLayer
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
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
    // 44 dp is the *minimum* row (the field's own), so turning into the bar never moves anything above it; a
    // failure's two lines and its Settings action grow it rather than being clipped at 2x font.
    val barLabel = stringResource(R.string.voice_bar)
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp).semantics(mergeDescendants = true) { contentDescription = barLabel },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        // Delete: subtle ghost icon so it never competes visually with the primary Send action. Enabled in every
        // phase — a failure with no way out left the composer unusable, even after granting the permission elsewhere.
        BarAction(Glyph.Cross, stringResource(if (recording) R.string.voice_bar_delete else R.string.voice_bar_close),
            Color.Transparent, t.secondaryLabel, 36.dp, enabled = true, onClick = onDelete)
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
                // Secondary: stop & transcribe into draft (subtle tonal fill); Primary: stop & send, ink like every primary (UI-SYSTEM D1).
                BarAction(Glyph.Stop, stringResource(R.string.voice_bar_stop), t.tertiaryFill, t.label, 34.dp, onClick = onStop)
                BarAction(Glyph.ArrowUp, stringResource(R.string.voice_bar_send), t.solid, t.onSolid, 40.dp, onClick = onSend)
            }
            BarPhase.Transcribing -> {
                val pulse = if (reduce) null else rememberInfiniteTransition(label = "transcribing")
                    .animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse), label = "t") // ambient: listening clock
                Wave(0.35f, Modifier.weight(1f).padding(horizontal = Space.xs)) { (pulse?.value ?: 0f) * 0.35f }
                BasicText(stringResource(R.string.voice_bar_recognising), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
            }
            is BarPhase.Failed -> {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(phase.reason, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = TextStyle(color = t.redInk, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
                    if (phase.needsSettings) {
                        dev.pocketagent.appui.ui.kit.MiodoActionPill(
                            text = stringResource(R.string.voice_bar_go_settings),
                            onClick = onSettings,
                            tone = dev.pocketagent.appui.ui.kit.ActionPillTone.Tinted,
                            icon = Glyph.Gear,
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
    // Live status stays neutral ink, not brand blue (UI-SYSTEM D1).
    val colour = if (scale > 0.9f) t.label else t.secondaryLabel.copy(alpha = .7f)
    // Symmetric organic height envelope matching Poki's dense waveform cadence.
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
private fun BarAction(glyph: Glyph, label: String, ground: Color, ink: Color, size: androidx.compose.ui.unit.Dp, enabled: Boolean = true, onClick: () -> Unit) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    // The disc keeps its size; the finger gets the full 48dp around it (UI-SYSTEM rule 7).
    Box(Modifier.size(Space.x4).clip(CircleShape)
        .clickable(source, null, enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(size).pressableScale(source, shape = CircleShape).clip(CircleShape).background(if (enabled) ground else t.tertiaryFill),
            contentAlignment = Alignment.Center) {
            GlyphIcon(glyph, if (enabled) ink else t.tertiaryLabel, size = size * 0.46f, weight = IconStroke.bold)
        }
    }
}

internal fun barClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}


/**
 * One dictation take: everything one press of the microphone owns. Two takes cannot share state, and a late
 * emission from an older take cannot be mistaken for the current one.
 */
private class Take(val lease: MicOwner.Lease) {
    var recorder: Recorder? = null
    private val jobs = mutableListOf<Job>()
    fun own(job: Job) { jobs += job }
    /** Stops the collectors and the ASR of this take. Idempotent. */
    fun end() { jobs.forEach { it.cancel() }; jobs.clear() }
}

/**
 * Runs one recording bar: microphone lease, permission, recorder, engine, and the merge into the draft. Kept out
 * of the composable so the gate tests can drive it without a microphone.
 *
 * The rules this encodes (VOICE-UI2-FIX1):
 * - The lease is taken **synchronously in [start]**, before any recorder is opened; a refusal is a phase, not a
 *   later effect, and a second ask from the same feature is refused too.
 * - Every way out — delete, stop, abandon, dispose — ends the take, cancels its own jobs, tears the recorder down
 *   off the UI thread and releases **that** lease. Nothing depends on a collector the page has already cancelled.
 * - The transcript is merged once, by the caller: [onWords] receives the final text and does not re-merge.
 * - A take is bound to the conversation it began in; a switch discards it instead of delivering elsewhere.
 */
class VoiceBarRunner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val recorder: () -> Recorder?,
    private val engine: suspend (ShortArray) -> String,
    private val onPhase: (BarPhase?) -> Unit,
    /** Off Main: `Recorder.stop()` joins the capture thread, and the engine reads the Keystore before it suspends. */
    private val blocking: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Written by the caller's thread (`start`, `finish`, `abandon`) and read by the collectors that run on
     * [scope]. Both are volatile because the collectors decide whether to keep publishing with `take === t`:
     * without visibility a collector could see the old take after `abandon` cleared it and republish
     * `Recording` over the `null` that says the bar is gone — which is exactly the flake the gate test caught
     * ("expected null, but was Recording(elapsedMs=0, level=0.3)").
     */
    @Volatile private var take: Take? = null
    @Volatile private var last: BarPhase? = null

    /**
     * Work this bar started that is still running after the call that started it returned.
     *
     * `start`, `finish` and `teardown` all hand work to [scope] (a device close, an engine call, the lease
     * release). Nothing awaited them, so "the bar is done" was only observable by sleeping and hoping —
     * which is exactly how the gate tests became timing-dependent. [awaitIdle] turns it into a join.
     */
    private val inFlight = java.util.Collections.synchronizedList(mutableListOf<kotlinx.coroutines.Job>())

    private fun track(block: suspend () -> Unit): kotlinx.coroutines.Job {
        // Registered before it can run, so `awaitIdle` can never observe "nothing in flight" for a job that
        // exists. Launching first and adding afterwards left that window: on a fast worker the job finished
        // (and pruned itself from the list) before the add, and a join that ran in between returned early —
        // the test then asserted the microphone was free while its release was still pending.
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


    /** True while anything this bar started is still running. */
    val busy: Boolean get() = synchronized(inFlight) { inFlight.any { !it.isCompleted } }

    /**
     * Waits for every piece of work this bar started, in the order it was started.
     *
     * Deterministic by construction: it joins jobs, it does not sleep. A caller that has taken the bar away
     * (a rotation, a page change) can use it to know the microphone is really free.
     */
    suspend fun awaitIdle() {
        while (true) {
            val pending = synchronized(inFlight) { inFlight.filter { !it.isCompleted } }
            if (pending.isEmpty()) return
            pending.forEach { runCatching { it.join() } }
        }
    }

    /** What the draft was before the bar opened; Delete puts it back. */
    var draftBefore: String = ""

    /** The conversation identity this bar is dictating into, captured at start (VOICE-UI2-FIX1 #8). */
    var conversation: Any? = null

    val open: Boolean get() = last != null
    val capturing: Boolean get() = take != null

    /**
     * The one place a phase is published.
     *
     * [stillMine] is checked and the phase written under the same lock: the collectors decide whether to keep
     * publishing with a condition on the take, and doing that check and the write separately let `abandon` clear
     * the take and publish `null` *between* them — the collector then republished `Recording` over it, which is
     * the gate test's "expected null, but was Recording(elapsedMs=0, level=0.3)". A caller that has no take to
     * guard passes null.
     */
    private fun report(p: BarPhase?, stillMine: Take? = take) {
        val accepted = synchronized(stateLock) {
            // A non-null phase belongs to a take: if that take is no longer current, the bar is gone and this
            // update is late news about something that has ended.
            if (p != null && stillMine != null && take !== stillMine) return
            last = p
            true
        }
        if (accepted) onPhase(p)
    }

    /** Lock for [take]/[last] transitions; the collectors and the caller's thread meet here. */
    private val stateLock = Any()

    /** True when the bar may start now, without touching anything (the composer's entry uses it). */
    fun mayStart(): Boolean = take == null && MicOwner.shared.availableTo(MicOwner.Feature.Bar)

    /** Start capturing. False (with a reason already reported) when the microphone is taken or will not open. */
    fun start(): Boolean {
        if (take != null) return true                    // already capturing: a second press is not a second take
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            // Not a lease problem and not an "open the device" problem: Android has not granted capture yet.
            report(BarPhase.Failed(context.getString(R.string.voice_bar_no_mic), needsSettings = true))
            return false
        }
        // The decision, synchronously, before anything touches the audio stack. A UI flag is only a snapshot and
        // the tap that read it can run after the other feature has taken the microphone.
        val lease = MicOwner.shared.acquire(MicOwner.Feature.Bar)
        if (lease == null) {
            report(BarPhase.Failed(context.getString(R.string.voice_bar_busy)))
            return false
        }
        val t = Take(lease).also { synchronized(stateLock) { take = it } }
        val r = runCatching { recorder() }.getOrNull()
        if (r == null) {
            // Construction itself threw (no audio HAL, no debug WAV): tear down and hand the microphone back. Saying
            // "permission denied" here is what made a broken device look like a refused grant.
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
        t.own(scope.launch {
            r.elapsedMs.collect { ms -> if (last is BarPhase.Recording) report(BarPhase.Recording(ms, r.level.value), stillMine = t) }
        })
        // The cap (60 s, enforced here rather than trusting each recorder's 120 s) stops and transcribes — never
        // auto-sends — so the words reach the draft and the microphone is released.
        t.own(scope.launch { r.autoStopped.collect { if (it && take === t) finish(send = false) } })
        // Capture ending on its own (a read error, the microphone taken away): say so instead of freezing on
        // "Recording" until the owner intervenes.
        t.own(scope.launch {
            r.recording.collect { on ->
                if (!on && take === t && last is BarPhase.Recording && !r.autoStopped.value) finish(send = false, lost = true)
            }
        })
        t.own(scope.launch {
            // 60 s hard limit, independent of what the recorder does.
            kotlinx.coroutines.delay(MAX_DICTATION_MS) // clock: dictation limit
            if (take === t && last is BarPhase.Recording) finish(send = false)
        })
        report(BarPhase.Recording(0, 0f))
        return true
    }

    /** Delete: throw the samples away and put [draftBefore] back. */
    fun delete(onRestore: (String) -> Unit) {
        val t = synchronized(stateLock) { take.also { take = null } }
        report(null)
        if (t != null) teardown(t)
        onRestore(draftBefore)
    }

    /**
     * Stop, transcribe, hand the words back. [onWords] gets the transcript **and** whether the owner asked to
     * send; the caller merges once and decides (a busy session keeps the draft).
     */
    fun finish(send: Boolean, onWords: (String, Boolean) -> Unit = { _, _ -> }, lost: Boolean = false) {
        val t = synchronized(stateLock) { take.also { take = null } } ?: return
        t.end()
        val r = t.recorder
        report(BarPhase.Transcribing)
        // `stop()` joins the capture thread (up to a second) and the engine reads the Keystore before its first
        // suspension: both belong off Main.
        track track@{
            val pcm = withContext(blocking) { runCatching { r?.stop() }.getOrNull() } ?: ShortArray(0)
            // The device is free now. A slow provider must not keep the call entry disabled for its whole timeout,
            // so the lease goes back before transcription starts.
            MicOwner.shared.release(t.lease)
            if (pcm.isEmpty()) {
                report(BarPhase.Failed(context.getString(if (lost) R.string.voice_bar_mic_lost else R.string.voice_bar_empty)))
                return@track
            }
            val text: String
            try {
                text = withContext(blocking) { engine(pcm) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e                                   // the page went away: not a failure to report
            } catch (e: Throwable) {
                report(BarPhase.Failed(context.getString(reasonOf(e))))
                return@track
            }
            // A conversation switch while recognising: drop it rather than delivering into another chat.
            if (conversation != conversationNow()) { report(null); return@track }
            if (text.isBlank()) {
                report(BarPhase.Failed(context.getString(R.string.voice_bar_empty)))
                return@track
            }
            onWords(text, send)
            report(null)
        }
    }

    /** The bar is going away with the page (the chat was left, or the call took over). */
    fun abandon() {
        val t = synchronized(stateLock) { take.also { take = null } }
        report(null)
        if (t != null) teardown(t)
    }

    /** Where the page says which conversation is current; compared against [conversation] before delivering. */
    var conversationNow: () -> Any? = { conversation }

    private fun teardown(t: Take) {
        t.end()
        val r = t.recorder
        t.recorder = null
        // A blocking join up to a second; the lease is held until the device is really closed.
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
        /** The dictation limit the UI promises, in ms (VOICE-UI2-FIX1 #4: 60 s, not the recorder's 120). */
        const val MAX_DICTATION_MS = 60_000L
    }
}

/**
 * The composer's handle on voice input: the runner, the runtime microphone permission (including "denied for
 * good", which only the system settings can undo), and the lifecycle teardown.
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
    /** Receives the **final, already merged** draft text once. Never merges again. */
    private val onWords: (String, Boolean) -> Unit,
    /** Reads the draft so Delete can put it back, and so a busy send leaves it alone. */
    private val currentDraft: () -> String,
    /** Whether the session can take a send right now; a busy one keeps the merged draft instead. */
    private val canSend: () -> Boolean,
    /** The conversation this composer is showing, for [VoiceBarRunner.conversation]. */
    private val conversation: () -> Any? = { null },
) {
    private val runner = VoiceBarRunner(context, scope, recorderFactory, engine, onPhase = { phase = it })
        .also { it.conversationNow = conversation }

    var phase: BarPhase? by mutableStateOf(null)

    /** True while the bar owns the composer row (capturing, transcribing or showing a reason). */
    val open: Boolean get() = phase != null

    /** Offered by the composer while the bar is closed. */
    fun mayStart(): Boolean = runner.mayStart()

    /**
     * Begins recording. The lease is taken inside [VoiceBarRunner.start], synchronously.
     *
     * Returns whether capture needs the runtime permission first: only Android can grant it the first time, and
     * going straight to "permission denied, open Settings" (what the old path did) is a dead end on a fresh
     * install. The caller shows the system prompt and calls [start] again when it comes back granted.
     */
    fun startNeedsPermission(): Boolean {
        if (phase is BarPhase.Recording) return false
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return true
        runner.draftBefore = currentDraft()
        runner.conversation = conversation()
        runner.start()
        return false
    }

    /** After the system prompt: take the lease and go. */
    fun startGranted() {
        if (phase is BarPhase.Recording) return
        runner.draftBefore = currentDraft()
        runner.conversation = conversation()
        runner.start()
    }

    /**
     * Stop. `send = true` is "stop and send": it still stops *and transcribes* first, so the words are in the
     * draft even when the session turns out to be busy — [onWords] decides that, not this class.
     */
    fun stop(send: Boolean) = runner.finish(send, onWords = { text, sendNow -> onWords(text, sendNow) })

    fun delete(onRestore: (String) -> Unit = {}) = runner.delete { restored -> onRestore(restored) }

    /** The system prompt came back refused: a phase with the reason, pointing at the settings only when needed. */
    fun denyReported() {
        // Android will not prompt again once it has been refused; the system settings are then the only way back.
        val permanent = !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(
            (context as? android.app.Activity) ?: return, Manifest.permission.RECORD_AUDIO)
        phase = BarPhase.Failed(context.getString(R.string.voice_bar_no_mic), needsSettings = permanent)
    }

    /** Dismisses a finished-with-failure bar, putting the draft back so typing works again. */
    fun dismiss() = runner.delete { }

    /** The permission is gone and Android will not prompt again: only the system settings can give it back. */
    fun openMicSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** The page is going away (left, rotated, backgrounded) or the call took over: release without sending. */
    fun abandon() = runner.abandon()
}

/**
 * Compact streaming transcript pill shown above [RecordingBar] when live ASR words arrive mid-utterance.
 */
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
