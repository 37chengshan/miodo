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
 *  - **a text answer is not a tool proof.** [note] writes [ProviderAccount.verifiedModels] only, so a run's prose can
 *    never claim the stronger one. [noteTools] is the same proof at the level a real tool call carries: a model that
 *    emitted a tool call and had it answered has done what the tool probe tests (11-29 walk: a real run used tool
 *    calls, and the model page still said 工具调用未测, because only the probe could write the stronger mark).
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
    fun note(binding: RoleBinding.Ready): Boolean = record(binding, tools = false)

    /**
     * Marks [binding]'s (account, model) as having **really called a tool**, which is the proof the model page's
     * stronger status waits for.
     *
     * Same rules as [note]: the stored configuration must still be the one the call ran on, and the write is a no-op
     * once the pair already carries the mark. A tool call is not prose — the loop only reports one when the provider
     * returned it and the run dispatched it — so this is allowed to write [ProviderAccount.toolVerifiedModels] where
     * [note] is not.
     */
    fun noteTools(binding: RoleBinding.Ready): Boolean = record(binding, tools = true)

    private fun record(binding: RoleBinding.Ready, tools: Boolean): Boolean {
        // The legacy form is not an account row: there is nothing a page can render as verified, and writing a
        // synthetic "legacy" row would resurrect one the owner never created.
        if (binding.accountId == ModelRunSnapshotFactory.LEGACY_ACCOUNT) return false
        val key = "${binding.accountId}\u0000${binding.modelId}"
        // The store is the truth, not the in-memory set: a fresh process, a cleared store or a restored backup can
        // leave a key here whose row is gone, and skipping on the set alone would then never write it back.
        if (key in seen) {
            val known = store.read().account(binding.accountId)
            if (known != null && binding.modelId in known.verifiedModels &&
                (!tools || binding.modelId in known.toolVerifiedModels)
            ) {
                return false
            }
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
            // The weaker mark alone is not "done" for a tool proof: a pair verified by prose still has to record the
            // tool call that followed it, or the page keeps saying 工具调用未测 forever.
            if (binding.modelId in account.verifiedModels && (!tools || binding.modelId in account.toolVerifiedModels)) {
                return@transaction
            }
            val next = account.copy(
                verifiedModels = account.verifiedModels + binding.modelId,
                // Prose writes only the connection mark; a real tool call is the stronger proof the page asks for.
                toolVerifiedModels = if (tools) account.toolVerifiedModels + binding.modelId else account.toolVerifiedModels,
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
