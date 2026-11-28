/*
 * The snapshot's shape is this repo's, but its contract follows the review's P0 section
 * (`loop/reviews/GPT-SMC-PLAN-1.md` §1 P0). It exists because two engines were each resolving "what model do I call"
 * independently: the settings page from one store, Mika's factory from `ModelPair.state`, the old planner from
 * `ProviderListStore`, and `VisionAccess` from a fourth reading. Any two of them could disagree, and the failure mode
 * is invisible — the page shows B and the run keeps calling A.
 */
package dev.pocketagent.model

import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore

/**
 * Why a role has no model, in the four cases a page says something different about.
 *
 * These are not error codes for a failed request: nothing was attempted. They are answers to "what did the owner
 * choose", and each one has its own next step.
 */
enum class RoleUnavailable {
    /** Nothing was ever chosen for this role. */
    NotChosen,

    /** The owner turned the role off. Only the vision role can be off. */
    TurnedOff,

    /** The role names an account that has been deleted. */
    AccountGone,

    /** The account exists and has no address: the owner has not finished setting it up. */
    NoAddress,

    /** The account needs a key and its slot is empty. A local server legitimately has none, so it never lands here. */
    NoKey,

    /** The key entry is there but cannot be decrypted right now; kept, not deleted, and retryable. */
    KeyUnreadable,
}

/** One role's binding, frozen for a run. */
sealed interface RoleBinding {

    /** A model that can be called right now: address and credential slot paired, by account. */
    data class Ready(
        val accountId: String,
        val modelId: String,
        /**
         * [SecretStore] slot the credential is read from, or null for a provider that needs none (a local server).
         *
         * The **slot**, never the key: a snapshot is logged, written into a trace and shown in a report.
         */
        val keySlot: String?,
        /** The provider id the wire format resolves through ([ProviderAccount.wireId]). */
        val providerId: String,
        val baseUrl: String,
        /**
         * Whether this model may be shown a picture, resolved from the owner's declaration or the catalogue.
         *
         * A preset account with `visionDeclared == null` still carries the catalogue's answer; an attachment gate
         * must never read the raw nullable declaration and mistake "not declared" for "cannot see images".
         */
        val vision: Boolean?,
        /** The thinking depth chosen for this role, or null when nothing was chosen yet. */
        val thinkingDepth: ThinkingDepth?,
        /**
         * The account's [ProviderAccount.configEpoch] when this binding was resolved.
         *
         * A verified mark or a credential read that names this binding must still see the same epoch: a key replaced
         * or an address moved after the dispatch proves nothing about the new pair (review P1-5/P0-1a).
         */
        val configEpoch: Long = 0L,
        /**
         * The exact reasoning level chosen for this role, in [ReasoningCatalog.normalize] form (`high`, `none`,
         * `budget:8192`), or null when nothing was chosen and the provider's own default applies.
         *
         * A second field rather than a wider [ThinkingDepth], because the three-way shortcut is one *product* choice
         * (low/medium/high) while a protocol's own level may be a token budget that no enum can hold. The shortcut
         * keeps its meaning; this is what a request actually carries when the owner picked a chip.
         */
        val reasoningLevel: String? = null,
    ) : RoleBinding {
        override fun toString(): String = "$accountId:$modelId"
    }

    /** No model, and the reason the page shows. */
    data class Unavailable(val reason: RoleUnavailable) : RoleBinding {
        override fun toString(): String = "unavailable($reason)"
    }
}

/**
 * One run's model configuration, resolved once and frozen.
 *
 * **Why a snapshot rather than three lookups.** A run makes hundreds of requests across minutes, and every one of
 * them must use the same model as the first: a plan that switches provider halfway because the owner saved a
 * different account is not a feature, it is a bug that looks like the provider misbehaving. The snapshot is also
 * what lets the settings page, the trace and the run agree by construction — they read the same object.
 *
 * **[configVersion] is the fencing token.** It is the store's monotonic version, bumped by any write. A probe or a
 * list fetch started before a change belongs to the old version and must not publish its result over the new state:
 * its answer describes an account that may no longer be configured that way. The version is *not* a cache key — it
 * exists so a late response can be dropped.
 *
 * **[warming] is deliberately first-class.** A run may start while the owner is still typing an address, and the
 * honest answer then is a typed reason, not an empty client built from a default that silently goes somewhere else.
 */
data class ModelRunSnapshot(
    val main: RoleBinding,
    /** The vision role, resolved: a named model, the main model, or the reason it is off. */
    val vision: RoleBinding,
    /** The main model's fallbacks, in the owner's order, at most [RoleChoices.MAX_FALLBACKS]. */
    val fallbacks: List<RoleBinding.Ready> = emptyList(),
    /** The store version this was read at; a response that finishes later reports back which version it belongs to. */
    val configVersion: Long = 0L,
    /** Epoch millis this was resolved, for the trace's "when was this configuration in force". */
    val resolvedAtMs: Long = 0L,
) {
    /** The chain a request actually walks: main first, then the fallbacks. */
    val chain: List<RoleBinding.Ready> get() = listOfNotNull(main as? RoleBinding.Ready) + fallbacks

    /** Whether a plan can be made at all. */
    val ready: Boolean get() = main is RoleBinding.Ready

    /** The one sentence a page shows when the run cannot start, or null when it can. */
    val blockedBy: RoleUnavailable? get() = (main as? RoleBinding.Unavailable)?.reason

    /** True when the vision role names the same account and model as main. */
    val visionIsMain: Boolean
        get() = (main as? RoleBinding.Ready)?.let { m ->
            (vision as? RoleBinding.Ready)?.let { v -> v.accountId == m.accountId && v.modelId == m.modelId }
        } == true

    override fun toString(): String =
        "ModelRunSnapshot(v$configVersion main=$main vision=$vision fallbacks=$fallbacks)"

    /** One binding, by role — the same answer [resolve] gave, so a caller never re-derives it. */
    fun bindingOf(role: ModelRole): RoleBinding = when (role) {
        ModelRole.Main -> main
        ModelRole.Vision -> vision
    }
}

/**
 * Turns a stored configuration into a [ModelRunSnapshot], in one place.
 *
 * This is the **only** reader a run uses. `ModelPair.state`, `ProviderListStore` and `VisionAccess` each used to
 * decide this for themselves, and the review's P0 is precisely that three independent answers can disagree while
 * each looks right.
 *
 * The credential decision is deliberate: a provider the catalogue says needs no key (a local server) is [Ready] with
 * **no slot**, a provider that needs one and has none is [RoleUnavailable.NoKey], and an entry that exists but does
 * not decrypt is [RoleUnavailable.KeyUnreadable] rather than "no key" — the owner's key is still there and will come
 * back.
 */
object ModelRunSnapshotFactory {

    /**
     * The snapshot for [state] at [configVersion].
     *
     * [thinkingDepth] is the role's chosen depth, read from wherever that is stored (SMC-T owns the store; this
     * factory only accepts the answer so the type does not have to change when that lands).
     */
    fun resolve(
        state: ModelSettingsState,
        configVersion: Long,
        secrets: SecretStore,
        mainThinkingDepth: ThinkingDepth? = null,
        visionThinkingDepth: ThinkingDepth? = null,
        nowMs: Long = 0L,
        /**
         * Where each role's chosen reasoning level is read from, asked per ref and role.
         *
         * A lambda rather than three values: a fallback is a list, and the store that answers (SMC-T's
         * [ReasoningStore]) is keyed by exactly (account, model, role), so asking it here keeps this factory from
         * needing to know which role a ref plays.
         */
        reasoningLevel: (ModelRef, ReasoningRole) -> String? = { _, _ -> null },
    ): ModelRunSnapshot = ModelRunSnapshot(
        main = binding(state.roles.main, state, secrets, mainThinkingDepth, reasoningLevel),
        vision = visionBinding(state, secrets, visionThinkingDepth, reasoningLevel),
        fallbacks = state.roles.mainFallbacks.mapNotNull { ref ->
            (binding(ref, state, secrets, mainThinkingDepth, reasoningLevel, ReasoningRole.Fallback) as? RoleBinding.Ready)
        }.take(RoleChoices.MAX_FALLBACKS),
        configVersion = configVersion,
        resolvedAtMs = nowMs,
    )

    /**
     * The snapshot for the **legacy** single-provider setting: one address, one model, one key in [SecretStore.LLM].
     *
     * Built directly rather than through a migrated account, for a reason a test found: a migration copies the chat
     * slot into a per-account slot, so a key the owner *removed* would still be found in the copy the previous
     * migration made — and the planner would keep planning with a credential the page shows as gone. This path reads
     * the one slot the setting has, so "removed" is removed.
     *
     * [settings.invalid] is honoured here too: an unusable stored address is [RoleUnavailable.NoAddress], never a
     * default that would carry this key to another host.
     */
    fun resolveLegacy(
        settings: ModelSettings,
        secret: SecretState,
        configVersion: Long = 0L,
        nowMs: Long = 0L,
        /** Same seam as [resolve]'s: the role's chosen level, read by the pair the binding is reported under. */
        reasoningLevel: (ModelRef, ReasoningRole) -> String? = { _, _ -> null },
    ): ModelRunSnapshot {
        val reason = when {
            settings.invalid -> RoleUnavailable.NoAddress
            settings.baseUrl.isBlank() -> RoleUnavailable.NoAddress
            settings.model.isBlank() -> RoleUnavailable.NotChosen
            secret is SecretState.Unreadable -> RoleUnavailable.KeyUnreadable
            secret is SecretState.Readable && secret.value.isBlank() && ProviderCatalog.needsKey(settings.provider) ->
                RoleUnavailable.NoKey
            secret is SecretState.Absent && ProviderCatalog.needsKey(settings.provider) -> RoleUnavailable.NoKey
            else -> null
        }
        val binding = if (reason != null) {
            RoleBinding.Unavailable(reason)
        } else {
            RoleBinding.Ready(
                accountId = LEGACY_ACCOUNT,
                modelId = settings.model,
                // Same rule as an account: a keyed provider always names its slot; an optional-key provider names
                // it only when a usable key is actually stored.
                keySlot = if (ProviderCatalog.needsKey(settings.provider) ||
                    (secret is SecretState.Readable && secret.value.isNotBlank())
                ) SecretStore.LLM else null,
                providerId = settings.provider,
                baseUrl = settings.baseUrl,
                vision = settings.vision ?: ProviderCatalog.declaresVision(settings.provider),
                thinkingDepth = settings.thinkingDepth,
                // The legacy pair is (LEGACY_ACCOUNT, settings.model): the same key the page writes when the owner has
                // not created an account yet, so a level chosen on the old form still reaches the request.
                reasoningLevel = reasoningLevel(ModelRef(LEGACY_ACCOUNT, settings.model), ReasoningRole.Main),
            )
        }
        return ModelRunSnapshot(
            main = binding,
            vision = RoleBinding.Unavailable(RoleUnavailable.TurnedOff),
            configVersion = configVersion,
            resolvedAtMs = nowMs,
        )
    }

    /** The account id a legacy snapshot is reported under; it is not an account the store knows. */
    const val LEGACY_ACCOUNT = "legacy"

    /** One explicit account/model, for a probe or a test that names its target rather than reading a role. */
    fun bindingOf(
        accountId: String,
        modelId: String,
        state: ModelSettingsState,
        secrets: SecretStore,
        thinkingDepth: ThinkingDepth? = null,
        reasoningLevel: (ModelRef, ReasoningRole) -> String? = { _, _ -> null },
    ): RoleBinding = binding(ModelRef(accountId, modelId), state, secrets, thinkingDepth, reasoningLevel, ReasoningRole.Main)

    private fun binding(
        ref: ModelRef?,
        state: ModelSettingsState,
        secrets: SecretStore,
        thinkingDepth: ThinkingDepth?,
        reasoningLevel: (ModelRef, ReasoningRole) -> String? = { _, _ -> null },
        role: ReasoningRole = ReasoningRole.Main,
    ): RoleBinding {
        if (ref == null) return RoleBinding.Unavailable(RoleUnavailable.NotChosen)
        val account = state.account(ref.accountId) ?: return RoleBinding.Unavailable(RoleUnavailable.AccountGone)
        if (ref.modelId.isBlank()) return RoleBinding.Unavailable(RoleUnavailable.NotChosen)
        if (account.baseUrl.isBlank()) return RoleBinding.Unavailable(RoleUnavailable.NoAddress)
        val slot = runCatching { secrets.state(account.keySlot) }.getOrDefault(SecretState.Absent)
        val storedCredential = slot is SecretState.Readable && slot.value.isNotBlank()
        when (slot) {
            is SecretState.Readable -> if (slot.value.isBlank() && account.needsKey) {
                return RoleBinding.Unavailable(RoleUnavailable.NoKey)
            }
            SecretState.Unreadable -> return RoleBinding.Unavailable(RoleUnavailable.KeyUnreadable)
            SecretState.Absent -> if (account.needsKey) return RoleBinding.Unavailable(RoleUnavailable.NoKey)
        }
        return RoleBinding.Ready(
            accountId = account.id,
            modelId = ref.modelId,
            // A no-key provider carries no slot when it has no secret: "send no credential". If the owner did store
            // one (a protected local proxy), the binding must name it so a request sends it (review P1-5).
            keySlot = if (account.needsKey || storedCredential) account.keySlot else null,
            providerId = account.wireId,
            baseUrl = account.baseUrl,
            vision = account.seesImages,
            thinkingDepth = thinkingDepth,
            configEpoch = account.configEpoch,
            reasoningLevel = reasoningLevel(ref, role),
        )
    }

    private fun visionBinding(
        state: ModelSettingsState,
        secrets: SecretStore,
        thinkingDepth: ThinkingDepth?,
        reasoningLevel: (ModelRef, ReasoningRole) -> String?,
    ): RoleBinding = when (val choice = state.roles.vision) {
        RoleChoice.Off -> RoleBinding.Unavailable(RoleUnavailable.TurnedOff)
        // "Same as main" is the same binding as main, depth included: a role that follows main must not follow a
        // stale copy of it — and its level is asked for as Main, because that is the model it resolves to.
        RoleChoice.SameAsMain -> binding(state.roles.main, state, secrets, null, reasoningLevel, ReasoningRole.Main)
        is RoleChoice.Model ->
            binding(choice.ref, state, secrets, thinkingDepth, reasoningLevel, ReasoningRole.Vision)
    }
}
