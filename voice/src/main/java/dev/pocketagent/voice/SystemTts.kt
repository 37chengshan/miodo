package dev.pocketagent.voice

import android.content.Context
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

    /** The voice names the engine offers, for the settings picker. */
    fun voices(): List<String>

    /**
     * Starts one utterance. At most one of [onDone]/[onError] arrives for it; [onStart] when
     * rendering begins. After [stop] the callbacks for that utterance never fire.
     */
    fun speak(text: String, voice: String?, onStart: () -> Unit, onDone: () -> Unit, onError: (Int) -> Unit)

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
        return SystemPlayback(body, voice?.takeIf { it.isNotBlank() })
    }

    fun voices(): List<String> = engine.voices()

    private inner class SystemPlayback(private val text: String, private val voice: String?) : Playback {

        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()

        private val stopped = AtomicBoolean(false)

        init {
            engine.speak(
                text = text,
                voice = voice,
                onStart = { if (!stopped.get()) _state.compareAndSet(PlaybackState.Buffering, PlaybackState.Playing) },
                onDone = { finish(PlaybackState.Done) },
                onError = { code -> finish(PlaybackState.Failed(TtsErrorKind.Unexpected, code)) },
            )
        }

        /** Only the first terminal state wins; a late callback after stop() changes nothing. */
        private fun finish(next: PlaybackState) {
            if (stopped.get()) return
            _state.value = next
        }

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            engine.stop()
            _state.value = PlaybackState.Stopped
        }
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
    private var ready = false
    private val utteranceIds = AtomicInteger(0)
    private val listeners = ConcurrentHashMap<String, Callbacks>()

    private class Callbacks(val onStart: () -> Unit, val onDone: () -> Unit, val onError: (Int) -> Unit)

    /** Called from the engine's own callback thread once initialization finishes. */
    private fun markReady() = synchronized(lock) {
        ready = true
        lock.notifyAll()
    }

    override fun isLanguageAvailable(locale: Locale): Boolean {
        if (!awaitReady()) return false
        val result = runCatching { tts.isLanguageAvailable(locale) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        return result >= TextToSpeech.LANG_AVAILABLE
    }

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

    override fun stop() {
        // Drop every pending callback first: the platform may report onStop, which we also ignore.
        listeners.clear()
        runCatching { tts.stop() }
    }

    override fun shutdown() {
        listeners.clear()
        runCatching { tts.shutdown() }
    }

    /** Blocks up to [READY_MS] for initialization; a dead engine then answers "no voice". */
    private fun awaitReady(): Boolean = synchronized(lock) {
        if (ready) return true
        val deadline = System.nanoTime() + READY_MS * 1_000_000L
        while (!ready) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0L) return false
            try {
                lock.wait(left)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        true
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

        /** Null when the platform refused to create an engine. */
        fun open(context: Context): AndroidSpeechEngine? {
            val holder = arrayOfNulls<AndroidSpeechEngine>(1)
            val tts = try {
                TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) holder[0]?.markReady()
                }
            } catch (e: Exception) {
                return null
            }
            val engine = AndroidSpeechEngine(tts)
            holder[0] = engine
            engine.installListener()
            return engine
        }
    }
}
