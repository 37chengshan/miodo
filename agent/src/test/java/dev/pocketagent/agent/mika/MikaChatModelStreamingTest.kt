package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason as WireStop
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.TurnListener
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C1 (P0 of `loop/reviews/GPT-SMC-PLAN-1.md` §2): the streaming callback's **contract**.
 *
 * `mika-loop-core/.../model/ChatModel.kt` says the callback receives *the visible text this request has produced so
 * far* — a snapshot, not a delta. `AgentLoop.previewFor` then assigns that value straight onto the running state, so a
 * delta-shaped callback would show the owner only the newest fragment.
 *
 * The adapter therefore accumulates the snapshot itself, and these tests pin all four facts the loop depends on:
 *
 *  1. two pieces `你` then `好` read as `你` then `你好`, never `你` then `好`;
 *  2. tool-call fragments and empty pieces never reach the callback (they are not visible text);
 *  3. an empty string is the caller's reset — the loop sends it on every retry and on a model switch, and the next
 *     snapshot must start from nothing rather than from the abandoned attempt's text;
 *  4. a finished call hands back exactly what a non-streaming call would, so streaming cannot change an answer.
 */
class MikaChatModelStreamingTest {

    private val capabilities = Capabilities(toolCalls = true, vision = true, contextTokens = 128_000, reasoning = true)

    /**
     * One request whose stream is scripted piece by piece.
     *
     * [script] runs inside `await`, which is where the transport's own listener callbacks happen, so the adapter's
     * accumulation is exercised in the real order (callback first, `Turn` last).
     */
    private class ScriptedClient(
        private val failure: LlmError? = null,
        private val script: (TurnListener) -> Turn,
    ) : ChatClient {
        val requests = mutableListOf<ChatRequest>()

        override fun start(request: ChatRequest): PendingTurn = start(request, object : TurnListener {})

        override fun start(request: ChatRequest, listener: TurnListener): PendingTurn {
            requests += request
            return object : PendingTurn {
                override fun await(): Turn {
                    failure?.let { throw it }
                    return script(listener)
                }

                override fun cancel() {}
            }
        }
    }

    private fun call(
        client: ScriptedClient,
        onText: (String) -> Unit,
    ): com.wangzan101.mika.core.model.ModelReply = runBlocking {
        MikaChatModel(client, "fake", capabilities, streams = true).completeStreaming(
            system = "system",
            messages = listOf(Message(Role.User, listOf(Part.Text("你好")), Author.User)),
            tools = listOf(ToolSpec("phone_tap", "tap", """{"type":"object"}""")),
            onText = onText,
        )
    }

    private fun turn(text: String?) = Turn(text, null, emptyList(), WireStop.EndTurn, null, 1)

    // ---- 1: snapshots, not deltas ------------------------------------------------------------------------------

    @Test
    fun theCallbackReceivesTheWholeVisibleTextSoFar() {
        val seen = mutableListOf<String>()
        val client = ScriptedClient { listener ->
            listener.onText("你")
            listener.onText("好")
            turn("你好")
        }
        call(client, seen::add)

        assertEquals("a snapshot per piece, each one the full text", listOf("你", "你好"), seen)
    }

    @Test
    fun theCallbackCountsOnlyVisibleTextNotReasoning() {
        val seen = mutableListOf<String>()
        val client = ScriptedClient { listener ->
            listener.onReasoning("先想")
            listener.onText("答")
            listener.onReasoning("再想")
            listener.onText("案")
            turn("答案")
        }
        call(client, seen::add)

        // The reasoning belongs to the thought row (a separate channel); this callback is the answer's own text.
        assertEquals(listOf("答", "答案"), seen)
    }

    // ---- 2: tool fragments are not visible text --------------------------------------------------------------

    @Test
    fun toolCallFragmentsNeverReachTheCallback() {
        val seen = mutableListOf<String>()
        val client = ScriptedClient { listener ->
            listener.onText("我看看")
            listener.onToolDelta()
            listener.onToolDelta()
            listener.onText("")
            turn("我看看")
        }
        call(client, seen::add)

        assertEquals("only the visible piece, once", listOf("我看看"), seen)
    }

    @Test
    fun everySnapshotStartsWithTheWholeAnswerOfItsOwnAttempt() {
        // This is what makes the answer row correct without any reset signal: a reader replaces the row's text with
        // each snapshot, so a retry's first snapshot can never be appended to the abandoned attempt's words.
        val seen = mutableListOf<String>()
        val client = ScriptedClient { listener ->
            listener.onText("第")
            listener.onText("一段")
            turn("第一段")
        }
        call(client, seen::add)

        assertEquals(listOf("第", "第一段"), seen)
        assertTrue("each snapshot is a prefix of the next", seen.zipWithNext().all { (a, b) -> b.startsWith(a) })
    }

    // ---- 3: an empty piece is the reset ----------------------------------------------------------------------

    @Test
    fun anEmptyPieceIsNotAReset() {
        // The transport sends "" for a `role`-only delta and for an empty usage chunk: "nothing arrived". Treating it
        // as a reset would wipe text the owner is already reading, so it publishes nothing and keeps the snapshot.
        val seen = mutableListOf<String>()
        val client = ScriptedClient { listener ->
            listener.onText("旧")
            listener.onText("")
            listener.onText("新")
            turn("旧新")
        }
        call(client, seen::add)

        assertEquals(listOf("旧", "旧新"), seen)
    }

    @Test
    fun aRetryAfterAFailureStartsFromNothing() {
        // `ModelCaller` sends "" before asking again, exactly like a model switch. The second attempt's first piece
        // must be a snapshot of the second attempt, not of both.
        val seen = mutableListOf<String>()
        var attempts = 0
        val client = ScriptedClient(
            script = { listener ->
                attempts++
                if (attempts == 1) {
                    listener.onText("半句")
                    throw LlmError.Timeout()
                }
                listener.onText("整")
                listener.onText("句")
                turn("整句")
            },
        )
        val model = MikaChatModel(client, "fake", capabilities, streams = true)
        runBlocking {
            val first = runCatching {
                model.completeStreaming("s", listOf(Message(Role.User, listOf(Part.Text("x")), Author.User)), emptyList()) { seen += it }
            }
            assertTrue("the first attempt failed", first.isFailure)
            model.completeStreaming("s", listOf(Message(Role.User, listOf(Part.Text("x")), Author.User)), emptyList()) { seen += it }
        }

        assertEquals("the failed attempt's text, then the retry's own", listOf("半句", "整", "整句"), seen)
    }

    // ---- 4: the answer is the same with or without streaming ---------------------------------------------------

    @Test
    fun aStreamedReplyIsTheSameTextAsAWholeOne() {
        val streamedClient = ScriptedClient { listener ->
            listener.onText("答")
            listener.onText("案")
            turn("答案")
        }
        val streamed = call(streamedClient) { }
        val whole = runBlocking {
            MikaChatModel(streamedClient, "fake", capabilities, streams = false).complete(
                "system",
                listOf(Message(Role.User, listOf(Part.Text("你好")), Author.User)),
                emptyList(),
            )
        }

        val text = { reply: com.wangzan101.mika.core.model.ModelReply ->
            reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
        }
        assertEquals("答案", text(streamed))
        assertEquals("the finished text is the same either way", text(streamed), text(whole))
    }

    @Test
    fun theFinishedReplyKeepsWhatArrivedWhenTheStreamWasCutShort() {
        // A provider can deliver half an answer and then fail. The owner has already read that half, so the failure
        // must not erase it: the trace's `reply` field and the row both keep it.
        val events = mutableListOf<MikaTraceEvent>()
        val seen = mutableListOf<String>()
        val client = ScriptedClient(
            script = { listener ->
                listener.onText("已经收到的")
                throw LlmError.Truncated("stream ended before any finish_reason")
            },
        )
        val model = MikaChatModel(client, "fake", capabilities, streams = true, onEvent = { events += it })
        val failure = runCatching {
            runBlocking {
                model.completeStreaming("s", listOf(Message(Role.User, listOf(Part.Text("x")), Author.User)), emptyList()) { seen += it }
            }
        }
        assertTrue("a cut stream is still a failure the loop must see", failure.isFailure)

        assertEquals("the owner saw it", listOf("已经收到的"), seen)
        assertEquals("and the trace records what was shown", "已经收到的", events.single().reply)
    }

    // ---- the reply a caller sees on a cancelled call -----------------------------------------------------------

    @Test
    fun aCancelledCallDoesNotPublishAFinishedReply() {
        val events = mutableListOf<MikaTraceEvent>()
        val client = ScriptedClient(
            script = { listener ->
                listener.onText("半")
                throw kotlinx.coroutines.CancellationException("stopped")
            },
        )
        val model = MikaChatModel(client, "fake", capabilities, streams = true, onEvent = { events += it })
        val outcome = runCatching {
            runBlocking {
                model.completeStreaming("s", listOf(Message(Role.User, listOf(Part.Text("x")), Author.User)), emptyList()) { }
            }
        }
        assertTrue(outcome.isFailure)

        val event = events.single()
        assertFalse("a cancellation is not a provider error", event.error != null && event.error != "CancellationException")
        assertEquals("the trace keeps the partial text it reached", "半", event.reply)
    }
}
