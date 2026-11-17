package dev.pocketagent.voice

/** Where speech-to-text is allowed to run. */
enum class VoiceMode {
    /** Cloud when configured and online; the on-device model when the cloud is not an option. */
    Auto,

    /** Only the on-device model: the audio never leaves the phone. */
    OnDevice,

    /** Only the configured cloud service. */
    Cloud,
}

/**
 * The decision table, in one place:
 *
 * | mode     | cloud | offline | online | result                                            |
 * |----------|-------|---------|--------|---------------------------------------------------|
 * | OnDevice | –     | yes     | –      | offline                                           |
 * | OnDevice | –     | no      | –      | `ModelMissing`                                    |
 * | Cloud    | yes   | –       | –      | cloud                                             |
 * | Cloud    | no    | –       | –      | `NotConfigured`                                   |
 * | Auto     | yes   | yes     | yes    | cloud; on Network/Timeout/5xx → offline, marked   |
 * | Auto     | yes   | no      | yes    | cloud; its failure is reported as is              |
 * | Auto     | yes   | yes     | no     | offline (no pointless round-trip)                 |
 * | Auto     | yes   | no      | no     | cloud (reports Network)                           |
 * | Auto     | no    | yes     | –      | offline                                           |
 * | Auto     | no    | no      | –      | `NotConfigured`                                   |
 *
 * A cloud failure that is *not* one of the transient three (bad key, too long, unknown HTTP) never
 * falls back: repeating it locally would hide a configuration error.
 */
class VoiceRouter(
    private val mode: VoiceMode,
    private val cloud: AsrEngine?,
    private val offline: AsrEngine?,
    private val online: () -> Boolean,
) : AsrEngine {

    override suspend fun transcribe(pcm: ShortArray): AsrResult = when (mode) {
        VoiceMode.OnDevice -> (offline ?: throw AsrError.ModelMissing).transcribe(pcm)
        VoiceMode.Cloud -> (cloud ?: throw AsrError.NotConfigured).transcribe(pcm)
        VoiceMode.Auto -> auto(pcm)
    }

    private suspend fun auto(pcm: ShortArray): AsrResult {
        val cloudEngine = cloud
        val offlineEngine = offline
        if (cloudEngine == null) {
            return (offlineEngine ?: throw AsrError.NotConfigured).transcribe(pcm)
        }
        if (!online()) {
            // No link: do not spend 15 s on a request that cannot leave the phone.
            return (offlineEngine ?: cloudEngine).transcribe(pcm)
        }
        try {
            return cloudEngine.transcribe(pcm)
        } catch (e: AsrError) {
            if (offlineEngine != null && transient(e)) return offlineEngine.transcribe(pcm)
            throw e
        }
    }

    /** Network, Timeout, and 5xx are "try again later"; everything else is the user's setup. */
    private fun transient(e: AsrError): Boolean = when (e) {
        AsrError.Network, AsrError.Timeout -> true
        is AsrError.Unexpected -> e.code in 500..599
        else -> false
    }
}
