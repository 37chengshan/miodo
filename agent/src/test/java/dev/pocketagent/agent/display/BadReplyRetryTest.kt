package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A ten-turn run ended on its first unusable reply; the same screen is asked about once more. */
class BadReplyRetryTest {

    private class Fails(private val errors: List<LlmError>, private val onFail: () -> Unit = {}) : ChatClient {
        var calls = 0
        val waits = mutableListOf<Long>()
        val streamed = mutableListOf<Boolean>()
        override fun start(request: ChatRequest): PendingTurn {
            waits += request.timeoutMs
            streamed += request.stream
            val error = errors.getOrNull(calls++)
            return object : PendingTurn {
                override fun await(): Turn {
                    if (error != null) { onFail(); throw error }
                    return Turn(null, null, listOf(ToolCall("c1", "tap", """{"ref":"n0-1"}""")), StopReason.ToolUse, Usage(1, 1, 0, 0), 1)
                }
                override fun cancel() {}
            }
        }
    }

    private fun next(client: ChatClient) = runBlocking {
        ModelDisplayPlanner(client = client, model = "m", language = "en")
            .next("x", listOf(PlanningNode("n0-1", ElementRole.BUTTON, "Internet")), emptyList())
    }

    @Test
    fun oneReplyThatCannotBeUsedIsAskedForAgain() {
        for (error in listOf(LlmError.Malformed("x"), LlmError.Empty(), LlmError.Truncated("x"), LlmError.Timeout())) {
            val client = Fails(listOf(error))
            assertTrue("$error", next(client) is DisplayTool.Tap)
            assertEquals("$error", 2, client.calls)
        }
    }

    @Test
    fun aCallThatHangsIsGivenUpEarlyTheFirstTime() {
        val client = Fails(listOf(LlmError.Timeout()))
        next(client)
        assertEquals(listOf(12_500L, 25_000L), client.waits)
    }

    @Test
    fun eachStreamedAttemptHasABoundedDeadline() {
        val client = Fails(listOf(LlmError.Timeout()))
        runBlocking {
            ModelDisplayPlanner(client = client, model = "m", language = "en", streams = true)
                .next("x", listOf(PlanningNode("n0-1", ElementRole.BUTTON, "Internet")), emptyList())
        }
        assertEquals(listOf(25_000L, 25_000L), client.waits)
        assertEquals(listOf(true, true), client.streamed)
    }

    @Test
    fun theSecondBadReplyEndsIt() {
        val last = LlmError.Empty()
        val client = Fails(listOf(LlmError.Malformed("x"), last))
        try { next(client); fail() } catch (e: LlmError) { assertSame(last, e) }
        assertEquals(2, client.calls)
    }

    @Test
    fun aProviderThatAnsweredNoIsNotAskedTwice() {
        for (error in listOf(LlmError.Http(401, "", 1), LlmError.Http(402, "", 1), LlmError.Http(429, "", 3), LlmError.Http(500, "", 3), LlmError.Tls("x"), LlmError.Cancelled())) {
            val client = Fails(listOf(error))
            try { next(client); fail("$error") } catch (e: LlmError) { assertSame(error, e) }
            assertEquals("$error", 1, client.calls)
        }
    }

    @Test
    fun aRunThatWasStoppedMeanwhileIsNotAskedAgain() {
        lateinit var job: Job
        val client = Fails(listOf(LlmError.Timeout())) { job.cancel() }
        try {
            runBlocking {
                job = coroutineContext[Job]!!
                ModelDisplayPlanner(client = client, model = "m", language = "en").next("x", emptyList(), emptyList())
            }
            fail()
        } catch (_: CancellationException) {
        }
        assertEquals(1, client.calls)
    }
}
