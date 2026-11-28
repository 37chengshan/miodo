package dev.pocketagent.model

import java.util.concurrent.ConcurrentHashMap

/**
 * Records that a model **actually answered in a real call**, so the page stops calling it untested.
 *
 * Why this exists. [ProviderAccount.verifiedModels] was written only by a "test connection" press, so a run whose
 * planner call returned a plan would still show 还没测过 for the very model that had just written it (found on
 * emulator-5554). Pressing a button to prove something the run has already proven is a lie in the other direction.
 *
 * Two properties matter more than the write itself:
 *
 *  - **it is cheap.** A run makes dozens of calls, and each one reinstalling a state document would be needless write
 *    amplification on the phone. [note] therefore writes at most once per (account, model) per process — the set is in
 *    memory, and a false return means "already known, wrote nothing".
 *  - **it cannot be wrong about *which* model.** The pair comes from the [RoleBinding] the client was built from, not
 *    from a request field or a page form, so a failover to the backup model marks the backup (which is the model that
 *    actually answered) and nothing else.
 *
 * A failure is not evidence, so nothing here is called from a failed turn: a 401 proves the opposite.
 */
class VerifiedModelRecorder(
    private val store: ProviderSettingsStore,
    /** The process-wide set, so two recorders over one store cannot write the same pair twice. */
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    /** Called after a write, so a page that listens to the store can republish. */
    private val onChanged: () -> Unit = {},
) {

    /**
     * Marks [binding]'s (account, model) as verified.
     *
     * @return true only when a write happened, so a caller can tell "newly proven" from "already known" without
     * reading the state back.
     */
    fun note(binding: RoleBinding.Ready): Boolean {
        // An account that is gone has nothing to record: its edit would resurrect a row the owner deleted.
        val key = "${binding.accountId}\u0000${binding.modelId}"
        // The store is the truth, not the in-memory set: a fresh process, a cleared store, a restored backup — any of
        // those can leave a key in the set whose row is gone, and skipping on the set alone would then never write it
        // back. The set only saves the read on the common path.
        if (key in seen) {
            val known = store.read().account(binding.accountId)
            if (known != null && binding.modelId in known.verifiedModels) return false
        }
        var wrote = false
        // One store transaction: the mark is compared and written against the latest document, so a stale copy can
        // never write old addresses or a previous key generation back (review P0-1b), and another account's change
        // does not cancel it (review R2).
        store.transaction {
            val current = store.read()
            val account = current.account(binding.accountId) ?: return@transaction
            // A normal answered request proves only the pair it ran on. When the binding names that pair (the run
            // chain always does), the current account must still be it — a moved origin, a new protocol or a newer
            // credential generation is a different configuration the answer did not test (review R2 P1).
            if (binding.keySlot != null && binding.keySlot != account.keySlot) return@transaction
            if (binding.providerId.isNotEmpty() &&
                (account.wireId != binding.providerId || !Providers.sameOrigin(account.baseUrl, binding.baseUrl))
            ) {
                return@transaction
            }
            if (binding.modelId in account.verifiedModels) return@transaction
            val next = account.copy(verifiedModels = account.verifiedModels + binding.modelId, savedUntested = false)
            wrote = store.write(current.copy(accounts = current.accounts.map { if (it.id == account.id) next else it }))
        }
        if (!wrote) return false
        seen += key
        onChanged()
        return true
    }

    /**
     * The same note for a real call on Mika's path, where the answering model is chosen inside the run.
     *
     * Kept as one method with the same rule rather than a second recorder: two sets would let a model be written twice
     * per process depending on which engine ran.
     */
    fun note(accountId: String, modelId: String): Boolean =
        note(
            RoleBinding.Ready(
                accountId = accountId,
                modelId = modelId,
                keySlot = null,
                providerId = "",
                baseUrl = "",
                vision = null,
                thinkingDepth = null,
            ),
        )

    /** The pairs this process has already written, for a test to assert the write really happened once. */
    internal fun noted(): Set<String> = seen.toSet()
}
