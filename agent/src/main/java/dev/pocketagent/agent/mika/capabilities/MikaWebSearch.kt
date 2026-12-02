package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.net.awaitBody
import com.wangzan101.mika.core.search.DeepSeekSearch
import com.wangzan101.mika.core.search.WebSearch
import com.wangzan101.mika.core.search.WebSearchHit
import com.wangzan101.mika.core.search.WebSearchResult
import com.wangzan101.mika.core.search.YouSearch
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Active primary web search backend shown in Settings and selected at run start. */
enum class SearchBackend { DeepSeek, Free }

/**
 * Multi-tier web search stack for Miodo's Mika runs (`web_search` tool).
 *
 * Strategy:
 * 1. Primary (when a search key is available — `SecretStore.SEARCH`, falling back to `SecretStore.ASR` per tt 12-01):
 *    [DeepSeekSearch] (`POST https://api.deepseek.com/v1/tools/search`, direct in China, ~$0.75 / 1k successful calls,
 *    high-quality Chinese + English ranked summaries), wrapped with [RetryingWebSearch] for transient 429/5xx.
 * 2. Free fallback (or primary when no search key is configured):
 *    [YouSearch] keyless endpoint (`https://api.you.com/v1/agents/search`, free 100/day) with 429/5xx retry.
 * 3. Final open fallback:
 *    [WikipediaWebSearch] (official MediaWiki open JSON API, zero key, zero CAPTCHA).
 * 4. Shared bounded TTL cache ([CachedWebSearch], keyed by backend + query + count) deduplicating repeated queries.
 *
 * Never prints or forwards any LLM key or exposes credentials in logs/errors.
 */
object MikaWebSearch {

    private val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val sharedCache = SearchTtlCache(ttlMs = 5 * 60_000L, maxEntries = 64)

    private val defaultFreeInstance: WebSearch by lazy { createDefault(sharedClient, searchKey = null, cache = sharedCache) }

    /** Keyless fallback chain (You.com + Wikipedia), kept for callers without a [SecretStore]. */
    fun default(): WebSearch = defaultFreeInstance

    /**
     * Resolves the DeepSeek search key: dedicated [SecretStore.SEARCH] wins; when unset, falls back to the seeded
     * DeepSeek key in [SecretStore.ASR]. Never logs or prints the returned value.
     */
    fun resolveSearchKey(secrets: SecretStore): String? {
        val dedicated = runCatching { secrets.get(SecretStore.SEARCH) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (dedicated != null) return dedicated
        return runCatching { secrets.get(SecretStore.ASR) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun activeBackend(secrets: SecretStore): SearchBackend = activeBackend(resolveSearchKey(secrets))

    fun activeBackend(searchKey: String?): SearchBackend =
        if (!searchKey.isNullOrBlank()) SearchBackend.DeepSeek else SearchBackend.Free

    /** Production entry: reads [SecretStore] at run start so seeded/updated search keys take effect immediately. */
    fun forSecrets(secrets: SecretStore): WebSearch = forKey(resolveSearchKey(secrets))

    fun forKey(searchKey: String?): WebSearch {
        val clean = searchKey?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultFreeInstance
        return createDefault(sharedClient, searchKey = clean, cache = sharedCache)
    }

    internal fun createDefault(
        client: OkHttpClient = sharedClient,
        searchKey: String? = null,
        deepSeekUrl: HttpUrl = DeepSeekSearch.URL.toHttpUrl(),
        youUrl: HttpUrl = YouSearch.KEYLESS_URL.toHttpUrl(),
        zhWikiApi: HttpUrl = WikipediaWebSearch.ZH_API.toHttpUrl(),
        enWikiApi: HttpUrl = WikipediaWebSearch.EN_API.toHttpUrl(),
        sleepMs: suspend (Long) -> Unit = { delay(it) },
        nowMs: () -> Long = System::currentTimeMillis,
        cache: SearchTtlCache? = null,
    ): WebSearch {
        val cleanKey = searchKey?.trim()?.takeIf { it.isNotEmpty() }
        val providers = buildList<WebSearch> {
            if (cleanKey != null) {
                add(
                    RetryingWebSearch(
                        delegate = DeepSeekSearch(apiKey = cleanKey, client = client, url = deepSeekUrl),
                        maxRetries = 1,
                        defaultDelayMs = 1_200L,
                        maxDelayMs = 2_500L,
                        sleepMs = sleepMs,
                    ),
                )
            }
            add(
                RetryingWebSearch(
                    delegate = YouSearch(apiKey = null, client = client, keylessUrl = youUrl),
                    maxRetries = 1,
                    defaultDelayMs = 1_200L,
                    maxDelayMs = 2_500L,
                    sleepMs = sleepMs,
                ),
            )
            add(
                WikipediaWebSearch(
                    client = client,
                    zhApi = zhWikiApi,
                    enApi = enWikiApi,
                ),
            )
        }
        val cacheScope = if (cleanKey != null) "ds" else "free"
        return CachedWebSearch(
            delegate = FallbackWebSearch(providers),
            cache = cache ?: SearchTtlCache(ttlMs = 5 * 60_000L, maxEntries = 64, nowMs = nowMs),
            scope = cacheScope,
        )
    }
}

/** Retries transient rate-limit or 5xx responses once with bounded backoff. */
internal class RetryingWebSearch(
    private val delegate: WebSearch,
    private val maxRetries: Int = 1,
    private val defaultDelayMs: Long = 1_200L,
    private val maxDelayMs: Long = 2_500L,
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
) : WebSearch {

    override suspend fun search(query: String, count: Int): WebSearchResult {
        var attempt = 0
        while (true) {
            val result = delegate.search(query, count)
            if (result !is WebSearchResult.Failure || attempt >= maxRetries || !isTransient(result.code)) {
                return result
            }
            attempt++
            val retryAfter = result.retryAfterSeconds?.takeIf { it > 0L }
            if (retryAfter != null && retryAfter > maxDelayMs / 1_000L) return result
            val waitMs = retryAfter?.times(1_000L) ?: defaultDelayMs
            sleepMs(waitMs)
        }
    }

    private fun isTransient(code: String): Boolean =
        code == "rate_limited" ||
            code == "service_unavailable" ||
            code == "server_error" ||
            code == "offline" ||
            code == "network_error" ||
            code == "timeout"
}

/** Tries providers in order until one returns non-empty hits; keeps the most informative failure if all fail. */
internal class FallbackWebSearch(
    private val providers: List<WebSearch>,
    private val totalTimeoutMs: Long = 18_000L,
    private val providerTimeoutMs: Long = 6_000L,
) : WebSearch {

    override suspend fun search(query: String, count: Int): WebSearchResult =
        withTimeoutOrNull(totalTimeoutMs) { searchProviders(query, count) } ?: timedOut()

    private suspend fun searchProviders(query: String, count: Int): WebSearchResult {
        var firstFailure: WebSearchResult.Failure? = null
        var sawPrimaryEmpty = false
        for (provider in providers) {
            when (val res = withTimeoutOrNull(providerTimeoutMs) { provider.search(query, count) } ?: timedOut()) {
                is WebSearchResult.Success -> {
                    if (res.hits.isNotEmpty()) return res
                    if (firstFailure == null) sawPrimaryEmpty = true
                }
                is WebSearchResult.Failure -> {
                    if (firstFailure == null) firstFailure = res
                }
            }
        }
        return if (sawPrimaryEmpty) WebSearchResult.Success(emptyList())
        else firstFailure ?: WebSearchResult.Failure("unavailable", "No web search provider is configured.")
    }

    private fun timedOut() = WebSearchResult.Failure(
        "timeout", "Web search exceeded its time budget. Continue with the browser or the target app's search.",
    )
}

/** Bounded in-memory TTL store shared across [CachedWebSearch] wrappers. */
internal class SearchTtlCache(
    private val ttlMs: Long = 5 * 60_000L,
    private val maxEntries: Int = 64,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val hits: List<WebSearchHit>, val expiresAtMs: Long)

    private val entries = object : LinkedHashMap<String, Entry>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
    }

    fun get(key: String): List<WebSearchHit>? {
        val now = nowMs()
        synchronized(entries) {
            val cached = entries[key] ?: return null
            if (cached.expiresAtMs > now) return cached.hits
            entries.remove(key)
            return null
        }
    }

    fun put(key: String, hits: List<WebSearchHit>) {
        synchronized(entries) {
            entries[key] = Entry(hits, nowMs() + ttlMs)
        }
    }
}

/** Bounded in-memory TTL cache for successful non-empty search responses. */
internal class CachedWebSearch(
    private val delegate: WebSearch,
    private val cache: SearchTtlCache = SearchTtlCache(),
    private val scope: String = "free",
) : WebSearch {

    override suspend fun search(query: String, count: Int): WebSearchResult {
        val clean = query.trim()
        val n = count.coerceIn(1, WebSearch.MAX_COUNT)
        val key = "$scope\u0000${clean.lowercase()}\u0000$n"
        cache.get(key)?.let { return WebSearchResult.Success(it) }
        val result = delegate.search(clean, n)
        if (result is WebSearchResult.Success && result.hits.isNotEmpty()) {
            cache.put(key, result.hits)
        }
        return result
    }
}

/**
 * Keyless MediaWiki search fallback (`zh.wikipedia.org` + `en.wikipedia.org`).
 * Official open JSON API without CAPTCHA or API key; suitable for hardware specs and factual lookups when the
 * primary web search endpoint is rate-limited or unreachable.
 */
internal class WikipediaWebSearch(
    private val client: OkHttpClient,
    private val zhApi: HttpUrl = ZH_API.toHttpUrl(),
    private val enApi: HttpUrl = EN_API.toHttpUrl(),
) : WebSearch {

    override suspend fun search(query: String, count: Int): WebSearchResult {
        val clean = query.trim()
        if (clean.isEmpty()) return WebSearchResult.Success(emptyList())
        val n = count.coerceIn(1, WebSearch.MAX_COUNT)
        val hasCjk = clean.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        val endpoints = if (hasCjk) listOf(zhApi to "zh", enApi to "en") else listOf(enApi to "en")
        var lastFailure: WebSearchResult.Failure? = null
        for ((api, lang) in endpoints) {
            when (val res = queryEndpoint(api, lang, clean, n)) {
                is WebSearchResult.Success -> if (res.hits.isNotEmpty()) return res
                is WebSearchResult.Failure -> if (lastFailure == null) lastFailure = res
            }
        }
        return lastFailure ?: WebSearchResult.Success(emptyList())
    }

    private suspend fun queryEndpoint(api: HttpUrl, lang: String, query: String, count: Int): WebSearchResult {
        val url = api.newBuilder()
            .addQueryParameter("action", "query")
            .addQueryParameter("list", "search")
            .addQueryParameter("srsearch", query)
            .addQueryParameter("format", "json")
            .addQueryParameter("utf8", "1")
            .addQueryParameter("srlimit", count.toString())
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "MiodoAgent/1.0 (Android)")
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            client.newCall(req).awaitBody { resp ->
                if (!resp.isSuccessful) {
                    val code = when (resp.code) {
                        429 -> "rate_limited"
                        in 500..599 -> "server_error"
                        else -> "http_${resp.code}"
                    }
                    return@awaitBody WebSearchResult.Failure(code, "Wikipedia search returned HTTP ${resp.code}.")
                }
                val body = resp.body?.string().orEmpty()
                parse(body, lang, count)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            WebSearchResult.Failure("network_error", "Wikipedia search failed: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: Exception) {
            WebSearchResult.Failure("invalid_response", "Wikipedia search parse error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun parse(body: String, lang: String, count: Int): WebSearchResult {
        val root = JSONObject(body)
        val arr = root.optJSONObject("query")?.optJSONArray("search")
            ?: return WebSearchResult.Failure("invalid_response", "Wikipedia response missing query.search.")
        val hits = ArrayList<WebSearchHit>(minOf(arr.length(), count))
        for (i in 0 until minOf(arr.length(), count)) {
            val item = arr.optJSONObject(i) ?: continue
            val title = item.optString("title").trim()
            if (title.isEmpty()) continue
            val encodedTitle = URLEncoder.encode(title.replace(' ', '_'), "UTF-8").replace("+", "%20")
            val pageUrl = "https://$lang.wikipedia.org/wiki/$encodedTitle"
            val snippet = cleanHtml(item.optString("snippet")).take(MAX_SNIPPET_CHARS)
            hits += WebSearchHit(title = title, url = pageUrl, snippet = snippet)
        }
        return WebSearchResult.Success(hits)
    }

    private fun cleanHtml(raw: String): String = raw
        .replace(HTML_TAG, "")
        .replace("&quot;", "\"")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#039;", "'")
        .replace("&apos;", "'")
        .replace(WHITESPACE, " ")
        .trim()

    companion object {
        const val ZH_API = "https://zh.wikipedia.org/w/api.php"
        const val EN_API = "https://en.wikipedia.org/w/api.php"
        private const val MAX_SNIPPET_CHARS = 600
        private val HTML_TAG = Regex("<[^>]+>")
        private val WHITESPACE = Regex("\\s+")
    }
}
