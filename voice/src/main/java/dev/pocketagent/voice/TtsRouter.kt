package dev.pocketagent.voice

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/**
 * Cloud first, the phone's own voice second.
 *
 * The rule the demo depends on: a failure **nobody heard** may be retried on another engine, a
 * failure that cut a sentence **already playing** may not. Falling back mid-sentence would replay
 * it from the start — the user hears the same words twice and cannot tell which one to trust. So
 * `Truncated` is reported, never retried.
 *
 * | cloud outcome                                                                    | result             |
 * |----------------------------------------------------------------------------------|--------------------|
 * | Done                                                                             | Done               |
 * | Stopped (user interrupted)                                                       | Stopped, no retry  |
 * | Failed(NoKey/Network/BadKey/RateLimited/ServerError/FirstByteTimeout/Unexpected)  | system engine      |
 * | Failed(Truncated)                                                                | Failed(Truncated)  |
 *
 * With no cloud engine the system engine speaks directly; with neither, the playback is
 * `Failed(NoVoice)` — never an exception on the caller's thread.
 */
class TtsRouter(
    private val cloud: TtsEngine?,
    private val system: TtsEngine?,
    private val fallback: () -> Boolean = { true },
) : TtsEngine {

    override fun speak(text: String, voice: String?): Playback {
        val cloudEngine = cloud
        if (cloudEngine == null) {
            val fallbackEngine = system ?: return FixedPlayback(PlaybackState.Failed(TtsErrorKind.NoVoice))
            return fallbackEngine.speak(text, voice)
        }
        val first = cloudEngine.speak(text, voice)
        // Nothing to fall back to, or the user turned the fallback off: the cloud playback is final.
        if (system == null || !fallback()) return first
        return RoutedPlayback(first, text, voice)
    }

    /** Follows the active engine into one playback; hands over on a cloud failure nobody heard. */
    private inner class RoutedPlayback(
        first: Playback,
        private val text: String,
        private val voice: String?,
    ) : Playback {

        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()

        private val stopped = AtomicBoolean(false)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        @Volatile private var active: Playback = first

        init {
            // A playback that is already finished must not look like it is still buffering.
            _state.value = first.state.value
            _level.value = first.level.value
            scope.launch { run(first) }
        }

        private suspend fun run(start: Playback) {
            var current = start
            var onSystem = false
            while (true) {
                val end = follow(current)
                if (stopped.get()) return
                val failed = end as? PlaybackState.Failed
                val fallBack = !onSystem && failed != null && failed.kind != TtsErrorKind.Truncated
                if (!fallBack) {
                    _state.value = end
                    return
                }
                val fallbackEngine = system ?: run {
                    _state.value = end
                    return
                }
                // Nothing was heard, so cutting the cloud attempt costs the user nothing audible.
                runCatching { current.stop() }
                _level.value = 0f
                val next = try {
                    fallbackEngine.speak(text, voice)
                } catch (e: Exception) {
                    _state.value = end
                    return
                }
                if (stopped.get()) {
                    runCatching { next.stop() }
                    return
                }
                active = next
                onSystem = true
                current = next
            }
        }

        /** Mirrors [playback] into this one, returning the terminal state it reached. */
        private suspend fun follow(playback: Playback): PlaybackState = kotlinx.coroutines.coroutineScope {
            val levels = launch {
                playback.level.collect { next -> if (!stopped.get()) _level.value = next }
            }
            playback.state.takeWhile { !it.terminal() }.collect { next ->
                if (!stopped.get()) _state.value = next
            }
            levels.cancel()
            playback.state.value
        }

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            runCatching { active.stop() }
            _state.value = PlaybackState.Stopped
            _level.value = 0f
            scope.cancel()
        }
    }
}

/** What the settings page stores for speaking. Keys stay in the secret store, never here. */
class TtsSettings(private val store: dev.pocketagent.secrets.KeyValueStore) {

    /** The DeepSeek voice id (`stella`, `tide`); the system engine ignores it and uses its default. */
    var voice: String
        get() = store.get(KEY_VOICE)?.takeIf { it.isNotBlank() } ?: DeepSeekTts.DEFAULT_VOICE
        set(value) {
            store.put(KEY_VOICE, value.trim())
        }

    /** False when the user wants failures surfaced instead of hearing a different voice. */
    var systemFallback: Boolean
        get() = store.get(KEY_FALLBACK)?.toBooleanStrictOrNull() ?: true
        set(value) {
            store.put(KEY_FALLBACK, value.toString())
        }

    /** Base URL for the TTS POST; absent means the DeepSeek default from the provider table. */
    var baseUrl: String
        get() = TtsEndpoint.base(store.get(KEY_BASE_URL))
        set(value) {
            store.put(KEY_BASE_URL, TtsEndpoint.base(value))
        }

    companion object {
        const val KEY_VOICE = "tts_voice"
        const val KEY_FALLBACK = "tts_system_fallback"
        const val KEY_BASE_URL = "tts_base_url"
    }
}
