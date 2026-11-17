package dev.pocketagent.model

import dev.pocketagent.secrets.SecretStore

/**
 * One consistent (settings, key) snapshot.
 *
 * The planner reads the address and the key; the settings page writes them. Both go through
 * [LOCK], so a plan can never observe the new address with the previous key (which would send the
 * old key to the new host) or the reverse. [toString] deliberately omits the key.
 */
class ModelPair internal constructor(
    val settings: ModelSettings,
    val key: String,
) {
    override fun toString(): String = "ModelPair(${settings.provider}, ${settings.model})"

    companion object {
        /** Shared by [ModelSaver.save] and [read]; never nested in another lock. */
        internal val LOCK = Any()

        /** The pair the planner must use, or null when no key is stored. */
        fun read(config: ModelConfigStore, secrets: SecretStore): ModelPair? = synchronized(LOCK) {
            val settings = config.read()
            val key = secrets.get(SecretStore.LLM)?.takeIf { it.isNotBlank() } ?: return null
            ModelPair(settings, key)
        }
    }
}
