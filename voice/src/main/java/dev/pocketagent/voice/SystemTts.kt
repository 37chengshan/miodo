package dev.pocketagent.voice

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The platform speech call, behind an interface: `android.speech.tts.TextToSpeech` needs a device,
 * while the [Playback] contract around it (one terminal state, stop is idempotent, no voice means
 * `Failed(NoVoice)`) is testable with a fake.
 */
interface SystemSpeechEngine {

    /** True when the engine has an installed voice for [locale]. */
    fun isLanguageAvailable(locale: Locale): Boolean

    /**
     * Selects [locale] for the next utterance. Querying support is not selection: without this, an
     * utterance can be spoken in the device default language even though Chinese is installed.
     * Returns false when the engine refused.
     */
    fun selectLanguage(locale: Locale): Boolean

    /** The platform's hard limit for one utterance; longer text must be split. */
    fun maxInputLength(): Int

    /** The voice names the engine offers, for the settings picker. */
    fun voices(): List<String>

    /**
     * Starts one utterance. At most one of [onDone]/[onError] arrives for it; [onStart] when
     * rendering begins. After [stop] the callbacks for that utterance never fire.
     */
    fun speak(text: String, voice: String?, onStart: () -> Unit, onDone: () -> Unit, onError: (Int) -> Unit)

    /**
     * Selects whether utterances route through the voice-communication stream (`USAGE_VOICE_COMMUNICATION`)
     * for hardware AEC during calls, or `USAGE_ASSISTANT` for plain read-aloud.
     */
    fun setForCall(forCall: Boolean) = Unit

    /** Stops immediately and drops everything queued. Safe from any thread, repeatedly. */
    fun stop()

    fun shutdown()
}

/**
 * The fallback when the cloud cannot speak: the phone's own TextToSpeech.
 *
 * Same [Playback] contract, with two honest limits: the platform engine exposes no rendered PCM, so
 * [Playback.level] stays 0 (the UI draws a static indicator, not a waveform), and a missing Chinese
 * voice is [TtsErrorKind.NoVoice] — reading Chinese with an English voice is worse than silence.
 */
class SystemTts(
    private val engine: SystemSpeechEngine,
    private val locale: Locale = Locale.SIMPLIFIED_CHINESE,
) : TtsEngine {

    override fun speak(text: String, voice: String?): Playback {
        val body = text.trim()
        if (body.isEmpty()) return FixedPlayback(PlaybackState.Done)
        if (!engine.isLanguageAvailable(locale)) return FixedPlayback(PlaybackState.Failed(TtsErrorKind.NoVoice))
        if (voice != null && voice.isBlank()) return FixedPlayback(PlaybackState.Done)
        // A requested voice is only honoured when the engine actually has it *and* after selecting our
        // language: `setVoice` with an unknown name (a DeepSeek id like `stella` that leaked through a
        // fallback) fails before `speak()` and would defeat the whole fallback.
        val usableVoice = voice?.takeIf { engine.voices().contains(it) }
        if (!engine.selectLanguage(locale)) return FixedPlayback(PlaybackState.Failed(TtsErrorKind.NoVoice))
        return SystemPlayback(body, usableVoice)
    }

    fun voices(): List<String> = engine.voices()

    /** Configures platform TTS audio attributes for call mode (`USAGE_VOICE_COMMUNICATION`) vs assistant mode. */
    fun setForCall(forCall: Boolean) = engine.setForCall(forCall)

    /** Releases the platform engine. The owner of a [SystemTts] must call this when done with it. */
    fun close() = engine.shutdown()

    private inner class SystemPlayback(private val text: String, private val voice: String?) : Playback {

        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()

        /** One lock for "is this still the utterance I own", so a callback cannot revive a stopped one. */
        private val lock = Any()
        private var stopped = false
        private var terminal = false
        private var nextChunk = 0

        private val chunks: List<String> = TextChunks.split(text, engine.maxInputLength())

        init {
            speakNext()
        }

        /**
         * Speaks chunk by chunk: `Done` only after the last one, and any failure ends the playback.
         *
         * The chunk index is taken and advanced in one place, and the platform call happens *outside*
         * the lock, so a callback that fires synchronously (a fake engine, or a very fast real one)
         * cannot deadlock against it.
         */
        private fun speakNext() {
            val index: Int
            synchronized(lock) {
                if (stopped || terminal) return
                if (nextChunk >= chunks.size) {
                    finish(PlaybackState.Done)
                    return
                }
                index = nextChunk
                nextChunk = index + 1
            }
            engine.speak(
                text = chunks[index],
                voice = voice,
                onStart = { publish(PlaybackState.Playing) },
                onDone = { speakNext() },
                onError = { code -> finish(PlaybackState.Failed(TtsErrorKind.Unexpected, code)) },
            )
        }

        private fun publish(next: PlaybackState) = synchronized(lock) {
            if (stopped || terminal) return
            _state.value = next
            Unit
        }

        /** Only the first terminal state wins, and nothing can leave it afterwards. */
        private fun finish(next: PlaybackState) = synchronized(lock) {
            if (stopped || terminal) return
            terminal = true
            _level.value = 0f
            _state.value = next
            Unit
        }

        override fun stop() {
            synchronized(lock) {
                // A finished or failed sentence is already over: stopping it now would rewrite history
                // (and tell the caller a completed utterance was interrupted).
                if (stopped || terminal) return
                stopped = true
                terminal = true
                _state.value = PlaybackState.Stopped
                _level.value = 0f
            }
            // Outside the lock: the platform call is what actually establishes silence.
            engine.stop()
        }
    }

    /** Splits at a sentence boundary near the platform limit, never mid-word where it can be avoided. */
    internal object TextChunks {
        fun split(text: String, limit: Int): List<String> {
            if (limit <= 0 || text.length <= limit) return listOf(text)
            val chunks = ArrayList<String>(text.length / limit + 1)
            var start = 0
            while (start < text.length) {
                val end = minOf(text.length, start + limit)
                val cut = if (end == text.length) end else {
                    val window = text.substring(start, end)
                    val boundary = window.indexOfLast { it in SENTENCE_ENDS || it == '\n' || it == ' ' }
                    // -1 means "no boundary in this window": cut at the limit rather than before start.
                    if (boundary >= limit / 2) start + boundary + 1 else end
                }
                chunks.add(text.substring(start, cut))
                start = cut
            }
            return chunks
        }

        private const val SENTENCE_ENDS = "。！？；.!?;，,、"
    }

    companion object {
        /** The real engine on this device; null when the platform has no TTS service at all. */
        fun fromContext(context: Context): SystemTts? = AndroidSpeechEngine.open(context)?.let { SystemTts(it) }
    }
}

/**
 * `TextToSpeech` under [SystemSpeechEngine]. One engine per instance (creating it costs ~100 ms and
 * the platform allows few), utterances are tagged so a callback for a stopped sentence is ignored.
 */
internal class AndroidSpeechEngine private constructor(private val tts: TextToSpeech) : SystemSpeechEngine {

    private val lock = Object()
    /** The init result: null while unknown, true when usable, false when the service refused. */
    private var ready: Boolean? = null
    private val utteranceIds = AtomicInteger(0)
    private val listeners = ConcurrentHashMap<String, Callbacks>()

    private class Callbacks(val onStart: () -> Unit, val onDone: () -> Unit, val onError: (Int) -> Unit)

    /** Called from the engine's own callback thread once initialization finishes (either way). */
    private fun markReady(success: Boolean) = synchronized(lock) {
        ready = success
        lock.notifyAll()
    }

    override fun isLanguageAvailable(locale: Locale): Boolean {
        if (!awaitReady()) return false
        val result = runCatching { tts.isLanguageAvailable(locale) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        return result >= TextToSpeech.LANG_AVAILABLE
    }

    /**
     * `setLanguage` is the call that actually picks the voice. `isLanguageAvailable` only answers a
     * question, so without this an utterance can be read in the device default language.
     */
    override fun selectLanguage(locale: Locale): Boolean {
        if (!awaitReady()) return false
        val result = runCatching { tts.setLanguage(locale) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        return result >= TextToSpeech.LANG_AVAILABLE
    }

    override fun maxInputLength(): Int = runCatching { TextToSpeech.getMaxSpeechInputLength() }
        .getOrDefault(MAX_INPUT_FALLBACK)

    override fun voices(): List<String> {
        if (!awaitReady()) return emptyList()
        return runCatching { tts.voices?.map { it.name }.orEmpty().sorted() }.getOrDefault(emptyList())
    }

    override fun speak(text: String, voice: String?, onStart: () -> Unit, onDone: () -> Unit, onError: (Int) -> Unit) {
        if (!awaitReady()) {
            onError(TextToSpeech.ERROR)
            return
        }
        val id = "utt-${utteranceIds.incrementAndGet()}"
        listeners[id] = Callbacks(onStart, onDone, onError)
        val queued = runCatching {
            if (voice != null) tts.voice = tts.voices?.firstOrNull { it.name == voice }
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        }.getOrDefault(TextToSpeech.ERROR)
        if (queued == TextToSpeech.ERROR) {
            listeners.remove(id)
            onError(TextToSpeech.ERROR)
        }
    }

    override fun setForCall(forCall: Boolean) {
        if (!awaitReady()) return
        runCatching {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioTrackSink.usageFor(forCall))
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }
    }

    override fun stop() {
        // Drop every pending callback first: the platform may report onStop, which we also ignore.
        listeners.clear()
        runCatching { tts.stop() }
    }

    override fun shutdown() {
        listeners.clear()
        runCatching { tts.shutdown() }
    }

    /**
     * Waits up to [READY_MS] for initialization and remembers the answer.
     *
     * Two details matter: the callback can arrive *before* the constructor returns (Android delivers
     * some TTS callbacks on the caller's own thread), so the result lives in a field rather than a
     * one-shot holder; and a failure is cached, so a dead engine is not awaited for two seconds on
     * every subsequent call.
     */
    private fun awaitReady(): Boolean = synchronized(lock) {
        ready?.let { return it }
        val deadline = System.nanoTime() + READY_MS * 1_000_000L
        while (ready == null) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0L) {
                ready = false
                return false
            }
            try {
                lock.wait(left)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        ready == true
    }

    private fun installListener() {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                utteranceId?.let { listeners[it] }?.onStart?.invoke()
            }

            override fun onDone(utteranceId: String?) {
                utteranceId?.let { listeners.remove(it) }?.onDone?.invoke()
            }

            @Deprecated("Still delivered by some engines; keep the contract to one terminal callback")
            override fun onError(utteranceId: String?) {
                utteranceId?.let { listeners.remove(it) }?.onError?.invoke(TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                utteranceId?.let { listeners.remove(it) }?.onError?.invoke(errorCode)
            }

            // onStop means our own stop() won; the playback is already Stopped, so nothing to publish.
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                utteranceId?.let { listeners.remove(it) }
            }
        })
    }

    companion object {
        /** The engine's init budget: past this the phone has no usable speech service. */
        private const val READY_MS = 2_000L

        /** Used when the platform will not answer; Android's documented limit is this order. */
        private const val MAX_INPUT_FALLBACK = 4_000

        /** Null when the platform refused to create an engine. */
        fun open(context: Context): AndroidSpeechEngine? {
            // A latch rather than a lambda-captured holder: the init callback can run inside the
            // TextToSpeech constructor, before any holder variable exists.
            val created = java.util.concurrent.atomic.AtomicReference<AndroidSpeechEngine?>()
            val init = java.util.concurrent.CompletableFuture<Boolean>()
            val tts = try {
                TextToSpeech(context.applicationContext) { status ->
                    init.complete(status == TextToSpeech.SUCCESS)
                    created.get()?.markReady(status == TextToSpeech.SUCCESS)
                }
            } catch (e: Exception) {
                return null
            }
            val engine = AndroidSpeechEngine(tts)
            created.set(engine)
            // If the callback already ran, it saw no engine; deliver the answer now.
            if (init.isDone) engine.markReady(init.getNow(false))
            engine.installListener()
            return engine
        }
    }
}
