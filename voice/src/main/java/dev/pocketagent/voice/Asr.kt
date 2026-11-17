package dev.pocketagent.voice

/** Where a transcript came from, so the UI can say "离线识别" when it did not leave the phone. */
sealed interface AsrEngineKind {
    /** [provider] is an [AsrProviders] id, shown in the result line. */
    data class Cloud(val provider: String) : AsrEngineKind
    data object Offline : AsrEngineKind
}

/** One finished transcription. [ms] is the whole engine call, upload/decoding included. */
data class AsrResult(val text: String, val engine: AsrEngineKind, val ms: Long)

/**
 * Every failure the UI has to name. Nothing here carries audio or a key; [Unexpected.code] is the
 * HTTP status when there was one, 0 when the failure was local.
 */
sealed class AsrError(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** No engine is configured for the current mode (cloud provider or offline model missing). */
    object NotConfigured : AsrError("asr not configured")

    /** The service rejected the key (401/403). */
    object BadKey : AsrError("asr key rejected")

    /** The request never got an answer: DNS, connect, reset, TLS. */
    object Network : AsrError("asr network")

    /** Our own deadline expired (15 s for the cloud call). */
    object Timeout : AsrError("asr timeout")

    /** Longer than the service allows (120 s or 8 MiB of WAV). */
    object TooLong : AsrError("audio too long")

    /** The offline model is not downloaded (or its files are gone). */
    object ModelMissing : AsrError("offline model missing")

    /** Anything else; [code] is the HTTP status, or 0 when there was no response. */
    class Unexpected(val code: Int) : AsrError("asr unexpected (HTTP $code)")
}

/** Both engines: cloud HTTP and the on-device recognizer. [pcm] is 16 kHz mono PCM16. */
interface AsrEngine {
    suspend fun transcribe(pcm: ShortArray): AsrResult
}

/** The service limits the cloud engine enforces before spending bandwidth. */
object AsrLimits {
    const val MAX_SECONDS = 120
    const val MAX_WAV_BYTES = 8 * 1024 * 1024
    const val MAX_SAMPLES = Wav.RATE * MAX_SECONDS

    /** Over the service's 120 s. */
    fun tooLong(pcm: ShortArray): Boolean = pcm.size > MAX_SAMPLES

    /**
     * Over the service's 8 MiB. With 16 kHz mono PCM16 the 120 s cap (3.84 MB) is reached first, so
     * this only ever fires if a future caller uploads at another rate — it is a real guard, not dead.
     */
    fun tooLarge(wavBytes: Int): Boolean = wavBytes > MAX_WAV_BYTES
}
