package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelPairState
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.ProviderListStore
import dev.pocketagent.model.ProviderPresets
import dev.pocketagent.secrets.SecretStore

/**
 * W1e: where the picture goes, answered from the app's own settings at the moment it is asked.
 *
 * Two sources, in this order:
 *
 *  1. **the provider list** (W5c), when the owner has one. It declares `vision` per profile, so "the first entry
 *     that can see" is the answer, in the owner's own order — the same rule as the chat failover;
 *  2. **the single configured model**, when no list exists. Its capability comes from the preset table's
 *     declaration for that provider, not from a probe: probing costs a real call with a real picture, and the
 *     answer is needed *before* deciding whether the feature can run at all.
 *
 * Nothing here invents a provider. A text-only model is never tried with a picture "to see what happens": that is
 * a real call, a real screenshot out of the phone, and a protocol error nobody can act on.
 *
 * The key is read from [SecretStore] at resolve time and handed straight to the client; it appears in no label,
 * log line or exception from this class. [Ready] deliberately holds only a closure and a label.
 */
class VisionRuntime(
    private val providers: ProviderListStore,
    private val config: ModelConfigStore,
    private val secrets: SecretStore,
    /** How to build a client for one resolved (settings, key): the seam a test replaces. */
    private val createClient: (ModelSettings, String) -> ChatClient = { settings, key ->
        ProviderClients.create(settings, key, VisionClient.MAX_TOKENS)
    },
    private val timeoutMs: Long = VisionClient.DEFAULT_TIMEOUT_MS,
) {

    /** The runtime answer: who to ask, or why nobody can be asked. */
    sealed interface Resolution {
        /**
         * A provider that can see and has been built into a callable ask.
         *
         * [label] is for a log line ("provider/model"), never a credential; [ask] blocks until the model answers.
         */
        class Ready(val label: String, val ask: (String, ByteArray) -> String) : Resolution {
            override fun toString(): String = "Ready($label)"
        }

        /** No picture can be sent, and [reason] is what the owner can act on. */
        data class None(val reason: VisionProviders.Unavailable) : Resolution
    }

    fun resolve(): Resolution {
        // The list first: it is the owner's explicit ordering and carries declared capabilities. An empty list is
        // "never configured", not "configure nobody" — the single-provider setting predates it and still works.
        val list = runCatching { providers.read() }.getOrNull()
        if (list != null && list.profiles.isNotEmpty()) {
            return when (val choice = VisionProviders.choose(list)) {
                is VisionProviders.Choice.None -> Resolution.None(choice.reason)
                is VisionProviders.Choice.Use -> {
                    val profile = choice.profile
                    // A profile whose wire family no built-in provider has cannot be aimed at any adapter; refuse
                    // rather than guessing a wire format from the profile's own id.
                    val settings = profile.asSettings()
                        ?: return Resolution.None(VisionProviders.Unavailable.NO_VISION_PROVIDER)
                    val key = if (profile.keyless) {
                        ""
                    } else {
                        runCatching { providers.key(profile) }.getOrNull()
                            ?: return Resolution.None(VisionProviders.Unavailable.NO_KEY)
                    }
                    ready(settings, key, profile.id)
                }
            }
        }
        // No list: the one model the app has always used. Its capability is the preset's declaration, so a provider
        // the table does not describe (a custom proxy) is assumed text-only.
        val pair = when (val state = runCatching { ModelPair.state(config, secrets) }.getOrNull()) {
            is ModelPairState.Ready -> state.pair
            // No key, an unreadable one or an unusable address: a picture is not the thing to fix first.
            ModelPairState.NoKey, ModelPairState.NeedsRepair, null -> return Resolution.None(
                VisionProviders.Unavailable.NO_PROVIDER,
            )
        }
        val capable = ProviderPresets.byId(pair.settings.spec.id)?.vision == true
        if (!capable) return Resolution.None(VisionProviders.Unavailable.NO_VISION_PROVIDER)
        return ready(pair.settings, pair.key, pair.settings.provider)
    }

    /** One ready closure, built from the settings and the key — the only place the two meet. */
    private fun ready(settings: ModelSettings, key: String, label: String): Resolution {
        val client = runCatching { createClient(settings, key) }.getOrNull()
            ?: return Resolution.None(VisionProviders.Unavailable.NO_PROVIDER)
        return Resolution.Ready(
            label = "$label/${settings.model}",
            ask = VisionClient(client, settings.model, timeoutMs)::ask,
        )
    }

    companion object {
        /** The app's stores, wired the same way the chat planner's are. */
        fun android(context: android.content.Context): VisionRuntime {
            val secrets = ModelStorage.secrets(context)
            return VisionRuntime(
                providers = ProviderListStore.android(context, secrets),
                config = ModelStorage.config(context),
                secrets = secrets,
            )
        }
    }
}
