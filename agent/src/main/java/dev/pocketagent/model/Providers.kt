package dev.pocketagent.model

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The wire family a provider speaks. [OpenAi] is anything speaking OpenAI Chat Completions
 * (DeepSeek, OpenAI, OpenRouter, SiliconFlow, local servers); the other two are their own shapes.
 */
enum class ApiFlavor { OpenAi, Anthropic, Gemini }

/**
 * A typed base URL that cannot be used. The message names the problem only — never a URL's
 * credentials, and never a key.
 */
/**
 * A pasted address that cannot be used. Its message is a *diagnostic* (logs and the settings page's own
 * localized wording is what the owner sees), so it stays ASCII and is not part of the copy surface.
 */
class ProviderUrlException(message: String) : IllegalArgumentException(message)

/** One selectable provider: its flavor, a sane base URL and model, and how to label it. */
data class ProviderSpec(
    val id: String,
    val label: String,
    val flavor: ApiFlavor,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val custom: Boolean = false,
)

/** The catalogue entry this spec was built from, when it came from the table. */
fun ProviderSpec.entry(): ProviderEntry? = ProviderCatalog.byId(id)

/**
 * The built-in provider table and the one place that turns what a user pasted into a base URL.
 *
 * `normalize` accepts the forms people actually paste (no scheme, trailing slash, the whole
 * `/chat/completions` endpoint, an `http://` LAN address, stray spaces, a `?key=` tail) and returns
 * the base URL an adapter can resolve its endpoint against. `preview` shows the exact final request
 * URL for that base, model and provider, so the settings page can prove what will be called.
 */
object Providers {

    const val DEEPSEEK = "deepseek"
    const val OPENAI = "openai"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"
    const val OPENROUTER = "openrouter"
    const val SILICONFLOW = "siliconflow"
    const val CUSTOM = "custom"

    /**
     * The adapter table, built from [ProviderCatalog] so a provider cannot exist in the picker without a wire format
     * or the other way around.
     *
     * Two entries share an id with a catalogue entry but not its address ([openAi] keeps the bare host: `normalize`
     * appends `/v1`), so the table is derived rather than copied field by field — the ic here is that the *set* of
     * ids is the catalogue's.
     */
    val deepSeek = specOf("deepseek")
    val openAi = specOf("openai")
    val anthropic = specOf("anthropic")
    val gemini = specOf("gemini")
    val openRouter = specOf("openrouter")
    val siliconFlow = specOf("siliconflow")

    val custom = ProviderSpec(
        id = CUSTOM,
        // Never shown: the settings page draws `mdl_custom` from its own resources for `custom = true`.
        label = "custom",
        flavor = ApiFlavor.OpenAi,
        defaultBaseUrl = "https://api.openai.com",
        defaultModel = "gpt-4o-mini",
        custom = true,
    )

    /**
     * One catalogue entry as an adapter spec: same id, same flavour, the catalogue's address and default model.
     *
     * An entry with no address of its own falls back to the custom endpoint's shape — the owner supplies one, and the
     * flavour still decides the wire format.
     */
    internal fun specOf(id: String): ProviderSpec =
        (ProviderCatalog.byId(id) ?: error("no catalogue entry '$id'")).spec

    /**
     * Display order: the catalogue's own order, so the picker and the adapter table cannot disagree.
     *
     * Built from [ProviderEntry.spec], which is self-contained on purpose — this object's initializer must not read
     * back into [Providers] through the catalogue.
     */
    val all: List<ProviderSpec> = ProviderCatalog.all.filter { it.id != CUSTOM }.map { it.spec } + custom

    val default: ProviderSpec = deepSeek

    /** Unknown/blank ids fall back to [default]; callers never have to validate UI input. */
    fun spec(id: String?): ProviderSpec = all.firstOrNull { it.id == id } ?: default

    /**
     * The provider a typed URL implies, for the legacy three-field form that has no provider picker:
     * a known host switches provider (so an Anthropic URL is used as Anthropic), an unknown host
     * keeps the current one (a custom proxy of the same flavor).
     */
    fun providerFor(typedUrl: String?, currentProvider: String?): String {
        val detected = detect(typedUrl)
        return if (detected.custom) spec(currentProvider).id else detected.id
    }

    /** Picks the provider a saved base URL most likely came from (legacy migration). */
    fun detect(rawUrl: String?): ProviderSpec {
        val host = hostOf(rawUrl) ?: return custom
        return all.firstOrNull { !it.custom && hostOf(it.defaultBaseUrl) == host } ?: custom
    }

    fun normalize(provider: String?, rawUrl: String?): String = normalize(spec(provider), rawUrl)

    /**
     * Whether a typed base URL can be used at all. Blank is usable (the provider default applies);
     * a non-http scheme, a missing host or unparsable text is not.
     */
    fun isUsable(rawUrl: String?): Boolean {
        val cleaned = rawUrl.orEmpty().filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return true
        val withScheme = if (cleaned.contains("://")) cleaned else "${schemePrefix(cleaned)}://$cleaned"
        val parsed = withScheme.toHttpUrlOrNull() ?: return false
        return (parsed.scheme == "http" || parsed.scheme == "https") && parsed.host.isNotEmpty()
    }

    /**
     * The base URL to store for [spec]: scheme, authority and path only, duplicate and trailing
     * slashes removed, the endpoint tail (`/chat/completions`, `/models`, `/v1beta/models/...`)
     * removed, and the version segment placed where the flavor wants it:
     * OpenAI-compatible keeps one `/v1`; Anthropic and Gemini carry no version (their adapters add
     * `/v1/messages` and `/v1beta/models/{model}:generateContent`).
     */
    fun normalize(spec: ProviderSpec, rawUrl: String?): String {
        val parts = split(spec, rawUrl)
        // Trailing slashes first: a pasted model endpoint often ends with one.
        var path = trim(parts.path)
        // A pasted model endpoint (/v1beta/models/gemini-2.5-flash:generateContent, Gemini) has no
        // fixed suffix to match, so cut it off by shape next.
        path = trim(MODEL_ACTION.replace(path, ""))
        var strips = 0
        while (strips++ < MAX_TAIL_STRIPS) {
            val tail = tails(spec).firstOrNull { path.endsWith(it, ignoreCase = true) } ?: break
            path = trim(path.dropLast(tail.length))
        }
        path = when (spec.flavor) {
            ApiFlavor.OpenAi -> if (VERSION_TAIL.containsMatchIn(path)) path else path + "/v1"
            ApiFlavor.Anthropic, ApiFlavor.Gemini -> VERSION_TAIL.replace(path, "")
        }
        return parts.origin + trim(path)
    }

    /** The exact URL a request will hit; what the settings page shows under the fields. */
    fun preview(provider: String?, rawUrl: String?, model: String?): String {
        val spec = spec(provider)
        val base = normalize(spec, rawUrl)
        val id = normalizeModel(spec, model)
        return when (spec.flavor) {
            ApiFlavor.OpenAi -> "$base/chat/completions"
            ApiFlavor.Anthropic -> "$base/v1/messages"
            ApiFlavor.Gemini -> "$base/v1beta/models/$id:generateContent"
        }
    }

    /** [preview] for a form that may be half-typed: null instead of throwing on an unusable address. */
    fun previewOrNull(provider: String?, rawUrl: String?, model: String?): String? = try {
        preview(provider, rawUrl, model)
    } catch (e: ProviderUrlException) {
        null
    }

    /**
     * Same scheme, host, port **and path** (HttpUrl fills default ports). Unparsable -> false.
     *
     * A path is not cosmetic: a multi-tenant gateway routes `/team-a/v1` and `/team-b/v1` to different upstreams, so
     * a path edit is a credential move like a host change (review risk route B). Trailing slashes are normalised
     * away, since stored addresses are already normalised that way.
     */
    fun sameOrigin(a: String?, b: String?): Boolean {
        val x = a?.toHttpUrlOrNull() ?: return false
        val y = b?.toHttpUrlOrNull() ?: return false
        return x.scheme == y.scheme && x.host == y.host && x.port == y.port &&
            x.encodedPath.trimEnd('/') == y.encodedPath.trimEnd('/')
    }

    /**
     * Whether a credential may be sent over [rawUrl]'s transport.
     *
     * HTTPS is always allowed. Plain HTTP is allowed only where the traffic cannot leave the owner's machine or
     * local network: loopback, RFC 1918 ranges, an emulator host, or a `.local` name. A keyed account on a public
     * `http://` address would put the key on the wire in clear text (review risk route A).
     */
    fun isCredentialSafe(rawUrl: String?): Boolean {
        val url = rawUrl?.toHttpUrlOrNull() ?: return false
        if (url.scheme == "https") return true
        if (url.scheme != "http") return false
        // Strict literal IP parsing only: `10.evil.com` is a DNS name, not a private address. `localhost` and
        // `::1` are the documented exceptions; a `.local` name is DNS and does not qualify.
        return isPrivateHost(url.host.lowercase())
    }

    /**
     * Whether [endpoint] is still inside the path [baseUrl] bound.
     *
     * A base URL may be a tenant prefix (`https://gateway/team-a`), and the endpoint is built by appending a
     * protocol path. Before any credential is attached, the resolved URL must have the same scheme/host/port and
     * a path equal to or below that prefix. `base.resolve` alone is not enough: a relative `..` segment can leave
     * the prefix while staying on the same host (review R6 P0-1).
     */
    fun endpointWithinBase(baseUrl: String?, endpoint: String?): Boolean {
        val base = baseUrl?.toHttpUrlOrNull() ?: return false
        val target = endpoint?.toHttpUrlOrNull() ?: return false
        if (base.scheme != target.scheme || base.host != target.host || base.port != target.port) return false
        val prefix = base.encodedPath.trimEnd('/')
        val path = target.encodedPath
        return prefix.isEmpty() || path == prefix || path.startsWith("$prefix/")
    }

    /** Gemini wants a bare id in the path; people (and the models list) often include `models/`. */
    fun normalizeModel(spec: ProviderSpec, model: String?): String {
        val raw = model?.trim().orEmpty()
        if (raw.isEmpty()) return spec.defaultModel
        return if (spec.flavor == ApiFlavor.Gemini) raw.removePrefix("models/") else raw
    }

    private class Parts(val origin: String, val path: String)

    /**
     * Parses with OkHttp's own URL parser, so the authority can never be influenced by path text:
     * `https://proxy.example/team@other.example/` keeps `proxy.example` (a hand-rolled
     * `substringAfterLast('@')` on the whole string would switch the host and send the key there).
     * Only credentials *in the authority* are dropped.
     */
    private fun split(spec: ProviderSpec, rawUrl: String?): Parts {
        val cleaned = rawUrl.orEmpty().filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return originOf(spec.defaultBaseUrl)
        val withScheme = if (cleaned.contains("://")) cleaned else "${schemePrefix(cleaned)}://$cleaned"
        val parsed = withScheme.toHttpUrlOrNull() ?: throw ProviderUrlException("not a usable address")
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw ProviderUrlException("only http and https addresses are supported")
        }
        if (parsed.host.isEmpty()) throw ProviderUrlException("the address has no host name")
        val withoutCredentials = parsed.newBuilder().username("").password("").build()
        return Parts(origin(withoutCredentials), withoutCredentials.encodedPath)
    }

    private fun originOf(url: String): Parts {
        val parsed = url.toHttpUrl()
        return Parts(origin(parsed), parsed.encodedPath)
    }

    /** `http://host:8080/` -> `http://host:8080`, IPv6 brackets and default ports handled by HttpUrl. */
    private fun origin(url: HttpUrl): String {
        val base = url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
        return base.trimEnd('/')
    }

    /** `/a//b//` -> `/a/b`; an empty path stays "". */
    private fun trim(path: String): String {
        var p = path.replace(MULTI_SLASH, "/")
        while (p.endsWith("/")) p = p.dropLast(1)
        return p
    }

    private fun tails(spec: ProviderSpec): List<String> = when (spec.flavor) {
        ApiFlavor.OpenAi -> OPENAI_TAILS
        ApiFlavor.Anthropic -> ANTHROPIC_TAILS
        ApiFlavor.Gemini -> GEMINI_TAILS
    }

    /**
     * A typed address without a scheme: LAN/loopback gets http, every DNS name gets https. The host
     * is taken from OkHttp's parser (provisional https), so a userinfo, query or fragment can never
     * make a public host look private — which would send the key over plaintext.
     */
    private fun schemePrefix(cleaned: String): String {
        val parsed = "https://$cleaned".toHttpUrlOrNull() ?: return "https"
        return if (isPrivateHost(parsed.host.lowercase())) "http" else "https"
    }

    /**
     * Only literal addresses that cannot be public: loopback identifiers and private IPv4 literals
     * (10/8, 172.16/12, 192.168/16, 127/8, 169.254/16, 100.64/10, 0/8). A DNS name that merely
     * *starts* like one (`10.example.com`) stays on https.
     */
    private fun isPrivateHost(host: String): Boolean {
        if (host == "localhost" || host == "::1" || host == "[::1]") return true
        val octets = ipv4(host) ?: return false
        val a = octets.first
        val b = octets.second
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
            a == 127 || (a == 169 && b == 254) || (a == 100 && b in 64..127) || a == 0
    }

    /** [host] as four 0..255 decimal octets, or null (a DNS name is not an IP literal). */
    private fun ipv4(host: String): Pair<Int, Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val values = IntArray(4)
        for (index in 0 until 4) {
            val part = parts[index]
            // ASCII digits only: `Char.isDigit()` also accepts Arabic-Indic numerals, which HttpUrl
            // treats as an IDNA hostname rather than an IPv4 literal.
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            values[index] = part.toInt()
            if (values[index] !in 0..255) return null
        }
        return values[0] to values[1]
    }

    private fun hostOf(rawUrl: String?): String? {
        val cleaned = rawUrl.orEmpty().filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return null
        val withScheme = if (cleaned.contains("://")) cleaned else "https://$cleaned"
        return withScheme.toHttpUrlOrNull()?.host?.lowercase()?.ifEmpty { null }
    }

    private val MULTI_SLASH = Regex("/{2,}")
    private val VERSION_TAIL = Regex("/v\\d+[a-z]*$", RegexOption.IGNORE_CASE)
    private val MODEL_ACTION = Regex("/models/[^/]+:(generateContent|streamGenerateContent)$", RegexOption.IGNORE_CASE)
    private const val MAX_TAIL_STRIPS = 4

    private val OPENAI_TAILS = listOf("/chat/completions", "/completions", "/embeddings", "/models")
    private val ANTHROPIC_TAILS = listOf("/v1/messages", "/v1/complete", "/messages", "/models")
    private val GEMINI_TAILS = listOf("/v1beta/models", "/v1/models", "/models")
}
