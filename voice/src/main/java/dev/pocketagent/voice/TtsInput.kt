package dev.pocketagent.voice

import android.content.Context
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * The engine the voice panel talks to.
 *
 * Three rules this class exists to enforce:
 *
 * 1. **A reused key never leaves its origin.** A TTS destination is user-editable, so a key saved for
 *    DeepSeek (or for a Groq ASR provider) must not ride along to a different host just because the
 *    URL box changed. [TtsCredentials] decides: a dedicated `tts` secret is used for whatever host the
 *    user configured; a borrowed `asr`/`llm` key is used **only** for the HTTPS DeepSeek origin it
 *    belongs to.
 * 2. **Nothing blocking on the caller's thread.** The key read (Android Keystore) and the platform
 *    `TextToSpeech` construction both happen on the playback's own worker, never in [speak].
 * 3. **An invalid URL is a typed failure, not an exception** — the router can then fall back to the
 *    phone's own voice, which is exactly what a user with a malformed settings field wants.
 */
class TtsInput(
    private val context: Context,
    val forCall: Boolean = false,
) : TtsEngine {

    /** The [android.media.AudioAttributes] usage applied to TTS playback (`USAGE_VOICE_COMMUNICATION` when [forCall]). */
    val audioUsage: Int get() = AudioTrackSink.usageFor(forCall)

    internal fun sinkFactory(): AudioSinkFactory = AudioTrackSink.factory(forCall = forCall)

    override fun speak(text: String, voice: String?): Playback {
        val app = context.applicationContext
        val prefs = PrefsKeyValueStore(app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE))
        val settings = TtsSettings(prefs)
        val secrets = ModelStorage.secrets(app)
        val keys = TtsCredentials(secrets, chatProvider = { ModelStorage.settings(app).provider })
        val asrProvider = runCatching { VoiceSettings(prefs).provider }.getOrDefault(AsrProviders.DEEPSEEK)

        val wantsFallback = runCatching { settings.systemFallback }.getOrDefault(true)
        // Resolved here so a bad URL cannot throw out of speak(); the key itself is read on the worker.
        val endpoint = runCatching { settings.baseUrl }.getOrNull()
        val cloud: TtsEngine = if (endpoint == null) {
            // A malformed URL is a cloud failure the router may fall back from; the credential is not
            // silently redirected to the default host, because that is exactly the leak to avoid.
            BrokenCloud
        } else {
            DeepSeekTts(
                baseUrl = endpoint,
                key = { keys.forTts(endpoint, asrProvider) },
                sinks = sinkFactory(),
            )
        }
        val system: TtsEngine? = if (wantsFallback) {
            // The platform engine is created on first use and cached; every utterance would otherwise
            // bind a new service connection and none would ever be released.
            SystemTts.singleton(app)?.also { it.setForCall(forCall) }
        } else {
            null
        }
        return TtsRouter(cloud, system) { wantsFallback }.speak(text, voice ?: settings.voice)
    }

    companion object {
        /** The settings the panel and the preview button share. */
        fun settings(context: Context): TtsSettings = TtsSettings(
            PrefsKeyValueStore(context.applicationContext.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)),
        )
    }
}

/** A cloud engine that can only fail: used when the configured endpoint is unusable. */
private object BrokenCloud : TtsEngine {
    override fun speak(text: String, voice: String?): Playback =
        FixedPlayback(PlaybackState.Failed(TtsErrorKind.Unexpected))
}

/**
 * Which credential a TTS request may carry.
 *
 * | stored                          | TTS target                   | used            |
 * |---------------------------------|------------------------------|-----------------|
 * | dedicated `tts` secret          | any                          | that key        |
 * | `asr` secret, DeepSeek provider | DeepSeek HTTPS origin        | the ASR key     |
 * | `asr` secret, any other provider| anything                     | **never**       |
 * | `llm` chat key, DeepSeek chat   | DeepSeek HTTPS origin        | the chat key    |
 *
 * The origin test is the whole point: the destination is a settings field, and a bearer token that
 * was saved for one service must not be spendable at another.
 */
class TtsCredentials(
    private val secrets: SecretStore,
    private val chatProvider: () -> String,
    dedicatedId: String = TTS_SECRET_ID,
) {

    /** The dedicated TTS secret id; `SecretStore` itself is owned by `:agent` and not extended. */
    private val dedicatedKey: String = dedicatedId

    /**
     * The dedicated TTS secret, when the settings page saved one. It lives in the same encrypted
     * store under its own id, so a TTS key is never confused with the ASR or chat one — and it is the
     * only credential that may travel to a non-DeepSeek TTS host.
     */
    var dedicated: String? = null

    /** The key for [endpoint], or null when the stored credentials may not be used there. */
    fun forTts(endpoint: String, asrProvider: String): dev.pocketagent.secrets.SpeechCredential? {
        secrets.get(dedicatedKey)?.takeIf { it.isNotBlank() }?.let { return dev.pocketagent.secrets.SpeechCredential(it) }
        if (!isDeepSeekOrigin(endpoint)) return null
        // A dedicated ASR key is only borrowed when it was configured *for* DeepSeek.
        if (AsrProviders.spec(asrProvider).flavor == AsrFlavor.DeepSeek) {
            secrets.get(SecretStore.ASR)?.takeIf { it.isNotBlank() }?.let {
                return dev.pocketagent.secrets.SpeechCredential(it)
            }
        }
        return if (chatProvider() == Providers.DEEPSEEK) {
            secrets.get(SecretStore.LLM)?.takeIf { it.isNotBlank() }
                ?.let { dev.pocketagent.secrets.SpeechCredential(it) }
        } else {
            null
        }
    }

    /**
     * True only for the official DeepSeek origin over HTTPS. Compared on host + scheme, never on the
     * full URL: a path is a user's business, an origin is a security boundary.
     */
    fun isDeepSeekOrigin(endpoint: String): Boolean {
        val url = runCatching { endpoint.toHttpUrlOrNull() }.getOrNull() ?: return false
        if (url.scheme != "https") return false
        val host = url.host.lowercase()
        return host == DEEPSEEK_HOST || host.endsWith(".$DEEPSEEK_HOST")
    }

    companion object {
        /** Its own id in the encrypted store: never confused with `asr` or `llm`. */
        const val TTS_SECRET_ID = "tts"

        private const val DEEPSEEK_HOST = "api.deepseek.com"
    }
}

/** The process-wide system engine: one platform binding, created on first use, released on exit. */
private object SystemTtsHolder {
    val engine = AtomicReference<SystemTts?>()
}

/** The cached system engine for [context]; null when the platform has no TTS service. */
internal fun SystemTts.Companion.singleton(context: Context): SystemTts? {
    SystemTtsHolder.engine.get()?.let { return it }
    val created = fromContext(context) ?: return null
    val existing = SystemTtsHolder.engine.compareAndExchange(null, created)
    if (existing != null) {
        created.close()
        return existing
    }
    return created
}
