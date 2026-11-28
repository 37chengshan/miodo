/*
 * The "resolve once, then freeze" shape is P0 of `loop/reviews/GPT-SMC-PLAN-1.md`; the types it returns are
 * [ModelRunSnapshot]'s. What this file adds is the part that needs the app's own stores.
 */
package dev.pocketagent.model

import android.content.Context
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore

/**
 * The one place a run's model configuration is read: accounts, roles and credentials, in one snapshot.
 *
 * Why one reader. `ModelPair.state`, `ProviderListStore`, the model page and `VisionAccess` each used to answer "what
 * model do I call" from their own reading of their own store, and any two of them could disagree while each looked
 * right. The failure is invisible — the page shows account B and the run keeps requesting account A — so the fix is
 * not a check but a type: a run takes a [ModelRunSnapshot] and builds every client from it.
 *
 * A snapshot is frozen when the run starts. A run that switches provider halfway because the owner saved a different
 * account is not a feature; it is a bug that looks like the provider misbehaving.
 */
class ModelSnapshots(
    private val store: ProviderSettingsStore,
    private val secrets: SecretStore,
    /**
     * The legacy single-provider configuration, folded in on the first read — see [ProviderSettingsStore.read].
     *
     * A function, not a value: the planner reads its settings on **every** plan so a saved key or address applies to
     * the next message, and a captured object would keep planning against the one the process started with.
     */
    private val legacy: () -> ModelSettings? = { null },
    private val now: () -> Long = { System.currentTimeMillis() },
    /**
     * The thinking depth chosen for a role, when the depth store exists.
     *
     * A seam rather than a read: the depth store belongs to SMC-T (`ModelConfigStore.thinkingDepth()` today). Reading
     * it here would be a second owner of the same preference, and the page's setting would stop reaching the run.
     */
    private val depthOf: (ModelRole) -> ThinkingDepth? = { null },
    /**
     * The reasoning level chosen for one (account, model, role), read from the store that owns it.
     *
     * The seam exists for the same reason as [depthOf]: the level store belongs to this module's reasoning half
     * ([ReasoningStore]), and a snapshot that invented a level would be a second owner of a preference the page edits.
     * Defaulted to null so an embedder that has no reasoning layer still resolves a snapshot.
     */
    private val reasoningLevelOf: (ModelRef, ReasoningRole) -> String? = { _, _ -> null },
) {

    /**
     * Records a model that answered a real call, so the page stops calling it untested — at most once per (account,
     * model) per process, because a run makes dozens of calls and a store write each would be needless.
     */
    val verified: VerifiedModelRecorder = VerifiedModelRecorder(store, VERIFIED, onChanged = ::republished)

    /**
     * What a page should do when a write happened behind its back.
     *
     * A lambda rather than a store subscription: this module has no UI, so "republish" is the page's business, and a
     * recorder that kept a listener list would be a second event system beside the controller's own StateFlow.
     */
    private var onRepublish: (() -> Unit)? = null

    /** Installs what to call after [verified] writes, for a page that wants to refresh. */
    fun onVerified(onChange: () -> Unit) {
        onRepublish = onChange
    }

    private fun republished() {
        onRepublish?.invoke()
    }

    /**
     * The snapshot for a run starting now.
     *
     * **The legacy setting wins when it is the only configuration.** Resolving it as a migrated account would let a
     * per-account key copy outlive the chat slot the owner actually edits, so a removed key would still plan — which a
     * test caught. With accounts present, those decide; that is what the model page writes.
     */
    fun snapshot(): ModelRunSnapshot {
        val legacyNow = legacy()
        // The state and its version in one instant: a snapshot that froze one state as another version's fence would
        // drop responses that belong to it. In the legacy-only branch the secret is read under the same lock, so the
        // fence and "the old form has a usable key" are one observation too.
        val (read, legacySecret) = store.transaction {
            val stateRead = store.stateRead()
            val secret = if (stateRead.state.accounts.isEmpty() && legacyNow != null && !stateRead.stored) {
                runCatching { secrets.state(SecretStore.LLM) }.getOrDefault(SecretState.Absent)
            } else {
                null
            }
            stateRead to secret
        }
        if (legacySecret != null && legacyNow != null) {
            // The legacy fallback only applies to an install this store never took over. A *saved* empty list means
            // the owner deleted their accounts, and rebuilding one of them here is how both engines kept sending
            // after the page showed none (review P0-2).
            return ModelRunSnapshotFactory.resolveLegacy(
                settings = legacyNow,
                secret = legacySecret,
                configVersion = read.version,
                nowMs = now(),
                // The legacy binding is reported under [ModelRunSnapshotFactory.LEGACY_ACCOUNT] with the model the
                // owner typed, so its level is read under exactly that pair — the same key the page writes when no
                // account exists yet.
                reasoningLevel = reasoningLevelOf,
            )
        }
        val state = if (read.state.accounts.isEmpty() && legacyNow != null) {
            store.readOrMigrate(legacyNow)
        } else {
            read.state
        }
        // A first-ever migration wrote and bumped the version; that new one is the fence for this snapshot.
        val version = if (state === read.state) read.version else store.version()
        return ModelRunSnapshotFactory.resolve(
            state = state,
            configVersion = version,
            secrets = secrets,
            mainThinkingDepth = depthOf(ModelRole.Main),
            visionThinkingDepth = depthOf(ModelRole.Vision),
            nowMs = now(),
            // Both engines read a role's level through this snapshot, so a run cannot be built with a level the page
            // did not write, and a level the page wrote cannot be missed by the wire.
            reasoningLevel = reasoningLevelOf,
        )
    }

    /**
     * The credential a [RoleBinding.Ready] names, or null when it has none **for the configuration it froze**.
     *
     * Read at the moment of use, not from the snapshot: a key is a secret, and a snapshot is logged, written into a
     * trace and shown in a report. The snapshot names the *slot*; this reads it — but only while the account still
     * has the address and protocol the binding was resolved with. A run that froze A must not read the key typed for
     * B, and the store answers that question in one critical section with the write that moves an account (review
     * P0-1).
     */
    fun credentialOf(binding: RoleBinding.Ready): PlannerCredential? {
        if (binding.keySlot == null) return PlannerCredential("")
        if (binding.accountId != ModelRunSnapshotFactory.LEGACY_ACCOUNT) {
            // The binding's own slot generation is part of the identity: if the account's committed generation moved,
            // this binding is stale even at the same origin (review P0-1b).
            return store.credentialFor(binding.accountId, binding.providerId, binding.baseUrl, binding.keySlot)
        }
        // The old single-provider form writes its key and its address under ModelPair.LOCK; taking the same lock
        // means a frozen legacy binding can never be paired with a key typed for a different address.
        return synchronized(ModelPair.LOCK) {
            val now = legacy() ?: return@synchronized null
            if (now.baseUrl != binding.baseUrl || now.provider != binding.providerId) return@synchronized null
            when (val state = runCatching { secrets.state(SecretStore.LLM) }.getOrDefault(SecretState.Absent)) {
                is SecretState.Readable -> state.value.takeIf { it.isNotBlank() }?.let(::PlannerCredential)
                SecretState.Absent, SecretState.Unreadable -> null
            }
        }
    }

    /**
     * The model-list entries cached for [accountId], which is where a thinking ladder's API answer comes from.
     *
     * Read from the store rather than from a snapshot on purpose: a model list is refreshed by the page while a run is
     * not using it, and a ladder that never moved after a refresh would be the same class of bug as a stale role.
     * Empty when the account is gone or was never listed.
     */
    /**
     * The legacy single-provider form, or null when the owner never saved one.
     *
     * Exposed because a level on a fresh install is chosen *before* any account exists, and it is keyed by this form's
     * pair — the same pair [snapshot] reports for the first run.
     */
    fun legacySettings(): ModelSettings? = legacy()

    /** Accounts and roles exactly as stored, without the legacy fold that [snapshot] applies. */
    fun state(): ModelSettingsState = store.read()

    fun listedModels(accountId: String): List<CachedModel> =
        // Deliberately **without** the legacy fold: `read(legacy)` migrates, and a page asking for a model list must
        // not be what decides which account a run is keyed under. A hint is a read; only the snapshot resolves.
        runCatching { store.read().account(accountId)?.models }.getOrNull().orEmpty()

    /**
     * The settings one request to [binding] is made with — address, protocol and the role's chosen reasoning level from
     * the same object.
     *
     * The level comes from `RoleBinding.Ready.reasoningLevel`, which [snapshot] fills from [reasoningLevelOf]. Reading
     * it here is what makes "the level the page wrote reaches the wire" true rather than a promise: every client this
     * repo builds for a role comes from a settings object made by this method.
     */
    fun settingsOf(binding: RoleBinding.Ready, depth: ThinkingDepth? = null): ModelSettings = ModelSettings(
        provider = binding.providerId,
        baseUrl = binding.baseUrl,
        model = binding.modelId,
        thinkingDepth = depth ?: binding.thinkingDepth ?: ThinkingDepth.Deep,
        vision = binding.vision,
        reasoningLevel = binding.reasoningLevel,
    )

    /** A pair a caller that has not moved to the snapshot API can use, with the same pairing guarantee. */
    fun pairOf(binding: RoleBinding.Ready, depth: ThinkingDepth? = null): ModelPair? {
        val credential = credentialOf(binding) ?: return null
        return ModelPair(settingsOf(binding, depth), credential)
    }

    /** The chain a run walks: main first, then the owner's fallbacks, each paired with its own credential slot. */
    fun chain(snapshot: ModelRunSnapshot): List<Pair<RoleBinding.Ready, PlannerCredential>> =
        snapshot.chain.mapNotNull { binding -> credentialOf(binding)?.let { binding to it } }

    companion object {
        /**
         * The process-wide "already written" set, shared by every reader over one store.
         *
         * Per process on purpose: the *state* is what matters and it is persisted, so a restart re-writing one row per
         * (account, model) is harmless — and a persisted set would be a second copy of `verifiedModels` to keep in
         * step.
         */
        private val VERIFIED: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /**
         * The reader for a caller that only has the legacy stores — a planner built by hand, or a host that never
         * wired accounts.
         *
         * Deliberately memory-only: a caller in this position has no accounts to read, so a file for it would let a
         * unit test write into the app's real settings.
         */
        fun fromLegacy(
            config: ModelConfigStore,
            secrets: SecretStore,
            now: () -> Long = { System.currentTimeMillis() },
        ): ModelSnapshots = ModelSnapshots(
            store = ProviderSettingsStore(MemoryOnly(), secrets),
            secrets = secrets,
            legacy = { config.takeIf { it.hasSaved() }?.let { runCatching { it.read() }.getOrNull() } },
            now = now,
        )

        /** A store that is empty at every read: this reader has no accounts, and must not invent a file for them. */
        private class MemoryOnly : dev.pocketagent.secrets.KeyValueStore {
            private val values = HashMap<String, String>()
            override fun get(key: String): String? = values[key]
            override fun put(key: String, value: String): Boolean { values[key] = value; return true }
            override fun putAll(values: Map<String, String>): Boolean { this.values.putAll(values); return true }
            override fun remove(key: String): Boolean { values.remove(key); return true }
            override fun clear(): Boolean { values.clear(); return true }
        }

        /** The app's own reader: the same store, keystore and legacy configuration the model page uses. */
        fun forApp(context: Context): ModelSnapshots {
            val app = context.applicationContext
            val config = runCatching { ModelStorage.config(app) }.getOrNull()
            val secrets = ModelStorage.secrets(app)
            val reasoning = ReasoningStore.forApp(app)
            return ModelSnapshots(
                store = ProviderSettingsStore.forApp(app),
                secrets = secrets,
                legacy = { config?.takeIf { it.hasSaved() }?.let { runCatching { it.read() }.getOrNull() } },
                depthOf = { _ -> runCatching { config?.thinkingDepth() }.getOrNull() },
                // One reader for the whole app: the model page and both engines ask this store, through this lambda.
                reasoningLevelOf = { ref, role -> reasoning.level(ref, role) },
            )
        }
    }
}
