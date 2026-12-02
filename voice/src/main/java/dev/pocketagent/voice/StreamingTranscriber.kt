package dev.pocketagent.voice

import android.content.Context
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.secrets.PrefsKeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Incremental live speech-to-text helper that drives real-time streaming captions while capture is open.
 *
 * Design rules:
 * 1. **Zero interference with final transcription**: reads a non-destructive PCM snapshot (`snapshotProvider`)
 *    and never owns or closes the underlying `Recorder` or `FrameSource`.
 * 2. **Privacy & mode fidelity**:
 *    - When `VoiceMode.OnDevice` is selected, NEVER calls any cloud endpoint.
 *    - When `ModelFiles.isInstalled(context)` is true (SenseVoice int8 on device), uses `OfflineAsr.singleton`
 *      for fast, zero-bandwidth ~480 ms live partial updates even if final transcription uses `Auto` / `Cloud`.
 *    - When only cloud ASR is available, uses a conservative 1,600 ms cadence so streaming words appear mid-sentence
 *      without spamming HTTP requests.
 * 3. **Silence-gated & window-bounded**: skips decoding when no new speech energy arrived or fewer than
 *    [minStepSamples] new samples accumulated since the last decode, and caps each decode window to [windowSamples]
 *    while preserving committed prefix text on long dictations.
 */
class StreamingTranscriber(
    private val scope: CoroutineScope,
    private val engine: suspend (ShortArray) -> String,
    private val pollIntervalMs: Long = DEFAULT_LOCAL_INTERVAL_MS,
    private val minSamplesToStart: Int = MIN_SAMPLES_TO_START,
    private val minStepSamples: Int = MIN_STEP_SAMPLES,
    private val windowSamples: Int = MAX_WINDOW_SAMPLES,
    private val speechFloor: Float = DEFAULT_SPEECH_FLOOR,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private var job: Job? = null
    @Volatile private var generation = 0L

    /**
     * Begins polling [snapshot] (`maxSamples -> ShortArray`) and publishing incremental transcripts to [partial].
     * Calling [start] again cancels any previous streaming loop and resets [partial].
     */
    fun start(
        totalSamplesHint: (() -> Int)? = null,
        snapshot: (Int) -> ShortArray,
    ) {
        stop()
        val gen = ++generation
        job = scope.launch {
            var lastTotalSamples = 0
            var committedPrefix = ""
            var lastWindowText = ""
            while (isActive && generation == gen) {
                delay(pollIntervalMs)
                if (!isActive || generation != gen) break
                val pcm = runCatching { snapshot(windowSamples) }.getOrDefault(ShortArray(0))
                if (pcm.size < minSamplesToStart) {
                    if (pcm.isEmpty() && lastTotalSamples > 0) {
                        // Underlying utterance reset (e.g. VoiceConversation finished a sentence and returned to Listening)
                        lastTotalSamples = 0
                        committedPrefix = ""
                        lastWindowText = ""
                        _partial.value = ""
                    }
                    continue
                }
                val reportedTotal = totalSamplesHint?.invoke()?.takeIf { it >= pcm.size } ?: pcm.size
                if (reportedTotal < lastTotalSamples) {
                    // Utterance boundary reset
                    lastTotalSamples = 0
                    committedPrefix = ""
                    lastWindowText = ""
                    _partial.value = ""
                }
                if (reportedTotal - lastTotalSamples < minStepSamples && lastWindowText.isNotEmpty()) {
                    continue
                }
                val tailCheck = minOf(pcm.size, minStepSamples.coerceAtLeast(3_200))
                val tailSlice = pcm.copyOfRange(pcm.size - tailCheck, pcm.size)
                if (RecordingCap.level(tailSlice) < speechFloor && lastWindowText.isNotEmpty()) {
                    continue
                }
                // If total speech exceeded our sliding window, fold stable head words into committedPrefix
                if (reportedTotal > windowSamples && lastWindowText.length > 16 && committedPrefix.isEmpty()) {
                    committedPrefix = lastWindowText.take(lastWindowText.length / 3).trimEnd()
                }
                lastTotalSamples = reportedTotal
                val decoded = try {
                    withContext(dispatcher) { engine(pcm).trim() }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    ""
                }
                if (!isActive || generation != gen) break
                if (decoded.isNotEmpty()) {
                    lastWindowText = decoded
                    val merged = mergeStreamingPrefix(committedPrefix, decoded)
                    if (merged != _partial.value) {
                        _partial.value = merged
                    }
                }
            }
        }
    }

    /** Stops polling and resets [partial] to empty. */
    fun stop() {
        generation++
        job?.cancel()
        job = null
        _partial.value = ""
    }

    companion object {
        const val DEFAULT_LOCAL_INTERVAL_MS = 460L
        const val DEFAULT_CLOUD_INTERVAL_MS = 1_600L
        /** ~350 ms at 16 kHz before the first partial attempt. */
        const val MIN_SAMPLES_TO_START = 5_600
        /** ~280 ms of fresh audio before re-running partial decode. */
        const val MIN_STEP_SAMPLES = 4_480
        /** 12 s sliding window keeps SenseVoice partial decode fast (< 180 ms on X200 Pro). */
        const val MAX_WINDOW_SAMPLES = Wav.RATE * 12
        const val DEFAULT_SPEECH_FLOOR = 0.035f

        /**
         * Creates a context-backed [StreamingTranscriber] that prefers local SenseVoice when installed
         * (instant, free, offline) and falls back to [VoiceInput] only when permitted by [VoiceSettings.mode].
         */
        fun forContext(context: Context, scope: CoroutineScope): StreamingTranscriber {
            val app = context.applicationContext
            val localInstalled = ModelFiles.isInstalled(app)
            val settings = VoiceSettings(
                PrefsKeyValueStore(app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)),
            )
            val useLocalFastPath = localInstalled
            val interval = if (useLocalFastPath) DEFAULT_LOCAL_INTERVAL_MS else DEFAULT_CLOUD_INTERVAL_MS
            val minStep = if (useLocalFastPath) MIN_STEP_SAMPLES else Wav.RATE // 1.0 s step for cloud
            return StreamingTranscriber(
                scope = scope,
                pollIntervalMs = interval,
                minStepSamples = minStep,
                engine = { pcm ->
                    if (ModelFiles.isInstalled(app)) {
                        OfflineAsr.singleton(ModelFiles.dir(app), ModelFiles.model(app), ModelFiles.tokens(app))
                            .transcribe(pcm).text
                    } else if (settings.mode != VoiceMode.OnDevice && Network.online(app)) {
                        // Cloud fallback only when keys are actually configured; errors are silently ignored by caller.
                        val spec = AsrProviders.spec(settings.provider)
                        val secrets = ModelStorage.secrets(app)
                        val keys = VoiceKeys(secrets) { ModelStorage.settings(app).provider }
                        if (keys.forProvider(spec) != null) {
                            CloudAsr(
                                provider = spec.id,
                                baseUrl = settings.baseUrl,
                                model = settings.model,
                                key = { keys.forProvider(spec) },
                            ).transcribe(pcm).text
                        } else {
                            ""
                        }
                    } else {
                        ""
                    }
                },
            )
        }

        /** Deduplicates overlap when [prefix] and sliding-window [windowText] share common words/characters. */
        internal fun mergeStreamingPrefix(prefix: String, windowText: String): String {
            if (prefix.isBlank()) return windowText
            if (windowText.isBlank()) return prefix
            if (windowText.startsWith(prefix)) return windowText
            val maxOverlap = minOf(prefix.length, windowText.length)
            for (len in maxOverlap downTo 2) {
                val tail = prefix.substring(prefix.length - len)
                if (windowText.startsWith(tail, ignoreCase = true)) {
                    return prefix.substring(0, prefix.length - len) + windowText
                }
            }
            val needsSpace = prefix.last().isLetterOrDigit() && windowText.first().isLetterOrDigit() &&
                prefix.last().code < 128 && windowText.first().code < 128
            return if (needsSpace) "$prefix $windowText" else "$prefix$windowText"
        }
    }
}
