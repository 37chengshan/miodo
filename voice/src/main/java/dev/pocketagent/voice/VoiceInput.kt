package dev.pocketagent.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore
import java.io.File

/** Stored voice preferences: mode, provider, base URL, model. Keys stay in the secret store. */
class VoiceSettings(private val store: KeyValueStore) {

    var mode: VoiceMode
        get() = runCatching { VoiceMode.valueOf(store.get(KEY_MODE) ?: "") }.getOrDefault(VoiceMode.Auto)
        set(value) {
            store.put(KEY_MODE, value.name)
        }

    var provider: String
        get() = AsrProviders.spec(store.get(KEY_PROVIDER)).id
        set(value) {
            store.put(KEY_PROVIDER, AsrProviders.spec(value).id)
        }

    var baseUrl: String
        get() {
            val spec = AsrProviders.spec(provider)
            return AsrProviders.normalize(spec, store.get(KEY_BASE_URL) ?: spec.defaultBaseUrl)
        }
        set(value) {
            store.put(KEY_BASE_URL, AsrProviders.normalize(AsrProviders.spec(provider), value))
        }

    var model: String
        get() {
            val spec = AsrProviders.spec(provider)
            return store.get(KEY_MODEL)?.takeIf { it.isNotBlank() } ?: spec.defaultModel.orEmpty()
        }
        set(value) {
            store.put(KEY_MODEL, value.trim())
        }

    fun endpoint(): String = AsrProviders.endpoint(AsrProviders.spec(provider), baseUrl)

    companion object {
        const val PREFS = "pocket_agent_voice"
        const val KEY_MODE = "mode"
        const val KEY_PROVIDER = "provider"
        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL = "model"
    }
}

/** The on-device model lives under app-private files and is downloaded once. */
object ModelFiles {
    const val DIR = "models/sensevoice"
    const val MODEL = "model.int8.onnx"
    const val TOKENS = "tokens.txt"

    fun dir(context: Context): File = File(context.filesDir, DIR)
    fun model(context: Context): File = File(dir(context), MODEL)
    fun tokens(context: Context): File = File(dir(context), TOKENS)
    fun isInstalled(context: Context): Boolean =
        model(context).let { it.isFile && it.length() == SenseVoiceModel.MODEL_BYTES } &&
            tokens(context).let { it.isFile && it.length() == SenseVoiceModel.TOKENS_BYTES }
}

/**
 * Which engines one press of the microphone may use, from the four facts that decide it.
 *
 * [VoiceInput] builds its engines from this, and the recorder bar's mode rules are tested on the JVM through it
 * rather than on a copy of them. Two of the fields are promises:
 *  - **OnDevice never constructs a cloud engine at all**: "the audio never leaves the phone" is a statement about
 *    construction, not a filter applied afterwards;
 *  - **no offline model means no offline engine**, and the router is what says `ModelMissing` out loud instead of
 *    returning empty text.
 */
data class VoicePlan(
    val mode: VoiceMode,
    val cloudConfigured: Boolean,
    val modelInstalled: Boolean,
    val online: Boolean,
) {
    /** Whether the cloud engine will be built for this press. */
    val withCloud: Boolean get() = mode != VoiceMode.OnDevice && cloudConfigured

    /** Whether the on-device engine will be built. */
    val withOffline: Boolean get() = modelInstalled
}

/** Whether the phone currently has a usable network (null service counts as "yes"). */
internal object Network {
    fun online(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

/**
 * The engine the recorder hands its samples to: settings are read at call time, the cloud engine is
 * built per call (cheap), and the offline recognizer is a process singleton so the model loads once.
 */
class VoiceInput(private val context: Context) : AsrEngine {

    override suspend fun transcribe(pcm: ShortArray): AsrResult {
        val app = context.applicationContext
        val settings = VoiceSettings(PrefsKeyValueStore(app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)))
        val secrets = ModelStorage.secrets(app)
        val keys = VoiceKeys(secrets) { ModelStorage.settings(app).provider }

        val mode = settings.mode
        val spec = AsrProviders.spec(settings.provider)
        val plan = run {
            val modelInstalled = ModelFiles.isInstalled(app)
            VoicePlan(mode, cloudConfigured = true, modelInstalled = modelInstalled, online = Network.online(app))
        }
        val cloud = if (!plan.withCloud) null else CloudAsr(
            provider = spec.id,
            baseUrl = settings.baseUrl,
            model = settings.model,
            key = { keys.forProvider(spec) },
        )
        val offline = if (plan.withOffline) {
            OfflineAsr.singleton(ModelFiles.dir(app), ModelFiles.model(app), ModelFiles.tokens(app))
        } else {
            null
        }
        // The plan's `online` was read once, when the press began: a link that drops mid-call is the router's
        // business (it falls back or reports), and asking twice could disagree with the engine choice.
        return VoiceRouter(plan.mode, cloud, offline) { plan.online }.transcribe(pcm)
    }

    companion object {
        /** The secret store the settings page writes voice keys to. */
        fun secrets(context: Context): SecretStore = ModelStorage.secrets(context.applicationContext)
    }
}
