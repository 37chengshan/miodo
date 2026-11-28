/*
 * The preset table that used to live in this file is now [ProviderCatalog]: two tables were how the settings page came
 * to offer seven providers while the agent knew eleven. The profile and list shapes stay here because the old
 * planner's failover reads them.
 */
package dev.pocketagent.model

import dev.pocketagent.secrets.SecretStore

/**
 * One configured provider the owner can use, and where its key lives.
 *
 * The key is **not** here. A profile is a description of a service — name, address, model — and the secret is
 * fetched from [SecretStore] by [keyId] at the moment a request is made. That separation is not tidiness: a profile
 * gets copied into a settings page, a log line, a report and an exception message, and a structure that cannot
 * hold a key cannot leak one.
 *
 * [vision] says whether this provider can be asked about a picture. It is declared per preset rather than
 * discovered because discovering it means spending a real call, and W1e needs to know before it decides whether to
 * offer the option.
 */
data class ProviderProfile(
    /** Stable id: the key id is derived from it, so renaming a profile must not orphan its secret. */
    val id: String,
    /** What the owner calls it. Free text a person typed, so it is not a translatable string. */
    val name: String,
    val flavor: ApiFlavor,
    val baseUrl: String,
    val model: String,
    /** Whether this provider accepts an image. Presets declare it; a custom entry is assumed false. */
    val vision: Boolean = false,
    /** True when this profile only fills an address and model and carries no key of its own. */
    val keyless: Boolean = false,
    /**
     * Which slot of the text chain this entry is, when it came from the owner's accounts.
     *
     * Null for a hand-written profile (the legacy escape hatch), which the planner then treats as a fallback — a
     * conservative label, since a hand-written entry is never entry one of a derived chain.
     */
    val role: ProviderListBridge.ChainRole? = null,
) {
    /** The [SecretStore] id for this profile's key. Derived, so a list edit cannot point at another profile's key. */
    val keyId: String get() = "$KEY_PREFIX$id"

    companion object {
        const val KEY_PREFIX = "llm.profile."
    }
}

/**
 * The provider list, in the order the owner put it in.
 *
 * The first entry is the one used; the rest are fallbacks, tried in order when the previous one fails in a way
 * that is worth retrying elsewhere. Order is the owner's, and it is preserved — a list that reorders itself is a
 * list nobody can reason about.
 */
data class ProviderList(val profiles: List<ProviderProfile> = emptyList()) {

    val primary: ProviderProfile? get() = profiles.firstOrNull()
    val fallbacks: List<ProviderProfile> get() = profiles.drop(1)

    fun byId(id: String): ProviderProfile? = profiles.firstOrNull { it.id == id }

    /**
     * The list to try, starting at [fromId] when it still exists.
     *
     * A run that already failed over to entry 3 must not start again at entry 1 on its next step: it would spend a
     * failing request per step forever. So the caller passes the profile it last used and gets the list from there.
     */
    fun from(fromId: String?): List<ProviderProfile> {
        val at = profiles.indexOfFirst { it.id == fromId }
        return if (at <= 0) profiles else profiles.drop(at)
    }

    fun withPrimary(id: String): ProviderList =
        byId(id)?.let { p -> ProviderList(listOf(p) + profiles.filter { it.id != id }) } ?: this

    fun without(id: String): ProviderList = ProviderList(profiles.filter { it.id != id })

    fun upsert(profile: ProviderProfile): ProviderList {
        val at = profiles.indexOfFirst { it.id == profile.id }
        return if (at < 0) ProviderList(profiles + profile) else ProviderList(profiles.toMutableList().also { it[at] = profile })
    }
}
