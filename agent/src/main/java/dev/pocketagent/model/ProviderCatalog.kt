/*
 * The provider catalogue is merged from two tables that used to disagree: this module's preset list
 * (`ProviderPresets`, itself taken from Poki's custom-provider list and PhoneGo's presets — INV-POKI, INV-PHONEGO)
 * and the app's own picker table (`Providers.all`). Both were tables of addresses and names, which is data rather
 * than implementation, so nothing here is a translation of upstream code.
 */
package dev.pocketagent.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What kind of service a provider is, so the settings page can group and search its list. */
enum class ProviderCategory(val wire: String) {
    /** A plan the owner subscribes to (one key, the vendor's own models). */
    Subscription("subscription"),

    /** The vendor's own public API. */
    Official("official"),

    /** One key, many vendors' models. */
    Aggregator("aggregator"),

    /** A server the owner runs on their own machine; usually no key. */
    Local("local"),

    /** An address and a protocol the owner supplies entirely. */
    Custom("custom"),
}

/** The fallback address and model for a catalogue entry that names neither; also the custom entry's defaults. */
private const val CUSTOM_ENDPOINT = "https://api.openai.com"
private const val CUSTOM_MODEL = "gpt-4o-mini"

/**
 * One provider the settings page can offer, with everything it needs to draw a row and fill a form.
 *
 * The catalogue is the **one** table: [Providers]' adapter table is built from it, so a provider cannot exist in the
 * picker without a wire format or the other way around. That was the defect M1 exists for — the app offered 7
 * providers, the agent knew 11, and a custom entry could not be declared vision-capable anywhere.
 *
 * The key is **not** here. [keyPrefix] only says what a key for this provider usually looks like, so a pasted key
 * can suggest a provider ([KeyHints]); the secret itself lives in the account ([Provider]), encrypted.
 */
data class ProviderEntry(
    /** Stable id. An account's key slot is derived from it, so renaming must not orphan a secret. */
    val id: String,
    /** What the owner reads, in each language. Provider brand names are untranslatable and simply repeat. */
    val nameZh: String,
    val nameEn: String,
    val protocol: ApiFlavor,
    val category: ProviderCategory,
    /** The address a new account starts with. Empty when the owner must supply one themselves. */
    val baseUrl: String,
    val defaultModel: String,
    /** Whether this service's models accept an image. Declared, never discovered: discovering costs a call. */
    val vision: Boolean,
    /** Whether a key is normally required. A local server usually has none. */
    val needsKey: Boolean = true,
    /** The prefix keys of this service start with, longest first, for [KeyHints]. Empty when the shape says nothing. */
    val keyPrefixes: List<String> = emptyList(),
    /** Drawable resource name the settings page resolves; the agent never renders it. */
    val logo: String,
    /** Brand colour as `#RRGGBB`, for the row's icon. */
    val brandColor: String,
    /** Words this vendor puts in its own model ids, lowercase: used to suggest its own models first. */
    val familyTokens: List<String> = emptyList(),
    /** A header every request must carry (a conversation id), when the service demands one. */
    val sessionHeader: String? = null,
    /**
     * True when [baseUrl] could not be confirmed against the vendor's own documentation and is therefore a guess
     * or empty. The settings page says so, and the owner may have to correct it.
     */
    val needsVerification: Boolean = false,
) {
    /**
     * This entry as an adapter spec: same id, same protocol, the entry's own address and default model.
     *
     * Deliberately **self-contained**: this is what [Providers.all] is built from, so reaching back into [Providers]
     * here would read that object while it is still initializing. An entry with no address of its own borrows the
     * custom endpoint's shape — the owner supplies the address, the protocol is the entry's.
     */
    val spec: ProviderSpec
        get() = ProviderSpec(
            id = id,
            label = nameEn,
            flavor = protocol,
            defaultBaseUrl = baseUrl.ifEmpty { CUSTOM_ENDPOINT },
            defaultModel = defaultModel.ifEmpty { CUSTOM_MODEL },
            custom = category == ProviderCategory.Custom,
        )

    /** True when an account can be created from this entry alone (an address and a default model exist). */
    val selfContained: Boolean get() = baseUrl.isNotEmpty() && defaultModel.isNotEmpty()

    /** Whether [query] names this provider, in either language, by id, or by one of its model-name words. */
    fun matches(query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return id.lowercase().contains(q) ||
            nameEn.lowercase().contains(q) ||
            nameZh.lowercase().contains(q) ||
            category.wire.contains(q) ||
            familyTokens.any { it.contains(q) } ||
            runCatching { baseUrl.toHttpUrlOrNull()?.host }.getOrNull()?.contains(q) == true
    }
}

/**
 * Every provider this app can talk to, in the order the picker shows them.
 *
 * Grouped: official APIs first (the common case), then aggregators, then subscriptions, then local servers, then
 * the escape hatch. `custom` is last because it is the answer when nothing else fits.
 */
object ProviderCatalog {

    val all: List<ProviderEntry> = listOf(
        // ---------------------------------------------------------------- official APIs
        ProviderEntry(
            id = "deepseek",
            nameZh = "DeepSeek",
            nameEn = "DeepSeek",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Official,
            baseUrl = "https://api.deepseek.com",
            defaultModel = "deepseek-chat",
            // The chat models are text-only; a picture sent here comes back as an error, not an answer.
            vision = false,
            keyPrefixes = listOf("sk-"),
            logo = "ic_provider_deepseek",
            brandColor = "#4D6BFE",
            familyTokens = listOf("deepseek"),
        ),
        ProviderEntry(
            id = "openai",
            nameZh = "OpenAI",
            nameEn = "OpenAI",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Official,
            baseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4o-mini",
            vision = true,
            keyPrefixes = listOf("sk-proj-", "sk-"),
            logo = "ic_provider_openai",
            brandColor = "#10A37F",
            familyTokens = listOf("gpt", "o1", "o3", "o4"),
        ),
        ProviderEntry(
            id = "anthropic",
            nameZh = "Anthropic",
            nameEn = "Anthropic",
            protocol = ApiFlavor.Anthropic,
            category = ProviderCategory.Official,
            baseUrl = "https://api.anthropic.com",
            defaultModel = "claude-sonnet-4-5",
            // Claude's models take an image.
            vision = true,
            // The one prefix that is conclusive on its own.
            keyPrefixes = listOf("sk-ant-"),
            logo = "ic_provider_anthropic",
            brandColor = "#D97757",
            familyTokens = listOf("claude"),
        ),
        ProviderEntry(
            id = "gemini",
            nameZh = "Google Gemini",
            nameEn = "Google Gemini",
            protocol = ApiFlavor.Gemini,
            category = ProviderCategory.Official,
            baseUrl = "https://generativelanguage.googleapis.com",
            defaultModel = "gemini-2.0-flash",
            vision = true,
            keyPrefixes = listOf("AIza"),
            logo = "ic_provider_gemini",
            brandColor = "#4285F4",
            familyTokens = listOf("gemini"),
        ),
        ProviderEntry(
            id = "xai",
            nameZh = "xAI",
            nameEn = "xAI",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Official,
            baseUrl = "https://api.x.ai/v1",
            defaultModel = "grok-2-latest",
            vision = true,
            keyPrefixes = listOf("xai-"),
            logo = "ic_provider_xai",
            brandColor = "#000000",
            familyTokens = listOf("grok"),
        ),
        ProviderEntry(
            id = "zhipu",
            nameZh = "智谱 GLM",
            nameEn = "Zhipu GLM",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Official,
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "glm-4v-plus",
            // GLM's 4v models take an image.
            vision = true,
            logo = "ic_provider_zhipu",
            brandColor = "#3859FF",
            familyTokens = listOf("glm"),
        ),
        ProviderEntry(
            id = "dashscope",
            nameZh = "百炼 DashScope",
            nameEn = "DashScope",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Official,
            // DashScope's OpenAI-compatible mode; the native SDK endpoint is a different path family.
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModel = "qwen-vl-max",
            vision = true,
            logo = "ic_provider_dashscope",
            brandColor = "#615CED",
            familyTokens = listOf("qwen"),
        ),
        ProviderEntry(
            id = "kimi",
            nameZh = "Kimi",
            nameEn = "Kimi",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Official,
            baseUrl = "https://api.moonshot.cn/v1",
            defaultModel = "moonshot-v1-8k",
            // Moonshot's chat models are text-only.
            vision = false,
            logo = "ic_provider_kimi",
            brandColor = "#000000",
            familyTokens = listOf("kimi", "moonshot"),
        ),
        ProviderEntry(
            id = "groq",
            nameZh = "Groq",
            nameEn = "Groq",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Official,
            baseUrl = "https://api.groq.com/openai/v1",
            defaultModel = "llama-3.3-70b-versatile",
            vision = false,
            keyPrefixes = listOf("gsk_"),
            logo = "ic_provider_groq",
            brandColor = "#F55036",
        ),

        // ---------------------------------------------------------------- aggregators
        ProviderEntry(
            id = "openrouter",
            nameZh = "OpenRouter",
            nameEn = "OpenRouter",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Aggregator,
            baseUrl = "https://openrouter.ai/api",
            defaultModel = "openai/gpt-4o-mini",
            // Whether an OpenRouter model sees pictures is a property of the model, which its model list reports.
            vision = true,
            keyPrefixes = listOf("sk-or-"),
            logo = "ic_provider_openrouter",
            brandColor = "#6566F1",
        ),
        ProviderEntry(
            id = "siliconflow",
            nameZh = "硅基流动",
            nameEn = "SiliconFlow",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Aggregator,
            baseUrl = "https://api.siliconflow.cn",
            defaultModel = "Qwen/Qwen2.5-7B-Instruct",
            // Hosted models differ; the model list says which.
            vision = true,
            logo = "ic_provider_siliconflow",
            brandColor = "#6E29F6",
        ),

        // ---------------------------------------------------------------- subscriptions
        ProviderEntry(
            id = "command-code",
            nameZh = "Command Code",
            nameEn = "Command Code",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Subscription,
            // Not confirmed against the vendor's own documentation: the owner fills it in, and the page says so.
            baseUrl = "",
            defaultModel = "",
            vision = true,
            logo = "ic_provider_command_code",
            brandColor = "#111111",
            needsVerification = true,
        ),
        ProviderEntry(
            id = "opencode",
            nameZh = "OpenCode Go",
            nameEn = "OpenCode Go",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Subscription,
            // Taken from Mika's preset list, not re-checked against the vendor's page: marked unverified.
            baseUrl = "https://opencode.ai/zen/go/v1",
            defaultModel = "",
            vision = true,
            // Every request must name the conversation; the service rejects one that does not.
            sessionHeader = "x-opencode-session",
            logo = "ic_provider_opencode",
            brandColor = "#0F0F0F",
            familyTokens = listOf("opencode"),
            needsVerification = true,
        ),
        ProviderEntry(
            id = "open-design",
            nameZh = "Open Design",
            nameEn = "Open Design",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Subscription,
            // Confirmed by tt 11-28: OpenAI-compatible. The model is still the owner's to pick from its list.
            baseUrl = "https://amr-link.open-design.ai/v1",
            defaultModel = "",
            vision = true,
            logo = "ic_provider_open_design",
            brandColor = "#0B7285",
            needsVerification = false,
        ),

        // ---------------------------------------------------------------- local servers
        ProviderEntry(
            id = "ollama",
            nameZh = "Ollama",
            nameEn = "Ollama",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Local,
            // Ollama's OpenAI-compatible listener. Running it on a computer means changing this to that machine's LAN
            // address; the form says so.
            baseUrl = "http://127.0.0.1:11434/v1",
            defaultModel = "llama3.1",
            vision = false,
            // A local server usually has no key.
            needsKey = false,
            logo = "ic_provider_ollama",
            brandColor = "#000000",
            familyTokens = listOf("llama", "qwen", "mistral"),
        ),
        ProviderEntry(
            id = "lmstudio",
            nameZh = "LM Studio",
            nameEn = "LM Studio",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Local,
            baseUrl = "http://127.0.0.1:1234/v1",
            defaultModel = "",
            vision = false,
            needsKey = false,
            logo = "ic_provider_lmstudio",
            brandColor = "#6B21A8",
        ),
        ProviderEntry(
            id = "local",
            nameZh = "本地",
            nameEn = "Local",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Local,
            // The pre-M8 catch-all for "something I run myself", kept so a stored id still resolves.
            baseUrl = "http://127.0.0.1:11434/v1",
            defaultModel = "llama3.1",
            vision = false,
            needsKey = false,
            logo = "ic_provider_local",
            brandColor = "#444444",
        ),

        // ---------------------------------------------------------------- escape hatch
        ProviderEntry(
            id = "custom",
            nameZh = "自定义",
            nameEn = "Custom",
            protocol = ApiFlavor.OpenAi,
            category = ProviderCategory.Custom,
            // Deliberately empty: the owner supplies the address, and borrowing OpenAI's would make this entry
            // indistinguishable from OpenAI's for host matching — a pasted OpenAI URL would then resolve to "custom".
            baseUrl = "",
            defaultModel = CUSTOM_MODEL,
            // An owner-selected compatibility endpoint is assumed to accept a picture, which is what this app's own
            // `supportsImages` said before the catalogue existed — and the owner can override it per account with
            // [ProviderAccount.visionDeclared]. Assuming "no" is what made an attached photo vanish silently.
            vision = true,
            logo = "ic_provider_custom",
            brandColor = "#6B7280",
        ),
    )

    /** The escape hatch; last, and the one entry whose protocol the owner picks themselves. */
    val custom: ProviderEntry get() = all.last()

    fun byId(id: String?): ProviderEntry? = all.firstOrNull { it.id == id }

    /** The entry a stored provider id names, or null. */
    fun of(id: String?): ProviderEntry? = byId(id)

    /**
     * The [SecretStore] slot an account's key lives in, derived from the account id.
     *
     * Derived rather than stored so a list edit cannot point at another account's key, and prefixed the way the
     * provider list already spelled it (`llm.profile.<id>`) so one account's key is one slot in both stores.
     */
    fun keySlot(accountId: String): String = "${ProviderProfile.KEY_PREFIX}$accountId"

    /**
     * The slot for one **generation** of an account's credential.
     *
     * Generation 0 is the historical `llm.profile.<id>` slot every existing install already has. A key change is
     * staged into the next generation's slot and the account's committed `credentialGeneration` is what points at it,
     * so a crash between the two writes leaves readers on the old, still-complete pair (review P0-1b). Generations are
     * monotonic per account and never reused.
     */
    fun keySlot(accountId: String, generation: Long): String =
        if (generation <= 0L) keySlot(accountId) else "${keySlot(accountId)}#$generation"

    /** Every entry, or the ones a search box's text names. Blank means "everything". */
    fun search(query: String?): List<ProviderEntry> {
        val q = query.orEmpty()
        return if (q.isBlank()) all else all.filter { it.matches(q) }
    }

    /** Whether a provider normally needs a key. Unknown ids are treated as needing one: refusing is the safe way. */
    fun needsKey(id: String?): Boolean = byId(id)?.needsKey ?: true

    /** Whether the provider's models take a picture. An unknown id is assumed not to: a screenshot costs a call. */
    fun declaresVision(id: String?): Boolean = byId(id)?.vision ?: false

    /** What a key of this provider usually starts with, longest first; for the paste hint. */
    fun keyPrefixes(id: String?): List<String> = byId(id)?.keyPrefixes.orEmpty()

    /** The address a new account of [id] starts with, or empty when the owner must supply one. */
    fun defaultBaseUrl(id: String?): String = byId(id)?.baseUrl.orEmpty()

    /** The model a new account of [id] starts with, or empty when the service has no obvious default. */
    fun defaultModel(id: String?): String = byId(id)?.defaultModel.orEmpty()

    /**
     * The entry whose address [url] already is, ignoring the path.
     *
     * Adding a second account of a provider the owner already configured is a mistake worth naming in the page, and
     * a pasted official address is the strongest signal there is.
     */
    fun forBaseUrl(url: String?): ProviderEntry? {
        val trimmed = url.orEmpty().trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        return all.firstOrNull { it.baseUrl.isNotEmpty() && it.baseUrl.trimEnd('/') == trimmed }
    }

    /**
     * The entry a typed host belongs to, when one matches by host and path shape.
     *
     * Two entries can share a host (智谱's API and its Coding Plan); the more specific path wins, and a tie keeps
     * the catalogue's order.
     */
    fun forHost(url: String?): ProviderEntry? {
        val parsed = url.orEmpty().trim().toHttpUrlOrNull() ?: return null
        val host = parsed.host
        val candidates = all.filter { entry ->
            entry.baseUrl.isNotEmpty() &&
                entry.baseUrl.toHttpUrlOrNull()?.host == host
        }
        return candidates.maxByOrNull { pathOverlap(it.baseUrl, url.orEmpty().trim()) }
    }

    /** How many leading path segments two addresses share. */
    private fun pathOverlap(a: String, b: String): Int {
        val first = a.toHttpUrlOrNull()?.pathSegments.orEmpty()
        val second = b.toHttpUrlOrNull()?.pathSegments.orEmpty()
        return first.indices.count { first[it] == second.getOrNull(it) }
    }
}
