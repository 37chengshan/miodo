/*
 * The storage shape follows wangzan101/Mika's `settings/ProviderStore.kt` (Apache-2.0, commit
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763): one file for accounts and roles, keys encrypted separately per
 * provider, and a migration from a legacy single-provider file. Re-typed for this app's KeyValueStore/SecretStore —
 * see NOTICE.
 */
package dev.pocketagent.model

import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretSnapshot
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
 * The state and the version it was read at, taken under one lock so a snapshot cannot pair a state with a version
 * minted for another one.
 *
 * [stored] is false only when no state document exists: "the owner deleted every account" saved an empty list and
 * is [stored] = true, which is what tells a migration it must not run (review P0-2).
 */
data class ModelStoreRead(
    val state: ModelSettingsState,
    val version: Long,
    val stored: Boolean,
)

/**
 * One account, the credential its own slot held, and the configuration version, all read at one instant.
 *
 * This is the pair every dispatch is built from; reading the three separately is what let a concurrent A→B edit
 * produce "B's address with A's key" (review P0-1).
 */
data class AccountPair(
    val account: ProviderAccount,
    val key: SecretState,
    val version: Long,
)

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
    /**
     * A refused delete whose record write also failed.
     *
     * Memory is the only remaining pointer after a failed durable write; the next [readLocked] retries it, so a
     * transient prefs failure does not leave ciphertext with nobody naming it (review R6 optional item).
     */
    private val pendingOrphans = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    init {
        // A deletion or generation replacement that the device refused leaves unreferenced ciphertext behind. It is
        // recorded instead of forgotten, and this retry runs on the next store open (review R6 P1-1 / optional).
        sweepOrphans()
    }

    /**
     * Accounts and roles, with a legacy single-provider configuration folded in on first read.
     *
     * **An empty answer is never persisted.** A reader with no legacy configuration — the model page opening first,
     * the settings tool asking for `model.main` — used to write an empty state, which then looked "already migrated"
     * to every later reader and left the owner's working single-provider setup (and a seeded test build's model)
     * unreachable forever. So the legacy fold happens only when a legacy configuration is actually supplied, and
     * nothing is written until there is something to write.
     */
    fun read(legacy: ModelSettings? = null): ModelSettingsState =
        synchronized(STORE_LOCK) { readLocked(legacy) }

    private fun readLocked(legacy: ModelSettings?): ModelSettingsState {
        // A failed orphan-record write is retried on the next read, not only on a new process.
        sweepOrphans()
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
     * The state, its version and whether a state document exists, read at one instant.
     *
     * The version must belong to the state it is paired with: a snapshot that froze version 4's accounts as version
     * 5's fence would drop the wrong responses. Deliberately no legacy fold here — [snapshot] decides that from
     * [stored] and the legacy value, and a read must not be what migrates (review P0-2).
     */
    fun stateRead(): ModelStoreRead = synchronized(STORE_LOCK) {
        val raw = keyValue.get(KEY_STATE)
        val stored = decode(raw)?.let(::repairNames)
        ModelStoreRead(
            state = stored ?: ModelSettingsState(),
            version = versionLocked(),
            stored = stored != null,
        )
    }

    /**
     * Runs [block] with the store's lock held.
     *
     * The controller composes several store operations into one decision (compare the version, then mark a model
     * verified), and an interleaved write in that gap is exactly the race the review found (P1-5). Reentrant, so the
     * store's own [read]/[write] are safe to call inside it.
     */
    inline fun <T> transaction(block: () -> T): T = synchronized(STORE_LOCK) { block() }

    /**
     * The account, its own credential's state and the version, read as one pair.
     *
     * [legacy] is folded in for a first reader exactly as [read] does; a caller that already read with it can omit
     * it because the document exists by then.
     */
    fun pair(accountId: String, legacy: ModelSettings? = null): AccountPair? = synchronized(STORE_LOCK) {
        val state = readLocked(legacy)
        val account = state.account(accountId) ?: return@synchronized null
        AccountPair(account = account, key = keyState(account), version = versionLocked())
    }

    /**
     * The credential a frozen binding may use, or null when its pair no longer describes the stored account.
     *
     * A run freezes an address, a protocol and a **slot generation**; the key is read at the moment of use. Without
     * this check, moving an account A→B (and typing B's key) would leave an already-frozen binding reading B's key
     * for A's address — the credential sent to the host it was not typed for. Same origin (scheme, host, port) is
     * enough for a path edit on the owner's own server, while a protocol change is not. [expectedKeySlot] is the
     * binding's own slot: if the account's committed generation moved, the binding is stale even at the same origin.
     */
    fun credentialFor(
        accountId: String,
        providerId: String,
        baseUrl: String,
        expectedKeySlot: String? = null,
    ): PlannerCredential? = synchronized(STORE_LOCK) {
        val account = readLocked(null).account(accountId) ?: return@synchronized null
        if (expectedKeySlot != null && account.keySlot != expectedKeySlot) return@synchronized null
        if (account.wireId != providerId) return@synchronized null
        if (!Providers.sameOrigin(account.baseUrl, baseUrl)) return@synchronized null
        // needsKey means "a key is normally required", not "any stored key is ignored": a reverse-proxied local
        // server can be protected by one, and the key typed for it must be sent (review P1-5).
        when (val state = keyState(account)) {
            is SecretState.Readable ->
                if (state.value.isNotBlank()) {
                    // A stored key on a public plain-HTTP address must not become a credentialed request, even when
                    // the document predates the save rule (review R6 P1-1). A blank/absent key sends no credential.
                    if (!Providers.isCredentialSafe(account.baseUrl)) null else PlannerCredential(state.value)
                } else if (account.needsKey) null else PlannerCredential("")
            SecretState.Absent -> if (account.needsKey) null else PlannerCredential("")
            // An entry that exists but cannot be read is not a credential to send; callers must ask for the key.
            SecretState.Unreadable -> null
        }
    }

    /**
     * The fold for a caller that may not have thought about legacy at all.
     *
     * Reads through [read] and, when the result is empty and [legacy] would produce one, migrates — the same order
     * the page and the planner must see, whoever asks first.
     */
    fun readOrMigrate(legacy: ModelSettings?): ModelSettingsState = synchronized(STORE_LOCK) {
        val current = readLocked(null)
        // An empty list is only a reason to look at the legacy setting when **this store never took over** — that is,
        // nothing was ever written. "The owner deleted their one account" *saved* an empty list, and that is authority:
        // folding the old configuration back in there would resurrect an account they deleted, for both engines, while
        // the page showed none (the review's P0-2). The legacy file itself is left alone for a downgrade.
        if (current.accounts.isNotEmpty() || legacy == null) return@synchronized current
        if (decode(keyValue.get(KEY_STATE)) != null) return@synchronized current
        readLocked(legacy)
    }

    /**
     * Writes accounts, roles and their next version in **one** transaction; false when the device refused it.
     *
     * A partial write is not a save: the caller must report [ModelSettingsProblem.NotSaved] rather than telling the
     * owner it landed (review P2). `commit(false)` may still have updated the in-memory map, so the previous bytes are
     * put back when the store says it failed.
     */
    fun write(state: ModelSettingsState): Boolean = synchronized(STORE_LOCK) {
        val previousState = keyValue.get(KEY_STATE)
        val previousVersion = keyValue.get(KEY_VERSION)
        val nextVersion = (versionLocked() + 1).toString()
        val wrote = keyValue.putAll(mapOf(KEY_STATE to encode(state), KEY_VERSION to nextVersion))
        if (!wrote) {
            // Both keys or neither: a version without its state (or the reverse) is what a later read must never see.
            runCatching {
                if (previousState == null) keyValue.remove(KEY_STATE) else keyValue.put(KEY_STATE, previousState)
                if (previousVersion == null) keyValue.remove(KEY_VERSION) else keyValue.put(KEY_VERSION, previousVersion)
            }
        }
        wrote
    }

    /**
     * Monotonic configuration version, bumped by every [write].
     *
     * Not a cache key and not a timestamp: two writes in the same millisecond are two versions, which is exactly
     * what a racing fetch needs to tell its result apart from the state it was started for.
     */
    fun version(): Long = synchronized(STORE_LOCK) { versionLocked() }

    private fun versionLocked(): Long = keyValue.get(KEY_VERSION)?.toLongOrNull() ?: 0L

    /**
     * Stores one account and, when [typedKey] is not null, its credential, in one critical section.
     *
     * Adds the account when its id is new and replaces it otherwise. An address that moved to another origin needs a
     * key in the same edit (or no stored key at all): otherwise the old credential would be sent to the new host on
     * the very next request. The refusal is [ModelSettingsProblem.KeyEmpty] because that is the page's existing
     * "a key is required here" line; a distinct code would need a string the page owns, and the behaviour is the same
     * one the old single-provider form enforced.
     *
     * The credential is written **before** the state, and restored when the state write is refused: an interrupted
     * edit leaves the old address with a new key (a failed request) — never the new address with the old key, which
     * would send the old credential to a host it was not typed for.
     */
    fun saveAccount(account: ProviderAccount, typedKey: String?, legacy: ModelSettings? = null): ModelSettingsProblem? =
        synchronized(STORE_LOCK) {
            val current = readLocked(legacy)
            val existing = current.account(account.id)
            val typedCredential = !typedKey.isNullOrBlank()
            val retainsStoredCredential = typedKey == null && existing != null && hasKey(existing)
            // A save that leaves a credential on the account may not point it at a public plain-HTTP host
            // (review risk route A). Clearing the key in the same save is allowed: nothing would be sent.
            if ((typedCredential || retainsStoredCredential) && !Providers.isCredentialSafe(account.baseUrl)) {
                return@synchronized ModelSettingsProblem.BadAddress
            }
            if (existing != null && typedKey == null && hasKey(existing) &&
                !Providers.sameOrigin(existing.baseUrl, account.baseUrl)
            ) {
                return@synchronized ModelSettingsProblem.KeyEmpty
            }
            writeAccountLocked(current, account, typedKey)
        }

    private fun writeAccountLocked(
        current: ModelSettingsState,
        account: ProviderAccount,
        typedKey: String?,
    ): ModelSettingsProblem? {
        val existing = current.account(account.id)
        // Generation 0 is the historical slot every install has. A credential change is written into the **next**
        // generation's slot, and the account's pointer moves in the same putAll as the address: a crash before that
        // commit leaves readers on the old generation's key with the old address (a complete old pair), never the new
        // key with the old address (review P0-1b).
        val stagedSlot: String
        val committed: ProviderAccount
        when {
            existing == null -> {
                stagedSlot = account.keySlot
                committed = account
            }
            typedKey != null -> {
                val generation = existing.credentialGeneration + 1
                stagedSlot = ProviderCatalog.keySlot(account.id, generation)
                committed = account.copy(credentialGeneration = generation)
            }
            else -> {
                stagedSlot = existing.keySlot
                committed = account
            }
        }
        var before: SecretSnapshot? = null
        var staged = false
        if (typedKey != null) {
            val trimmed = typedKey.trim()
            if (trimmed.isNotEmpty()) {
                when (ApiKey.problem(trimmed)) {
                    ApiKey.Problem.Empty -> return ModelSettingsProblem.KeyEmpty
                    ApiKey.Problem.TooLong -> return ModelSettingsProblem.KeyTooLong
                    ApiKey.Problem.BadCharacters -> return ModelSettingsProblem.KeyBadCharacters
                    null -> Unit
                }
            }
            before = secrets.snapshot(stagedSlot)
            // An entry we cannot read right now may come back; replacing or deleting it now would destroy it.
            if (before is SecretSnapshot.Unreadable) return ModelSettingsProblem.KeyNotSaved
            staged = true
            try {
                if (trimmed.isEmpty()) {
                    // A clear still moves to a fresh generation: the old slot must stop being the committed one.
                    if (!secrets.remove(stagedSlot)) return ModelSettingsProblem.KeyNotSaved
                } else {
                    secrets.put(stagedSlot, trimmed)
                }
            } catch (e: SecretStoreException) {
                return ModelSettingsProblem.KeyNotSaved
            }
        }
        val configChanged = existing != null &&
            (existing.baseUrl != committed.baseUrl || existing.flavor != committed.flavor ||
                existing.credentialGeneration != committed.credentialGeneration || typedKey != null)
        val next = if (configChanged) {
            // A model that answered for A's address (or A's key) proves nothing about B: the green mark is part of
            // the configuration pair, so a change that moves either clears it (review P1-5).
            committed.copy(
                configEpoch = existing.configEpoch + 1,
                verifiedModels = emptySet(),
                toolVerifiedModels = emptySet(),
            )
        } else {
            committed
        }
        val accounts = if (existing == null) {
            current.accounts + next
        } else {
            current.accounts.map { if (it.id == next.id) next else it }
        }
        if (!write(current.copy(accounts = accounts))) {
            // The commit did not land, so readers still use the old generation. The staged slot is unreferenced; put
            // its previous bytes back where possible, and a refused rollback is never reported as a saved edit.
            if (staged) secrets.restore(stagedSlot, before)
            return ModelSettingsProblem.NotSaved
        }
        // The pointer moved. The previous generation is unreachable now; deleting it is best-effort — a refused
        // delete leaves an orphan ciphertext that no request can be built from, never a pair the account names.
        // Record it so the next store open retries instead of leaving it forever (review risk route D).
        if (existing != null && existing.keySlot != next.keySlot && !removeSlot(existing.keySlot)) {
            rememberOrphan(existing.keySlot)
        }
        return null
    }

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
    fun setMain(accountId: String, modelId: String): ModelSettingsProblem? = transaction {
        val current = readLocked(null)
        if (current.account(accountId) == null) return@transaction ModelSettingsProblem.UnknownAccount
        if (modelId.isBlank()) return@transaction ModelSettingsProblem.UnknownModel
        val ref = ModelRef(accountId, modelId)
        val roles = current.roles.copy(
            main = ref,
            // An entry equal to main would retry the provider that just failed.
            mainFallbacks = current.roles.mainFallbacks.filter { it != ref },
        )
        if (!write(current.copy(roles = roles))) return@transaction ModelSettingsProblem.NotSaved
        null
    }

    fun setVision(choice: RoleChoice): ModelSettingsProblem? = transaction {
        val current = readLocked(null)
        if (choice is RoleChoice.Model) {
            if (current.account(choice.ref.accountId) == null) return@transaction ModelSettingsProblem.UnknownAccount
            if (choice.ref.modelId.isBlank()) return@transaction ModelSettingsProblem.UnknownModel
        }
        if (!write(current.copy(roles = current.roles.copy(vision = choice)))) {
            return@transaction ModelSettingsProblem.NotSaved
        }
        null
    }

    fun setFallback(slot: Int, ref: ModelRef?): ModelSettingsProblem? = transaction {
        val current = readLocked(null)
        if (ref != null) {
            if (current.account(ref.accountId) == null) return@transaction ModelSettingsProblem.UnknownAccount
            if (ref.modelId.isBlank()) return@transaction ModelSettingsProblem.UnknownModel
        }
        val roles = current.roles.withFallback(slot, ref) ?: return@transaction ModelSettingsProblem.NotSaved
        if (roles == current.roles) return@transaction null
        if (!write(current.copy(roles = roles))) return@transaction ModelSettingsProblem.NotSaved
        null
    }

    /**
     * The daily check switch. Applied to every account, because the settings id has one value.
     *
     * Reads the latest document inside the same transaction: a stale copy written back would undo another save's
     * address or generation (review P0-1b's negative control).
     */
    fun setAutoRefresh(on: Boolean): ModelSettingsProblem? = transaction {
        val current = readLocked(null)
        if (!write(current.copy(accounts = current.accounts.map { it.copy(autoRefreshDaily = on) }))) {
            return@transaction ModelSettingsProblem.NotSaved
        }
        null
    }

    // ---------------------------------------------------------------- keys

    /** This account's key, or null when there is none (a local server) or it cannot be read right now. */
    fun key(account: ProviderAccount): String? = runCatching { secrets.get(account.keySlot) }.getOrNull()

    /** The key's state without reading the secret, so a caller can tell "absent" from "unreadable". */
    fun keyState(account: ProviderAccount): SecretState = runCatching { secrets.state(account.keySlot) }
        .getOrDefault(SecretState.Absent)

    fun hasKey(account: ProviderAccount): Boolean = keyState(account) != SecretState.Absent

    /** Deletes the account's current credential; false when the device refused (review P0-1b). */
    fun forgetKey(account: ProviderAccount): Boolean {
        val removed = removeSlot(account.keySlot)
        if (!removed) rememberOrphan(account.keySlot)
        return removed
    }

    /** True when the slot is empty afterwards: an already-absent entry is not a failed delete. */
    private fun removeSlot(slot: String): Boolean = when (
        // A failed state read is "there may be something", so still try the delete rather than skipping it.
        runCatching { secrets.state(slot) }.getOrDefault(SecretState.Unreadable)
    ) {
        SecretState.Absent -> true
        else -> runCatching { secrets.remove(slot) }.getOrDefault(false)
    }

    /** Slots whose ciphertext outlived the account or generation that named them. */
    private fun orphanSlots(): List<String> {
        val stored = keyValue.get(KEY_ORPHANS).orEmpty().split('\n').filter { it.isNotBlank() }
        return (stored + pendingOrphans).distinct()
    }

    private fun rememberOrphan(slot: String) {
        synchronized(STORE_LOCK) {
            pendingOrphans.add(slot)
            persistOrphans()
        }
    }

    /** Writes the current set; a refused write leaves it in [pendingOrphans] for the next retry. */
    private fun persistOrphans() {
        val slots = orphanSlots()
        if (slots.isEmpty()) {
            pendingOrphans.clear()
            return
        }
        if (keyValue.put(KEY_ORPHANS, slots.joinToString("\n"))) pendingOrphans.clear()
    }

    /** Removes what the device allows; retries the record itself when an earlier write was refused. */
    private fun sweepOrphans() {
        synchronized(STORE_LOCK) {
            val slots = orphanSlots()
            if (slots.isEmpty()) return
            val remaining = slots.filterNot { removeSlot(it) }
            pendingOrphans.retainAll(remaining.toSet())
            if (remaining.isEmpty()) {
                pendingOrphans.clear()
                keyValue.remove(KEY_ORPHANS)
            } else {
                persistOrphans()
            }
        }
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
        // An empty array is a *saved decision* — the owner deleted every account — and must decode as such. Returning
        // null here made the caller re-run the legacy fold, which is exactly how a deleted account came back.

        val roles = RoleChoices.decode(root.optJSONObject("roles"))
            // A role pointing at an account that did not survive decoding would build a client for nothing.
            .keepOnly { ref -> accounts.any { it.id == ref.accountId } }
        return ModelSettingsState(accounts = accounts, roles = roles)
    }

    companion object {
        /**
         * One lock for every store in this process, because [forApp] builds a new store on each call.
         *
         * An instance lock let a reader in one store observe a writer's half-finished pair in another (review
         * P0-1b); the committed credential generation is what covers a process kill, but the in-process layer still
         * needs one lock. A `KeyValueStore` has no file identity to key a finer lock by, so this is the coarsest
         * correct lock — contention only, never a wrong answer.
         */
        @PublishedApi
        internal val STORE_LOCK = Any()

        /** Bumped only when the stored shape changes in a way an older build cannot read. */
        private const val VERSION = 1

        private const val KEY_STATE = "provider_settings_v1"
        private const val KEY_VERSION = "provider_settings_version"

        /** Unreferenced credential slots the device refused to delete; retried on the next store open. */
        private const val KEY_ORPHANS = "provider_settings_orphan_slots"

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
