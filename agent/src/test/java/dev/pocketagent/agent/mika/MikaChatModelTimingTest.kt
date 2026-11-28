package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.TurnListener
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * F3 / TIME01: only effective output starts the first-token clock.
 *
 * The device trace has one turn at `durationMs = 17_022` whose `firstTokenMs` is 3_168 — the row itself does not say
 * it timed out, so the timeout the log reports must be read per attempt and not inferred from a long turn. What the
 * trace *cannot* show is whether the 3_168 ms was the model's first real word or a keepalive that arrived first.
 * These tests pin the distinction on the adapter, where it is decidable:
 *
 *  - an SSE keepalive (`:` line) never reaches the listener at all (`OkHttpChatClient` skips it);
 *  - a `role`-only delta and an empty `choices: []` usage chunk reach it as nothing;
 *  - an empty content piece is delivered as `""` and must not count;
 *  - a real text or reasoning piece does start the clock.
 */
class MikaChatModelTimingTest {

    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = true)

    /** A client whose one call runs [script] with the listener the adapter passed. */
    private class ScriptedClient(private val script: (TurnListener) -> Turn) : ChatClient {
        var requests = mutableListOf<ChatRequest>()
        var listeners = 0

        override fun start(request: ChatRequest): PendingTurn = start(request, object : TurnListener {})

        override fun start(request: ChatRequest, listener: TurnListener): PendingTurn {
            requests += request
            listeners++
            return object : PendingTurn {
                override fun await(): Turn = script(listener)
                override fun cancel() {}
            }
        }
    }

    private fun model(
        script: (TurnListener) -> Turn,
        events: MutableList<MikaTraceEvent> = mutableListOf(),
        clock: AtomicLong = AtomicLong(0),
    ): Pair<MikaChatModel, ScriptedClient> {
        val client = ScriptedClient(script)
        val m = MikaChatModel(
            client = client,
            name = "fake-model",
            caps = capabilities,
            streams = true,
            onEvent = { events += it },
            now = { clock.get() },
        )
        return m to client
    }

    /** A clock the script can advance, so "first token arrived at X ms" is asserted, not measured. */
    private class StepClock(var now: Long = 0) {
        fun advance(ms: Long) {
            now += ms
        }
    }

    @Test
    fun keepaliveAndEmptyPiecesDoNotStartTheClock() = runBlocking {
        val events = mutableListOf<MikaTraceEvent>()
        val clock = StepClock()
        val client = ScriptedClient { listener ->
            // What a provider sends while it is still thinking: nothing the loop can act on.
            clock.advance(500); listener.onReasoning("")
            clock.advance(500); listener.onText("")
            clock.advance(500); listener.onToolDelta()
            clock.advance(4_000)
            // Then the first real word:
            listener.onText("Searching")
            clock.advance(1_000)
            Turn("Searching", null, emptyList(), StopReason.EndTurn, null, 1)
        }
        val m = MikaChatModel(
            client = client, name = "fake", caps = capabilities, streams = true,
            onEvent = { events += it }, now = { clock.now },
        )
        m.complete("sys", listOf(Message(Role.User, listOf(Part.Text("go")), com.wangzan101.mika.core.model.Author.User)), emptyList())
        val row = events.single()
        assertEquals("first effective output was at 5500 ms, four empty pieces earlier", 5_500L, row.firstTokenMs)
        assertEquals(6_500L, row.durationMs)
    }

    @Test
    fun noOutputAtAllLeavesFirstTokenNullRatherThanZero() = runBlocking {
        val events = mutableListOf<MikaTraceEvent>()
        val clock = StepClock()
        val client = ScriptedClient { listener ->
            clock.advance(15_000)
            listener.onReasoning("")
            // The provider gave up without saying anything the loop could use.
            throw LlmError.Timeout()
        }
        val m = MikaChatModel(
            client = client, name = "fake", caps = capabilities, streams = true,
            onEvent = { events += it }, now = { clock.now },
        )
        val failure = runCatching {
            m.complete("sys", listOf(Message(Role.User, listOf(Part.Text("go")), com.wangzan101.mika.core.model.Author.User)), emptyList())
        }.exceptionOrNull()
        assertNotNull(failure)
        val row = events.single()
        assertNull("a timeout with no output must not claim a first token", row.firstTokenMs)
        assertEquals(15_000L, row.durationMs)
        // F5C-B2: the row carries the transport's detail too, so a timeout is not silently the same row as a
        // credential rejection (both were `Network`).
        assertEquals("Network: timeout", row.error)
    }

    @Test
    fun reasoningAloneStartsTheClock() = runBlocking {
        val events = mutableListOf<MikaTraceEvent>()
        val clock = StepClock()
        val client = ScriptedClient { listener ->
            clock.advance(1_200)
            listener.onReasoning("Looking at the screen")
            clock.advance(800)
            Turn(null, "Looking at the screen", emptyList(), StopReason.EndTurn, null, 1)
        }
        val m = MikaChatModel(
            client = client, name = "fake", caps = capabilities, streams = true,
            onEvent = { events += it }, now = { clock.now },
        )
        m.complete("sys", listOf(Message(Role.User, listOf(Part.Text("go")), com.wangzan101.mika.core.model.Author.User)), emptyList())
        assertEquals(1_200L, events.single().firstTokenMs)
    }

    @Test
    fun everyLogicalCallGetsItsOwnClock() = runBlocking {
        val events = mutableListOf<MikaTraceEvent>()
        val clock = StepClock()
        var call = 0
        val client = ScriptedClient { listener ->
            call++
            if (call == 1) {
                clock.advance(9_000)
                throw LlmError.Http(503, "unavailable", 1)
            }
            clock.advance(700)
            listener.onText("Second time works")
            Turn("Second time works", null, emptyList(), StopReason.EndTurn, null, 1)
        }
        val m = MikaChatModel(
            client = client, name = "fake", caps = capabilities, streams = true,
            onEvent = { events += it }, now = { clock.now },
        )
        val history = listOf(Message(Role.User, listOf(Part.Text("go")), com.wangzan101.mika.core.model.Author.User))
        runCatching { m.complete("sys", history, emptyList()) }
        m.complete("sys", history, emptyList())
        assertEquals(2, events.size)
        assertNull("the failed attempt produced nothing", events[0].firstTokenMs)
        assertEquals("Server: HTTP 503", events[0].error)
        assertEquals("the retry must not inherit the failed attempt's 9 s", 700L, events[1].firstTokenMs)
        assertEquals(700L, events[1].durationMs)
    }

    @Test
    fun aToolCallFragmentIsNotFirstOutput() = runBlocking {
        // `onToolDelta` carries no payload: an empty packet and a real fragment look the same, so neither starts the
        // clock. The Turn's own tool calls are what the loop acts on, and they are timestamped by the reply itself.
        val events = mutableListOf<MikaTraceEvent>()
        val clock = StepClock()
        val client = ScriptedClient { listener ->
            clock.advance(2_000); listener.onToolDelta()
            clock.advance(3_000)
            Turn(null, null, listOf(ToolCall("c1", "phone_observe", "{}")), StopReason.ToolUse, null, 1)
        }
        val m = MikaChatModel(
            client = client, name = "fake", caps = capabilities, streams = true,
            onEvent = { events += it }, now = { clock.now },
        )
        m.complete("sys", listOf(Message(Role.User, listOf(Part.Text("go")), com.wangzan101.mika.core.model.Author.User)), emptyList())
        val row = events.single()
        assertNull("a tool-call fragment must not claim a first token", row.firstTokenMs)
        assertEquals(listOf("c1"), row.callIds)
    }

    @Test
    fun aRateLimitDoesNotCarryItsOwnBackoffIntoTheLoop() {
        // TIME01's "one layer only": the transport honours Retry-After for its own attempts, so the 429 handed to
        // `ModelCaller` must not name a second wait — otherwise the two back-offs multiply.
        val e = MikaChatModel.toMikaError(LlmError.Http(429, "", 1), "fake")
        assertNull(
            "the 429 must arrive without a retryAfterMs of its own",
            (e as com.wangzan101.mika.core.model.ModelError.RateLimited).retryAfterMs,
        )
    }

    @Test
    fun aServerErrorIsTransientSoTheLoopMayRetryItOnce() {
        // The other half: the class must be one `RetryPolicy` calls transient, or a 503 would never be retried.
        val e = MikaChatModel.toMikaError(LlmError.Http(503, "", 1), "fake")
        assertTrue(com.wangzan101.mika.core.agent.RetryPolicy.transient(e))
    }

    @Test
    fun offersToolsWithoutRequiringACall() = runBlocking {
        // F5C: this used to assert `requireToolUse` — the inverse of what the loop needs. Mika ends a task on a
        // reply with text and no call (`AgentLoop.conclude`), so `tool_choice: "required"` made that ending
        // unreachable: on VD01 20261128-152547 the model reasoned "Done. Report." from turn 4 and called tools for
        // eleven more turns instead. `MikaToolChoiceTest` pins the encoded body; this keeps the timing test's own
        // two facts (tools still offered, still streaming) where they were.
        val events = mutableListOf<MikaTraceEvent>()
        val client = ScriptedClient { Turn("done", null, emptyList(), StopReason.EndTurn, null, 1) }
        val m = MikaChatModel(client = client, name = "fake", caps = capabilities, streams = true, onEvent = { events += it })
        val tools = listOf(ToolSpec("phone_observe", "look", "{}"))
        m.complete("sys", listOf(Message(Role.User, listOf(Part.Text("go")), com.wangzan101.mika.core.model.Author.User)), tools)
        assertEquals("the tools travel with the request", 1, client.requests.single().tools.size)
        assertFalse(
            "but a call is not mandatory: text is how the loop finishes",
            client.requests.single().requireToolUse,
        )
        assertTrue(client.requests.single().stream)
    }
}
