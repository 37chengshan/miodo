/*
 * The storage shape follows wangzan101/Mika's `settings/ProviderStore.kt` (Apache-2.0, commit
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763): one file for accounts and roles, keys encrypted separately per
 * provider, and a migration from a legacy single-provider file. Re-typed for this app's KeyValueStore/SecretStore —
 * see NOTICE.
 */
package dev.pocketagent.model

import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.secrets.SecretStoreException
import org.json.JSONArray
import org.json.JSONObject

/** Everything the model settings page reads, in one immutable snapshot so a half-updated page is impossible. */
data class ModelSettingsState(
    val accounts: List<ProviderAccount> = emptyList(),
    val roles: RoleChoices = RoleChoices(),
) {
    fun account(id: String?): ProviderAccount? = accounts.firstOrNull { it.id == id }

    /** The account the main model lives on, when one is chosen and still exists. */
    val mainAccount: ProviderAccount? get() = account(roles.main?.accountId)

    /** The settings a plan is made with, or null when nothing usable is chosen. */
    val main: ResolvedModel? get() = resolve(ModelRole.Main)

    /** The settings a screenshot may be sent with, or null when the owner declined or nothing is chosen. */
    val vision: ResolvedModel? get() = resolve(ModelRole.Vision)

    /** The main model's fallback chain, in order, skipping entries that no longer resolve. */
    val fallbacks: List<ResolvedModel>
        get() = roles.mainFallbacks.mapNotNull { ref ->
            account(ref.accountId)?.takeIf { it.baseUrl.isNotBlank() }?.let { ResolvedModel(account = it, modelId = ref.modelId) }
        }

    /** Every model a role currently uses, as refs: main, vision (when explicit) and the chain. */
    val referenced: List<ModelRef>
        get() = buildList {
            roles.main?.let { add(it) }
            (roles.vision as? RoleChoice.Model)?.ref?.let { add(it) }
            addAll(roles.mainFallbacks)
        }.distinct()

    /**
     * One role, resolved.
     *
     * A role resolves to nothing when it is unused, when the account it names is gone, or when that account has no
     * address — each of which the page shows as "not configured" rather than as a failure to send.
     */
    fun resolve(role: ModelRole): ResolvedModel? {
        val ref = when (role) {
            ModelRole.Main -> roles.main
            ModelRole.Vision -> roles.visionRef()
        } ?: return null
        val account = account(ref.accountId) ?: return null
        if (account.baseUrl.isBlank() || ref.modelId.isBlank()) return null
        return ResolvedModel(account = account, modelId = ref.modelId)
    }
}

/** Two roles, named the way the page names them. */
enum class ModelRole { Main, Vision }

/**
 * One role's answer: which account, which model, and the settings a call is made with.
 *
 * The key is **not** here. A resolved role names the account, and the key is read from that account's slot at the
 * moment the call is made — so this object can be shown, logged and reported.
 */
data class ResolvedModel(val account: ProviderAccount, val modelId: String) {
    val providerId: String get() = account.providerId
    val baseUrl: String get() = account.baseUrl
    val keySlot: String get() = account.keySlot

    /** The pair the adapter takes, with the account's own vision declaration carried through. */
    fun settings(thinkingDepth: ThinkingDepth = ThinkingDepth.Deep): ModelSettings =
        account.settings(modelId, thinkingDepth)

    override fun toString(): String = "${account.id}:$modelId"
}

/** Why a change was refused. The UI turns each into words; nothing here can quote a key. */
enum class ModelSettingsProblem {
    UnknownAccount,
    UnknownModel,
    BadAddress,
    BadName,
    KeyEmpty,
    KeyBadCharacters,
    KeyTooLong,
    KeyNotSaved,
    NotSaved,
}

/**
 * Where accounts and role choices live, on disk and encrypted keys in the secret store.
 *
 * Two properties are load-bearing:
 *
 *  - **[read] is one transaction.** Accounts and roles are written together and read together, so a page can never
 *    observe "this account is gone" while a role still names it.
 *  - **an update cannot lose an owner's setup.** [migrate] folds the legacy single-provider setting (address, model,
 *    provider, and its key) into the first account, copying the key rather than moving it, so a rollback to an
 *    older build still finds it.
 *
 * Keys are addressed by account id (`llm.profile.<id>`, the same slot the provider list uses), so a key is only
 * ever read for the account a call is being made for.
 */
class ProviderSettingsStore(
    private val keyValue: KeyValueStore,
    private val secrets: SecretStore,
) {

    /** Serialises the version bump against every other write, so two writers cannot mint one version. */
    private val VERSION_LOCK = Any()

    /**
     * Accounts and roles, with a legacy single-provider configuration folded in on first read.
     *
     * **An empty answer is never persisted.** A reader with no legacy configuration — the model page opening first,
     * the settings tool asking for `model.main` — used to write an empty state, which then looked "already migrated"
     * to every later reader and left the owner's working single-provider setup (and a seeded test build's model)
     * unreachable forever. So the legacy fold happens only when a legacy configuration is actually supplied, and
     * nothing is written until there is something to write.
     */
    fun read(legacy: ModelSettings? = null): ModelSettingsState {
        val stored = decode(keyValue.get(KEY_STATE))?.let(::repairNames)
        if (stored != null) return stored
        // Nothing stored yet: an owner who has been using the app already has an address, a model and a key, and
        // those become account one. Without one there is nothing to migrate, and persisting "nothing" would be a
        // migration that can never happen again.
        val migrated = legacy?.let { migrate(it) } ?: return ModelSettingsState()
        write(migrated)
        return migrated
    }

    /**
     * The fold for a caller that may not have thought about legacy at all.
     *
     * Reads through [read] and, when the result is empty and [legacy] would produce one, migrates — the same order
     * the page and the planner must see, whoever asks first.
     */
    fun readOrMigrate(legacy: ModelSettings?): ModelSettingsState {
        val current = read()
        if (current.accounts.isNotEmpty() || legacy == null) return current
        return read(legacy)
    }

    /**
     * Writes accounts and roles in one transaction and bumps [version].
     *
     * The version is what fences a late response: a probe or a fetch that started at version 4 must not publish its
     * answer over version 5's state, because version 5 may describe a different address or a deleted account.
     */
    fun write(state: ModelSettingsState) {
        synchronized(VERSION_LOCK) {
            keyValue.put(KEY_STATE, encode(state))
            keyValue.put(KEY_VERSION, (versionLocked() + 1).toString())
        }
    }

    /**
     * Monotonic configuration version, bumped by every [write].
     *
     * Not a cache key and not a timestamp: two writes in the same millisecond are two versions, which is exactly
     * what a racing fetch needs to tell its result apart from the state it was started for.
     */
    fun version(): Long = synchronized(VERSION_LOCK) { versionLocked() }

    private fun versionLocked(): Long = keyValue.get(KEY_VERSION)?.toLongOrNull() ?: 0L

    /** Accounts only, for a caller that does not need the roles. */
    fun accounts(legacy: ModelSettings? = null): List<ProviderAccount> = read(legacy).accounts

    fun roles(legacy: ModelSettings? = null): RoleChoices = read(legacy).roles

    /**
     * Turns a legacy single-provider configuration into a one-account state.
     *
     * The account id is derived from the provider and the model, not random: re-running the migration yields the
     * same id, so a key written under it is found again instead of orphaned. The key is **copied** from the chat
     * slot, so both the old build and this one can read it.
     */
    fun migrate(settings: ModelSettings): ModelSettingsState {
        val entry = ProviderCatalog.byId(settings.provider)
        val account = ProviderAccount(
            id = legacyId(settings),
            providerId = entry?.id ?: Providers.CUSTOM,
            // The account is named after what its address *is*, not after which picker entry the owner used: a legacy
            // `custom` setting pointing at Open Design's endpoint was migrating as "Custom", which names nothing.
            name = AccountNaming.forLegacy(entry, settings.baseUrl, settings.provider),
            flavor = settings.spec.flavor,
            baseUrl = settings.baseUrl,
            models = listOf(CachedModel(settings.model)),
            // The legacy form never declared vision, so nothing is claimed here.
            visionDeclared = entry?.vision,
            typedModels = setOf(settings.model),
        )
        runCatching { secrets.get(SecretStore.LLM) }.getOrNull()?.let { key ->
            if (runCatching { secrets.get(account.keySlot) }.getOrNull() == null) {
                runCatching { secrets.put(account.keySlot, key) }
            }
        }
        return ModelSettingsState(
            accounts = listOf(account),
            roles = RoleChoices(main = ModelRef(account.id, settings.model)),
        )
    }

    /**
     * Fixes the names an earlier build wrote from the catalogue alone.
     *
     * A value-only fix would leave every phone that already upgraded showing "Custom" for an Open Design endpoint:
     * migration ran once, and its result is what is on disk. So the repair happens on read, and it is **narrow** — only
     * an account whose name is still exactly the catalogue's generic custom name is touched, so a name a person typed
     * (including a deliberate "Custom") is never overwritten. Nothing else in the state changes, and a state that
     * needs no repair is returned as the same object, so a read does not bump anything.
     */
    private fun repairNames(state: ModelSettingsState): ModelSettingsState {
        var changed = false
        val accounts = state.accounts.map { account ->
            val renamed = AccountNaming.repair(account)
            if (renamed === account) account else { changed = true; renamed }
        }
        return if (changed) state.copy(accounts = accounts) else state
    }

    /** A stable id for a migrated setting: the provider and model, which do not change under an update. */
    private fun legacyId(settings: ModelSettings): String =
        "legacy-${settings.provider}-${settings.model}".replace(Regex("[^A-Za-z0-9._-]"), "-")

    // ---------------------------------------------------------------- role and switch writes

    /**
     * The controller's mutations, as synchronous store operations.
     *
     * They live here rather than only on the controller because the settings port answers a sentence *on the
     * planner's thread* and cannot suspend; both surfaces must apply the same rules, so the rules are the store's and
     * the controller's suspend methods are thin wrappers that also republish the state.
     *
     * Each returns the typed problem, or null when it was written.
     */
    fun setMain(accountId: String, modelId: String): ModelSettingsProblem? {
        val current = read()
        if (current.account(accountId) == null) return ModelSettingsProblem.UnknownAccount
        if (modelId.isBlank()) return ModelSettingsProblem.UnknownModel
        val ref = ModelRef(accountId, modelId)
        val roles = current.roles.copy(
            main = ref,
            // An entry equal to main would retry the provider that just failed.
            mainFallbacks = current.roles.mainFallbacks.filter { it != ref },
        )
        write(current.copy(roles = roles))
        return null
    }

    fun setVision(choice: RoleChoice): ModelSettingsProblem? {
        val current = read()
        if (choice is RoleChoice.Model) {
            if (current.account(choice.ref.accountId) == null) return ModelSettingsProblem.UnknownAccount
            if (choice.ref.modelId.isBlank()) return ModelSettingsProblem.UnknownModel
        }
        write(current.copy(roles = current.roles.copy(vision = choice)))
        return null
    }

    fun setFallback(slot: Int, ref: ModelRef?): ModelSettingsProblem? {
        val current = read()
        if (ref != null) {
            if (current.account(ref.accountId) == null) return ModelSettingsProblem.UnknownAccount
            if (ref.modelId.isBlank()) return ModelSettingsProblem.UnknownModel
        }
        val roles = current.roles.withFallback(slot, ref) ?: return ModelSettingsProblem.NotSaved
        if (roles == current.roles) return null
        write(current.copy(roles = roles))
        return null
    }

    /** The daily check switch. Applied to every account, because the settings id has one value. */
    fun setAutoRefresh(on: Boolean): ModelSettingsProblem? {
        val current = read()
        write(current.copy(accounts = current.accounts.map { it.copy(autoRefreshDaily = on) }))
        return null
    }

    // ---------------------------------------------------------------- keys

    /** This account's key, or null when there is none (a local server) or it cannot be read right now. */
    fun key(account: ProviderAccount): String? = runCatching { secrets.get(account.keySlot) }.getOrNull()

    /** The key's state without reading the secret, so a caller can tell "absent" from "unreadable". */
    fun keyState(account: ProviderAccount): SecretState = runCatching { secrets.state(account.keySlot) }
        .getOrDefault(SecretState.Absent)

    fun hasKey(account: ProviderAccount): Boolean = keyState(account) != SecretState.Absent

    /**
     * Stores this account's key, or clears it when [key] is blank.
     *
     * Refuses a key that OkHttp would reject (it quotes the value in its own exception) and restores the previous
     * ciphertext on a refused write, so a failed save never destroys a working key.
     */
    fun putKey(account: ProviderAccount, key: String): ModelSettingsProblem? {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            secrets.remove(account.keySlot)
            return null
        }
        when (ApiKey.problem(trimmed)) {
            ApiKey.Problem.Empty -> return ModelSettingsProblem.KeyEmpty
            ApiKey.Problem.TooLong -> return ModelSettingsProblem.KeyTooLong
            ApiKey.Problem.BadCharacters -> return ModelSettingsProblem.KeyBadCharacters
            null -> Unit
        }
        try {
            secrets.put(account.keySlot, trimmed)
        } catch (e: SecretStoreException) {
            return ModelSettingsProblem.KeyNotSaved
        }
        return null
    }

    fun forgetKey(account: ProviderAccount) {
        secrets.remove(account.keySlot)
    }

    // ---------------------------------------------------------------- encoding

    private fun encode(state: ModelSettingsState): String = JSONObject().apply {
        put("version", VERSION)
        put("accounts", JSONArray().also { array -> state.accounts.forEach { array.put(it.encode()) } })
        put("roles", state.roles.encode())
    }.toString()

    /** Null when nothing was ever stored or the text is not this format's; the caller then migrates. */
    private fun decode(text: String?): ModelSettingsState? {
        if (text.isNullOrBlank()) return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optInt("version", -1) != VERSION) return null
        val array = root.optJSONArray("accounts") ?: return null
        val accounts = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(ProviderAccount::decode) }
        if (accounts.isEmpty()) return null
        val roles = RoleChoices.decode(root.optJSONObject("roles"))
            // A role pointing at an account that did not survive decoding would build a client for nothing.
            .keepOnly { ref -> accounts.any { it.id == ref.accountId } }
        return ModelSettingsState(accounts = accounts, roles = roles)
    }

    companion object {
        /** Bumped only when the stored shape changes in a way an older build cannot read. */
        private const val VERSION = 1

        private const val KEY_STATE = "provider_settings_v1"
        private const val KEY_VERSION = "provider_settings_version"

        /** The prefs file the provider list and the model page both write. */
        const val PREFS = "model_providers"

        /**
         * The one store the app uses: the same prefs file, the same keystore and the same legacy configuration the old
         * planner reads, so "whoever asks first" cannot change the answer.
         *
         * A page, a settings tool and a plan must all see one store; three call sites each constructing their own from
         * `Context` is how a second prefs file name or a second keystore silently appears.
         */
        fun forApp(context: android.content.Context): ProviderSettingsStore {
            val app = context.applicationContext
            return ProviderSettingsStore(
                dev.pocketagent.secrets.PrefsKeyValueStore(app.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)),
                ModelStorage.secrets(app),
            )
        }
    }
}
