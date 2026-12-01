package dev.pocketagent.llm.http

import dev.pocketagent.agent.NetworkStallPhase
import dev.pocketagent.agent.NetworkStallState
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.RetryPolicy
import dev.pocketagent.llm.Turn
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

/**
 * The transport every non-OpenAI adapter shares: one blocking worker per call with the same
 * cancel/`await` linearization as [dev.pocketagent.llm.okhttp.OkHttpChatClient], the same
 * [RetryPolicy], the same whole-call deadline, the same no-redirect/no-transport-retry rules, and
 * the same error mapping. A [WireProtocol] only supplies the URL path, the headers, the body and
 * the 2xx parser, so Anthropic and Gemini differ in nothing else.
 *
 * Only non-stream requests are supported: the planner needs one plain-text reply, and both provider
 * protocols have a simpler non-stream shape.
 */
internal class WireClient(
    baseUrl: String,
    private val protocol: WireProtocol,
    private val http: OkHttpClient = DEFAULT_WIRE_CLIENT,
    private val slowThresholdMs: Long = DEFAULT_WIRE_SLOW_THRESHOLD_MS,
    private val onStallStateChanged: ((NetworkStallState?) -> Unit)? = null,
) : ChatClient {

    private val base: HttpUrl = run {
        val normalized = if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/"
        normalized.toHttpUrl()
    }

    override fun start(request: ChatRequest): PendingTurn = PendingCall(request).start()

    /**
     * Non-streaming transport: the listener would never be called, and forwarding it silently would
     * hide that. The request itself is still the only thing that decides (a stream request is
     * rejected in [PendingCall.execute]); this overload only exists so the type is explicit.
     */
    override fun start(request: ChatRequest, listener: dev.pocketagent.llm.TurnListener): PendingTurn = start(request)

    private inner class PendingCall(private val request: ChatRequest) : PendingTurn {

        private val deadlineAt: Long = deadlineNanos(request.timeoutMs)
        private val cancelled = AtomicBoolean(false)
        private val done = CountDownLatch(1)

        @Volatile
        private var activeCall: Call? = null

        @Volatile
        private var watchdogFuture: ScheduledFuture<*>? = null

        @Volatile
        private var lastPublishedStall: NetworkStallState? = null

        @Volatile
        private var publishedTurn: Turn? = null

        @Volatile
        private var publishedFailure: LlmError? = null

        private val worker = Thread({ executeSafely() }, "pocket-agent-llm-call").apply { isDaemon = true }

        fun start(): PendingTurn {
            worker.start()
            return this
        }

        override fun await(): Turn {
            while (true) {
                try {
                    done.await()
                    break
                } catch (e: InterruptedException) {
                    cancel()
                    Thread.currentThread().interrupt()
                    throw LlmError.Cancelled()
                }
            }
            if (cancelled.get()) throw LlmError.Cancelled()
            val failure = publishedFailure
            if (failure != null) {
                if (cancelled.get()) throw LlmError.Cancelled()
                throw failure
            }
            val result = publishedTurn
                ?: throw LlmError.Malformed("internal error: the call finished without a result")
            if (cancelled.get()) throw LlmError.Cancelled()
            return result
        }

        override fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            watchdogFuture?.cancel(false)
            activeCall?.cancel()
            notifyStall(null)
            worker.interrupt()
            done.countDown()
            if (Thread.currentThread() !== worker) {
                try {
                    worker.join(CANCEL_JOIN_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        private fun notifyStall(state: NetworkStallState?) {
            if (lastPublishedStall == state) return
            lastPublishedStall = state
            onStallStateChanged?.let { cb -> runCatching { cb(state) } }
        }

        private fun executeSafely() {
            try {
                publishedTurn = execute()
            } catch (e: LlmError) {
                publishedFailure = if (cancelled.get()) LlmError.Cancelled() else redact(e)
            } catch (e: InterruptedException) {
                publishedFailure = LlmError.Cancelled()
            } catch (e: Exception) {
                // Never copy an arbitrary exception message: it can carry a header value (the key).
                publishedFailure = LlmError.Malformed("internal ${e.javaClass.simpleName}")
            } finally {
                done.countDown()
            }
        }

        /**
         * The key may appear in a server's error body, in a 200 envelope we reject, or in a parse
         * detail; every outward error text passes through here. Substitution, not truncation.
         */
        private fun redact(error: LlmError): LlmError = when (error) {
            is LlmError.Http -> LlmError.Http(error.code, protocol.redact(error.body), error.attempts)
            is LlmError.Malformed -> LlmError.Malformed(detail(error, "malformed: ").let(protocol::redact))
            is LlmError.Truncated -> LlmError.Truncated(detail(error, "truncated: ").let(protocol::redact))
            is LlmError.Tls -> LlmError.Tls(detail(error, "tls: ").let(protocol::redact))
            else -> error
        }

        /** The LlmError constructors already prefix their detail; do not stack a second one. */
        private fun detail(error: LlmError, prefix: String): String =
            error.message.orEmpty().removePrefix(prefix)

        /** Request construction is the one place OkHttp throws with the header value in the message. */
        private fun buildRequest(endpoint: HttpUrl, payload: String): Request = try {
            // Before the protocol can attach the credential: the resolved URL must still belong to the configured
            // tenant path. The model-id validator is the first line; this check also covers a protocol path bug.
            if (!dev.pocketagent.model.Providers.endpointWithinBase(base.toString(), endpoint.toString())) {
                throw LlmError.Malformed("endpoint leaves the configured base path")
            }
            val builder = Request.Builder().url(endpoint).post(payload.toRequestBody(JSON_MEDIA_TYPE))
            protocol.applyHeaders(builder)
            builder.build()
        } catch (e: IllegalArgumentException) {
            throw LlmError.Malformed("the request headers are not valid")
        }

        private fun execute(): Turn {
            if (request.stream) throw LlmError.Malformed("this adapter supports non-stream requests only")
            val path = protocol.endpointPath(request.model)
            val endpoint = base.resolve(path)
                ?: throw LlmError.Malformed("cannot resolve '$path' against the configured base URL")
            val payload = protocol.encode(request)
            val client = http.newBuilder()
                // A delegating selector gives this call a fresh RouteDatabase (see OkHttpChatClient).
                .proxySelector(DelegatingProxySelector(http.proxySelector))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor(RETRY_AFTER_SHIELD)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build()

            var attempt = 0
            var stallRetries = 0
            try {
                while (true) {
                    attempt++
                    if (cancelled.get()) throw LlmError.Cancelled()
                    val remainingMs = remainingMillis(deadlineAt)
                    if (remainingMs <= 0L) throw LlmError.Timeout()
                    val call = client.newCall(buildRequest(endpoint, payload))
                    activeCall = call
                    if (remainingMs != NO_DEADLINE) {
                        call.timeout().timeout(remainingMs, TimeUnit.MILLISECONDS)
                    }
                    if (cancelled.get()) {
                        call.cancel()
                        throw LlmError.Cancelled()
                    }
                    val startNanos = System.nanoTime()
                    startSlowWatchdog(startNanos, stallRetries, request.model)
                    val response = try {
                        call.execute()
                    } catch (e: IOException) {
                        watchdogFuture?.cancel(false)
                        val err = asLlmError(e)
                        if (err is LlmError.Timeout || err is LlmError.Truncated) {
                            evictPoolSafely(client)
                            if (!cancelled.get() && stallRetries < 1 && remainingMillis(deadlineAt) > 100L) {
                                stallRetries++
                                val sec = ((System.nanoTime() - startNanos) / 1_000_000_000L).toInt().coerceAtLeast(1)
                                notifyStall(NetworkStallState(NetworkStallPhase.Reconnecting, sec, stallRetries, request.model))
                                continue
                            }
                        }
                        throw err
                    }
                    try {
                        response.use { received ->
                            val code = received.code
                            if (isRetryable(code) && attempt < RetryPolicy.MAX_ATTEMPTS) {
                                received.body?.close()
                                val delayMs = retryDelayMillis(received, attempt)
                                if (cancelled.get()) throw LlmError.Cancelled()
                                val remainingBeforeSleep = remainingMillis(deadlineAt)
                                if (remainingBeforeSleep <= 0L || remainingBeforeSleep < delayMs) throw LlmError.Timeout()
                                try {
                                    Thread.sleep(delayMs)
                                } catch (e: InterruptedException) {
                                    throw LlmError.Cancelled()
                                }
                                return@use
                            }
                            if (code !in 200..299) {
                                throw LlmError.Http(code, protocol.redact(readErrorBody(received)), attempt)
                            }
                            val payloadText = try {
                                decodeUtf8Strict(readBodyCapped(received.body ?: throw LlmError.Empty()), "response body")
                            } catch (e: LlmError) {
                                if (e is LlmError.Timeout || e is LlmError.Truncated) {
                                    evictPoolSafely(client)
                                }
                                throw e
                            }
                            val turn = protocol.parse(payloadText, attempt)
                            if (remainingMillis(deadlineAt) <= 0L) throw LlmError.Timeout()
                            return turn
                        }
                    } finally {
                        watchdogFuture?.cancel(false)
                    }
                }
            } finally {
                watchdogFuture?.cancel(false)
                notifyStall(null)
            }
        }

        private fun startSlowWatchdog(startNanos: Long, retryCount: Int, model: String) {
            watchdogFuture?.cancel(false)
            if (slowThresholdMs <= 0L || onStallStateChanged == null) return
            val tickMs = (slowThresholdMs / 4L).coerceIn(25L, 250L)
            watchdogFuture = WIRE_WATCHDOG_EXECUTOR.scheduleWithFixedDelay({
                if (cancelled.get() || done.count == 0L) return@scheduleWithFixedDelay
                val elapsed = System.nanoTime() - startNanos
                if (elapsed >= slowThresholdMs.coerceAtMost(NO_DEADLINE / 1_000_000L) * 1_000_000L) {
                    val sec = (elapsed / 1_000_000_000L).toInt().coerceAtLeast(1)
                    notifyStall(NetworkStallState(NetworkStallPhase.WaitingFirstByte, sec, retryCount, model))
                }
            }, tickMs, tickMs, TimeUnit.MILLISECONDS)
        }

        private fun deadlineNanos(timeoutMs: Long): Long {
            if (timeoutMs <= 0L) return NO_DEADLINE
            val millis = timeoutMs.coerceAtMost(NO_DEADLINE / 1_000_000L)
            return System.nanoTime() + millis * 1_000_000L
        }

        private fun remainingMillis(deadlineAt: Long): Long =
            if (deadlineAt == NO_DEADLINE) NO_DEADLINE
            else (deadlineAt - System.nanoTime()) / 1_000_000L

        private fun asLlmError(e: IOException): LlmError = when {
            cancelled.get() -> LlmError.Cancelled()
            e is InterruptedIOException -> LlmError.Timeout()
            isTlsFailure(e) -> LlmError.Tls(tlsDetail(e))
            else -> LlmError.Truncated("request I/O failed: ${e.message ?: e.javaClass.simpleName}")
        }

        private fun isRetryable(code: Int): Boolean =
            code == 429 || code == 500 || code == 502 || code == 503 || code == 504

        private fun retryDelayMillis(response: Response, attempt: Int): Long {
            val raw = (response.header(RETRY_AFTER_HEADER) ?: response.header("Retry-After"))?.trim()
            val seconds = if (raw != null && raw.isNotEmpty() && raw.all { it in '0'..'9' }) raw.toLongOrNull() else null
            if (seconds != null) {
                return seconds.coerceAtMost(RetryPolicy.RETRY_AFTER_CAP_MS / 1000) * 1000
            }
            return 200L shl (attempt - 1)
        }

        private fun readBodyCapped(body: ResponseBody): ByteArray {
            val source = body.source()
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = try {
                    source.read(chunk, 0, chunk.size)
                } catch (e: IOException) {
                    throw asLlmError(e)
                }
                if (read == -1) break
                total += read
                if (total > MAX_BODY_BYTES) throw LlmError.Malformed("response body exceeds 8 MiB")
                out.write(chunk, 0, read)
            }
            return out.toByteArray()
        }

        private fun readErrorBody(response: Response): String {
            val body = response.body ?: return ""
            val source = body.source()
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0L
            try {
                while (total < MAX_ERROR_BODY_BYTES) {
                    val wanted = minOf(chunk.size.toLong(), MAX_ERROR_BODY_BYTES - total).toInt()
                    val read = source.read(chunk, 0, wanted)
                    if (read == -1) break
                    out.write(chunk, 0, read)
                    total += read
                }
            } catch (e: IOException) {
                // Diagnostic only; keep what arrived.
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}

internal val JSON_MEDIA_TYPE = "application/json".toMediaType()

/** See [dev.pocketagent.llm.okhttp]: OkHttp re-sends 503 + Retry-After: 0 on its own; we own retries. */
private const val RETRY_AFTER_HEADER = "X-PA-Retry-After"

private val RETRY_AFTER_SHIELD = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    val retryAfter = response.header("Retry-After")
    if (response.code == 503 && retryAfter != null) {
        response.newBuilder().removeHeader("Retry-After").header(RETRY_AFTER_HEADER, retryAfter).build()
    } else {
        response
    }
}

private const val NO_DEADLINE = Long.MAX_VALUE
private const val MAX_BODY_BYTES = 8L * 1024 * 1024
private const val MAX_ERROR_BODY_BYTES = 8L * 1024 * 1024
private const val CANCEL_JOIN_MS = 1_000L
private const val CONNECT_TIMEOUT_MS = 15_000L
private const val WRITE_TIMEOUT_MS = 30_000L
private const val DEFAULT_WIRE_SLOW_THRESHOLD_MS = 12_000L

private val WIRE_WATCHDOG_EXECUTOR = Executors.newScheduledThreadPool(1) { r ->
    Thread(r, "pocket-agent-wire-watchdog").apply { isDaemon = true }
}

private val WIRE_EVICT_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
    Thread(r, "pocket-agent-wire-evict").apply { isDaemon = true }
}

private fun evictPoolSafely(client: OkHttpClient) {
    WIRE_EVICT_EXECUTOR.execute {
        runCatching { client.connectionPool.evictAll() }
    }
}

/** Shared transport client with bounded connect/write timeouts; read timeout stays governed by request deadline. */
internal val DEFAULT_WIRE_CLIENT: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .build()

internal fun decodeUtf8Strict(bytes: ByteArray, what: String): String {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        throw LlmError.Malformed("invalid UTF-8 in the $what")
    }
}

/** A handshake/certificate failure anywhere in the cause chain (OkHttp may wrap JSSE errors). */
internal fun isTlsFailure(error: Throwable): Boolean {
    var cause: Throwable? = error
    var depth = 0
    while (cause != null && depth++ < 8) {
        if (cause is SSLException || cause is GeneralSecurityException) return true
        cause = cause.cause
    }
    return false
}

internal fun tlsDetail(error: Throwable): String {
    val parts = ArrayList<String>(3)
    var cause: Throwable? = error
    var depth = 0
    while (cause != null && depth++ < 4) {
        parts.add("${cause.javaClass.simpleName}: ${cause.message}")
        cause = cause.cause
    }
    return parts.joinToString(" <- ")
}

private class DelegatingProxySelector(private val delegate: ProxySelector) : ProxySelector() {
    override fun select(uri: URI?): MutableList<Proxy>? = delegate.select(uri)

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        delegate.connectFailed(uri, sa, ioe)
    }
}
