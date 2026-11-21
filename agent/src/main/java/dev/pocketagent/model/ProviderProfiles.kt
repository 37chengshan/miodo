/*
 * Preset base URLs and defaults are taken from Poki's custom-provider list and PhoneGo's presets (INV-POKI,
 * INV-PHONEGO), re-typed for the Android endpoints this app talks to. No code was copied — the upstream lists are
 * a table of addresses and model names, which is data rather than implementation.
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
) {
    /** The [SecretStore] id for this profile's key. Derived, so a list edit cannot point at another profile's key. */
    val keyId: String get() = "$KEY_PREFIX$id"

    /**
     * The [ModelSettings] shape the adapters take, or null when no built-in provider has this wire family.
     *
     * The **provider id is the flavour's built-in id**, not this profile's own: [ModelSettings.spec] resolves the
     * adapter from that id, so a custom profile id would silently fall back to the default flavour and send the
     * wrong wire format. The address and model are this profile's; only the id is borrowed, because it is the
     * field this app already uses to mean "which wire format".
     */
    fun asSettings(): ModelSettings? {
        val builtIn = Providers.all.firstOrNull { it.flavor == flavor } ?: return null
        return ModelSettings(provider = builtIn.id, baseUrl = baseUrl, model = model)
    }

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

/**
 * A ready-made provider the owner can add in one tap.
 *
 * [vision] is declared, not discovered: telling the owner "this one can look at a screenshot" must not cost a
 * request, and the answer changes what W1e may offer.
 */
data class ProviderPreset(
    val id: String,
    val label: String,
    val flavor: ApiFlavor,
    val baseUrl: String,
    val model: String,
    val vision: Boolean,
    /** True when the preset exists only to point at something the owner runs locally. */
    val local: Boolean = false,
    /**
     * Whether a key is normally required.
     *
     * A local server usually has none — for those the settings page must not insist on a key, and the failover path must treat "no key" as "nothing to send" rather than "bad key".
     */
    val needsKey: Boolean = true,
    /** True when the preset exists to point at an address only, with no credential ever attached. */
    val keyless: Boolean = false,
)

object ProviderPresets {

    /**
     * The shortlist, with the endpoints each service documents for OpenAI-compatible access.
     *
     * Kept as data in one place so a URL change is one edit, and so the report can point at it when a provider
     * moves its endpoint.
     */
    val all: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "deepseek",
            label = "DeepSeek",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "https://api.deepseek.com",
            model = "deepseek-chat",
            // The chat models are text-only; a picture sent here comes back as an error, not an answer.
            vision = false,
        ),
        ProviderPreset(
            id = "zhipu",
            label = "智谱 GLM",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            model = "glm-4v-plus",
            // GLM's 4v models take an image.
            vision = true,
        ),
        ProviderPreset(
            id = "dashscope",
            label = "百炼 DashScope",
            flavor = ApiFlavor.OpenAi,
            // DashScope's OpenAI-compatible mode; the native SDK endpoint is a different path family.
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            model = "qwen-vl-max",
            vision = true,
        ),
        ProviderPreset(
            id = "kimi",
            label = "Kimi",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "https://api.moonshot.cn/v1",
            model = "moonshot-v1-8k",
            // Moonshot's chat models are text-only.
            vision = false,
        ),
        ProviderPreset(
            id = "openai",
            label = "OpenAI",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            vision = true,
        ),
        ProviderPreset(
            id = "anthropic",
            label = "Anthropic",
            flavor = ApiFlavor.Anthropic,
            baseUrl = "https://api.anthropic.com",
            model = "claude-sonnet-4-5",
            // Claude's models take an image.
            vision = true,
        ),
        ProviderPreset(
            id = "gemini",
            label = "Google Gemini",
            flavor = ApiFlavor.Gemini,
            baseUrl = "https://generativelanguage.googleapis.com",
            model = "gemini-2.0-flash",
            vision = true,
        ),
        ProviderPreset(
            id = "xai",
            label = "xAI",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "https://api.x.ai/v1",
            model = "grok-2-latest",
            vision = true,
        ),
        ProviderPreset(
            id = "groq",
            label = "Groq",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "https://api.groq.com/openai/v1",
            model = "llama-3.3-70b-versatile",
            vision = false,
        ),
        ProviderPreset(
            id = "local",
            label = "本地（Ollama / LM Studio）",
            flavor = ApiFlavor.OpenAi,
            // Ollama's OpenAI-compatible listener; LM Studio defaults to the same port shape.
            baseUrl = "http://127.0.0.1:11434/v1",
            model = "llama3.1",
            vision = false,
            local = true,
            needsKey = false,
        ),
        ProviderPreset(
            id = "open-design",
            label = "Open Design",
            flavor = ApiFlavor.OpenAi,
            // The preset itself carries no address, model or key (the owner's own endpoint is filled in by them);
            // the endpoint does take a key, stored like any other. Its eco model reads images, which W1e uses.
            baseUrl = "",
            model = "",
            vision = true,
        ),
    )

    fun byId(id: String): ProviderPreset? = all.firstOrNull { it.id == id }
}
