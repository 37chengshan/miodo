package dev.pocketagent.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * What an account is called, derived from what it actually is rather than from which picker entry created it.
 *
 * Two problems, one rule:
 *
 *  - **migration.** A legacy setting stores the provider id the owner picked — `custom` when they pasted their own
 *    endpoint — and the catalogue's name for that id is the generic English "Custom". A phone whose pasted endpoint was
 *    Open Design's was migrating as an account called "Custom" at `amr-link.open-design.ai`, which names nothing and
 *    reads like a catalogue bug (found on emulator-5554).
 *  - **upgrades already on disk.** The migration runs once, so a value-only fix would leave every upgraded phone
 *    showing the old name. [repair] fixes those on read, narrowly.
 *
 * The order is deliberate: the catalogue entry whose **address** this is, then the host, then whatever the owner's
 * setting named. A name is never empty, because an empty row is worse than a vague one.
 */
object AccountNaming {

    /**
     * The name a migrated account starts with.
     *
     * [entry] is the catalogue entry its provider id names — which for a pasted endpoint is the escape hatch, whose own
     * name is the generic one — and [baseUrl] is the address that says what the endpoint really is.
     */
    fun forLegacy(entry: ProviderEntry?, baseUrl: String, providerId: String): String {
        // A catalogue provider whose own name is specific keeps it: DeepSeek is DeepSeek whatever its address.
        val named = entry?.takeIf { it.category != ProviderCategory.Custom }
        if (named != null) return named.nameEn
        return catalogueNameFor(baseUrl) ?: hostName(baseUrl) ?: entry?.nameEn ?: providerId
    }

    /**
     * The same account after a read, when an earlier build named it from the catalogue alone.
     *
     * Only the exact catalogue-generic name is replaced, and only for a **custom** endpoint: anything else is either a
     * name the owner typed or a provider that names itself. Returns the argument itself when nothing changes, so a
     * caller can tell "repaired" from "already right" without comparing every field.
     */
    fun repair(account: ProviderAccount): ProviderAccount {
        if (account.providerId != ProviderCatalog.custom.id) return account
        if (account.name != ProviderCatalog.custom.nameEn) return account
        val better = catalogueNameFor(account.baseUrl) ?: hostName(account.baseUrl) ?: return account
        return account.copy(name = better)
    }

    /** The catalogue entry whose **address** this is, whatever id the owner used to reach it. */
    private fun catalogueNameFor(baseUrl: String): String? {
        val url = baseUrl.trim().trimEnd('/')
        if (url.isEmpty()) return null
        // Exact address first (the same string a preset ships), then the same host with a different path, which is
        // how a pasted `/v1` or `/api/paas/v4` tail still resolves to the provider it belongs to.
        val exact = ProviderCatalog.forBaseUrl(url)
        val entry = exact ?: ProviderCatalog.forHost(url)
        return entry?.takeIf { it.category != ProviderCategory.Custom }?.nameEn
    }

    /** The address' own host, which is at least a fact; null when the text is not an address at all. */
    private fun hostName(baseUrl: String): String? {
        val url = baseUrl.trim()
        if (url.isEmpty()) return null
        return runCatching {
            val withScheme = if (url.contains("://")) url else "https://$url"
            withScheme.toHttpUrlOrNull()?.host?.removePrefix("www.")?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
}
