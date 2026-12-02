package dev.pocketagent.llm.okhttp

import dev.pocketagent.agent.NetworkStallPhase
import dev.pocketagent.agent.NetworkStallState
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.RetryPolicy
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.TurnListener
import dev.pocketagent.llm.Usage
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.HashSet
import java.util.TreeMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlin.math.floor

/**
 * Hand-written OpenAI-compatible Chat Completions client for the M0-D adapter contract.
 *
 * - One blocking worker thread per call. `cancel()` is idempotent and linearized with `await()`:
 *   an await that returns after cancel() completed throws [LlmError.Cancelled], and interrupting a
 *   thread blocked in `await()` counts as cancel(). A bounded join releases the worker thread.
 * - OkHttp only; JSON via org.json (provided by the Android framework at runtime, zero APK cost).
 *   Transport-level retries are disabled (`retryOnConnectionFailure(false)`), so `attempts` equals
 *   the HTTP requests that actually reached the server.
 * - Redirects are never followed; the Authorization header only ever goes to the configured URL.
 * - Retry policy is exactly [RetryPolicy]: 429/500/502/503/504 only (408 is not retried), max 3
 *   attempts, Retry-After seconds capped at 2 s (0 = immediate, anything non-numeric/negative/
 *   overflowing falls back to 200/400 ms). Never retried: other 4xx, Timeout, Cancelled, Malformed,
 *   Truncated, Tls.
 * - [ChatRequest.timeoutMs] is a whole-call deadline measured from `start()` (serialization
 *   included) across ALL attempts and back-offs. Each attempt's OkHttp call timeout is the
 *   remaining budget, a back-off that cannot fit fails with [LlmError.Timeout] instead of sleeping,
 *   and the deadline is re-checked before a parsed Turn is published.
 * - Protocol hardening: strict field types (no optString coercion), arguments validated by
 *   [StrictJson] (exactly one JSON object, no trailing data, no duplicate keys, no lenient syntax),
 *   strict UTF-8, limits (1 MiB SSE line, 8 MiB body, 64 KiB arguments), no choice deltas after
 *   finish_reason, `error` objects inside a 200 stream are Malformed, and a socket drop *after*
 *   finish_reason is a success. TLS handshake / certificate failures map to [LlmError.Tls].
 */
class OkHttpChatClient(
    baseUrl: String,
    private val apiKey: String,
    private val http: OkHttpClient = defaultHttpClient(),
    /**
     * Sent as `reasoning_effort` in the request body when set (THINK: DeepSeek takes "high"). Only
     * the caller that knows the provider sets it: an unknown field would be rejected elsewhere.
     */
    private val reasoningEffort: String? = null,
    /**
     * Inter-chunk stall budget (in ms) for streaming bodies: 15-18s of effective content silence terminates
     * half-open streams (0 disables chunk idle checks for tests). Keep-alive comments never reset this deadline.
     */
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    /**
     * Absolute budget from attempt start to the first effective SSE byte (<=20s).
     */
    private val firstByteTimeoutMs: Long = FIRST_BYTE_TIMEOUT_MS,
    private val retryWithoutReasoningEffort: Boolean = false,
    /**
     * Ordered fallback values for `reasoning_effort` when a provider returns HTTP 400 refusing the initial value
     * (e.g. `"none"` -> `"low"` -> omitted when [retryWithoutReasoningEffort] is true).
     */
    private val reasoningEffortFallbacks: List<String> = emptyList(),
    /** Threshold (ms) after which a silent stream emits [NetworkStallState] for UI feedback (default 12s). */
    private val slowThresholdMs: Long = DEFAULT_SLOW_THRESHOLD_MS,
    /** Optional callback for structured network stall / reconnect state updates. */
    private val onStallStateChanged: ((NetworkStallState?) -> Unit)? = null,
    /** Bounded idempotent reconnect retries after a half-open / TTFB stall (with connection pool eviction). */
    private val maxStallRetries: Int = 0,
) : ChatClient {

    /** The configured base URL, kept for the refusal memory's key (a20). */
    private val baseUrlKey: String = baseUrl

    private val endpoint: HttpUrl = run {
        val base = if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/"
        base.toHttpUrl().resolve("chat/completions")
            ?: throw IllegalArgumentException("cannot resolve chat/completions against '$baseUrl'")
    }

    companion object {
        private val endpointsWithoutEffort = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val refusedEffortValues = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** The shared transport a production client uses; a replay supplies its own. */
        fun defaultHttpClient(): OkHttpClient = DEFAULT_HTTP_CLIENT

        /** Tests only: clears process-wide `reasoning_effort` refusal memory between cases. */
        internal fun forgetRefusedEffortsForTests() {
            endpointsWithoutEffort.clear()
            refusedEffortValues.clear()
        }
    }

    override fun start(request: ChatRequest): PendingTurn = PendingCall(request, null).start()

    /** A listener makes the reasoning pieces visible while the answer arrives (THINK). */
    override fun start(request: ChatRequest, listener: TurnListener): PendingTurn =
        PendingCall(request, listener).start()

    private inner class PendingCall(
        private val request: ChatRequest,
        private val listener: TurnListener?,
    ) : PendingTurn {

        /** Whole-call deadline in [System.nanoTime] units, measured from start(). */
        private val deadlineAt: Long = deadlineNanos(request.timeoutMs)

        private val cancelled = AtomicBoolean(false)
        private val done = CountDownLatch(1)

        @Volatile
        private var activeCall: Call? = null

        @Volatile
        private var watchdogFuture: ScheduledFuture<*>? = null

        @Volatile
        private var attemptFirstByteDeadlineNanos: Long = NO_DEADLINE

        @Volatile
        private var progressDeadlineNanos: Long = NO_DEADLINE

        @Volatile
        private var lastProgressNanos: Long = 0L

        @Volatile
        private var effectiveChunkSeen: Boolean = false

        @Volatile
        private var responseBodySeen: Boolean = false

        @Volatile
        private var effectiveOutputEmitted: Boolean = false

        @Volatile
        private var stallTimeoutKind: String? = null

        @Volatile
        private var stallRetryCount: Int = 0

        @Volatile
        private var lastPublishedStall: NetworkStallState? = null

        private fun startAttemptWatchdogIfNeeded() = startAttemptWatchdog()

        // Written by the worker (or cancel's publication conversion) before done.countDown(), so
        // await() sees them through the latch's happens-before edge; reads are lock-free so the
        // final cancel check sits as close as possible to the return.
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
                    // Interrupting a thread blocked in await() counts as cancel(). cancel() runs
                    // before the interrupt status is restored so its worker join is not aborted.
                    cancel()
                    Thread.currentThread().interrupt()
                    throw LlmError.Cancelled()
                }
            }
            if (cancelled.get()) throw LlmError.Cancelled()
            val failure = publishedFailure
            val result = publishedTurn
            if (failure != null) {
                if (cancelled.get()) throw LlmError.Cancelled()
                throw failure
            }
            if (result == null) {
                throw LlmError.Malformed("internal error: the call finished without a result")
            }
            // Final check as close to the return as possible: a cancel() that raced with this
            // decision must win, never a Turn.
            if (cancelled.get()) throw LlmError.Cancelled()
            return result
        }

        override fun cancel() {
            // First statement: the linearization point for "no Turn after cancel()".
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
            val prev = lastPublishedStall
            if (prev == state) return
            lastPublishedStall = state
            onStallStateChanged?.let { cb -> runCatching { cb(state) } }
        }

        private fun executeSafely() {
            try {
                publishedTurn = execute()
            } catch (e: LlmError) {
                // Contract: once cancel() happened, every await observes Cancelled, never an error
                // that the cancellation itself produced.
                publishedFailure = if (cancelled.get()) LlmError.Cancelled() else redact(e)
            } catch (e: InterruptedException) {
                publishedFailure = LlmError.Cancelled()
            } catch (e: Exception) {
                // await() must only ever throw LlmError; surface internal bugs as Malformed, with no
                // copied message (a header value — the key — can be inside one).
                publishedFailure = LlmError.Malformed("internal ${e.javaClass.simpleName}")
            } finally {
                done.countDown()
            }
        }

        /**
         * The key may sit in a server's error body or in a rejected 200 envelope; every outward error
         * text is rewritten so it cannot travel. Substitution, not truncation.
         */
        private fun redact(error: LlmError): LlmError = when (error) {
            is LlmError.Http -> LlmError.Http(error.code, redactSecret(error.body), error.attempts)
            is LlmError.Malformed -> LlmError.Malformed(redactSecret(detail(error, "malformed: ")))
            is LlmError.Truncated -> LlmError.Truncated(redactSecret(detail(error, "truncated: ")))
            is LlmError.Tls -> LlmError.Tls(redactSecret(detail(error, "tls: ")))
            else -> error
        }

        /** The LlmError constructors already prefix their detail; do not stack a second one. */
        private fun detail(error: LlmError, prefix: String): String =
            error.message.orEmpty().removePrefix(prefix)

        /** See [redactSecretValue]: the key plain, JSON-escaped, or cut in half by a cap. */
        private fun redactSecret(text: String): String =
            if (apiKey.isEmpty()) text else redactSecretValue(text, apiKey)

        /** `(baseUrl, model)` for the refusal memory: the same endpoint and model is the same provider decision. */
        private val key: String get() = baseUrlKey + "\u0000" + request.model

        private fun execute(): Turn {
            // a20: what this call will ask for. "required" is the request's own answer unless this (baseUrl, model)
            // has already refused it once, in which case the same call goes out as "auto" from the start.
            val wantsRequired = request.requireToolUse && request.tools.isNotEmpty()
            // A key this process saw refused goes out as "auto" explicitly: leaving it null would let `encode` read
            // `requireToolUse` again and ask for the very thing that was refused.
            var toolChoice: String? = when {
                !wantsRequired -> null
                RefusesRequiredToolChoice.mayUseRequired(key) -> "required"
                else -> "auto"
            }
            val effortCandidates = buildList {
                if (!reasoningEffort.isNullOrBlank()) add(reasoningEffort)
                reasoningEffortFallbacks.filter { it.isNotBlank() && it !in this }.forEach(::add)
            }
            var effortIndex = 0
            fun nextAllowedEffort(): String? {
                if (retryWithoutReasoningEffort && baseUrlKey in endpointsWithoutEffort) return null
                while (effortIndex < effortCandidates.size) {
                    val candidate = effortCandidates[effortIndex++]
                    if (!retryWithoutReasoningEffort || "$baseUrlKey\u0000$candidate" !in refusedEffortValues) {
                        return candidate
                    }
                }
                return null
            }
            var effort = nextAllowedEffort()
            var payload = RequestJson.encode(request, effort, toolChoice)
            var droppedRequired = false
            // Watchdog enforces firstByteTimeoutMs and idleTimeoutMs independently; OkHttp's readTimeout is only a
            // socket safety net and must use maxOrNull() so a shorter idleTimeoutMs never kills a slow first byte early.
            val socketReadBudget = if (request.stream) {
                listOf(idleTimeoutMs, firstByteTimeoutMs).filter { it > 0L }.maxOrNull()
            } else {
                null
            }
            val client = http.newBuilder()
                // A streaming call fails when the provider goes silent, not only at the overall deadline.
                .apply { if (socketReadBudget != null) readTimeout(socketReadBudget, TimeUnit.MILLISECONDS) }
                // A delegating wrapper changes the selector identity, which makes OkHttp create a
                // fresh RouteDatabase for this client. Otherwise a route marked failed by a
                // cancelled connect is postponed for every later call sharing the caller's client
                // (and with retryOnConnectionFailure(false) it is never retried), so subsequent
                // calls would try only the remaining address (e.g. ::1 for localhost) and fail.
                .proxySelector(DelegatingProxySelector(http.proxySelector))
                .followRedirects(false)
                .followSslRedirects(false)
                // Contract: no hidden transport retries, attempts counts real requests.
                .retryOnConnectionFailure(false)
                // OkHttp re-sends 503 + Retry-After: 0 by itself; the contract owns retries.
                .addNetworkInterceptor(RETRY_AFTER_SHIELD)
                // Each attempt is bounded by the remaining whole-call budget (Call.timeout below).
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build()

            var attempt = 0
            try {
                while (true) {
                    attempt++
                    if (cancelled.get()) throw LlmError.Cancelled()
                    val remainingMs = remainingMillis(deadlineAt)
                    if (remainingMs <= 0L) throw LlmError.Timeout()
                    val outgoing = try {
                        Request.Builder()
                            .url(endpoint)
                            .header("Authorization", "Bearer $apiKey")
                            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                            .build()
                    } catch (e: IllegalArgumentException) {
                        // Never copy the message: OkHttp's header validation quotes the value (the key).
                        throw LlmError.Malformed("the request headers are not valid")
                    }

                    val nowNanos = System.nanoTime()
                    lastProgressNanos = nowNanos
                    effectiveChunkSeen = false
                    responseBodySeen = false
                    effectiveOutputEmitted = false
                    stallTimeoutKind = null
                    attemptFirstByteDeadlineNanos = if (request.stream && firstByteTimeoutMs > 0L) {
                        nowNanos + millisToNanos(firstByteTimeoutMs)
                    } else {
                        NO_DEADLINE
                    }
                    progressDeadlineNanos = if (request.stream && idleTimeoutMs > 0L) {
                        nowNanos + millisToNanos(idleTimeoutMs)
                    } else {
                        NO_DEADLINE
                    }

                    val call = client.newCall(outgoing)
                    activeCall = call
                    if (remainingMs != NO_DEADLINE) {
                        call.timeout().timeout(remainingMs, TimeUnit.MILLISECONDS)
                    }
                    if (cancelled.get()) {
                        call.cancel()
                        throw LlmError.Cancelled()
                    }
                    startAttemptWatchdog()
                    try {
                        val response = try {
                            call.execute()
                        } catch (e: IOException) {
                            throw mapAttemptIoError(e, duringBody = false)
                        }
                        response.use { received ->
                            val code = received.code
                            if (isRetryable(code) && attempt < RetryPolicy.MAX_ATTEMPTS) {
                                received.body?.close()
                                val delayMs = retryDelayMillis(received, attempt)
                                if (cancelled.get()) throw LlmError.Cancelled()
                                val remainingBeforeSleep = remainingMillis(deadlineAt)
                                // Contract: the deadline spans the back-off; never sleep past it.
                                if (remainingBeforeSleep <= 0L || remainingBeforeSleep < delayMs) {
                                    throw LlmError.Timeout("backoff")
                                }
                                try {
                                    Thread.sleep(delayMs)
                                } catch (e: InterruptedException) {
                                    throw LlmError.Cancelled()
                                }
                                return@use
                            }
                            if (code !in 200..299) {
                                val errorBody = readErrorBody(received)
                                if (code == 400 && retryWithoutReasoningEffort && effort != null &&
                                    refusesReasoningEffort(errorBody)
                                ) {
                                    refusedEffortValues += "$baseUrlKey\u0000$effort"
                                    val next = nextAllowedEffort()
                                    if (next == null) endpointsWithoutEffort += baseUrlKey
                                    effort = next
                                    payload = RequestJson.encode(request, effort, toolChoice)
                                    return@use
                                }
                                // a20: exactly one fallback, and only for the case it exists for — a provider that will not
                                // take "required". Anything else (auth, quota, a bad field of ours, 5xx, a timeout) keeps its
                                // path and its attempt count: this must not become a second retry loop.
                                if (code in 400..499 && !droppedRequired && toolChoice == "required" &&
                                    RequestJson.refusesRequiredToolChoice(errorBody)
                                ) {
                                    droppedRequired = true
                                    RefusesRequiredToolChoice.remember(key)
                                    toolChoice = "auto"
                                    payload = RequestJson.encode(request, effort, toolChoice)
                                    // The refused request counted: `attempts` is "HTTP requests made", and two were made.
                                    return@use
                                }
                                throw LlmError.Http(code, errorBody, attempt)
                            }
                            val turn = if (request.stream) parseStream(received, attempt)
                            else parseNonStream(received, attempt)
                            // Contract: the deadline is checked before publishing a Turn.
                            if (remainingMillis(deadlineAt) <= 0L) throw LlmError.Timeout()
                            notifyStall(null)
                            return turn
                        }
                    } catch (e: LlmError) {
                        watchdogFuture?.cancel(false)
                        if (cancelled.get()) throw LlmError.Cancelled()
                        val kind = stallTimeoutKind
                        val resolved = if (kind != null && e is LlmError.Cancelled) {
                            LlmError.Timeout(kind)
                        } else {
                            e
                        }
                        if (resolved is LlmError.Timeout || resolved is LlmError.Truncated) {
                            evictPoolSafely(client)
                        }
                        val canRecoverHalfOpen = request.stream &&
                            !effectiveOutputEmitted &&
                            stallRetryCount < maxStallRetries &&
                            (resolved is LlmError.Truncated ||
                                (resolved is LlmError.Timeout &&
                                    (stallTimeoutKind == "first-byte" || resolved.phase == "first-byte"))) &&
                            remainingMillis(deadlineAt) > 100L
                        if (canRecoverHalfOpen) {
                            stallRetryCount++
                            val waitedSec = ((System.nanoTime() - lastProgressNanos) / 1_000_000_000L)
                                .toInt().coerceAtLeast(1)
                            notifyStall(
                                NetworkStallState(
                                    phase = NetworkStallPhase.Reconnecting,
                                    waitedSeconds = waitedSec,
                                    retryCount = stallRetryCount,
                                    detail = resolved.message,
                                ),
                            )
                            continue
                        }
                        throw resolved
                    } finally {
                        watchdogFuture?.cancel(false)
                    }
                }
            } finally {
                watchdogFuture?.cancel(false)
                notifyStall(null)
            }
        }

        private fun startAttemptWatchdog() {
            watchdogFuture?.cancel(false)
            if (!request.stream) return
            val hasStallBudget = idleTimeoutMs > 0L || firstByteTimeoutMs > 0L || slowThresholdMs > 0L
            if (!hasStallBudget) return
            val minBudget = listOfNotNull(
                slowThresholdMs.takeIf { it > 0L },
                idleTimeoutMs.takeIf { it > 0L },
                firstByteTimeoutMs.takeIf { it > 0L },
            ).minOrNull() ?: 250L
            val tickMs = (minBudget / 4L).coerceIn(15L, 250L)
            watchdogFuture = SSE_WATCHDOG_EXECUTOR.scheduleWithFixedDelay({
                if (cancelled.get() || done.count == 0L) return@scheduleWithFixedDelay
                val now = System.nanoTime()
                val fbDeadline = attemptFirstByteDeadlineNanos
                val idleDeadline = progressDeadlineNanos
                if (!effectiveChunkSeen && !responseBodySeen && fbDeadline != NO_DEADLINE) {
                    if (now >= fbDeadline) {
                        if (stallTimeoutKind == null) stallTimeoutKind = "first-byte"
                        activeCall?.cancel()
                        return@scheduleWithFixedDelay
                    }
                } else if (idleDeadline != NO_DEADLINE && now >= idleDeadline) {
                    if (stallTimeoutKind == null) {
                        stallTimeoutKind = "idle"
                    }
                    activeCall?.cancel()
                    return@scheduleWithFixedDelay
                }
                if (slowThresholdMs > 0L && now - lastProgressNanos >= millisToNanos(slowThresholdMs)) {
                    val waitedSec = ((now - lastProgressNanos) / 1_000_000_000L).toInt().coerceAtLeast(1)
                    val phase = if (!effectiveChunkSeen) NetworkStallPhase.WaitingFirstByte else NetworkStallPhase.Stalled
                    notifyStall(
                        NetworkStallState(
                            phase = phase,
                            waitedSeconds = waitedSec,
                            retryCount = stallRetryCount,
                            detail = request.model,
                        ),
                    )
                }
            }, tickMs, tickMs, TimeUnit.MILLISECONDS)
        }

        private fun mapAttemptIoError(e: IOException, duringBody: Boolean): LlmError {
            if (cancelled.get()) return LlmError.Cancelled()
            stallTimeoutKind?.let { kind -> return LlmError.Timeout(kind) }
            return asLlmError(e, duringBody)
        }

        private fun nextProgressDeadline(): Long =
            if (idleTimeoutMs > 0) deadlineNanos(idleTimeoutMs) else NO_DEADLINE

        private fun millisToNanos(millis: Long): Long =
            millis.coerceAtMost(NO_DEADLINE / 1_000_000L) * 1_000_000L

        /** [System.nanoTime] value of the whole-call deadline, or [NO_DEADLINE] when disabled. */
        private fun deadlineNanos(timeoutMs: Long): Long {
            if (timeoutMs <= 0L) return NO_DEADLINE
            val millis = timeoutMs.coerceAtMost(NO_DEADLINE / 1_000_000L)
            return System.nanoTime() + millis * 1_000_000L
        }

        private fun remainingMillis(deadlineAt: Long): Long =
            if (deadlineAt == NO_DEADLINE) NO_DEADLINE
            else (deadlineAt - System.nanoTime()) / 1_000_000L

        /** InterruptedIOException covers SocketTimeoutException; both mean "no byte in time". */
        private fun isTimeout(e: IOException): Boolean =
            e is InterruptedIOException || (e.cause as? InterruptedIOException != null)

        private fun asLlmError(e: IOException, duringBody: Boolean): LlmError = when {
            cancelled.get() -> LlmError.Cancelled()
            // A socket read that timed out is the provider going silent: the first body byte has its own check in
            // `nextByte`, so by the time a read fails the body had started and stopped.
            e is InterruptedIOException -> LlmError.Timeout(if (duringBody) "idle" else "first-byte")
            isTlsFailure(e) -> LlmError.Tls(tlsDetail(e))
            else -> LlmError.Truncated(
                "${if (duringBody) "response body" else "request"} I/O failed: " +
                    (e.message ?: e.javaClass.simpleName),
            )
        }

        /** A handshake/certificate failure anywhere in the cause chain (OkHttp may wrap JSSE errors). */
        private fun isTlsFailure(error: Throwable): Boolean {
            var cause: Throwable? = error
            var depth = 0
            while (cause != null && depth++ < 8) {
                if (cause is SSLException || cause is GeneralSecurityException) return true
                cause = cause.cause
            }
            return false
        }

        private fun tlsDetail(error: Throwable): String {
            val parts = ArrayList<String>(3)
            var cause: Throwable? = error
            var depth = 0
            while (cause != null && depth++ < 4) {
                parts.add("${cause.javaClass.simpleName}: ${cause.message}")
                cause = cause.cause
            }
            return parts.joinToString(" <- ")
        }

        private fun isRetryable(code: Int): Boolean =
            code == 429 || code == 500 || code == 502 || code == 503 || code == 504

        /**
         * Retry-After is honour only as a plain non-negative integer number of seconds; HTTP-dates,
         * negative numbers, other syntax and overflows fall back to the 200/400 ms back-off.
         */
        private fun retryDelayMillis(response: Response, attempt: Int): Long {
            val raw = (response.header(RETRY_AFTER_HEADER) ?: response.header("Retry-After"))?.trim()
            val seconds = if (raw != null && raw.isNotEmpty() && raw.all { it in '0'..'9' }) {
                raw.toLongOrNull()
            } else {
                null
            }
            if (seconds != null) {
                val cappedSeconds = seconds.coerceAtMost(RetryPolicy.RETRY_AFTER_CAP_MS / 1000)
                return cappedSeconds * 1000
            }
            return 200L shl (attempt - 1)
        }

        /** Reads at most one full body; the 8 MiB cap is enforced from the byte stream. */
        private fun readBodyCapped(body: ResponseBody): ByteArray {
            val source = body.source()
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val read = try {
                    source.read(chunk, 0, chunk.size)
                } catch (e: IOException) {
                    throw asLlmError(e, duringBody = true)
                }
                if (read == -1) break
                total += read
                if (total > MAX_BODY_BYTES) throw LlmError.Malformed("response body exceeds 8 MiB")
                out.write(chunk, 0, read)
            }
            return out.toByteArray()
        }

        /** Error bodies are diagnostic: cap the read and decode leniently so the HTTP code survives. */
        private fun readErrorBody(response: Response): String {
            val body = response.body ?: return ""
            val source = body.source()
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0L
            try {
                while (total < MAX_BODY_BYTES) {
                    val wanted = minOf(chunk.size.toLong(), MAX_BODY_BYTES - total).toInt()
                    val read = source.read(chunk, 0, wanted)
                    if (read == -1) break
                    out.write(chunk, 0, read)
                    total += read
                }
            } catch (e: IOException) {
                // Keep whatever was received; Http.body is diagnostic only.
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }

        private fun parseStream(response: Response, attempt: Int): Turn {
            val body = response.body ?: throw LlmError.Empty()
            val reader = SseLineReader(
                body,
                // Headers alone do not start the stream: the first body byte has its own budget.
                firstByteDeadlineAt = if (firstByteTimeoutMs > 0L) attemptFirstByteDeadlineNanos else NO_DEADLINE,
            )

            val text = StringBuilder()
            var textSeen = false
            val reasoning = StringBuilder()
            var reasoningSeen = false
            var finishReason: String? = null
            // A row is shown and then persisted in plaintext history: a provider (or proxy) echoing
            // the bearer key inside reasoning must not get it there.
            val reasoningPieces = ReasoningPieces(apiKey) { piece ->
                reasoning.append(piece)
                reasoningSeen = true
                effectiveOutputEmitted = true
                // Contract: the listener sees exactly what the Turn will hold.
                if (!cancelled.get() && finishReason == null) runCatching { listener?.onReasoning(piece) }
            }
            var choiceSeen = false
            var usage: Usage? = null
            val toolCalls = TreeMap<Int, ToolCallAccumulator>()
            val pendingData = ArrayList<String>(1)
            var progressDeadline = if (idleTimeoutMs > 0) deadlineNanos(idleTimeoutMs) else NO_DEADLINE

            while (true) {
                val waitingFirstByte = !effectiveChunkSeen && !responseBodySeen && attemptFirstByteDeadlineNanos != NO_DEADLINE
                val readDeadline = if (waitingFirstByte) attemptFirstByteDeadlineNanos else progressDeadline
                val line = try {
                    reader.readLine(readDeadline, if (waitingFirstByte) "first-byte" else "idle")
                } catch (e: LlmError) {
                    if (e is LlmError.Timeout && stallTimeoutKind == null) {
                        stallTimeoutKind = e.phase
                    }
                    throw e
                } catch (e: IOException) {
                    // A socket *drop* after finish_reason is a success. A read that timed out is not
                    // a drop: the server still holds the connection and simply stopped talking,
                    // which the idle budget exists to fail.
                    if (finishReason != null && !isTimeout(e) && stallTimeoutKind == null) break
                    throw mapAttemptIoError(e, duringBody = true)
                }
                if (line == null) break
                if (!responseBodySeen) {
                    progressDeadline = nextProgressDeadline()
                    progressDeadlineNanos = progressDeadline
                    responseBodySeen = true
                }
                if (line.isEmpty()) {
                    if (pendingData.isEmpty()) continue
                    val payload = pendingData.joinToString("\n")
                    pendingData.clear()
                    if (payload == "[DONE]") break
                    // Strict syntax + exactly one value before org.json gets to be lenient.
                    StrictJson.requireDocument(payload, "SSE data", ::redactSecret)
                    val chunk = try {
                        JSONObject(payload)
                    } catch (e: JSONException) {
                        // Structural only: the payload can quote reasoning, and this message becomes
                        // an assistant row and a history line.
                        throw LlmError.Malformed("SSE data is not a JSON object (${payload.length} bytes)")
                    }
                    if (chunk.has("error") && !chunk.isNull("error")) {
                        // The provider's error text can echo reasoning (or a key): name it, not it.
                        throw LlmError.Malformed("error object inside a 200 stream")
                    }
                    val choices = strictArrayOrNull(chunk, "choices", "chunk")
                    if (choices != null && choices.length() > 0) {
                        // Contract: only a usage-only "choices": [] chunk and [DONE] may follow finish.
                        if (finishReason != null) throw LlmError.Malformed("choice delta after finish_reason")
                        for (position in 0 until choices.length()) {
                            val choice = choices.opt(position) as? JSONObject
                                ?: throw LlmError.Malformed("chunk.choices[$position] is not an object")
                            choiceSeen = true
                            val choiceIndex = strictIndexOrNull(
                                choice,
                                "index",
                                "chunk.choices[$position]",
                                required = false,
                            ) ?: 0
                            if (choiceIndex != 0) continue
                            // A second index-0 choice in one event, after the first carried finish:
                            // the Turn would hold reasoning the listener is forbidden to deliver.
                            if (finishReason != null) throw LlmError.Malformed("choice delta after finish_reason")
                            val delta = strictObjectOrNull(choice, "delta", "chunk.choices[$position]")
                            if (delta != null) {
                                val contentPiece = strictStringOrNull(delta, "content", "chunk.delta")
                                if (contentPiece != null && contentPiece.isNotEmpty()) {
                                    progressDeadline = nextProgressDeadline()
                                    progressDeadlineNanos = progressDeadline
                                    effectiveChunkSeen = true
                                    effectiveOutputEmitted = true
                                    lastProgressNanos = System.nanoTime()
                                    notifyStall(null)
                                    text.append(contentPiece)
                                    textSeen = true
                                    if (!cancelled.get() && finishReason == null) {
                                        runCatching { listener?.onText(contentPiece) }
                                    }
                                }
                                val rawReasoning = strictStringOrNull(delta, "reasoning", "chunk.delta")
                                    ?: strictStringOrNull(delta, "reasoning_content", "chunk.delta")
                                    ?: decodeDeltaReasoningDetails(delta)
                                if (!rawReasoning.isNullOrEmpty()) {
                                    progressDeadline = nextProgressDeadline()
                                    progressDeadlineNanos = progressDeadline
                                    effectiveChunkSeen = true
                                    effectiveOutputEmitted = true
                                    lastProgressNanos = System.nanoTime()
                                    notifyStall(null)
                                    reasoningPieces.onRaw(rawReasoning)
                                }
                                strictArrayOrNull(delta, "tool_calls", "chunk.delta")?.let { fragments ->
                                    if (fragments.length() > 0) {
                                        progressDeadline = nextProgressDeadline()
                                        progressDeadlineNanos = progressDeadline
                                        effectiveChunkSeen = true
                                        effectiveOutputEmitted = true
                                        lastProgressNanos = System.nanoTime()
                                        notifyStall(null)
                                        if (!cancelled.get()) runCatching { listener?.onToolDelta() }
                                    }
                                    for (fragmentIndex in 0 until fragments.length()) {
                                        val fragment = fragments.opt(fragmentIndex) as? JSONObject
                                            ?: throw LlmError.Malformed(
                                                "chunk.delta.tool_calls[$fragmentIndex] is not an object",
                                            )
                                        accumulateToolCall(fragment, fragmentIndex, toolCalls)
                                    }
                                }
                            }
                            strictStringOrNull(choice, "finish_reason", "chunk.choices[$position]")?.let {
                                // Anything held back for redaction is published before the listener
                                // closes: the finish chunk's own piece belongs to the Turn.
                                reasoningPieces.finish()
                                progressDeadline = nextProgressDeadline()
                                progressDeadlineNanos = progressDeadline
                                effectiveChunkSeen = true
                                lastProgressNanos = System.nanoTime()
                                notifyStall(null)
                                finishReason = it
                            }
                        }
                    }
                    strictObjectOrNull(chunk, "usage", "chunk")?.let { usage = decodeUsage(it) }
                } else if (line.startsWith(":")) {
                    continue // SSE comment / keep-alive.
                } else if (line.startsWith("data:")) {
                    var value = line.substring(5)
                    if (value.startsWith(" ")) value = value.substring(1)
                    pendingData.add(value)
                }
                // event:/id:/retry: fields carry nothing we need and are ignored.
            }

            // A cancel or a cut-short reply still returns what it had already shown.
            reasoningPieces.finish()
            val finalFinish = finishReason
            if (finalFinish != null) {
                val calls = finalizeToolCalls(toolCalls)
                val finalText = if (textSeen) text.toString() else null
                val finalReasoning = if (reasoningSeen) reasoning.toString() else null
                if (finalText == null && finalReasoning == null && calls.isEmpty()) throw LlmError.Empty()
                return Turn(
                    text = finalText,
                    reasoning = finalReasoning,
                    toolCalls = calls,
                    stop = stopReason(finalFinish),
                    usage = usage,
                    attempts = attempt,
                )
            }
            if (cancelled.get()) throw LlmError.Cancelled()
            if (!choiceSeen) throw LlmError.Empty()
            throw LlmError.Truncated("stream ended before any finish_reason")
        }

        private fun accumulateToolCall(
            fragment: JSONObject,
            fragmentIndex: Int,
            toolCalls: TreeMap<Int, ToolCallAccumulator>,
        ) {
            val path = "chunk.delta.tool_calls[$fragmentIndex]"
            val toolIndex = strictIndexOrNull(fragment, "index", path, required = true)!!
            val accumulator = toolCalls.getOrPut(toolIndex) { ToolCallAccumulator(toolIndex) }
            accumulator.id = mergeTag(
                incoming = strictStringOrNull(fragment, "id", path),
                current = accumulator.id,
                label = "$path.id",
            )
            val function = strictObjectOrNull(fragment, "function", path) ?: return
            val functionPath = "$path.function"
            accumulator.name = mergeTag(
                incoming = strictStringOrNull(function, "name", functionPath),
                current = accumulator.name,
                label = "$functionPath.name",
            )
            strictStringOrNull(function, "arguments", functionPath)?.let { piece ->
                accumulator.argumentBytes += utf8Length(piece)
                if (accumulator.argumentBytes > MAX_ARGUMENTS_BYTES) {
                    throw LlmError.Malformed("tool call index $toolIndex arguments exceed 64 KiB")
                }
                accumulator.arguments.append(piece)
            }
        }

        private fun parseNonStream(response: Response, attempt: Int): Turn {
            val body = response.body ?: throw LlmError.Empty()
            val payload = decodeUtf8Strict(readBodyCapped(body), "response body")
            // Strict syntax + exactly one value before org.json gets to be lenient.
            StrictJson.requireDocument(payload, "response body", ::redactSecret)
            val root = try {
                JSONObject(payload)
            } catch (e: JSONException) {
                throw LlmError.Malformed("response body is not a JSON object: ${abbreviate(redactSecret(payload))}")
            }
            val choices = strictArrayOrNull(root, "choices", "response")
            if (choices == null || choices.length() == 0) throw LlmError.Empty()
            val choice = choices.opt(0) as? JSONObject
                ?: throw LlmError.Malformed("response.choices[0] is not an object")
            strictIndexOrNull(choice, "index", "response.choices[0]", required = false)
            val message = strictObjectOrNull(choice, "message", "response.choices[0]")

            val text = message?.let { strictStringOrNull(it, "content", "message") }
            val reasoning = message?.let { decodeReasoning(it) }
            val toolCalls = message?.let { decodeNonStreamToolCalls(it) } ?: emptyList()
            val finishReason = strictStringOrNull(choice, "finish_reason", "response.choices[0]")
            val usage = strictObjectOrNull(root, "usage", "response")?.let { decodeUsage(it) }

            if (text == null && reasoning == null && toolCalls.isEmpty()) throw LlmError.Empty()
            // Contract: a missing/null finish_reason in a non-stream response is Unknown("") - the
            // payload is still usable, but callers must not treat it as success.
            val stop = if (finishReason.isNullOrEmpty()) StopReason.Unknown("") else stopReason(finishReason)
            return Turn(
                text = text,
                reasoning = reasoning,
                toolCalls = toolCalls,
                stop = stop,
                usage = usage,
                attempts = attempt,
            )
        }

        private fun decodeDeltaReasoningDetails(delta: JSONObject): String? {
            val details = strictArrayOrNull(delta, "reasoning_details", "chunk.delta") ?: return null
            val sb = StringBuilder()
            for (index in 0 until details.length()) {
                val detail = details.opt(index) as? JSONObject ?: continue
                val piece = strictStringOrNull(detail, "text", "chunk.delta.reasoning_details[$index]")
                    ?.takeIf { it.isNotEmpty() }
                    ?: strictStringOrNull(detail, "summary", "chunk.delta.reasoning_details[$index]")
                        ?.takeIf { it.isNotEmpty() }
                if (piece != null) sb.append(piece)
            }
            return sb.toString().takeIf { it.isNotEmpty() }
        }

        private fun decodeReasoning(message: JSONObject): String? {
            strictStringOrNull(message, "reasoning", "message")?.takeIf { it.isNotEmpty() }?.let { return it }
            strictStringOrNull(message, "reasoning_content", "message")?.takeIf { it.isNotEmpty() }?.let { return it }
            val details = strictArrayOrNull(message, "reasoning_details", "message") ?: return null
            val summaries = (0 until details.length()).mapNotNull { index ->
                val detail = details.opt(index) as? JSONObject
                    ?: throw LlmError.Malformed("message.reasoning_details[$index] is not an object")
                strictStringOrNull(detail, "summary", "message.reasoning_details[$index]")
                    ?.takeIf { it.isNotEmpty() }
            }
            return summaries.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        private fun decodeNonStreamToolCalls(message: JSONObject): List<ToolCall> {
            val calls = strictArrayOrNull(message, "tool_calls", "message") ?: return emptyList()
            val seenIds = HashSet<String>()
            return (0 until calls.length()).map { index ->
                val path = "message.tool_calls[$index]"
                val call = calls.opt(index) as? JSONObject
                    ?: throw LlmError.Malformed("$path is not an object")
                strictIndexOrNull(call, "index", path, required = false)
                val id = strictStringOrNull(call, "id", path)?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("$path has no id")
                if (!seenIds.add(id)) throw LlmError.Malformed("duplicate tool call id '$id'")
                val function = strictObjectOrNull(call, "function", path)
                    ?: throw LlmError.Malformed("tool call $id has no function object")
                val name = strictStringOrNull(function, "name", "$path.function")?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("tool call $id has no function name")
                val arguments = strictStringOrNull(function, "arguments", "$path.function")
                    ?: throw LlmError.Malformed("tool call $id has no arguments")
                validateArguments(id, arguments, lenient = request.lenientToolArguments)
                ToolCall(id, name, arguments)
            }
        }

        private fun finalizeToolCalls(accumulators: TreeMap<Int, ToolCallAccumulator>): List<ToolCall> {
            val seenIds = HashSet<String>()
            return accumulators.values.map { accumulator ->
                val id = accumulator.id?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("tool call at index ${accumulator.index} has no id")
                if (!seenIds.add(id)) throw LlmError.Malformed("duplicate tool call id '$id'")
                val name = accumulator.name?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("tool call $id has no function name")
                val arguments = accumulator.arguments.toString()
                validateArguments(id, arguments, lenient = request.lenientToolArguments)
                ToolCall(id, name, arguments)
            }
        }

        private fun validateArguments(toolCallId: String, arguments: String, lenient: Boolean = false) {
            // The size cap is a transport fact (the client will not buffer more) and holds on both paths.
            if (utf8Length(arguments) > MAX_ARGUMENTS_BYTES) {
                throw LlmError.Malformed("tool call $toolCallId arguments exceed 64 KiB")
            }
            // F5C-B3: a lenient caller validates arguments where they are used. See ChatRequest.lenientToolArguments.
            if (lenient) return
            StrictJson.requireObject(arguments, "tool call $toolCallId arguments", ::redactSecret)
        }

        private fun decodeUsage(usage: JSONObject): Usage {
            val promptDetails = strictObjectOrNull(usage, "prompt_tokens_details", "usage")
            val completionDetails = strictObjectOrNull(usage, "completion_tokens_details", "usage")
            val cachedInputTokens = promptDetails?.let { details ->
                strictIntOrNull(details, "cached_tokens", "usage.prompt_tokens_details")
                    ?: strictIntOrNull(details, "cached_read_tokens", "usage.prompt_tokens_details")
                    ?: 0
            } ?: 0
            val reasoningTokens = completionDetails?.let { details ->
                strictIntOrNull(details, "reasoning_tokens", "usage.completion_tokens_details")
            } ?: 0
            return Usage(
                inputTokens = strictIntOrNull(usage, "prompt_tokens", "usage") ?: 0,
                outputTokens = strictIntOrNull(usage, "completion_tokens", "usage") ?: 0,
                cachedInputTokens = cachedInputTokens,
                reasoningTokens = reasoningTokens,
            )
        }
    }
}

/** Exact media type the contract's request check expects. */
private val JSON_MEDIA_TYPE = "application/json".toMediaType()

/**
 * OkHttp's own follow-up logic re-sends a request that receives `503` with `Retry-After: 0`. That
 * would add a hidden request and make `attempts` disagree with the requests that reached the
 * server, so a network interceptor (which runs before that follow-up decision) moves the header to
 * a private name. The client's RetryPolicy reads it from there and owns the retry.
 */
private const val RETRY_AFTER_HEADER = "X-M0D-Retry-After"

private val RETRY_AFTER_SHIELD = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    val retryAfter = response.header("Retry-After")
    if (response.code == 503 && retryAfter != null) {
        response.newBuilder()
            .removeHeader("Retry-After")
            .header(RETRY_AFTER_HEADER, retryAfter)
            .build()
    } else {
        response
    }
}

/** Sentinel for "no whole-call deadline" (`ChatRequest.timeoutMs <= 0`). */
private const val NO_DEADLINE = Long.MAX_VALUE

/**
 * Absolute budget for the first effective SSE byte, counted from attempt start (<=20s).
 */
private const val FIRST_BYTE_TIMEOUT_MS = 20_000L
private const val DEFAULT_IDLE_TIMEOUT_MS = 18_000L
private const val DEFAULT_SLOW_THRESHOLD_MS = 12_000L
private const val MAX_STALL_RECOVERIES = 1
private const val CONNECT_TIMEOUT_MS = 15_000L
private const val WRITE_TIMEOUT_MS = 30_000L

private val SSE_WATCHDOG_EXECUTOR = Executors.newScheduledThreadPool(2) { r ->
    Thread(r, "pocket-agent-sse-watchdog").apply { isDaemon = true }
}

private val POOL_EVICT_EXECUTOR = Executors.newSingleThreadExecutor { r ->
    Thread(r, "pocket-agent-pool-evict").apply { isDaemon = true }
}

private fun evictPoolSafely(client: OkHttpClient) {
    val future = POOL_EVICT_EXECUTOR.submit {
        runCatching { client.connectionPool.evictAll() }
    }
    runCatching { future.get(150L, TimeUnit.MILLISECONDS) }
}

/**
 * Reasoning text, redacted before it leaves the client: the row is shown, then persisted in plaintext
 * history.
 *
 * Redacting each delta on its own misses a key the provider split across two deltas: the first piece
 * ends in a key prefix short of the threshold, the second starts inside the key. So a delta is
 * delivered as it came, unless its end looks like the start of the key — just that suffix then waits
 * for the next delta and the two are redacted together. Piece boundaries stay exactly as the provider
 * sent them, so `Turn.reasoning` is still the concatenation of what the listener saw.
 */
internal class ReasoningPieces(private val apiKey: String, private val emit: (String) -> Unit) {

    private val pending = StringBuilder()

    fun onRaw(piece: String) {
        pending.append(piece)
        if (apiKey.isEmpty()) {
            flush(pending.length)
            return
        }
        flush(pending.length - keyPrefixSuffixLength())
    }

    /** Publishes whatever is still held; called when the reply ends or is cut short. */
    fun finish() {
        flush(pending.length)
    }

    private fun flush(upTo: Int) {
        if (upTo <= 0) return
        val text = pending.substring(0, upTo)
        pending.delete(0, upTo)
        safe(text).takeIf { it.isNotEmpty() }?.let(emit)
    }

    /** Length of the longest suffix of [pending] that is a proper prefix of the key (0 = none). */
    private fun keyPrefixSuffixLength(): Int {
        val max = minOf(apiKey.length - 1, pending.length)
        for (length in max downTo MIN_HOLD) {
            if (pending.regionMatches(pending.length - length, apiKey, 0, length)) return length
        }
        return 0
    }

    private fun safe(text: String): String {
        if (apiKey.isEmpty()) return text
        // "The whole body may hold the key" is a diagnostic marker; dropping real reasoning would
        // also break the Turn == listener-pieces rule, and this text is ours to keep.
        val redacted = redactSecretValue(text, apiKey)
        return if (redacted == OMITTED_BODY) text else redacted
    }

    /**
     * One character is enough: per-piece redaction only notices a tail of six or more, so a key split
     * below that would still be whole in the concatenation the row and the history keep.
     */
    private val MIN_HOLD = 1
}

/** Protocol limits (bytes); exceeded values are [LlmError.Malformed]. */
private const val MAX_BODY_BYTES = 8L * 1024 * 1024
private const val MAX_SSE_LINE_BYTES = 1024 * 1024
private const val MAX_ARGUMENTS_BYTES = 64L * 1024

/** How long cancel() waits for the worker to terminate after cancelling the call. */
private const val CANCEL_JOIN_MS = 1_000L


/**
 * Shared default. Socket-level timeouts are disabled because the contract's deadline is the whole
 * call across attempts (`ChatRequest.timeoutMs`, applied as the remaining budget on each attempt's
 * Call timeout); per-call clients are derived with `newBuilder()`, which keeps this client's
 * connection pool and dispatcher.
 */
private val DEFAULT_HTTP_CLIENT: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .build()

private class ToolCallAccumulator(val index: Int) {
    var id: String? = null
    var name: String? = null
    val arguments = StringBuilder()
    var argumentBytes: Long = 0L
}

/**
 * Identity-different delegate for the client's [ProxySelector]; passing it to the builder resets
 * OkHttp's per-client RouteDatabase while preserving the caller's proxy behaviour exactly.
 */
private class DelegatingProxySelector(private val delegate: ProxySelector) : ProxySelector() {
    override fun select(uri: URI?): MutableList<Proxy>? = delegate.select(uri)

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        delegate.connectFailed(uri, sa, ioe)
    }
}

/**
 * Byte-level SSE line reader: strict UTF-8 (REPORT), CR/LF/CRLF, a 1 MiB line cap and an 8 MiB
 * total-body cap. Lines are decoded only once complete, so multi-byte characters split across
 * network flushes decode correctly.
 */
private class SseLineReader(
    private val body: ResponseBody,
    /** [System.nanoTime] budget for the first body byte; [NO_DEADLINE] disables it. */
    private val firstByteDeadlineAt: Long = NO_DEADLINE,
) {

    private val input: InputStream = body.byteStream()
    private val buffer = ByteArray(8 * 1024)
    private var position = 0
    private var limit = 0
    private var totalBytes = 0L
    private var line = ByteArray(256)
    private var lineLength = 0
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)

    /** Returns the next line (without its terminator), or null at EOF. */
    fun readLine(progressDeadline: Long = NO_DEADLINE, deadlineKind: String = "idle"): String? {
        lineLength = 0
        var sawBytes = false
        while (true) {
            if (progressDeadline != NO_DEADLINE && System.nanoTime() >= progressDeadline) {
                throw LlmError.Timeout(deadlineKind)
            }
            val byte = nextByte()
            if (byte == EOF) {
                return if (sawBytes) decodeLine() else null
            }
            sawBytes = true
            when (byte) {
                LF -> return decodeLine()
                CR -> {
                    if (peekByte() == LF) position++
                    return decodeLine()
                }
                else -> append(byte)
            }
        }
    }

    private fun append(byte: Int) {
        if (lineLength == line.size) {
            if (line.size >= MAX_SSE_LINE_BYTES) throw LlmError.Malformed("SSE line exceeds 1 MiB")
            line = line.copyOf(minOf(MAX_SSE_LINE_BYTES, line.size * 2))
        }
        line[lineLength++] = byte.toByte()
    }

    private fun nextByte(): Int {
        if (position == limit) {
            val read = input.read(buffer)
            if (read == -1) return EOF
            if (totalBytes == 0L && firstByteDeadlineAt != NO_DEADLINE && System.nanoTime() > firstByteDeadlineAt) {
                // The provider sent headers long ago and is only now starting the body.
                throw LlmError.Timeout("first-byte")
            }
            position = 0
            limit = read
        }
        totalBytes++
        if (totalBytes > MAX_BODY_BYTES) throw LlmError.Malformed("response body exceeds 8 MiB")
        return buffer[position++].toInt() and 0xFF
    }

    private fun peekByte(): Int {
        if (position == limit) {
            val read = input.read(buffer)
            if (read == -1) return EOF
            position = 0
            limit = read
        }
        return buffer[position].toInt() and 0xFF
    }

    private fun decodeLine(): String {
        if (lineLength == 0) return ""
        val bytes = ByteBuffer.wrap(line, 0, lineLength)
        return try {
            decoder.decode(bytes).toString()
        } catch (e: CharacterCodingException) {
            throw LlmError.Malformed("invalid UTF-8 in the SSE stream")
        }
    }

    private companion object {
        const val EOF = -1
        const val LF = 0x0A
        const val CR = 0x0D
    }
}

private fun decodeUtf8Strict(bytes: ByteArray, what: String): String {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        throw LlmError.Malformed("invalid UTF-8 in the $what")
    }
}

/** Exact UTF-8 byte length; stops early once [stopAfter] is exceeded. */
private fun utf8Length(text: CharSequence, stopAfter: Long = Long.MAX_VALUE): Long {
    var bytes = 0L
    var index = 0
    while (index < text.length) {
        val c = text[index]
        bytes += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            Character.isHighSurrogate(c) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1]) -> {
                index++
                4
            }
            else -> 3
        }
        index++
        if (bytes > stopAfter) return bytes
    }
    return bytes
}

/** A non-empty incoming id/name may appear only once per tool-call index. */
private fun mergeTag(incoming: String?, current: String?, label: String): String? {
    if (incoming.isNullOrEmpty()) return current
    if (current == null) return incoming
    if (current != incoming) throw LlmError.Malformed("$label changed from '$current' to '$incoming'")
    return current
}

private fun strictStringOrNull(source: JSONObject, key: String, path: String): String? {
    if (!source.has(key)) return null
    return when (val value = source.opt(key)) {
        null, JSONObject.NULL -> null
        is String -> value
        else -> throw LlmError.Malformed("$path.$key must be a string or null")
    }
}

private fun strictObjectOrNull(source: JSONObject, key: String, path: String): JSONObject? {
    if (!source.has(key)) return null
    return when (val value = source.opt(key)) {
        null, JSONObject.NULL -> null
        is JSONObject -> value
        else -> throw LlmError.Malformed("$path.$key must be an object")
    }
}

private fun strictArrayOrNull(source: JSONObject, key: String, path: String): JSONArray? {
    if (!source.has(key)) return null
    return when (val value = source.opt(key)) {
        null, JSONObject.NULL -> null
        is JSONArray -> value
        else -> throw LlmError.Malformed("$path.$key must be an array")
    }
}

private fun strictIntOrNull(source: JSONObject, key: String, path: String): Int? {
    if (!source.has(key)) return null
    val value = source.opt(key)
    if (value === JSONObject.NULL) return null
    return integralInt(value, "$path.$key")
}

/** Parses a required (when [required]) non-negative integer, rejecting strings/doubles/booleans. */
private fun strictIndexOrNull(
    source: JSONObject,
    key: String,
    path: String,
    required: Boolean,
): Int? {
    if (!source.has(key)) {
        if (required) throw LlmError.Malformed("$path.$key is required")
        return null
    }
    val value = source.opt(key)
    if (value === JSONObject.NULL) {
        if (required) throw LlmError.Malformed("$path.$key is required")
        return null
    }
    val number = integralInt(value, "$path.$key")
    if (number < 0) throw LlmError.Malformed("$path.$key must be >= 0")
    return number
}

private fun integralInt(value: Any?, path: String): Int {
    val number = value as? Number ?: throw LlmError.Malformed("$path must be an integer")
    val asDouble = number.toDouble()
    if (!asDouble.isFinite() || asDouble != floor(asDouble) ||
        asDouble < Int.MIN_VALUE.toDouble() || asDouble > Int.MAX_VALUE.toDouble()
    ) {
        throw LlmError.Malformed("$path must be an integer")
    }
    return asDouble.toInt()
}

private fun stopReason(raw: String): StopReason = when (raw) {
    "tool_calls", "function_call" -> StopReason.ToolUse
    "stop" -> StopReason.EndTurn
    "length" -> StopReason.MaxTokens
    "content_filter" -> StopReason.ContentFilter
    else -> StopReason.Unknown(raw)
}

private fun abbreviate(text: String, max: Int = 200): String =
    if (text.length <= max) text else text.take(max) + "\u2026"

/**
 * Providers this process has seen refuse `tool_choice: "required"` (VD-1124 a20).
 *
 * Keyed by base URL and model: the decision belongs to that endpoint's model, not to the caller, and a different
 * model on the same endpoint may accept it. Process-wide on purpose — it is a fact about a provider learned once,
 * and re-learning it on every call would mean a refused request (and its charge) per step.
 *
 * The first refusal is still paid for: one request goes out with "required", is refused, and is retried as "auto".
 * After that, calls to the same endpoint and model go out as "auto" directly.
 */
internal object RefusesRequiredToolChoice {
    private val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** False once this endpoint and model have refused "required"; true until then. */
    fun mayUseRequired(key: String): Boolean = key !in refused

    fun remember(key: String) {
        refused += key
    }

    /** Tests only: the memory is process-wide, and one case must not decide another's fallback. */
    fun forgetAll() = refused.clear()
}

/** Serializes [ChatRequest] into the OpenAI Chat Completions request body. */
internal object RequestJson {

    /**
     * [toolChoice] overrides what the request asks for, and exists only for the one retry that drops `required`
     * (a provider that refuses it). Null means "follow the request", which is every other call.
     */
    fun encode(request: ChatRequest, reasoningEffort: String? = null, toolChoice: String? = null): String {
        val body = JSONObject()
        body.put("model", request.model)
        // Only a provider that asked for it (DeepSeek) sees this key; everyone else omits it.
        if (!reasoningEffort.isNullOrBlank()) body.put("reasoning_effort", reasoningEffort)
        body.put("messages", JSONArray().apply {
            request.messages.forEach { message -> put(encodeMessage(message)) }
        })
        if (request.tools.isNotEmpty()) {
            body.put("tools", JSONArray().apply {
                request.tools.forEach { tool -> put(encodeTool(tool)) }
            })
            // a20: three shapes, and only the third differs from what this client has always sent.
            //  - requireToolUse = false (every other caller): "auto", byte for byte as before;
            //  - requireToolUse = true: "required", so the model must call something this turn;
            //  - the retry after a provider refused "required" passes "auto" here for the same payload.
            val choice = toolChoice ?: if (request.requireToolUse) "required" else "auto"
            body.put("tool_choice", choice)
        }
        body.put("stream", request.stream)
        if (request.stream) {
            body.put("stream_options", JSONObject().put("include_usage", true))
        }
        return body.toString()
    }

    /**
     * Whether a 4xx body is a provider saying it will not take `tool_choice: "required"`.
     *
     * Deliberately narrow: the body has to be an error that *names* tool_choice (or its value). A generic
     * "bad request" is our bug or another field's, and falling back there would hide it and double the requests.
     */
    fun refusesRequiredToolChoice(body: String): Boolean {
        val text = runCatching { JSONObject(body).toString() }.getOrNull() ?: body
        val lower = text.lowercase()
        if (!lower.contains("tool_choice") && !lower.contains("tool choice")) return false
        // The value is what the provider objected to; a complaint about the *parameter name* alone is still the
        // same refusal, which is why the name check above is enough.
        return true
    }

    private fun encodeTool(tool: ToolSpec): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", tool.name)
            put("description", tool.description)
            put("parameters", encodeParameters(tool))
        })
    }

    private fun encodeParameters(tool: ToolSpec): JSONObject = try {
        JSONObject(tool.parametersJsonSchema)
    } catch (e: JSONException) {
        throw LlmError.Malformed(
            "tool '${tool.name}' parametersJsonSchema is not a JSON object: " +
                abbreviate(tool.parametersJsonSchema),
        )
    }

    private fun encodeMessage(message: Message): JSONObject = when (message) {
        is Message.System -> JSONObject().apply {
            put("role", "system")
            put("content", message.text)
        }

        is Message.User -> JSONObject().apply {
            put("role", "user")
            put("content", encodeUserContent(message.parts))
        }

        is Message.Assistant -> JSONObject().apply {
            put("role", "assistant")
            put("content", message.text ?: JSONObject.NULL)
            if (message.toolCalls.isNotEmpty()) {
                put("tool_calls", JSONArray().apply {
                    message.toolCalls.forEach { call ->
                        put(JSONObject().apply {
                            put("id", call.id)
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", call.name)
                                // Tool arguments stay raw JSON text; no re-encoding.
                                put("arguments", call.argumentsJson)
                            })
                        })
                    }
                })
            }
        }

        is Message.ToolResult -> JSONObject().apply {
            put("role", "tool")
            put("tool_call_id", message.toolCallId)
            put("content", message.content)
        }
    }

    private fun encodeUserContent(parts: List<Part>): Any {
        if (parts.size == 1 && parts[0] is Part.Text) {
            return (parts[0] as Part.Text).text
        }
        return JSONArray().apply {
            parts.forEach { part ->
                put(when (part) {
                    is Part.Text -> JSONObject().apply {
                        put("type", "text")
                        put("text", part.text)
                    }

                    is Part.Image -> JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().put(
                            "url",
                            "data:${part.mime};base64," + Base64.getEncoder().encodeToString(part.bytes),
                        ))
                    }
                })
            }
        }
    }
}

/** Marker shown where a secret was removed. Truncation is not redaction; this is substitution. */
private const val REDACTED_SECRET = "***"

/** A tail at least this long is a key prefix, not a coincidence: a capped read ends mid-secret. */
private const val MIN_PARTIAL_SECRET = 6

/** A fragment this long found anywhere is a truncated echo of the key, not chance. */
private const val MIN_ANYWHERE_SECRET = 8

/** What a body is replaced with when redaction cannot be proven complete. */
private const val OMITTED_BODY = "<provider body omitted>"

/**
 * Removes [secret] from [text] wherever it appears — plain, JSON-escaped (`\\`, `\/`, `\uXXXX`),
 * or as a prefix left behind by a byte or display cap. Diagnostics are redacted in full *before*
 * they are shortened; shortening first would leave a prefix no exact match can find.
 */
private fun redactSecretValue(text: String, secret: String): String {
    if (text.isEmpty()) return text
    var out = text
    for (variant in secretVariants(secret)) {
        if (out.contains(variant)) out = out.replace(variant, REDACTED_SECRET)
    }
    val max = minOf(secret.length - 1, out.length)
    for (length in max downTo MIN_PARTIAL_SECRET) {
        if (out.endsWith(secret.substring(0, length))) out = out.dropLast(length) + REDACTED_SECRET
    }
    for (length in (secret.length - 1) downTo MIN_ANYWHERE_SECRET) {
        val prefix = secret.substring(0, length)
        if (out.contains(prefix)) out = out.replace(prefix, REDACTED_SECRET)
    }
    // Escapes cannot be enumerated: decode every `\uXXXX` and drop the diagnostic if the key (or a
    // long fragment of it) is still there once JSON decoding is applied.
    return if (containsAfterDecoding(out, secret)) OMITTED_BODY else out
}

private fun containsAfterDecoding(text: String, secret: String): Boolean {
    val decoded = decodeUnicodeEscapes(text)
    if (decoded.contains(secret)) return true
    for (length in (secret.length - 1) downTo MIN_ANYWHERE_SECRET) {
        if (decoded.contains(secret.substring(0, length))) return true
    }
    return false
}

private fun decodeUnicodeEscapes(text: String): String {
    if (!text.contains("\\u")) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\\' && i + 5 < text.length && text[i + 1] == 'u' &&
            text.substring(i + 2, i + 6).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        ) {
            out.append(text.substring(i + 2, i + 6).toInt(16).toChar())
            i += 6
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

private fun secretVariants(secret: String): List<String> =
    listOf(secret, jsonEscapeSecret(secret, escapeSlash = false), jsonEscapeSecret(secret, escapeSlash = true))
        .distinct()
        .sortedByDescending { it.length }

private fun jsonEscapeSecret(text: String, escapeSlash: Boolean): String {
    val out = StringBuilder(text.length + 8)
    for (c in text) {
        when {
            c == '\\' -> out.append("\\\\")
            c == '"' -> out.append("\\\"")
            c == '/' && escapeSlash -> out.append("\\/")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' -> out.append("\\u%04x".format(c.code))
            else -> out.append(c)
        }
    }
    return out.toString()
}

internal fun refusesReasoningEffort(body: String): Boolean {
    val text = body.lowercase(java.util.Locale.ROOT)
    return "reasoning_effort" in text || "unknown field" in text || "unrecognized field" in text ||
        "unexpected field" in text
}
