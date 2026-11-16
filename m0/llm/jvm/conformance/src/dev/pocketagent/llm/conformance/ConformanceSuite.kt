package dev.pocketagent.llm.conformance

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ServerSocketFactory

/**
 * Shared M0-D conformance runner. Implementations subclass it and return their client:
 *
 * ```
 * class MyConformanceTest : ConformanceSuite() {
 *     override fun client(baseUrl: String, apiKey: String) = MyClient(baseUrl, apiKey)
 * }
 * ```
 *
 * The consumer build must (1) add `m0/llm/jvm/conformance/src` as a test source dir, (2) set the
 * `pocketagent.llm.root` system property to the absolute path of `m0/llm`, and (3) provide JUnit 5,
 * `com.squareup.okhttp3:mockwebserver` and `org.json:json` on the test classpath.
 *
 * Every case runs against a fresh okhttp MockWebServer (and a second one for redirect checks); the
 * implementation is always given `baseUrl` = primary server's `.../v1/` URL and apiKey `test-key`.
 * No test talks to a real provider.
 */
abstract class ConformanceSuite {

    /** Creates the client under test. [baseUrl] ends with '/' and is an OpenAI `.../v1/` root. */
    abstract fun client(baseUrl: String, apiKey: String): ChatClient

    @TestFactory
    fun conformance(): List<DynamicTest> {
        val oracle = Oracle.locate()
        return loadCases(oracle).map { spec ->
            DynamicTest.dynamicTest(spec.id) { runCase(oracle, spec) }
        }
    }

    private fun runCase(oracle: Oracle, spec: CaseSpec) {
        // Strict oracle v3: a typo in the oracle must fail the case, not silently skip a check.
        verifyKnownKeys(spec)

        val primary = MockWebServer()
        val other = MockWebServer()
        val primaryBackend = ScriptedBackend(
            responses = spec.responses,
            otherServerBaseUrl = { other.url("/").toString() },
            repeat = spec.cancelRaceIterations != null,
        )
        primary.dispatcher = primaryBackend
        other.dispatcher = ScriptedBackend(
            responses = listOf(
                CaseResponse(
                    status = 200,
                    bodyBytes = "data: [DONE]\n\n".toByteArray(UTF_8),
                    bodyText = null,
                    contentType = "text/event-stream",
                    headers = emptyList(),
                    behavior = null,
                ),
            ),
            otherServerBaseUrl = { null },
        )
        val acceptedConnections = AtomicInteger()
        if (spec.server == "https_self_signed") {
            primary.useHttps(SelfSignedTls.serverSocketFactory(), false)
            // MockWebServer layers TLS on top of a plain server socket; wrap the default
            // factory so accepted TCP connections remain countable.
            primary.serverSocketFactory =
                CountingServerSocketFactory(ServerSocketFactory.getDefault(), acceptedConnections)
        } else {
            check(spec.server == "http") { "case '${spec.id}' uses unsupported server '${spec.server}'" }
        }
        primary.start()
        other.start()
        try {
            val request = RequestFactory(oracle).build(spec)
            val baseUrl = primary.url("/v1/")
            val implementation = client(baseUrl.toString(), API_KEY)
            val expectedPath = baseUrl.encodedPath.trimEnd('/') + "/chat/completions"
            val baselineThreads = liveThreadIds()

            if (spec.cancelRaceIterations != null) {
                runCancelRace(spec, implementation, request, spec.cancelRaceIterations, baselineThreads)
                val recorded = drainRequests(primary)
                verifyGlobalRequestContract(spec, recorded, expectedPath)
                return
            }

            val startedAt = System.nanoTime()
            val pending = try {
                implementation.start(request)
            } catch (e: Throwable) {
                failCase(spec, "start() threw ${e.javaClass.name}: ${e.message}")
            }

            var cancelLatencyMs: Long? = null
            val outcome: AwaitOutcome
            when {
                spec.interruptAwaitAfterMs != null -> {
                    val probe = startAwait(spec, pending, "interrupt")
                    Thread.sleep(spec.interruptAwaitAfterMs)
                    val interruptedAt = System.nanoTime()
                    probe.thread.interrupt()
                    outcome = probe.join(CANCEL_AWAIT_DEADLINE_MS)
                    cancelLatencyMs = millis(outcome.finishedAt - interruptedAt)
                    if (spec.expect.subsequentAwaits != null) {
                        verifySubsequentAwaits(spec, pending)
                    }
                }

                spec.cancelAfterMs != null -> {
                    Thread.sleep(spec.cancelAfterMs)
                    val cancelledAt = System.nanoTime()
                    try {
                        // Contract: cancel() is idempotent and thread-safe.
                        pending.cancel()
                        pending.cancel()
                    } catch (e: Throwable) {
                        failCase(spec, "cancel() threw ${e.javaClass.name}: ${e.message}")
                    }
                    // Contract: every await() after cancellation is Cancelled.
                    val probes = (0 until CANCEL_AWAIT_COUNT).map { index ->
                        startAwait(spec, pending, "cancel-$index")
                    }
                    val outcomes = probes.map { it.join(CANCEL_AWAIT_DEADLINE_MS) }
                    outcomes.forEachIndexed { index, result ->
                        if (result.error !is LlmError.Cancelled) {
                            failCase(
                                spec,
                                "await() #$index after cancel() returned " +
                                    describe(result) + " instead of Cancelled",
                            )
                        }
                    }
                    outcome = outcomes.first()
                    cancelLatencyMs = outcomes.maxOf { millis(it.finishedAt - cancelledAt) }
                    if (spec.expect.subsequentAwaits != null) {
                        verifySubsequentAwaits(spec, pending)
                    }
                }

                else -> {
                    val probe = startAwait(spec, pending, "await")
                    outcome = probe.join(AWAIT_DEADLINE_MS)
                    if (spec.expect.subsequentAwaits != null) {
                        verifySubsequentAwaits(spec, pending)
                    }
                }
            }
            val elapsedMs = millis(outcome.finishedAt - startedAt)

            val recorded = drainRequests(primary)
            verifyGlobalRequestContract(spec, recorded, expectedPath)
            if (spec.expect.workerThreadsReleased == true) {
                assertNoLeakedWorkerThreads(spec, baselineThreads, WORKER_THREAD_GRACE_MS)
            }
            verify(
                spec = spec,
                oracle = oracle,
                outcome = outcome,
                elapsedMs = elapsedMs,
                cancelLatencyMs = cancelLatencyMs,
                recorded = recorded,
                primaryRequestCount = primary.requestCount,
                primaryCompletedRequestCount = primaryBackend.completedRequestCount,
                acceptedConnections = acceptedConnections.get(),
                otherRequestCount = other.requestCount,
            )
        } finally {
            primary.shutdown()
            other.shutdown()
        }
    }

    private fun verifyKnownKeys(spec: CaseSpec) {
        val unknown = buildList {
            addAll(spec.unknownKeys.map { "case.$it" })
            addAll(spec.expect.unknownKeys.map { "expect.$it" })
        }
        if (unknown.isNotEmpty()) {
            failCase(spec, "unknown keys in oracle: ${unknown.joinToString()}")
        }
    }

    /** v3 global request contract: every recorded request must look like a Chat Completions POST. */
    private fun verifyGlobalRequestContract(
        spec: CaseSpec,
        recorded: List<RecordedRequest>,
        expectedPath: String,
    ) {
        for (request in recorded) {
            assertEquals(
                "POST",
                request.method,
                "${spec.id}: HTTP method on '${request.requestLine}'",
            )
            assertEquals(
                expectedPath,
                request.path,
                "${spec.id}: path on '${request.requestLine}'",
            )
            val mediaType = request.getHeader("Content-Type")
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
            assertEquals(
                "application/json",
                mediaType,
                "${spec.id}: Content-Type on '${request.requestLine}'",
            )
            assertEquals(
                "Bearer $API_KEY",
                request.getHeader("Authorization"),
                "${spec.id}: Authorization header on '${request.requestLine}'",
            )
        }
    }

    private fun runCancelRace(
        spec: CaseSpec,
        implementation: ChatClient,
        request: dev.pocketagent.llm.ChatRequest,
        iterations: Int,
        baselineThreads: Set<Long>,
    ) {
        val random = Random(0x5EED)
        repeat(iterations) { iteration ->
            val pending = try {
                implementation.start(request)
            } catch (e: Throwable) {
                failCase(spec, "race iteration $iteration: start() threw ${e.javaClass.name}: ${e.message}")
            }

            val awaitProbe = startAwait(spec, pending, "race-$iteration-await")
            val cancelGate = CountDownLatch(1)
            val cancelAt = AtomicLong(0L)
            val cancelReturnedAt = AtomicLong(0L)
            val cancelFailure = AtomicReference<Throwable?>()
            // Thread B: cancel at a random point while thread A is blocked in await().
            val cancelThread = Thread({
                try {
                    cancelGate.await()
                    cancelAt.set(System.nanoTime())
                    pending.cancel()
                } catch (t: Throwable) {
                    cancelFailure.set(t)
                } finally {
                    cancelReturnedAt.set(System.nanoTime())
                }
            }, "conformance-cancel-${spec.id}-$iteration")
            cancelThread.isDaemon = true
            cancelThread.start()

            // Random point in the first few milliseconds; includes 0 (cancel before await returns).
            Thread.sleep(random.nextInt(4).toLong())
            cancelGate.countDown()
            cancelThread.join(CANCEL_AWAIT_DEADLINE_MS)
            if (cancelThread.isAlive) {
                failCase(spec, "race iteration $iteration: cancel() did not return within ${CANCEL_AWAIT_DEADLINE_MS}ms")
            }
            cancelFailure.get()?.let {
                failCase(spec, "race iteration $iteration: cancel() threw ${it.javaClass.name}: ${it.message}")
            }

            val outcome = awaitProbe.join(CANCEL_AWAIT_DEADLINE_MS)
            if (outcome.unexpected != null) {
                failCase(
                    spec,
                    "race iteration $iteration: await() threw ${outcome.unexpected.javaClass.name}: " +
                        "${outcome.unexpected.message}; the contract requires an LlmError",
                )
            }
            val cancelObservedAt = cancelAt.get()
            val returnedBeforeCancel = outcome.finishedAt < cancelObservedAt
            when {
                outcome.turn != null && !returnedBeforeCancel ->
                    failCase(
                        spec,
                        "race iteration $iteration: Turn published after cancel() " +
                            "(${millis(outcome.finishedAt - cancelObservedAt)}ms after cancel started, " +
                            "cancel itself took ${millis(cancelReturnedAt.get() - cancelObservedAt)}ms)",
                    )

                outcome.turn == null && outcome.error !is LlmError.Cancelled ->
                    failCase(
                        spec,
                        "race iteration $iteration: await() returned ${describe(outcome)} instead of Cancelled",
                    )

                outcome.error is LlmError.Cancelled && returnedBeforeCancel ->
                    failCase(
                        spec,
                        "race iteration $iteration: await() was Cancelled before cancel() was called",
                    )
            }

            if (outcome.error is LlmError.Cancelled) {
                // Every await() after cancellation must also be Cancelled; cancel() stays idempotent.
                try {
                    pending.cancel()
                } catch (t: Throwable) {
                    failCase(spec, "race iteration $iteration: second cancel() threw ${t.javaClass.name}: ${t.message}")
                }
                repeat(RACE_SUBSEQUENT_AWAITS) { index ->
                    val probe = startAwait(spec, pending, "race-$iteration-subsequent-$index")
                    val result = probe.join(CANCEL_AWAIT_DEADLINE_MS)
                    if (result.error !is LlmError.Cancelled) {
                        failCase(
                            spec,
                            "race iteration $iteration: subsequent await() #$index returned " +
                                describe(result) + " instead of Cancelled",
                        )
                    }
                }
            }
        }
        // Also covers the expectation's "no leaked threads" clause for the race case.
        assertNoLeakedWorkerThreads(spec, baselineThreads, CANCEL_RACE_THREAD_GRACE_MS)
    }

    private fun verifySubsequentAwaits(spec: CaseSpec, pending: PendingTurn) {
        val expected = spec.expect.subsequentAwaits ?: return
        if (expected != "Cancelled") {
            failCase(spec, "unsupported subsequentAwaits expectation '$expected'")
        }
        repeat(SUBSEQUENT_AWAITS_COUNT) { index ->
            val probe = startAwait(spec, pending, "subsequent-$index")
            val outcome = probe.join(CANCEL_AWAIT_DEADLINE_MS)
            if (outcome.error !is LlmError.Cancelled) {
                failCase(
                    spec,
                    "subsequent await() #$index returned ${describe(outcome)} instead of Cancelled",
                )
            }
        }
    }

    private fun liveThreadIds(): Set<Long> =
        Thread.getAllStackTraces().keys.filter { it.isAlive }.map { it.id }.toSet()

    /**
     * "No leaked worker threads": wait a short grace period for newly created, non-infrastructure
     * threads to die. OkHttp/MockWebServer/JUnit pool threads are infrastructure, not client
     * per-call workers; a thread named by the client is expected to be gone after settle.
     */
    private fun assertNoLeakedWorkerThreads(spec: CaseSpec, baseline: Set<Long>, graceMs: Long) {
        val deadline = System.nanoTime() + graceMs * 1_000_000L
        var extra: List<Thread>
        while (true) {
            extra = Thread.getAllStackTraces().keys.filter { thread ->
                thread.isAlive && thread.id !in baseline && !isInfrastructureThread(thread)
            }
            if (extra.isEmpty()) return
            if (System.nanoTime() >= deadline) break
            Thread.sleep(25)
        }
        failCase(
            spec,
            "worker thread(s) still alive after settle: " +
                extra.joinToString { "${it.name}#${it.id}(daemon=${it.isDaemon})" },
        )
    }

    private fun isInfrastructureThread(thread: Thread): Boolean {
        val name = thread.name
        return name.startsWith("OkHttp") ||
            name.startsWith("MockWebServer") ||
            name.startsWith("JUnit") ||
            name == "Test worker" ||
            name.startsWith("ForkJoinPool") ||
            name == "Common-Cleaner" ||
            name == "Reference Handler" ||
            name == "Finalizer" ||
            name == "Signal Dispatcher" ||
            name == "Attach Listener" ||
            name == "Notification Thread" ||
            name == "process reaper" ||
            name == "Timer" ||
            name == "DestroyJavaVM" ||
            name.startsWith("GC ")
    }

    private fun verify(
        spec: CaseSpec,
        oracle: Oracle,
        outcome: AwaitOutcome,
        elapsedMs: Long,
        cancelLatencyMs: Long?,
        recorded: List<RecordedRequest>,
        primaryRequestCount: Int,
        primaryCompletedRequestCount: Int,
        acceptedConnections: Int,
        otherRequestCount: Int,
    ) {
        val expect = spec.expect

        outcome.unexpected?.let {
            failCase(spec, "await() threw ${it.javaClass.name}: ${it.message}; the contract requires an LlmError")
        }

        if (expect.error != null) {
            val error = outcome.error ?: failCase(
                spec,
                "expected LlmError.${expect.error} but the call returned ${describe(outcome)}",
            )
            assertEquals(expect.error, error.javaClass.simpleName, "${spec.id}: wrong LlmError subtype (${error.message})")
            if (error is LlmError.Http) {
                expect.httpCode?.let { assertEquals(it, error.code, "${spec.id}: LlmError.Http.code") }
                expect.bodyContains?.let { needle ->
                    assertTrue(
                        error.body.contains(needle),
                        "${spec.id}: LlmError.Http.body does not contain '$needle': '${abbreviate(error.body, 300)}'",
                    )
                }
                expect.attempts?.let { assertEquals(it, error.attempts, "${spec.id}: LlmError.Http.attempts") }
            } else {
                // Only LlmError.Http carries `attempts`. For other errors observe transport
                // attempts server-side: parsed HTTP requests normally, accepted TCP connections
                // when TLS fails before any request can be parsed.
                expect.attempts?.let {
                    val observed = if (spec.server == "https_self_signed") acceptedConnections else primaryRequestCount
                    val what = if (spec.server == "https_self_signed") "accepted TCP connections" else "server requestCount"
                    assertEquals(it, observed, "${spec.id}: attempts (observed as $what)")
                }
            }
        } else {
            outcome.error?.let {
                failCase(spec, "expected a turn but got ${it.javaClass.simpleName}: ${it.message}")
            }
            val turn = outcome.turn ?: failCase(spec, "the call produced neither a turn nor an LlmError")
            expect.turn?.let { verifyTurn(spec, it, turn) }
        }

        expect.requestCount?.let {
            assertEquals(it, primaryRequestCount, "${spec.id}: primary server requestCount")
        }
        expect.completedRequestCount?.let {
            assertEquals(it, primaryCompletedRequestCount, "${spec.id}: primary server completedRequestCount")
        }
        expect.otherServerRequestCount?.let {
            assertEquals(it, otherRequestCount, "${spec.id}: other server requestCount")
        }
        expect.minElapsedMs?.let {
            assertTrue(elapsedMs >= it, "${spec.id}: elapsed ${elapsedMs}ms is below minElapsedMs $it")
        }
        expect.maxElapsedMs?.let {
            assertTrue(elapsedMs <= it, "${spec.id}: elapsed ${elapsedMs}ms is above maxElapsedMs $it")
        }
        expect.maxMsAfterCancel?.let { limit ->
            val latency = cancelLatencyMs ?: failCase(spec, "maxMsAfterCancel is set but no cancel/interrupt happened")
            assertTrue(
                latency <= limit,
                "${spec.id}: await() threw ${latency}ms after cancel/interrupt, above maxMsAfterCancel $limit",
            )
        }
        if (spec.cancelAfterMs != null || spec.interruptAwaitAfterMs != null) {
            val latency = cancelLatencyMs ?: failCase(spec, "cancellation case had no await latency")
            assertTrue(
                latency <= CANCELLED_AWAIT_LIMIT_MS,
                "${spec.id}: await() threw ${latency}ms after cancel/interrupt, above the contract's " +
                    "${CANCELLED_AWAIT_LIMIT_MS}ms",
            )
        }
        expect.authHeader?.let { expected ->
            assertTrue(recorded.isNotEmpty(), "${spec.id}: no HTTP request reached the primary server")
            for (request in recorded) {
                assertEquals(
                    expected,
                    request.getHeader("Authorization"),
                    "${spec.id}: Authorization header on '${request.requestLine}'",
                )
            }
        }
        expect.requestBodyShape?.let { shape ->
            val request = recorded.firstOrNull()
                ?: failCase(spec, "a request body shape is expected but no HTTP request was recorded")
            val body = request.body.clone().readUtf8()
            when (shape) {
                "REQ_TWO_TURN_SHAPE" -> verifyTwoTurnShape(spec, oracle, body)
                "REQ_IMAGE_SHAPE" -> verifyImageShape(spec, body)
                else -> failCase(spec, "unknown requestBody shape '$shape'")
            }
        }
    }

    private fun verifyTurn(spec: CaseSpec, expect: TurnExpect, turn: Turn) {
        if (expect.hasText) assertEquals(expect.text, turn.text, "${spec.id}: turn.text")
        if (expect.reasoningNonEmpty) {
            assertTrue(
                !turn.reasoning.isNullOrEmpty(),
                "${spec.id}: expected non-empty reasoning, was '${turn.reasoning}'",
            )
        }
        if (!expect.hasToolCalls) {
            // v3: omitting toolCalls means "there must be no tool calls", not "don't check".
            assertTrue(
                turn.toolCalls.isEmpty(),
                "${spec.id}: turn.toolCalls must be empty (no toolCalls key in expect.turn), " +
                    "was ${turn.toolCalls}",
            )
        }
        expect.toolCalls?.let { expectedCalls ->
            assertEquals(expectedCalls.size, turn.toolCalls.size, "${spec.id}: turn.toolCalls size")
            expectedCalls.forEachIndexed { index, expected ->
                val actual = turn.toolCalls[index]
                assertEquals(expected.id, actual.id, "${spec.id}: toolCalls[$index].id")
                assertEquals(expected.name, actual.name, "${spec.id}: toolCalls[$index].name")
                val equal = try {
                    JsonSemantics.equal(expected.argumentsJson, actual.argumentsJson)
                } catch (e: IllegalArgumentException) {
                    failCase(spec, "toolCalls[$index].argumentsJson is not valid JSON: '${actual.argumentsJson}'")
                }
                assertTrue(
                    equal,
                    "${spec.id}: toolCalls[$index].argumentsJson differs: " +
                        "expected ${expected.argumentsJson}, was ${actual.argumentsJson}",
                )
            }
        }
        expect.stop?.let { assertEquals(it, stopName(turn.stop), "${spec.id}: turn.stop") }
        if (expect.hasUsage) {
            val expectedUsage = expect.usage
            if (expectedUsage == null) {
                assertNull(turn.usage, "${spec.id}: turn.usage")
            } else {
                val actual = turn.usage ?: failCase(spec, "expected usage $expectedUsage but turn.usage was null")
                expectedUsage.inputTokens?.let { assertEquals(it, actual.inputTokens, "${spec.id}: usage.inputTokens") }
                expectedUsage.outputTokens?.let { assertEquals(it, actual.outputTokens, "${spec.id}: usage.outputTokens") }
                expectedUsage.cachedInputTokens?.let {
                    assertEquals(it, actual.cachedInputTokens, "${spec.id}: usage.cachedInputTokens")
                }
                expectedUsage.reasoningTokens?.let {
                    assertEquals(it, actual.reasoningTokens, "${spec.id}: usage.reasoningTokens")
                }
            }
        }
        expect.attempts?.let { assertEquals(it, turn.attempts, "${spec.id}: turn.attempts") }
    }

    /**
     * REQ_TWO_TURN_SHAPE: semantic equality with the recorded request, allowing exactly the
     * differences cases.json permits (no replayed reasoning, null-or-absent assistant content,
     * optional tool_choice). `stream`/`stream_options` are inside the recording, so they are
     * compared too; tool parameters must be a JSON object.
     */
    private fun verifyTwoTurnShape(spec: CaseSpec, oracle: Oracle, body: String) {
        val expected = JSONObject(
            oracle.fixture("recorded/t2-stream-after-toolresult.request.json").readText(UTF_8),
        )
        val actual = try {
            JSONObject(body)
        } catch (e: JSONException) {
            failCase(spec, "request body is not a JSON object: ${abbreviate(body, 500)}")
        }
        reconcileAllowedTwoTurnDifferences(expected, actual)
        val difference = JsonSemantics.difference(expected, actual)
        if (difference != null) {
            failCase(spec, "request body mismatch at $difference\n  expected: $expected\n  actual:   $actual")
        }
    }

    private fun reconcileAllowedTwoTurnDifferences(expected: JSONObject, actual: JSONObject) {
        val expectedMessages = expected.optJSONArray("messages")
        val actualMessages = actual.optJSONArray("messages")
        if (expectedMessages != null && actualMessages != null) {
            for (index in 0 until minOf(expectedMessages.length(), actualMessages.length())) {
                val expectedMessage = expectedMessages.optJSONObject(index) ?: continue
                val actualMessage = actualMessages.optJSONObject(index) ?: continue
                if (expectedMessage.optString("role") == "assistant" &&
                    actualMessage.optString("role") == "assistant"
                ) {
                    if (!actualMessage.has("reasoning")) expectedMessage.remove("reasoning")
                    if (!actualMessage.has("content")) actualMessage.put("content", JSONObject.NULL)
                }
            }
        }
        if (expected.opt("tool_choice") == "auto" && !actual.has("tool_choice")) {
            actual.put("tool_choice", "auto")
        }
    }

    /** REQ_IMAGE_SHAPE: text part, then an image_url data URL; `detail` is the only extra key allowed. */
    private fun verifyImageShape(spec: CaseSpec, body: String) {
        val root = try {
            JSONObject(body)
        } catch (e: JSONException) {
            failCase(spec, "request body is not a JSON object: ${abbreviate(body, 500)}")
        }
        val messages = root.optJSONArray("messages") ?: failCase(spec, "messages is not an array")
        assertTrue(messages.length() >= 2, "${spec.id}: messages has ${messages.length()} entries, expected at least 2")
        val user = messages.optJSONObject(1) ?: failCase(spec, "messages[1] is not an object")
        assertEquals("user", user.optString("role"), "${spec.id}: messages[1].role")
        val content = user.optJSONArray("content")
            ?: failCase(spec, "messages[1].content must be an array, was ${user.opt("content")}")
        assertEquals(2, content.length(), "${spec.id}: messages[1].content size")

        val textPart = content.optJSONObject(0) ?: failCase(spec, "messages[1].content[0] is not an object")
        assertEquals(setOf("type", "text"), textPart.keySet(), "${spec.id}: messages[1].content[0] keys")
        assertEquals("text", textPart.optString("type"), "${spec.id}: messages[1].content[0].type")
        assertEquals("look", textPart.optString("text"), "${spec.id}: messages[1].content[0].text")

        val imagePart = content.optJSONObject(1) ?: failCase(spec, "messages[1].content[1] is not an object")
        assertEquals(
            setOf("type", "image_url"),
            imagePart.keySet(),
            "${spec.id}: messages[1].content[1] keys",
        )
        assertEquals("image_url", imagePart.optString("type"), "${spec.id}: messages[1].content[1].type")
        val imageUrl = imagePart.optJSONObject("image_url")
            ?: failCase(spec, "messages[1].content[1].image_url is not an object")
        val unexpectedKeys = imageUrl.keySet() - setOf("url", "detail")
        assertTrue(
            unexpectedKeys.isEmpty(),
            "${spec.id}: messages[1].content[1].image_url has unexpected keys $unexpectedKeys",
        )
        assertEquals(
            expectedImageDataUrl(),
            imageUrl.optString("url"),
            "${spec.id}: messages[1].content[1].image_url.url",
        )
    }

    private fun expectedImageDataUrl(): String =
        "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() })

    private fun drainRequests(server: MockWebServer): List<RecordedRequest> {
        val requests = ArrayList<RecordedRequest>()
        while (true) {
            val request = server.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            requests.add(request)
        }
        return requests
    }

    private class AwaitOutcome(
        val turn: Turn?,
        val error: LlmError?,
        val unexpected: Throwable?,
        val finishedAt: Long,
    )

    private inner class AwaitProbe(
        private val spec: CaseSpec,
        val thread: Thread,
        private val holder: AtomicReference<AwaitOutcome>,
    ) {
        fun join(deadlineMs: Long): AwaitOutcome {
            thread.join(deadlineMs)
            if (thread.isAlive) {
                failCase(spec, "await() did not return within ${deadlineMs}ms")
            }
            return holder.get() ?: failCase(spec, "await() produced neither a Turn nor an error")
        }
    }

    private fun startAwait(spec: CaseSpec, pending: PendingTurn, label: String): AwaitProbe {
        val holder = AtomicReference<AwaitOutcome>()
        val waiter = Thread({
            var turn: Turn? = null
            var error: LlmError? = null
            var unexpected: Throwable? = null
            try {
                turn = pending.await()
            } catch (e: LlmError) {
                error = e
            } catch (e: Throwable) {
                unexpected = e
            }
            holder.set(AwaitOutcome(turn, error, unexpected, System.nanoTime()))
        }, "conformance-await-${spec.id}-$label")
        waiter.isDaemon = true
        waiter.start()
        return AwaitProbe(spec, waiter, holder)
    }

    private fun describe(outcome: AwaitOutcome): String = when {
        outcome.unexpected != null ->
            "threw ${outcome.unexpected.javaClass.name}: ${outcome.unexpected.message}"
        outcome.turn != null -> {
            val turn = outcome.turn
            "Turn(stop=${turn.stop}, textLen=${turn.text?.length ?: -1}, " +
                "reasoningLen=${turn.reasoning?.length ?: -1}, toolCalls=${turn.toolCalls.size}, " +
                "attempts=${turn.attempts}, usage=${turn.usage})"
        }
        outcome.error != null -> outcome.error.javaClass.simpleName
        else -> "<no outcome>"
    }

    private fun millis(nanos: Long): Long = nanos / 1_000_000L

    private fun stopName(stop: StopReason): String = when (stop) {
        StopReason.ToolUse -> "ToolUse"
        StopReason.EndTurn -> "EndTurn"
        StopReason.MaxTokens -> "MaxTokens"
        StopReason.ContentFilter -> "ContentFilter"
        is StopReason.Unknown -> "Unknown:${stop.raw}"
    }

    private fun failCase(spec: CaseSpec, message: String): Nothing =
        throw AssertionError("[${spec.id}] $message")

    private companion object {
        const val API_KEY = "test-key"
        const val AWAIT_DEADLINE_MS = 30_000L
        const val CANCEL_AWAIT_DEADLINE_MS = 5_000L
        const val CANCELLED_AWAIT_LIMIT_MS = 500L
        const val CANCEL_AWAIT_COUNT = 3
        const val SUBSEQUENT_AWAITS_COUNT = 3
        const val RACE_SUBSEQUENT_AWAITS = 2
        const val WORKER_THREAD_GRACE_MS = 1_000L
        const val CANCEL_RACE_THREAD_GRACE_MS = 1_500L
    }
}
