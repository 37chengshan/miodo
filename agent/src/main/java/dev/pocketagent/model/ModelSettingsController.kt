/*
 * The controller's shape follows wangzan101/Mika's `settings/ProviderStore.kt` (Apache-2.0, commit
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763): StateFlow properties, a role choice set, a bounded fallback chain and
 * a "test and save" probe that records what answered. Re-typed: no Compose type appears here, and the stores are
 * this app's KeyValueStore/SecretStore — see NOTICE.
 */
package dev.pocketagent.model

import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.llm.probe.TestResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Everything the model settings page shows, in one state.
 *
 * Two properties make this safe to render:
 *
 *  - **it is derived.** Accounts and roles come from the store; the per-account fetch state comes from the
 *    controller's own map. A page never has to merge two sources and get it wrong.
 *  - **a key is never in it.** [ProviderAccount] holds the slot id, not the secret; [keyPresent] is a boolean.
 */
data class ModelSettingsUiState(
    val accounts: List<ProviderAccount> = emptyList(),
    val roles: RoleChoices = RoleChoices(),
    /** Per account, what the last list fetch came to. Missing means "never fetched in this session". */
    val fetches: Map<String, ModelFetch> = emptyMap(),
    /** Per account, whether a key is stored. An unreadable key counts as present: it is the owner's. */
    val keyPresent: Map<String, Boolean> = emptyMap(),
    /** True while any fetch is in flight, so the page can disable the refresh control rather than guess. */
    val busy: Boolean = false,
) {
    fun account(id: String?): ProviderAccount? = accounts.firstOrNull { it.id == id }

    fun fetch(accountId: String): ModelFetch = fetches[accountId] ?: ModelFetch.Idle

    /** The main model's name for the settings page's one summary row, or null when none is chosen. */
    val mainName: String? get() = roles.main?.let { ref ->
        val account = account(ref.accountId)
        if (account == null) null else "${account.name} · ${ref.modelId}"
    }
}

/**
 * The model settings page's whole non-UI half: accounts, roles, the model list, and the key.
 *
 * Deliberately Compose-free: the page subscribes to [state] and calls these methods, and every rule that decides
 * *what* is allowed lives here rather than in a Composable. That is what lets the rules be tested without a device,
 * and what lets a second surface (the agent's own settings tool) reach the same stores by the same rules.
 *
 * Threading: every mutation and read of [ProviderSettingsStore] happens on the controller's own [Mutex], because
 * the page, a background refresh and the settings tool can all arrive at once. The device's stores are not atomic
 * across accounts + roles, and a page must never render "role points at a deleted account".
 */
class ModelSettingsController(
    private val store: ProviderSettingsStore,
    /**
     * The pre-existing single-provider configuration, when the host has one.
     *
     * Passed to every read so the first reader — whichever surface it is — folds it in. Without it an updated app
     * whose model page opens before its first plan would show no accounts at all.
     */
    private val legacy: ModelSettings? = null,
    /** The real provider probe; a test supplies a fake so nothing leaves the JVM. */
    private val probe: ModelProbe = ModelProbe(),
    /** Where "now" comes from, so a test can place a fetch a day in the past. */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** How long a fetched list is considered fresh. The page refreshes on open past this; a day by default. */
    private val staleAfterMs: Long = DAY_MS,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {

    private val _state = MutableStateFlow(load())
    val state: StateFlow<ModelSettingsUiState> = _state.asStateFlow()

    private val lock = Mutex()

    /** In-flight fetches, so a second call for the same account joins the first instead of sending twice. */
    private val inFlight = HashMap<String, MutableStateFlow<ModelFetch>>()

    // ---------------------------------------------------------------- accounts

    /**
     * Adds an account.
     *
     * The catalogue supplies the address and the default model when the caller does not: adding DeepSeek is one tap,
     * and adding a fully custom endpoint is the same call with a name, a protocol and an address.
     */
    suspend fun addAccount(
        providerId: String,
        name: String? = null,
        baseUrl: String? = null,
        flavor: ApiFlavor? = null,
        visionDeclared: Boolean? = null,
        key: String? = null,
        model: String? = null,
    ): Result<ProviderAccount> {
        val entry = ProviderCatalog.byId(providerId) ?: return Result.failure(
            IllegalArgumentException("unknown provider '$providerId'"),
        )
        val address = baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: entry.baseUrl
        if (address.isEmpty()) return Result.failure(IllegalArgumentException("an address is required"))
        if (!Providers.isUsable(address)) return Result.failure(ProviderUrlException("not a usable address"))
        val protocol = flavor ?: entry.protocol
        val target = if (entry.id == ProviderCatalog.custom.id) protocol else entry.protocol
        // A model the caller names explicitly is the owner's own entry (they typed it); the catalogue's default is
        // only a placeholder the form shows, so it must not become a stored model that survives every refresh.
        val typedModel = model?.trim()?.takeIf { it.isNotEmpty() }
        val account = ProviderAccount(
            id = newId(),
            providerId = entry.id,
            name = name?.trim()?.takeIf { it.isNotEmpty() } ?: entry.nameEn,
            flavor = target,
            baseUrl = runCatching { Providers.normalize(Providers.spec(entry.id).copy(flavor = target), address) }
                .getOrDefault(address),
            // The catalogue's default is a *suggestion* the form shows as a placeholder, not a claim that the
            // provider listed it: writing it as a model would mark it as the owner's own typed entry and keep it
            // alive through every refresh. The first fetch fills [models] with what the service actually offers.
            models = typedModel?.let { listOf(CachedModel(it)) },
            typedModels = typedModel?.let { setOf(it) }.orEmpty(),
            visionDeclared = visionDeclared ?: entry.vision.takeIf { entry.id == ProviderCatalog.custom.id },
            sessionHeader = entry.sessionHeader,
            savedUntested = key.isNullOrBlank(),
        )
        var problem: ModelSettingsProblem? = null
        lock.withLock {
            problem = key?.takeIf { it.isNotBlank() }?.let { store.putKey(account, it) }
            if (problem != null) return@withLock
            store.write(store.read(legacy).let { it.copy(accounts = it.accounts + account) })
        }
        if (problem != null) return Result.failure(ModelSettingsRefusal(problem!!))
        refresh()
        // A saved account should not sit on an empty list: fetching here is what makes "add and choose" one gesture
        // rather than three. A keyed provider with no key yet is the exception — the page must ask for the key first,
        // so the fetch reports BadKey without a request rather than a network failure the owner cannot act on.
        fetchModels(account.id)
        return Result.success(account)
    }

    /** Updates the fields a page can edit. A null keeps the stored value; a blank [key] clears it. */
    suspend fun updateAccount(
        accountId: String,
        name: String? = null,
        baseUrl: String? = null,
        flavor: ApiFlavor? = null,
        visionDeclared: Boolean? = null,
        key: String? = null,
        autoRefreshDaily: Boolean? = null,
    ): ModelSettingsProblem? {
        val problem = updateLocked(accountId, name, baseUrl, flavor, visionDeclared, key, autoRefreshDaily)
        if (problem == null) {
            // Outside the lock: [refresh] takes it too, and a non-reentrant mutex would deadlock the page on itself.
            refresh()
            // A changed key or address invalidates the list; the caller asked for a working account, so fetch again.
            if (key != null || baseUrl != null || flavor != null) fetchModels(accountId)
        }
        return problem
    }

    /**
     * The write half of [updateAccount].
     *
     * Deliberately separate: a `Mutex` is not reentrant, so anything that takes the lock again — a refresh, a fetch —
     * must happen after this returns. That is what keeps a single slow provider from wedging the whole page.
     */
    private suspend fun updateLocked(
        accountId: String,
        name: String?,
        baseUrl: String?,
        flavor: ApiFlavor?,
        visionDeclared: Boolean?,
        key: String?,
        autoRefreshDaily: Boolean?,
    ): ModelSettingsProblem? = lock.withLock {
        val current = store.read(legacy)
        val account = current.account(accountId) ?: return ModelSettingsProblem.UnknownAccount
        val nextAddress = baseUrl?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (!Providers.isUsable(it)) return ModelSettingsProblem.BadAddress
            runCatching { Providers.normalize(account.settings(account.models?.firstOrNull()?.id.orEmpty()).spec, it) }
                .getOrElse { return ModelSettingsProblem.BadAddress }
        }
        val updated = account.copy(
            name = name?.trim()?.takeIf { it.isNotEmpty() } ?: account.name,
            baseUrl = nextAddress ?: account.baseUrl,
            flavor = flavor ?: account.flavor,
            visionDeclared = visionDeclared ?: account.visionDeclared,
            autoRefreshDaily = autoRefreshDaily ?: account.autoRefreshDaily,
            // An address or protocol change makes the cached list describe something else.
            models = if (nextAddress != null && nextAddress != account.baseUrl) null else account.models,
            fetchedAtMs = if (nextAddress != null && nextAddress != account.baseUrl) null else account.fetchedAtMs,
        )
        key?.let { if (store.putKey(updated, it) != null) return ModelSettingsProblem.KeyNotSaved }
        store.write(current.let { state -> state.copy(accounts = state.accounts.map { if (it.id == accountId) updated else it }) })
        null
    }

    /**
     * Removes an account and everything that pointed at it.
     *
     * The roles fall back to their defaults rather than keeping a dangling reference, and the encrypted key is
     * deleted with the account: an orphaned secret with no reader is one more thing to leak.
     */
    suspend fun removeAccount(accountId: String): Boolean = removeAccountReporting(accountId).removed

    /**
     * The same deletion, saying what it did to the roles.
     *
     * P0 item 6 asks for this to be explicit rather than implicit: the page has to be able to say "main went back to
     * unset, the vision role was turned off, and a fallback slot is free again", because the owner is about to find a
     * run that no longer has a model. A running task keeps the snapshot it froze — that is the point of freezing one
     * — and ends as a model failure on its next request rather than silently switching provider mid-task.
     */
    suspend fun removeAccountReporting(accountId: String): AccountRemoval {
        val removed = removeAccountLocked(accountId)
        if (removed.removed) refresh()
        return removed
    }

    private suspend fun removeAccountLocked(accountId: String): AccountRemoval = lock.withLock {
        val current = store.read(legacy)
        if (current.account(accountId) == null) return AccountRemoval(removed = false)
        val account = current.account(accountId)!!
        // The encrypted key goes with the account: an orphaned secret with no reader is one more thing to leak.
        store.forgetKey(account)
        val accounts = current.accounts.filterNot { it.id == accountId }
        val roles = current.roles.keepOnly { ref -> ref.accountId != accountId }
        val visionReferenced = when (val choice = current.roles.vision) {
            is RoleChoice.Model -> choice.ref.accountId == accountId
            // "Same as main" only changed when main did.
            RoleChoice.SameAsMain -> current.roles.main?.accountId == accountId
            RoleChoice.Off -> false
        }
        store.write(ModelSettingsState(accounts = accounts, roles = roles))
        AccountRemoval(
            removed = true,
            mainCleared = current.roles.main?.accountId == accountId,
            visionChange = if (visionReferenced) current.roles.vision else null,
            fallbacksFreed = current.roles.mainFallbacks.count { it.accountId == accountId },
        )
    }

    /** Stores or clears an account's key. A blank [key] clears it, which a local server legitimately has. */
    suspend fun setKey(accountId: String, key: String): ModelSettingsProblem? {
        val problem = lock.withLock {
            val account = store.read(legacy).account(accountId) ?: return ModelSettingsProblem.UnknownAccount
            store.putKey(account, key)
        }
        if (problem == null) {
            refresh()
            if (key.isNotBlank()) fetchModels(accountId)
        }
        return problem
    }

    // ---------------------------------------------------------------- models

    /**
     * Fetches the account's model list, keeping everything a failure must not lose.
     *
     * Three properties, and each is a rule someone will try to break:
     *
     *  - **a failed fetch keeps the previous list.** "The provider had a bad minute" must not empty the picker.
     *  - **typed models survive.** The owner typed a model name because the list did not have it.
     *  - **a model a role still uses survives.** Deleting it would silently break that role; it is kept and marked
     *    by [ProviderAccount.missingFromList].
     *
     * Concurrent calls for one account share a single request rather than racing each other.
     */
    suspend fun fetchModels(accountId: String): ModelFetch {
        val account = lock.withLock { store.read(legacy).account(accountId) }
        if (account == null) return ModelFetch.Failed(ProbeFailure.NotFound, 0)
        val flight = synchronized(inFlight) { inFlight[accountId] }
        if (flight != null) return flight.value
        val gate = MutableStateFlow<ModelFetch>(ModelFetch.Idle)
        synchronized(inFlight) { inFlight[accountId] = gate }
        publishFetch(accountId, ModelFetch.Loading)
        val startedAt = store.version()
        val outcome = try {
            fetchOnce(account, startedAt)
        } finally {
            synchronized(inFlight) { inFlight.remove(accountId) }
        }
        publishFetch(accountId, outcome)
        gate.value = outcome
        return outcome
    }

    /**
     * One list request, fenced by [startedAt].
     *
     * A response is only published when the configuration did not move while it was in flight: an answer that names
     * an address, a key or an account that has since been replaced describes a setup that no longer exists, and
     * writing it would show the owner a list for something they deleted. The check is inside the same lock as the
     * write, so nothing can change between "the version still matches" and "the list is stored".
     */
    private suspend fun fetchOnce(account: ProviderAccount, startedAt: Long): ModelFetch {
        // A service the owner runs locally needs no key; anything else needs a readable one before a request is worth
        // sending, and "no key" is the answer the page shows rather than a network failure.
        val key = lock.withLock { store.key(account) }.orEmpty()
        if (account.needsKey && key.isBlank()) return ModelFetch.Failed(ProbeFailure.BadKey, account.models?.size ?: 0)
        val result = try {
            probe.listModelDetails(account.wireId, account.baseUrl, key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ModelFetch.Failed(classify(e), account.models?.size ?: 0)
        }
        return result.fold(
            onSuccess = { listed ->
                val at = clock()
                lock.withLock {
                    if (store.version() != startedAt) return ModelFetch.Failed(ProbeFailure.Stale, 0)
                    val current = store.read(legacy)
                    val latest = current.account(account.id) ?: return ModelFetch.Failed(ProbeFailure.NotFound, 0)
                    // The roles are read at write time, so the merge keeps a model a role still uses instead of
                    // dropping it behind that role's back.
                    val inUse = current.referenced.filter { it.accountId == account.id }.map { it.modelId }.toSet()
                    val next = latest.withModels(listed, at, keep = inUse)
                    store.write(
                        current.copy(accounts = current.accounts.map { if (it.id == account.id) next else it }),
                    )
                }
                refresh()
                ModelFetch.Ok(at, listed.size)
            },
            onFailure = { failure -> ModelFetch.Failed(classify(failure), account.models?.size ?: 0) },
        )
    }

    /**
     * Refreshes every account whose cache is older than [staleAfterMs] and whose owner asked for that.
     *
     * Called when the app starts or the model page opens — deliberately not by a scheduled job: a background ticker
     * would wake the phone and spend the owner's quota at 3 a.m., and a model list that is a day old is not an
     * emergency. [ignoreAutoRefresh] fetches everything, which is what a pull-to-refresh does.
     */
    suspend fun refreshIfStale(ignoreAutoRefresh: Boolean = false): List<ModelFetch> {
        val now = clock()
        val due = lock.withLock {
            store.read(legacy).accounts.filter { account ->
                (ignoreAutoRefresh || account.autoRefreshDaily) &&
                    (account.fetchedAtMs == null || now - account.fetchedAtMs!! >= staleAfterMs)
            }
        }
        return due.map { fetchModels(it.id) }
    }

    /** Adds a model name the owner typed: the list did not have it, or the service lists nothing at all. */
    suspend fun addTypedModel(accountId: String, model: String): ModelSettingsProblem? {
        val name = model.trim()
        if (name.isEmpty()) return ModelSettingsProblem.UnknownModel
        val problem = lock.withLock {
            val current = store.read(legacy)
            val account = current.account(accountId) ?: return ModelSettingsProblem.UnknownAccount
            val listed = account.models.orEmpty()
            val next = account.copy(
                typedModels = account.typedModels + name,
                models = if (listed.any { it.id == name }) listed else listed + CachedModel(name),
            )
            store.write(current.copy(accounts = current.accounts.map { if (it.id == accountId) next else it }))
            null
        }
        if (problem == null) refresh()
        return problem
    }

    /** Forgets a typed model. Refused while a role uses it: that would leave the role pointing at nothing. */
    suspend fun removeTypedModel(accountId: String, model: String): ModelSettingsProblem? {
        val problem = removeTypedModelLocked(accountId, model)
        if (problem == null) refresh()
        return problem
    }

    private suspend fun removeTypedModelLocked(accountId: String, model: String): ModelSettingsProblem? = lock.withLock {
        val current = store.read(legacy)
        val account = current.account(accountId) ?: return ModelSettingsProblem.UnknownAccount
        val ref = ModelRef(accountId, model)
        if (ref in current.referenced) return ModelSettingsProblem.UnknownModel
        val next = account.copy(
            typedModels = account.typedModels - model,
            models = account.models?.filterNot { it.id == model && account.models?.any { listed -> listed.id == model } == true }
                ?.takeIf { it.isNotEmpty() || account.verifiedModels.isNotEmpty() },
        )
        store.write(current.copy(accounts = current.accounts.map { if (it.id == accountId) next else it }))
        null
    }

    /** Records that [model] answered a probe on this account ([ProviderAccount.verifiedModels]). */
    suspend fun markVerified(accountId: String, model: String) {
        lock.withLock {
            val current = store.read(legacy)
            val account = current.account(accountId) ?: return@withLock
            val next = account.copy(verifiedModels = account.verifiedModels + model, savedUntested = false)
            store.write(current.copy(accounts = current.accounts.map { if (it.id == accountId) next else it }))
        }
        refresh()
    }

    /**
     * Asks whether this account's model answers at all, and records what it learned.
     *
     * The result is the probe's own table ([TestResult]), so the page's wording for "wrong key" and "no credit" is
     * the one `ModelPrefs` already uses — not a second vocabulary that could drift.
     */
    suspend fun testConnection(accountId: String, model: String): ModelProbeResult {
        val startedAt = store.version()
        val account = lock.withLock { store.read(legacy).account(accountId) }
            ?: return ModelProbeResult(accountId = accountId, modelId = model, baseUrl = "", result = TestResult.NotFound)
        val key = lock.withLock { store.key(account) }.orEmpty()
        val name = model.trim().ifEmpty { account.knownModels.firstOrNull() ?: "" }
        // Naming what was actually asked is the point: a page that says "connected" while the run uses another model
        // is the failure the review's P0 names.
        fun outcome(result: TestResult) = ModelProbeResult(accountId, name, account.baseUrl, result)
        if (name.isEmpty()) return outcome(TestResult.NotFound)
        if (account.needsKey && key.isBlank()) return outcome(TestResult.BadKey)
        val result = try {
            probe.testConnection(account.wireId, account.baseUrl, name, key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return outcome(TestResult.Unexpected(0))
        }
        // A success is recorded only for the configuration it was measured on; a probe that finished after the owner
        // changed the key proves nothing about the new one.
        if (result is TestResult.Ok && store.version() == startedAt) markVerified(accountId, name)
        return outcome(result)
    }

    // ---------------------------------------------------------------- roles

    /** Sets the main model. Refused unless that account and that model name are real. */
    suspend fun setMainModel(accountId: String, model: String): ModelSettingsProblem? = chooseMain(ModelRef(accountId, model))

    private suspend fun chooseMain(ref: ModelRef): ModelSettingsProblem? {
        val problem = chooseMainLocked(ref)
        if (problem == null) refresh()
        return problem
    }

    private suspend fun chooseMainLocked(ref: ModelRef): ModelSettingsProblem? = lock.withLock {
        val current = store.read(legacy)
        val account = current.account(ref.accountId) ?: return ModelSettingsProblem.UnknownAccount
        if (ref.modelId.isBlank()) return ModelSettingsProblem.UnknownModel
        // A typed name is legitimate even when the list does not know it: the owner may be pointing at a gateway
        // route that lists nothing. What is refused is naming *another* account's type-ahead.
        val known = account.knownModels
        if (known.isNotEmpty() && ref.modelId !in known && !account.needsKey) {
            // A local server lists nothing until it is running; its models are still real. Keep the refusal narrow.
            return ModelSettingsProblem.UnknownModel
        }
        val roles = current.roles.copy(
            main = ref,
            // A chain entry equal to main would retry the provider that just failed.
            mainFallbacks = current.roles.mainFallbacks.filter { it != ref },
            vision = when (val choice = current.roles.vision) {
                RoleChoice.SameAsMain -> RoleChoice.SameAsMain
                else -> choice
            },
        )
        store.write(current.copy(roles = roles))
        null
    }

    /**
     * Sets the vision role. Off and "same as main" are the two cases the page offers first; a named model is the
     * third. Nothing here checks capabilities: the owner's choice is the decision.
     */
    suspend fun setVisionRole(choice: RoleChoice): ModelSettingsProblem? {
        val problem = lock.withLock {
            val current = store.read(legacy)
            if (choice is RoleChoice.Model) {
                val account = current.account(choice.ref.accountId) ?: return ModelSettingsProblem.UnknownAccount
                if (choice.ref.modelId.isBlank()) return ModelSettingsProblem.UnknownModel
                if (account.baseUrl.isBlank()) return ModelSettingsProblem.BadAddress
            }
            store.write(current.copy(roles = current.roles.copy(vision = choice)))
            null
        }
        if (problem == null) refresh()
        return problem
    }

    /**
     * Sets a fallback slot. [slot] is 0 or 1 — [RoleChoices.MAX_FALLBACKS] is the rule, not a copy of it.
     */
    suspend fun setFallback(slot: Int, ref: ModelRef?): ModelSettingsProblem? {
        val problem = lock.withLock {
            val current = store.read(legacy)
            if (ref != null) {
                current.account(ref.accountId) ?: return ModelSettingsProblem.UnknownAccount
                if (ref.modelId.isBlank()) return ModelSettingsProblem.UnknownModel
            }
            val roles = current.roles.withFallback(slot, ref) ?: return ModelSettingsProblem.NotSaved
            if (roles == current.roles) return null
            store.write(current.copy(roles = roles))
            null
        }
        if (problem == null) refresh()
        return problem
    }

    /** The provider a pasted key looks like it belongs to; a suggestion, never a change. */
    fun suggestProvider(key: String?): KeyHints.Hint? = KeyHints.suggest(key)

    /** Every advertised provider, optionally narrowed by a search box. */
    fun catalog(query: String? = null): List<ProviderEntry> = ProviderCatalog.search(query)

    /** Re-reads the stores: the page calls this after any outside write (the agent's settings tool, a restore). */
    suspend fun reload() = refresh()

    companion object {
        /** A day: the "check daily" switch's own period. */
        const val DAY_MS = 24L * 60L * 60L * 1000L

        /**
         * The one controller the app's model page builds.
         *
         * It carries the legacy configuration, so whichever reader happens to run first — this page, the settings tool,
         * a plan — still folds the owner's single-provider setup into account one. A controller built without it
         * would show an empty page to an upgraded owner, and a page save would then persist that emptiness.
         */
        fun forApp(context: android.content.Context): ModelSettingsController = ModelSettingsController(
            store = ProviderSettingsStore.forApp(context),
            legacy = legacyOf(context),
            clock = { System.currentTimeMillis() },
        )

        /** The legacy single-provider setting the store folds in, exactly as the old planner reads it. */
        fun legacyOf(context: android.content.Context): ModelSettings? = runCatching {
            val config = ModelStorage.config(context.applicationContext)
            if (config.hasSaved()) config.read() else null
        }.getOrNull()
    }

    // ---------------------------------------------------------------- internals

    private fun load(): ModelSettingsUiState {
        val stored = store.read(legacy)
        return ModelSettingsUiState(
            accounts = stored.accounts,
            roles = stored.roles,
            keyPresent = stored.accounts.associate { it.id to store.hasKey(it) },
        )
    }

    /** Republishes the state from the stores, keeping the per-account fetch table. */
    private suspend fun refresh() {
        lock.withLock {
            val stored = store.read(legacy)
            val previous = _state.value
            _state.value = ModelSettingsUiState(
                accounts = stored.accounts,
                roles = stored.roles,
                fetches = previous.fetches,
                keyPresent = stored.accounts.associate { it.id to store.hasKey(it) },
                busy = previous.fetches.values.any { it is ModelFetch.Loading },
            )
        }
    }

    private fun publishFetch(accountId: String, fetch: ModelFetch) {
        val previous = _state.value
        val fetches = previous.fetches + (accountId to fetch)
        _state.value = previous.copy(fetches = fetches, busy = fetches.values.any { it is ModelFetch.Loading })
    }

    /** A probe or a fetch failure, in the page's own terms. Never carries a key or a body. */
    private fun classify(error: Throwable): ProbeFailure = when (error) {
        is dev.pocketagent.llm.LlmError.Http -> when (error.code) {
            401, 403 -> ProbeFailure.BadKey
            402 -> ProbeFailure.NoCredit
            404 -> ProbeFailure.NotFound
            429 -> ProbeFailure.RateLimited
            else -> ProbeFailure.Unexpected(error.code)
        }
        is dev.pocketagent.llm.LlmError.Timeout -> ProbeFailure.Timeout
        is dev.pocketagent.llm.LlmError.Tls -> ProbeFailure.Tls
        is dev.pocketagent.llm.LlmError.Malformed -> ProbeFailure.Malformed
        is java.io.InterruptedIOException -> ProbeFailure.Timeout
        is java.net.SocketTimeoutException -> ProbeFailure.Timeout
        is javax.net.ssl.SSLException -> ProbeFailure.Tls
        is java.io.IOException -> ProbeFailure.Network
        else -> ProbeFailure.Unexpected(0)
    }

}

/** What one account deletion changed, in the page's own terms. */
data class AccountRemoval(
    val removed: Boolean,
    /** True when the main role pointed at it; the role went back to unset. */
    val mainCleared: Boolean = false,
    /** The vision role before the deletion, when it referenced the account (a named model or "same as main"). */
    val visionChange: RoleChoice? = null,
    /** How many fallback slots were freed. */
    val fallbacksFreed: Int = 0,
)

/** A refusal as an exception, for the callers that want [Result]. Carries the typed problem, never a value. */
class ModelSettingsRefusal(val problem: ModelSettingsProblem) : Exception(problem.name)
