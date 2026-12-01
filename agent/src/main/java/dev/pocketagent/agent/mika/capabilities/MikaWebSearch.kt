package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.search.WebSearch
import com.wangzan101.mika.core.search.WebSearchHit
import com.wangzan101.mika.core.search.WebSearchResult
import com.wangzan101.mika.core.search.YouSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Zero-cost, keyless web search stack for Miodo's Mika runs (`web_search` tool).
 *
 * Strategy:
 * 1. Primary: [YouSearch] keyless endpoint (`https://api.you.com/v1/agents/search`, free 100/day, structured JSON
 *    with strong Chinese + English hardware benchmark & review coverage), wrapped with [RetryingWebSearch] so
 *    transient HTTP 429/5xx spikes recover in ~1.2 s automatically.
 * 2. Fallback: [WikipediaWebSearch] (official MediaWiki open JSON API, zero key, zero CAPTCHA) for specs & product
 *    facts whenever the primary endpoint is unreachable or rate-limited.
 * 3. In-process short TTL cache ([CachedWebSearch]) deduplicating repeated queries within the same task to reduce
 *    latency and stay well under free-tier quotas.
 *
 * Never attaches any LLM or ASR credential.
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

    private val defaultInstance: WebSearch by lazy { createDefault(sharedClient) }

    fun default(): WebSearch = defaultInstance

    internal fun createDefault(
        client: OkHttpClient = sharedClient,
        youUrl: HttpUrl = YouSearch.KEYLESS_URL.toHttpUrl(),
        zhWikiApi: HttpUrl = WikipediaWebSearch.ZH_API.toHttpUrl(),
        enWikiApi: HttpUrl = WikipediaWebSearch.EN_API.toHttpUrl(),
        sleepMs: suspend (Long) -> Unit = { delay(it) },
        nowMs: () -> Long = System::currentTimeMillis,
    ): WebSearch {
        val primary = RetryingWebSearch(
            delegate = YouSearch(apiKey = null, client = client, keylessUrl = youUrl),
            maxRetries = 1,
            defaultDelayMs = 1_200L,
            maxDelayMs = 2_500L,
            sleepMs = sleepMs,
        )
        val fallback = WikipediaWebSearch(
            client = client,
            zhApi = zhWikiApi,
            enApi = enWikiApi,
        )
        return CachedWebSearch(
            delegate = FallbackWebSearch(listOf(primary, fallback)),
            ttlMs = 5 * 60_000L,
            maxEntries = 64,
            nowMs = nowMs,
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
            val waitMs = result.retryAfterSeconds
                ?.takeIf { it > 0L }
                ?.let { (it * 1_000L).coerceAtMost(maxDelayMs) }
                ?: defaultDelayMs
            sleepMs(waitMs)
        }
    }

    private fun isTransient(code: String): Boolean =
        code == "rate_limited" || code == "server_error" || code == "network_error" || code == "timeout"
}

/** Tries providers in order until one returns non-empty hits; keeps the most informative failure if all fail. */
internal class FallbackWebSearch(
    private val providers: List<WebSearch>,
) : WebSearch {

    override suspend fun search(query: String, count: Int): WebSearchResult {
        var firstFailure: WebSearchResult.Failure? = null
        var sawEmptySuccess = false
        for (provider in providers) {
            when (val res = provider.search(query, count)) {
                is WebSearchResult.Success -> {
                    if (res.hits.isNotEmpty()) return res
                    sawEmptySuccess = true
                }
                is WebSearchResult.Failure -> {
                    if (firstFailure == null) firstFailure = res
                }
            }
        }
        return if (sawEmptySuccess) WebSearchResult.Success(emptyList())
        else firstFailure ?: WebSearchResult.Failure("unavailable", "No web search provider is configured.")
    }
}

/** Bounded in-memory TTL cache for successful non-empty search responses. */
internal class CachedWebSearch(
    private val delegate: WebSearch,
    private val ttlMs: Long = 5 * 60_000L,
    private val maxEntries: Int = 64,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : WebSearch {

    private data class Entry(val hits: List<WebSearchHit>, val expiresAtMs: Long)

    private val cache = object : LinkedHashMap<String, Entry>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
    }

    override suspend fun search(query: String, count: Int): WebSearchResult {
        val clean = query.trim()
        val n = count.coerceIn(1, WebSearch.MAX_COUNT)
        val key = "${clean.lowercase()}\u0000$n"
        val now = nowMs()
        synchronized(cache) {
            val cached = cache[key]
            if (cached != null) {
                if (cached.expiresAtMs > now) return WebSearchResult.Success(cached.hits)
                cache.remove(key)
            }
        }
        val result = delegate.search(clean, n)
        if (result is WebSearchResult.Success && result.hits.isNotEmpty()) {
            synchronized(cache) {
                cache[key] = Entry(result.hits, nowMs() + ttlMs)
            }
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

    private suspend fun queryEndpoint(api: HttpUrl, lang: String, query: String, count: Int): WebSearchResult =
        withContext(Dispatchers.IO) {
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
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val code = when (resp.code) {
                            429 -> "rate_limited"
                            in 500..599 -> "server_error"
                            else -> "http_${resp.code}"
                        }
                        return@withContext WebSearchResult.Failure(code, "Wikipedia search returned HTTP ${resp.code}.")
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
