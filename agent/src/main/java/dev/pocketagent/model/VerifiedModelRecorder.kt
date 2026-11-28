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
        var wrote = false
        // One critical section for the identity comparison and the merge (review P1-5): a key replaced between them
        // must not receive a mark measured against the previous pair.
        store.transaction {
            val current = store.read()
            val account = current.account(binding.accountId) ?: return@transaction
            // Identity is the triple the request was dispatched with: origin, wire format and epoch.
            if (account.configEpoch != binding.configEpoch) return@transaction
            if (account.wireId != binding.providerId) return@transaction
            if (!Providers.sameOrigin(account.baseUrl, binding.baseUrl)) return@transaction
            if (binding.modelId in account.verifiedModels) return@transaction
            val next = account.copy(
                verifiedModels = account.verifiedModels + binding.modelId,
                savedUntested = false,
            )
            wrote = store.write(current.copy(accounts = current.accounts.map { if (it.id == account.id) next else it }))
        }
        if (wrote) onChanged()
        return wrote
    }
}
