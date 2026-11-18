package dev.pocketagent.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The frames-to-transcript pipe: [DuplexSession] decides *when* a sentence ended, this hands it to the
 * recognizer.
 *
 * Everything is sequential on purpose. A recognizer call is 1–3 s on the device path, and letting a
 * second sentence start while the first is being transcribed is how a voice UI ends up with two
 * answers to one question. Frames that arrive during a call are dropped with a counted reason, so the
 * UI can say "还在识别" instead of silently losing the user's words.
 */
class Utterances(
    private val engine: AsrEngine,
    private val config: DuplexConfig = DuplexConfig.DEFAULT,
    private val encode: (ShortArray) -> ByteArray = { Wav.encode(it, config.sampleRate) },
) {

    /** One finished sentence and what came back. */
    sealed interface Result {
        data class Recognized(
            val pcm: ShortArray,
            val transcription: AsrResult,
            /** True when the sentence hit `maxUtteranceMs`: the text is probably cut too. */
            val truncated: Boolean,
        ) : Result

        /** The recognizer failed; [error] is the same kind the rest of `:voice` uses. */
        data class Failed(val pcm: ShortArray, val error: AsrError, val truncated: Boolean) : Result

        /** Shorter than one frame of audio after trimming: noise, not speech. */
        data object TooShort : Result
    }

    private val _busy = MutableStateFlow(false)

    /** True while a transcription is in flight. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _dropped = MutableStateFlow(0)

    /** Sentences discarded because a transcription was already running. */
    val dropped: StateFlow<Int> = _dropped.asStateFlow()

    /** The exact bytes the recognizer would upload for [pcm]; exposed so a test can check the WAV. */
    fun wav(pcm: ShortArray): ByteArray = encode(pcm)

    /**
     * Transcribes one sentence. Suspends for the engine call; returns [Result.TooShort] without
     * calling the engine when there is nothing to recognize.
     */
    suspend fun submit(pcm: ShortArray, truncated: Boolean = false): Result {
        if (pcm.size < config.frameSamples) return Result.TooShort
        if (_busy.value) {
            _dropped.value = _dropped.value + 1
            return Result.TooShort
        }
        _busy.value = true
        return try {
            Result.Recognized(pcm, engine.transcribe(pcm), truncated)
        } catch (e: AsrError) {
            Result.Failed(pcm, e, truncated)
        } finally {
            _busy.value = false
        }
    }
}
