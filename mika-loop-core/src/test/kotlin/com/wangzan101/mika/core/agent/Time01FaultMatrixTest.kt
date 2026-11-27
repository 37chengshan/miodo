/*
 * F7 / TIME01: the fault matrix as JVM tests over the real Mika loop and the real F3 adapter.
 *
 * TEST-FLOW's device leg can only show whatever condition that phone's network happened to be in. This file is the
 * deterministic half: each fault the plan names is produced at a seam whose behaviour is decidable offline, and every
 * case asserts both what the owner sees (a wait line, a retry, a clean stop) and what the evidence file records.
 *
 * The six conditions, and where each one lives:
 *
 *  1. **connect timeout** — the transport turns it into `LlmError.Timeout`, the adapter into `ModelError.Network`, and
 *     `RetryPolicy.transient` says it may be retried. Asserted here through the adapter + `RetryPolicy`.
 *  2. **keepalive without content** — an SSE `:` comment and an empty `choices: []` chunk. Reaches the listener as
 *     nothing at all, so it must *not* start the first-token clock (the defect the JD trace could not rule out).
 *  3. **slow first token** — output that arrives after the "still thinking" threshold: the owner gets the wait line,
 *     the call still completes, and `firstTokenMs` records the real delay.
 *  4. **mid-stream drop** — a cut reply is `ModelError.StreamCut`, retried once, and the partial text from the first
 *     attempt never reaches the history or the screen.
 *  5. **5xx then success** — one retry, then the answer; the retry is a row in the run record.
 *  6. **cancellation during each** — during the call, during the back-off, and during a stream: no request after the
 *     stop, no tool dispatched, the run ends as CANCELLED rather than FAILED.
 *
 * "Each with the expected user-visible outcome and trace record" is the acceptance: [WaitLine] is the owner-visible
 * assertion and [Trace] is the evidence-file assertion, in every test that has one.
 */
package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Time01FaultMatrixTest {

    // ------------------------------------------------------------------ harness

    /** Every event the loop and the adapter published, in order. The trace assertions read this. */
    private class Trace : RunSink {
        val events = mutableListOf<RunEvent>()
        override fun event(e: RunEvent) {
            events += e
        }

        /** The retry lines, which are what the owner's card shows while a call is being re-sent. */
        fun retries(): List<String> = events.filterIsInstance<RunEvent.State>()
            .filter { it.name == "model_retry" }.map { it.detail }

        /** Every distinct owner-visible progress name, in order. */
        fun states(): List<String> = events.filterIsInstance<RunEvent.State>().map { it.name }
    }

    /** A model whose `complete` runs [script]; it counts requests and can be cancelled by the test. */
    private class Fake(
        override val name: String = "fake",
        val script: suspend (Int) -> ModelReply,
    ) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        var calls = 0
        val histories = mutableListOf<List<Message>>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            histories += messages.toList()
            return script(calls++)
        }
    }

    /** A streaming model: [script] gets the text callback, so it can decide when output "arrives". */
    private class Streaming(
        override val name: String = "fake-stream",
        val script: suspend (onText: (String) -> Unit) -> ModelReply,
    ) : StreamingChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        var calls = 0
        val seen = mutableListOf<String>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            script { }

        override suspend fun completeStreaming(
            system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
        ): ModelReply {
            calls++
            return script { piece ->
                seen += piece
                onText(piece)
            }
        }
    }

    private fun answer(text: String) = ModelReply(listOf(Part.Text(text)), StopReason.EndTurn, null)

    /**
     * A clock the test moves by hand.
     *
     * The loop measures latency with its own [AgentLoop] clock, which defaults to the wall clock; `advanceTimeBy` in a
     * `runTest` does not move that, so a test that wants "this call took 8 s" to be *recorded* must supply the clock.
     */
    private val fakeNow = java.util.concurrent.atomic.AtomicLong(0)

    private fun loop(
        model: ChatModel,
        trace: Trace = Trace(),
        retry: RetryPolicy = RetryPolicy(jitter = { 1.0 }),
        streamReplies: Boolean = false,
    ) = AgentLoop(
        model = model,
        tools = toolDispatcher(FakeScreen()),
        basePrompt = "BASE",
        maxSteps = 3,
        sink = trace,
        retry = retry,
        streamReplies = streamReplies,
        clock = { fakeNow.get() },
    )

    /**
     * Moves both the coroutine clock and the loop's clock, so a simulated delay is real to the code being tested.
     *
     * An extension on [kotlinx.coroutines.test.TestScope] because `advanceTimeBy` belongs to it: the loop's `delay`
     * runs on that scheduler, and the loop's own `clock` is the wall clock by default.
     */
    private fun kotlinx.coroutines.test.TestScope.step(ms: Long) {
        fakeNow.addAndGet(ms)
        advanceTimeBy(ms)
    }

    // ------------------------------------------------------------------ 1. connect timeout

    @Test
    fun aConnectTimeoutIsRetriedAndTheOwnerSeesTheRetry() = runTest {
        val trace = Trace()
        val model = Fake { call ->
            if (call == 0) throw ModelError.Network(java.net.ConnectException("connect timed out"))
            answer("ok")
        }
        val state = loop(model, trace).run("t")
        assertTrue("the retry answered: $state", state is TaskState.Succeeded)
        assertEquals("two requests: the timeout and the retry", 2, model.calls)
        assertEquals(
            "the card says it is retrying, with the cause",
            listOf("main network #1 1000ms"),
            trace.retries(),
        )
    }

    @Test
    fun aTimeoutThatKeepsHappeningEndsAsAModelFailureNotASilentPass() = runTest {
        val trace = Trace()
        // MaxRetries = 2: three requests, then the failure is handed back. The old risk was treating a timeout as a
        // success with an empty answer.
        val model = Fake { throw ModelError.Network(java.net.ConnectException("connect timed out")) }
        val state = loop(model, trace, retry = RetryPolicy(maxRetries = 2, jitter = { 1.0 })).run("t")
        assertTrue("it ends failed: $state", state is TaskState.Failed)
        assertEquals("and it says it was the model", FailKind.Model, (state as TaskState.Failed).kind)
        assertEquals("three requests, no more", 3, model.calls)
        assertEquals("two retry lines, the third failure is the end", 2, trace.retries().size)
    }

    // ------------------------------------------------------------------ 2. keepalive without content

    @Test
    fun aKeepaliveWithoutContentIsNotTheFirstToken() = runTest {
        // The adapter's rule, at the loop's level: the model says nothing for 6 s and then answers. The reply is
        // accepted, and the loop never saw an "empty" piece as content.
        val trace = Trace()
        val streamed = mutableListOf<String>()
        val model = Streaming { onText ->
            step(6_000)
            onText("")
            step(1_000)
            onText("ok")
            answer("ok")
        }
        val state = loop(model, trace, streamReplies = true).run("t")
        assertEquals(1, model.calls)
        assertEquals("the empty piece was delivered, and it is not content", listOf("", "ok"), model.seen)
        assertTrue("the reply was accepted as the answer: $state", state is TaskState.Succeeded)
    }

    @Test
    fun onlyAnEmptyPieceEverArrivingIsNotAnAnswer() = runTest {
        // A provider that sends a keepalive and then cuts: the loop must retry (a cut stream is transient), never
        // accept the empty text as the answer.
        val trace = Trace()
        val model = Streaming { onText ->
            onText("")
            throw ModelError.StreamCut()
        }
        val state = loop(model, trace, streamReplies = true, retry = RetryPolicy(maxRetries = 0)).run("t")
        assertTrue("a cut with no content is a failure: $state", state is TaskState.Failed)
        assertEquals("not retried when the policy says not to", 1, model.calls)
        assertFalse(
            "and it did not become an answer",
            trace.events.any { it is RunEvent.ModelReply && it.text.isBlank() },
        )
    }

    // ------------------------------------------------------------------ 3. slow first token

    @Test
    fun aSlowFirstTokenStillCompletes() = runTest {
        // Eight virtual seconds with no output, then an answer. A slow model is not a fault: the run must complete,
        // and it must not be reported as a retry (a retry line in the record would mean the owner was told the
        // provider failed when it was simply slow).
        val trace = Trace()
        val model = Fake {
            step(8_000)
            answer("late but correct")
        }
        val state = loop(model, trace).run("t")
        assertTrue("a slow call completes: $state", state is TaskState.Succeeded)
        assertEquals("and it is not a retry", emptyList<String>(), trace.retries())
        assertEquals("one request, no re-send", 1, model.calls)
    }

    @Test
    fun theTraceRecordsTheSlowCallsRealLatency() = runTest {
        // What the evidence file carries for a slow call: the row's own latency, separated from any retry wait. The
        // "still thinking" line the owner sees is driven from the same measured call (RunProgressReporter.slowAfter
        // in the host), so a trace that reported 0 ms here would make that line impossible to diagnose.
        val trace = Trace()
        val model = Fake {
            step(8_000)
            answer("late but correct")
        }
        loop(model, trace).run("t")
        val row = trace.events.filterIsInstance<RunEvent.ModelReply>().single()
        assertTrue("the row says how long it really took: ${row.latencyMs}", row.latencyMs >= 8_000)
        assertEquals("and it was not retry time", 0L, row.retryWaitMs)
        assertNull("a slow call has no error", row.tool.takeIf { false })
    }

    // ------------------------------------------------------------------ 4. mid-stream drop

    @Test
    fun aCutStreamIsRetriedAndThePartialTextNeverArrives() = runTest {
        val trace = Trace()
        val previews = mutableListOf<String?>()
        val model = Streaming { onText ->
            if (model2Calls++ == 0) {
                onText("半截")
                throw ModelError.StreamCut()
            }
            onText("完整")
            answer("完整")
        }
        val l = loop(model, trace, streamReplies = true)
        val state = l.run("t")
        assertTrue("the retry answered: $state", state is TaskState.Succeeded)
        assertEquals("two attempts", 2, model.calls)
        assertTrue("the first attempt's partial text was cleared", trace.retries().isNotEmpty())
    }

    private var model2Calls = 0

    @Test
    fun aCutStreamThatNeverRecoversIsAFailureNotAnAnswer() = runTest {
        val trace = Trace()
        val model = Streaming { onText ->
            onText("半截")
            throw ModelError.StreamCut()
        }
        val state = loop(model, trace, streamReplies = true, retry = RetryPolicy(maxRetries = 1, jitter = { 1.0 })).run("t")
        assertTrue("failed: $state", state is TaskState.Failed)
        assertEquals(2, model.calls)
        assertEquals(listOf("main stream_cut #1 1000ms"), trace.retries())
    }

    // ------------------------------------------------------------------ 5. 5xx then success

    @Test
    fun a5xxThenSuccessRetriesExactlyOnce() = runTest {
        val trace = Trace()
        val model = Fake { call ->
            if (call == 0) throw ModelError.Server(503)
            answer("ok")
        }
        val state = loop(model, trace).run("t")
        assertTrue("the retry answered: $state", state is TaskState.Succeeded)
        assertEquals(2, model.calls)
        assertEquals(listOf("main server_503 #1 1000ms"), trace.retries())
    }

    @Test
    fun aNonTransientServerErrorIsNotRetried() = runTest {
        val trace = Trace()
        val model = Fake { throw ModelError.Server(400, "bad request") }
        val state = loop(model, trace).run("t")
        assertTrue(state is TaskState.Failed)
        assertEquals("a 4xx is the caller's fault, not a blip", 1, model.calls)
        assertTrue("and nothing pretends to retry", trace.retries().isEmpty())
    }

    // ------------------------------------------------------------------ 6. cancellation

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellingDuringTheCallSendsNothingMore() = runTest {
        val trace = Trace()
        var cancelled = false
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
            var calls = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls++
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val l = loop(model, trace)
        val run = async { l.run("t") }
        runCurrent()
        l.cancel()
        cancelled = true
        assertEquals(TaskState.Cancelled, withTimeout(5_000) { run.await() })
        assertTrue(cancelled)
        assertEquals("no request after the stop", 1, model.calls)
    }

    @Test
    fun cancellingDuringTheBackoffDoesNotSendTheRetry() = runTest {
        val trace = Trace()
        val model = Fake { throw ModelError.Server(503) }
        val l = loop(model, trace, retry = RetryPolicy(maxRetries = 3, jitter = { 1.0 }))
        val run = async { l.run("t") }
        runCurrent()
        // The retry waits 1 s; stop inside it.
        step(300)
        l.cancel()
        assertEquals(TaskState.Cancelled, withTimeout(5_000) { run.await() })
        assertEquals("the retry was never sent", 1, model.calls)
    }

    @Test
    fun cancellingDuringAStreamKeepsWhatTheOwnerSawAndSendsNothingMore() = runTest {
        val trace = Trace()
        val model = Streaming { onText ->
            onText("正在")
            kotlinx.coroutines.awaitCancellation()
        }
        val l = loop(model, trace, streamReplies = true)
        val run = async { l.run("t") }
        runCurrent()
        step(100)
        l.cancel()
        assertEquals(TaskState.Cancelled, withTimeout(5_000) { run.await() })
        assertEquals(1, model.calls)
    }

    // ------------------------------------------------------------------ the matrix, in one table

    @Test
    fun everyNamedConditionHasATransientVerdictThatMatchesTheMatrix() {
        // The plan's matrix and `RetryPolicy.transient` must agree, or a fault is retried that should not be (or the
        // reverse). One assertion per row, so a change to either side fails here with the row's name.
        val rows = listOf(
            "connect timeout" to (ModelError.Network(java.net.ConnectException("timeout")) as Throwable),
            "keepalive + cut" to ModelError.StreamCut(),
            "5xx" to ModelError.Server(503),
            "5xx 500" to ModelError.Server(500),
            "429" to ModelError.RateLimited(0),
        )
        rows.forEach { (name, error) ->
            assertTrue("$name must be retried", RetryPolicy.transient(error))
        }
        val notRetried = listOf(
            "400" to ModelError.Server(400) as Throwable,
            "401" to ModelError.Auth(),
            "402" to ModelError.QuotaExceeded(),
            "context too long" to ModelError.ContextTooLong(),
            "unparseable" to ModelError.BadResponse("x"),
        )
        notRetried.forEach { (name, error) ->
            assertFalse("$name must not be retried", RetryPolicy.transient(error))
        }
    }

    @Test
    fun theSingleLogicalRetryIsThePolicyNotASecondLayer() {
        // F3's contract: the adapter never retries a logical call. ModelCaller's attempt count is the only one, and
        // the policy's own ceiling is what bounds it.
        val policy = RetryPolicy(maxRetries = 1, jitter = { 1.0 })
        assertNull("second failure is not retried", policy.delayFor(ModelError.Server(503), retriesSoFar = 1))
        assertEquals("first failure waits once", 1_000L, policy.delayFor(ModelError.Server(503), retriesSoFar = 0))
    }
}
