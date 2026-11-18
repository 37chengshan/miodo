package dev.pocketagent.voice

import android.content.Context
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore

/**
 * The engine the voice panel talks to: settings are read at call time, so changing the voice or
 * turning the fallback off applies to the next sentence without rebuilding anything.
 *
 * Keys come from [VoiceKeys], the same rule the recorder uses — a dedicated `asr` key wins, and a
 * DeepSeek speech provider reuses the DeepSeek chat key. TTS therefore needs no new secret and no
 * change to `:agent`; the key is read inside the lambda, never stored on an object that could be
 * logged.
 */
class TtsInput(private val context: Context) : TtsEngine {

    override fun speak(text: String, voice: String?): Playback {
        val app = context.applicationContext
        val prefs = PrefsKeyValueStore(app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE))
        val settings = TtsSettings(prefs)
        val secrets = ModelStorage.secrets(app)
        val keys = VoiceKeys(secrets) { ModelStorage.settings(app).provider }
        val spec = AsrProviders.deepSeek

        val cloud = DeepSeekTts(
            baseUrl = settings.baseUrl,
            key = { keys.forProvider(spec) },
        )
        // The system engine is only paid for when it is about to speak: creating TextToSpeech costs
        // ~100 ms and the platform allows few engines per process.
        val system = SystemTts.fromContext(app)
        return TtsRouter(cloud, system) { settings.systemFallback }
            .speak(text, voice ?: settings.voice)
    }

    companion object {
        /** The settings the panel and the preview button share. */
        fun settings(context: Context): TtsSettings = TtsSettings(
            PrefsKeyValueStore(context.applicationContext.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)),
        )
    }
}
