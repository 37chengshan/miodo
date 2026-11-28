/*
 * The list shape is this repo's (`ProviderList`); the "derive it from the accounts and roles the settings page writes"
 * part is the wiring M4 asks for. Nothing here re-states [Failover]'s rule.
 */
package dev.pocketagent.model

/**
 * M4: the bridge that makes the **old** engine read the same accounts and roles the page writes.
 *
 * Before this, there were two independent configurations: the page wrote `ModelConfigStore` (one provider, one model,
 * one key in the global slot) and `ProviderListStore` had no writer at all, so the planner's failover chain could
 * only ever be filled by hand. A run could therefore switch nothing, and the page could show an account the planner
 * never read.
 *
 * Three properties:
 *
 *  - **one source.** [list] is derived from [ModelSettingsState], so the chain a run walks and the chain the page
 *    draws cannot disagree.
 *  - **main first.** The role itself is entry one — that is what "the main model" means — and the fallbacks follow in
 *    the owner's order.
 *  - **keys are not copied.** A derived profile names the account's own slot ([ProviderProfile.keyId] =
 *    `llm.profile.<account>`), which is where the page already put the secret. Copying it into a second slot would be
 *    a second copy of a credential.
 */
object ProviderListBridge {

    /**
     * The legacy-shaped list for [state].
     *
     * A role that resolves to nothing contributes nothing: a profile with no address would make the planner build a
     * client for a provider that cannot answer, which reads as an outage instead of as "not configured".
     */
    fun list(state: ModelSettingsState): ProviderList {
        val main = state.main
        val entries = buildList {
            main?.let { add(profileOf(it, ChainRole.Main)) }
            // **The independent vision role is not a text fallback.** It answers pictures through its own credential
            // and its own budget; putting it in the text chain meant a main 429 spent a chat request on the vision
            // account (and marked it "verified" for text on the strength of one success).
            //
            // There is no arm for `state.vision` here on purpose: a vision model that is also wanted for text is the
            // owner's to name as a fallback, which is a different decision with its own slot.
            state.fallbacks.forEachIndexed { slot, resolved -> add(profileOf(resolved, ChainRole.Fallback(slot))) }
        }.distinctBy { it.id }
        return ProviderList(entries)
    }

    /** Which slot of the text chain an entry is, so [profileOf] can label it and the planner can pick its level. */
    sealed interface ChainRole {
        data object Main : ChainRole
        data class Fallback(val slot: Int) : ChainRole
    }

    private fun profileOf(resolved: ResolvedModel, role: ChainRole): ProviderProfile {
        val account = resolved.account
        return ProviderProfile(
            // The old engine keys a profile by id and reads its key from the derived slot, so the id must encode the
            // account *and* the model: one account can be in the chain twice with two different models.
            id = "${account.id}:${resolved.modelId}",
            name = account.name,
            flavor = account.flavor,
            baseUrl = account.baseUrl,
            model = resolved.modelId,
            vision = account.seesImages,
            // Carried so the planner does not have to re-derive "which level does this entry carry" from an id string,
            // and so entry one is not labelled a fallback (which is the bug: a normal run dropped the main level).
            role = role,
        )
    }
}

/**
 * The reverse direction, for a caller that has already resolved a role: the account and model a profile names.
 *
 * A derived id is `accountId:modelId`; an id written by hand need not be, and that is why this returns a pair rather
 * than a profile.
 */
fun ProviderProfile.resolvedId(): Pair<String, String>? {
    val at = id.indexOf(':')
    if (at <= 0 || at == id.length - 1) return null
    return id.substring(0, at) to id.substring(at + 1)
}
