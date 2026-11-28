/*
 * One rule for where a reasoning level lives.
 *
 * Before this file two readers keyed the level by the *legacy* single-provider configuration
 * (`ModelRef(settings.provider, settings.model)` — `AppSettingsPort.reasoningRef()` and
 * `EngineSession.reasoningLevelInForce()`) while every run's model comes from [ModelRunSnapshot] as
 * `ModelRef(accountId, modelId)`, per role. The page wrote under one key and the request read another, so the chosen
 * level silently never reached the wire — and the failure is invisible: the chip looks selected and the request carries
 * nothing.
 *
 * The rule, and the only one: **a level is keyed by the snapshot's [ModelRef] plus a [ReasoningRole]** — written by the
 * page and by the `settings` sentence, and read when the request for that role is built, by both engines and by every
 * entry of the failover chain.
 *
 * The snapshot types are SMC-M's ([ModelRunSnapshot], [ModelSnapshots]); this file contributes the reasoning half: the
 * entry point the UI binds to, and the lambda [ModelRunSnapshotFactory] already accepts.
 */
package dev.pocketagent.model

import android.content.Context
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PrefsKeyValueStore

/**
 * The reasoning setting for one (account, model) pair, seen per role.
 *
 * This is the object a settings page holds: it answers the detectable ladder and the chosen level for the *same* ref
 * the run will use, so a page and a request cannot key one level two ways.
 *
 * [accountId] is SMC-M's account id, not a provider id — two accounts of one vendor are two accounts, and each may run
 * a different model with a different level.
 */
class ReasoningForModel(
    private val store: ReasoningStore,
    val ref: ModelRef,
    /**
     * The provider id whose wire format this model speaks (from [RoleBinding.Ready.providerId]), and the model's own
     * id. Kept apart from [ref] because a level is validated against the *protocol* the provider speaks, which a store
     * key does not know.
     */
    val providerId: String,
    /** The provider's cached model list entries, so detection can use what the list disclosed. */
    private val listed: List<CachedModel> = emptyList(),
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    /** What this model disclosed about thinking, from the cached list entry, or null when the list said nothing. */
    fun hints(): ReasoningHints? = ReasoningHints.of(listed.firstOrNull { it.id == ref.modelId })

    /**
     * The levels this model should offer, and where that answer came from.
     *
     * [role] picks a level's *owner*, not a ladder: a fallback and the main model may be the same account and model,
     * in which case they share one ladder — the owner typed it for the model, not for a slot in the chain.
     */
    fun options(role: ReasoningRole = ReasoningRole.Main): ReasoningOptions =
        ReasoningCatalog.detect(
            provider = providerId,
            model = ref.modelId,
            hints = hints(),
            manual = store.custom(ref),
            now = now(),
        )

    /** The level chosen for [role], or null when the provider's own default applies (no field is sent). */
    fun level(role: ReasoningRole = ReasoningRole.Main): String? = store.level(ref, role)

    /** Every role's chosen level for this model, with only the roles that have one. */
    fun levels(): Map<ReasoningRole, String> = store.levels(ref)

    /** Stores [wire] for [role] with the provider's own validation; null or blank is "restore the provider default". */
    fun writeLevel(role: ReasoningRole, wire: String?): ReasoningStore.LevelWrite =
        store.writeLevel(
            ref = ref,
            role = role,
            wire = wire,
            provider = providerId,
            model = ref.modelId,
            hints = hints(),
        )

    /** The owner's own ladder for this model, or null when they never typed one. */
    fun custom(): List<String>? = store.custom(ref)

    /**
     * Stores the owner's own ladder, replacing auto-detection; an empty list is "restore auto".
     *
     * Validated first ([ReasoningLadder.validate]), with the same range the page shows: a budget outside what this
     * model documents is refused rather than stored.
     */
    fun setCustom(levels: List<String>): ReasoningLadder.Checked {
        val checked = ReasoningLadder.validate(providerId, ref.modelId, levels, hints())
        if (checked is ReasoningLadder.Checked.Ok) {
            val canonical = ReasoningCatalog.canonicalLevels(
                checked.levels,
                ReasoningProtocol.of(Providers.spec(providerId).flavor),
            )
            if (!store.setCustom(ref, canonical)) {
                return ReasoningLadder.Checked.Refused(ReasoningProblem.UnknownLevel)
            }
            // P2: the ladder is what the page lets the owner choose. A level removed from it (or an owner's ladder
            // restored to auto-detection) must not stay stored for a role, or the page shows no selected chip while
            // the request still carries the old value — the exact silent disagreement this feature exists to prevent.
            pruneLevelsOffLadder()
        }
        return checked
    }

    /** Forgets the owner's ladder for this model, so the next [options] answers from detection. */
    fun clearCustom(): Boolean {
        val cleared = store.setCustom(ref, emptyList())
        // "Restore auto" changes the ladder too: the detected list may not contain the role's stored level, and a
        // level that is no longer offered must be cleared rather than silently continue to be sent.
        if (cleared) pruneLevelsOffLadder()
        return cleared
    }

    /** Clears every role's chosen level that the ladder [options] now answers does not offer. */
    private fun pruneLevelsOffLadder() {
        val offered = options().levels.toSet()
        for (role in ReasoningRole.entries) {
            val chosen = store.level(ref, role) ?: continue
            if (chosen !in offered) store.setLevel(ref, role, null)
        }
    }

    /** Forgets every role's level for this model (a page's "use the provider default everywhere"). */
    fun clearLevels(): Boolean = store.forgetLevels(ref)

    /**
     * The level [role]'s request carries, as the wire value, or null when nothing is chosen.
     *
     * The one translation a client may use: a level the protocol cannot carry is not sent, rather than sent and
     * rejected. [ReasoningWire.wireFor] is the same table the clients call, so a page's chip and a request agree.
     */
    fun wireFor(role: ReasoningRole = ReasoningRole.Main): String? =
        ReasoningWire.wireFor(Providers.spec(providerId).flavor, level(role))
}

/**
 * The store plus the snapshot: one place that answers "which model is in which role, and what level does it carry".
 *
 * This is what the model page binds to. Both halves come from the same snapshot, so a page that draws the main model's
 * chips and a run that builds the main model's request are looking at one account, one model and one level.
 */
class ReasoningSettings(
    val store: ReasoningStore,
    private val snapshots: ModelSnapshots,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    /** The model a role resolves to right now, or null when the role has none (no account, turned off, keyless). */
    fun binding(role: ReasoningRole): RoleBinding.Ready? = when (role) {
        ReasoningRole.Main -> snapshots.snapshot().main
        ReasoningRole.Vision -> snapshots.snapshot().vision
        // A fallback is a slot in an ordered chain, not a role of its own: the page addresses slot 0/1, and the
        // reasoning role a fallback's level is stored under is [ReasoningRole.Fallback] for every slot — a model that
        // appears twice in the chain is one model with one level, which is what the owner would expect to edit once.
        ReasoningRole.Fallback -> snapshots.snapshot().fallbacks.firstOrNull()
    } as? RoleBinding.Ready

    /** Every fallback currently configured, in the owner's order. */
    fun fallbacks(): List<RoleBinding.Ready> = snapshots.snapshot().fallbacks

    /** The reasoning setting for the model [role] resolves to, or null when the role has none. */
    fun forRole(role: ReasoningRole): ReasoningForModel? = identity(role)

    /**
     * P2: the identity for **one fallback slot**, so two slots naming different models are edited separately.
     *
     * [forRole] answers slot zero for the fallback role, which is right for a run that failed over to the first entry
     * but wrong for a page drawing two rows: without this, pressing a chip on slot 1 wrote slot 0's model. Keying is
     * still `(account, model)` per role, so two slots naming the *same* model deliberately share one level — a model
     * has one fallback level, not one per list position.
     */
    fun forFallback(slot: Int): ReasoningForModel? {
        fallbacks().getOrNull(slot)?.let { return of(it) }
        // The owner's chosen ref survives a missing key or a deleted-but-still-named account, exactly as [identity]
        // does for a role: a preference about a model outlives this minute's callability.
        val chosen = state().roles.mainFallbacks.getOrNull(slot) ?: return null
        return ofChosen(chosen)
    }

    /**
     * The pair a role resolves to, **whether or not it is callable right now**.
     *
     * A level is a preference about a model, not a claim that its key decrypts this minute: an owner who filled the form
     * while the key slot was unreadable must not lose the chip they picked, and the page must still show the row. The
     * role's future request reads the same pair, so nothing is re-entered.
     *
     * Resolution order is the snapshot's own, minus the credential: a callable binding's pair, else the ref the owner
     * *chose* for the role, else the legacy single-provider pair the first run would use (an install with no account
     * yet). Null only when nothing names a model at all.
     */
    fun identity(role: ReasoningRole): ReasoningForModel? {
        val bound = binding(role)
        if (bound != null) return of(ModelRef(bound.accountId, bound.modelId), bound.providerId)
        val chosen = chosenRef(role)
        if (chosen != null) return ofChosen(chosen)
        return legacyIdentity()
    }

    /** [identity]'s second step: a ref the owner picked, with the account's provider id when the account still exists. */
    private fun ofChosen(ref: ModelRef): ReasoningForModel {
        val account = runCatching { state().account(ref.accountId) }.getOrNull()
        // A level outlives its account being deleted, for the same reason a role does: the pair is what the owner chose.
        // The protocol is the account's **wire** id, not its catalogue id: a custom Anthropic/Gemini account would
        // otherwise be read as OpenAI, and its level would be mapped into the wrong request field (review P1-4).
        val providerId = account?.wireId ?: Providers.spec(ref.accountId).id
        return of(ref, providerId)
    }

    /**
     * [identity]'s third step: the pair a fresh install's first run would use.
     *
     * Read from the same legacy fold the planner reads ([ModelSnapshots.snapshot] with no accounts), **without** the
     * credential check — a level is chosen before a key is pasted, and the page shows the row while prompting for one.
     * The provider comes from the legacy form itself, so the protocol validation is the one that form will send with.
     */
    private fun legacyIdentity(): ReasoningForModel {
        // A *brand-new* install has saved nothing, and the first run still has a model: the planner's own default
        // (`ModelSettings.default()`), which is the pair a first request is sent with. A page that rendered no chips at
        // all until the owner saved a form would be a page with nothing to press on a new phone.
        val legacy = runCatching { snapshots.legacySettings() }.getOrNull() ?: ModelSettings.default()
        val provider = Providers.spec(legacy.provider).id
        val model = legacy.model.takeIf { it.isNotBlank() } ?: Providers.spec(provider).defaultModel
        return of(ModelRef(ModelRunSnapshotFactory.LEGACY_ACCOUNT, model), provider)
    }

    /** Accounts and roles as they are stored, without the legacy fold: a read that must not change what a run uses. */
    fun state(): ModelSettingsState = runCatching { snapshots.state() }.getOrElse { ModelSettingsState() }

    /** The ref the owner chose for [role], before any credential or address is considered. */
    private fun chosenRef(role: ReasoningRole): ModelRef? = when (role) {
        ReasoningRole.Main -> state().roles.main
        ReasoningRole.Vision -> when (val choice = state().roles.vision) {
            RoleChoice.Off -> null
            RoleChoice.SameAsMain -> state().roles.main
            is RoleChoice.Model -> choice.ref
        }
        ReasoningRole.Fallback -> state().roles.mainFallbacks.firstOrNull()
    }

    /** The reasoning setting for one explicit account/model (a row the page is drawing before a role is chosen). */
    fun of(binding: RoleBinding.Ready?): ReasoningForModel? =
        binding?.let { of(ModelRef(it.accountId, it.modelId), it.providerId) }

    /** [of] for one pair, with the provider id the wire format resolves through. */
    fun of(ref: ModelRef, providerId: String): ReasoningForModel =
        ReasoningForModel(store, ref, providerId, listed = listedFor(ref.accountId), now = now)

    /** The model-list entries cached for [accountId], which is where a ladder's API answer comes from. */
    fun listedFor(accountId: String): List<CachedModel> =
        runCatching { snapshots.listedModels(accountId) }.getOrDefault(emptyList())

    /**
     * The lambda [ModelRunSnapshotFactory] takes: every role's level, read by the ref the factory resolved.
     *
     * The one seam both engines get their level through, so a run cannot be built with a level the page did not write
     * — and the page cannot write a level no run reads.
     */
    fun levelOf(): (ModelRef, ReasoningRole) -> String? = { ref, role -> store.level(ref, role) }

    companion object {
        /** The app's own reader: one prefs file, one snapshot source, no second copy of either. */
        fun forApp(context: Context): ReasoningSettings {
            val app = context.applicationContext
            return ReasoningSettings(
                store = ReasoningStore.forApp(app),
                snapshots = ModelSnapshots.forApp(app),
            )
        }

        /** A reader over explicit stores, for a test that must not touch the app's files. */
        fun of(store: ReasoningStore, snapshots: ModelSnapshots): ReasoningSettings =
            ReasoningSettings(store, snapshots)
    }
}
