package dev.pocketagent.model

import android.content.Context
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore

/**
 * Where the provider list lives, and the one place the old single-provider setting is folded into it.
 *
 * The migration is the delicate part: an owner who has been using this app already has a provider, an address, a
 * model and a key. Turning that into "the first entry of a list" must be **lossless** — the same address, the same
 * model, the same provider, and the same key still attached — because the alternative is an update that silently
 * stops a working setup from working.
 */
class ProviderListStore(
    private val keyValue: KeyValueStore,
    private val secrets: SecretStore,
) {

    /** Reads the list, migrating a legacy single-provider setting the first time it is asked for. */
    fun read(legacy: ModelSettings? = null): ProviderList {
        val stored = decode(keyValue.get(KEY_LIST))
        if (!stored.profiles.isEmpty()) return stored
        // Nothing stored yet. If the owner has a legacy setting, its values become entry one — and are written
        // back immediately, so a second read does not migrate twice and mint a second id.
        val migrated = legacy?.let(::migrate) ?: return ProviderList()
        write(migrated)
        return migrated
    }

    fun write(list: ProviderList) {
        keyValue.put(KEY_LIST, encode(list))
    }

    /**
     * Turns the single stored provider into a one-entry list.
     *
     * The id is derived from the provider and the model, not random: re-running the migration for the same settings
     * yields the same id, so a key already written under it is found again instead of orphaned.
     */
    fun migrate(settings: ModelSettings): ProviderList {
        val profile = ProviderProfile(
            id = legacyId(settings),
            name = settings.spec.label,
            flavor = settings.spec.flavor,
            baseUrl = settings.baseUrl,
            model = settings.model,
            // The legacy form never declared vision, so nothing is claimed: W1e must not offer a feature on the
            // strength of a migration.
            vision = false,
        )
        // The key stays where it is (SecretStore.LLM) and is *copied* to the profile's id. Copying rather than
        // moving means a rollback to an older build still finds its key — and the owner never sees a "no key"
        // screen after an update.
        secrets.get(SecretStore.LLM)?.let { secrets.put(profile.keyId, it) }
        return ProviderList(listOf(profile))
    }

    /** The profile's key, or null. Never logged, never included in an error by this class. */
    fun key(profile: ProviderProfile): String? =
        if (profile.keyless) null else secrets.get(profile.keyId)

    /**
     * Stores a key. Refuses for a keyless profile: "Open Design" takes an address and a model and nothing else, and
     * writing a credential under it would be a secret with no reader.
     */
    fun putKey(profile: ProviderProfile, key: String): Boolean {
        if (profile.keyless) return false
        secrets.put(profile.keyId, key)
        return true
    }

    fun forget(profile: ProviderProfile) {
        secrets.remove(profile.keyId)
    }

    /**
     * The one-time migration of a legacy key, for a profile that was migrated before its key existed.
     *
     * Separate from [migrate] because the two failure modes are different: a legacy *setting* without a list is
     * normal, while a legacy *key* without a profile key means the copy failed or the owner added the profile by
     * hand. Returns whether anything was copied.
     */
    fun adoptLegacyKey(profile: ProviderProfile): Boolean {
        if (profile.keyless) return false
        if (secrets.get(profile.keyId) != null) return false
        val legacy = secrets.get(SecretStore.LLM) ?: return false
        secrets.put(profile.keyId, legacy)
        return true
    }

    /** A stable id for a migrated setting: the provider and model, which do not change under an update. */
    private fun legacyId(settings: ModelSettings): String =
        "legacy-${settings.provider}-${settings.model}".replace(Regex("[^A-Za-z0-9._-]"), "-")

    // ---------------------------------------------------------------- encoding

    /**
     * The list as lines: one header, then one tab-separated line per profile.
     *
     * Same reasoning as the run record: no JSON library here, and the fields are ids, names and a model name, none
     * of which contains a tab. A **key is never in this string** — the encode function has no parameter for one.
     */
    private fun encode(list: ProviderList): String = buildString {
        append(HEADER).append('\n')
        list.profiles.forEach { p ->
            append(p.id.replace('\t', ' ')).append('\t')
            append(p.name.replace('\t', ' ')).append('\t')
            append(p.flavor.name).append('\t')
            append(p.baseUrl.replace('\t', ' ')).append('\t')
            append(p.model.replace('\t', ' ')).append('\t')
            append(p.vision).append('\t')
            append(p.keyless).append('\n')
        }
    }

    private fun decode(text: String?): ProviderList {
        val lines = text?.lines().orEmpty()
        if (lines.firstOrNull() != HEADER) return ProviderList()
        val profiles = lines.drop(1).mapNotNull { line ->
            val f = line.split('\t')
            if (f.size != 7) return@mapNotNull null
            val flavor = ApiFlavor.entries.firstOrNull { it.name == f[2] } ?: return@mapNotNull null
            ProviderProfile(
                id = f[0],
                name = f[1],
                flavor = flavor,
                baseUrl = f[3],
                model = f[4],
                vision = f[5].toBooleanStrictOrNull() ?: false,
                keyless = f[6].toBooleanStrictOrNull() ?: false,
            )
        }
        return ProviderList(profiles)
    }

    companion object {
        /**
         * The on-disk list, built from a Context. One factory so every reader (the chat planner and W1e's vision
         * lookup) opens the same prefs file — two copies of the name are two ways for a later rename to split
         * the list.
         */
        fun android(context: Context, secrets: SecretStore): ProviderListStore =
            ProviderListStore(
                PrefsKeyValueStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
                secrets,
            )

        /** The prefs file this list lives in. */
        const val PREFS = "model_providers"

        private const val KEY_LIST = "provider_list"
        private const val HEADER = "#providers\tv1"
    }
}
