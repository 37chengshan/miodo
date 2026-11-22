package dev.pocketagent.model

import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore

/**
 * One consistent (settings, key) snapshot.
 *
 * The planner reads the address and the key; the settings page writes them. Both go through
 * [LOCK], so a plan can never observe the new address with the previous key (which would send the
 * old key to the new host) or the reverse. [toString] deliberately omits the key.
 */
sealed interface ModelPairState {
    class Ready internal constructor(val pair: ModelPair) : ModelPairState
    data object NoKey : ModelPairState

    /** Unusable address or unreadable key: the planner refuses, the settings page explains. */
    data object NeedsRepair : ModelPairState
}

class ModelPair internal constructor(
    val settings: ModelSettings,
    /** A planner credential: the chat slot, carried as its own type (see [dev.pocketagent.secrets.PlannerCredential]). */
    val key: dev.pocketagent.secrets.PlannerCredential,
) {
    override fun toString(): String = "ModelPair(${settings.provider}, ${settings.model})"

    companion object {
        /** Shared by [ModelSaver.save], the migration and [state]; never nested in another lock. */
        internal val LOCK = Any()

        /** The pair the planner must use, or null when it must not send anything. */
        fun read(config: ModelConfigStore, secrets: SecretStore): ModelPair? =
            (state(config, secrets) as? ModelPairState.Ready)?.pair

        /**
         * A plan needs a *usable* address and a *readable* key, read as one snapshot:
         * - an unusable stored address means "ask the user to fix it" — never the provider default,
         *   which would carry this key to another host;
         * - a temporarily unreadable key means "do not send" (the ciphertext is kept).
         */
        fun state(config: ModelConfigStore, secrets: SecretStore): ModelPairState = synchronized(LOCK) {
            val settings = config.read()
            if (settings.invalid) return ModelPairState.NeedsRepair
            when (val secret = secrets.state(SecretStore.LLM)) {
                SecretState.Absent -> ModelPairState.NoKey
                SecretState.Unreadable -> ModelPairState.NeedsRepair
                is SecretState.Readable ->
                    if (secret.value.isBlank()) ModelPairState.NoKey
                    else ModelPairState.Ready(
                        ModelPair(settings, dev.pocketagent.secrets.PlannerCredential(secret.value)),
                    )
            }
        }
    }
}
