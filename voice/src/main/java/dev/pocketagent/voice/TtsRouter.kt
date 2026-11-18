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
 * it from the start — the user hears the same words twice and cannot tell which one to trust.
 *
 * | cloud outcome                                                                    | result             |
 * |----------------------------------------------------------------------------------|--------------------|
 * | Done                                                                             | Done               |
 * | Stopped (user interrupted)                                                       | Stopped, no retry  |
 * | Failed(NoKey/Network/BadKey/RateLimited/ServerError/FirstByteTimeout/Unexpected)  | system engine      |
 * | Failed(Truncated)                                                                | Failed(Truncated)  |
 *
 * `Truncated` means audio actually reached the speaker (`DeepSeekTts` reports it only when the drain
 * saw the playback head move), so it is the one failure that must not be replayed. A cloud attempt
 * that accepted frames but rendered none is `Unexpected` instead, and does fall back — silence is
 * not a sentence the user heard.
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
        // The fallback preference is read *before* the cloud request starts: if it throws (a corrupt
        // preference, a wrong-typed value), the caller must not be left holding a handle to a request
        // it cannot stop.
        val wantsFallback = runCatching { fallback() }.getOrDefault(true)
        val cloudEngine = cloud
        if (cloudEngine == null) {
            val fallbackEngine = system ?: return FixedPlayback(PlaybackState.Failed(TtsErrorKind.NoVoice))
            return fallbackEngine.speak(text, voice)
        }
        val first = cloudEngine.speak(text, voice)
        val fallbackEngine = system
        if (fallbackEngine == null || !wantsFallback) return first
        return RoutedPlayback(first, text, voice, fallbackEngine)
    }

    /** Follows the active engine into one playback; hands over on a cloud failure nobody heard. */
    private inner class RoutedPlayback(
        first: Playback,
        private val text: String,
        private val voice: String?,
        private val systemEngine: TtsEngine,
    ) : Playback {

        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()

        /**
         * One lock for every publication and for the handoff. Without it, `stop()` racing the
         * fallback could stop the cloud attempt and then miss the system playback entirely (it was
         * assigned between the flag check and the swap), leaving the phone talking to nobody.
         */
        private val lock = Any()
        private var stopped = false
        private var terminal = false
        @Volatile private var active: Playback = first
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            // A synchronous *success* is final and visible immediately. A synchronous *failure* is
            // not: it is exactly the case the fallback exists for, and publishing it as terminal would
            // let a caller clear its handle before the system voice ever speaks.
            val initial = first.state.value
            val eligibleForFallback = initial is PlaybackState.Failed && initial.kind != TtsErrorKind.Truncated
            _state.value = if (eligibleForFallback) PlaybackState.Buffering else initial
            if (initial.terminal()) terminal = !eligibleForFallback
            _level.value = first.level.value
            scope.launch { run(first) }
        }

        private suspend fun run(start: Playback) {
            var current = start
            var onSystem = false
            while (true) {
                val end = follow(current)
                if (isStopped()) return
                val failed = end as? PlaybackState.Failed
                val shouldFallBack = !onSystem && failed != null && failed.kind != TtsErrorKind.Truncated
                if (!shouldFallBack) {
                    publishTerminal(end)
                    return
                }
                // Nothing was heard, so cutting the cloud attempt costs the user nothing audible.
                runCatching { current.stop() }
                setLevel(0f)
                val next = try {
                    systemEngine.speak(text, null)
                } catch (e: Exception) {
                    publishTerminal(end)
                    return
                }
                if (!adopt(next)) {
                    // stop() won the race while the system engine was starting: silence it now.
                    runCatching { next.stop() }
                    return
                }
                onSystem = true
                current = next
            }
        }

        /** Makes [next] the active handle unless a stop already happened. */
        private fun adopt(next: Playback): Boolean = synchronized(lock) {
            if (stopped || terminal) return false
            active = next
            true
        }

        /** Mirrors [playback] into this one, returning the terminal state it reached. */
        private suspend fun follow(playback: Playback): PlaybackState = kotlinx.coroutines.coroutineScope {
            val levels = launch {
                playback.level.collect { next -> setLevel(next) }
            }
            playback.state.takeWhile { !it.terminal() }.collect { next ->
                if (!isStopped()) _state.value = next
            }
            levels.cancel()
            playback.state.value
        }

        /**
         * A terminal state is published once, never replaced, and always with a silent level: a
         * waveform stuck at the last nonzero value after the sentence ended is the bug this prevents.
         */
        private fun publishTerminal(state: PlaybackState) = synchronized(lock) {
            if (stopped || terminal) return
            terminal = true
            _level.value = 0f
            _state.value = state
            Unit
        }

        private fun setLevel(value: Float) = synchronized(lock) {
            if (stopped || terminal) return
            _level.value = value
            Unit
        }

        private fun isStopped(): Boolean = synchronized(lock) { stopped }

        /**
         * Idempotent, and it returns only once both the active handle and any in-flight handoff are
         * silenced: the flag is set first (so a handoff that is about to adopt a new playback sees it
         * and stops that playback itself), then the current handle is stopped.
         */
        override fun stop() {
            val current = synchronized(lock) {
                if (stopped) return
                stopped = true
                terminal = true
                _level.value = 0f
                _state.value = PlaybackState.Stopped
                active
            }
            runCatching { current.stop() }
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

    /**
     * The same three setters, reporting whether the store accepted the write. A failed `commit()`
     * can still leave the value visible in memory, so a UI that wants to say "saved" must read this.
     */
    fun setVoice(value: String): Boolean = store.put(KEY_VOICE, value.trim())

    fun setSystemFallback(value: Boolean): Boolean = store.put(KEY_FALLBACK, value.toString())

    fun setBaseUrl(value: String): Boolean = store.put(KEY_BASE_URL, TtsEndpoint.base(value))

    companion object {
        const val KEY_VOICE = "tts_voice"
        const val KEY_FALLBACK = "tts_system_fallback"
        const val KEY_BASE_URL = "tts_base_url"
    }
}
