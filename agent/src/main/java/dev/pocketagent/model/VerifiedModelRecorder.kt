package dev.pocketagent.model

/**
 * Records that a model **actually answered in a real call**, so the page stops calling it untested.
 *
 * Why this exists. [ProviderAccount.verifiedModels] was written only by a "test connection" press, so a run whose
 * planner call returned a plan would still show 还没测过 for the very model that had just written it (found on
 * emulator-5554). Pressing a button to prove something the run has already proven is a lie in the other direction.
 *
 * What the mark means, after the round-2 review:
 *
 *  - **it belongs to the configuration that was dispatched**, not to the account id alone. The binding carries the
 *    address, wire id and [ProviderAccount.configEpoch] it was frozen with; a key replaced or an address moved after
 *    the call proves nothing about the new pair, so the write is refused unless the stored account still matches on
 *    all three.
 *  - **compare and merge are one transaction.** The check and the write take the store's own lock, so a save between
 *    them cannot land the green mark on a configuration nothing measured (review P1-5).
 *  - **a text answer is not a tool proof.** This recorder writes [ProviderAccount.verifiedModels] only. The tool
 *    probe writes [ProviderAccount.toolVerifiedModels]; a run's prose can never claim the stronger one.
 *  - **it is cheap.** Nothing is written when the model is already verified; a run makes dozens of calls.
 *
 * A failure is not evidence, so nothing here is called from a failed turn: a 401 proves the opposite.
 */
class VerifiedModelRecorder(
    private val store: ProviderSettingsStore,
    /** The process-wide set, so two recorders over one store cannot write the same pair twice. */
    private val seen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
    /** Called after a write, so a page that listens to the store can republish. */
    private val onChanged: () -> Unit = {},
) {

    /**
     * Marks [binding]'s (account, model) as having answered, if the stored configuration is still the one the
     * binding was frozen from.
     *
     * @return true only when a write happened, so a caller can tell "newly proven" from "already known" or
     * "the configuration moved".
     */
    fun note(binding: RoleBinding.Ready): Boolean {
        // The legacy form is not an account row: there is nothing a page can render as verified, and writing a
        // synthetic "legacy" row would resurrect one the owner never created.
        if (binding.accountId == ModelRunSnapshotFactory.LEGACY_ACCOUNT) return false
        val key = "${binding.accountId}\u0000${binding.modelId}"
        // The store is the truth, not the in-memory set: a fresh process, a cleared store or a restored backup can
        // leave a key here whose row is gone, and skipping on the set alone would then never write it back.
        if (key in seen) {
            val known = store.read().account(binding.accountId)
            if (known != null && binding.modelId in known.verifiedModels) return false
        }
        var wrote = false
        // One store transaction: the comparison and the merge run under the store's own lock, so a save between them
        // cannot land the mark on a configuration nothing measured (review P1-5 / P0-1b).
        store.transaction {
            val current = store.read()
            val account = current.account(binding.accountId) ?: return@transaction
            // A normal answered request proves only the pair it ran on. The binding names its slot generation, its
            // wire format and its epoch; a moved address, a new protocol or a newer credential generation is a
            // different configuration the answer did not test (review R2 P1).
            if (binding.keySlot != null && binding.keySlot != account.keySlot) return@transaction
            if (account.configEpoch != binding.configEpoch) return@transaction
            if (binding.providerId.isNotEmpty() &&
                (account.wireId != binding.providerId || !Providers.sameOrigin(account.baseUrl, binding.baseUrl))
            ) {
                return@transaction
            }
            if (binding.modelId in account.verifiedModels) return@transaction
            val next = account.copy(
                verifiedModels = account.verifiedModels + binding.modelId,
                // Only the tool probe writes the stronger claim; a run's prose never does.
                savedUntested = false,
            )
            wrote = store.write(current.copy(accounts = current.accounts.map { if (it.id == account.id) next else it }))
        }
        if (!wrote) return false
        seen += key
        onChanged()
        return true
    }

    /** The pairs this process has already written, for a test to assert the write really happened once. */
    internal fun noted(): Set<String> = seen.toSet()
}
