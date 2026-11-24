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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 a22: a display lost while the model is thinking is noticed then, not after the answer.
 *
 * Measured on 5560: the virtual display went away at 04:20:13.154 (`live-stream end=Eof`) while the first model
 * request was in flight, and the run kept showing "the model is thinking" for a minute — the 0.5 s reaction people
 * had seen only happened when the loss coincided with an action or an observation.
 *
 * The seam is the planner's `whileWaiting`: it is asked on a short cadence while a request is in flight, and a
 * confirmed "gone" cancels the HTTP call itself (`PendingTurn.cancel()`), not just its result.
 */
class WaitingDisplayGoneTest {

    /**
     * A client whose call answers after [answerAfterMs] unless it is cancelled first.
     *
     * A client that only ever returns on cancel would hang every test that expects a normal answer, so the ordinary
     * case is a call that finishes on its own shortly after the watcher's first poll.
     */
    private class Hanging(private val answerAfterMs: Long = 60_000L) : ChatClient {
        var cancelled = false
        var started = 0

        override fun start(request: ChatRequest): PendingTurn {
            started++
            val latch = java.util.concurrent.CountDownLatch(1)
            if (answerAfterMs < 60_000L) {
                Thread {
                    Thread.sleep(answerAfterMs)
                    latch.countDown()
                }.apply { isDaemon = true }.start()
            }
            return object : PendingTurn {
                override fun await(): Turn {
                    latch.await()
                    if (cancelled) throw LlmError.Cancelled()
                    return Turn(null, null, listOf(ToolCall("c1", "tap", """{"ref":"n0-1"}""")), StopReason.ToolUse, Usage(1, 1, 0, 0), 1)
                }

                override fun cancel() {
                    cancelled = true
                    latch.countDown()
                }
            }
        }
    }

    private val nodes = listOf(PlanningNode("n0-1", ElementRole.BUTTON, "Internet"))

    @Test
    fun aDisplayLostWhileTheModelThinksCancelsTheRequestAndEndsTheStep() {
        val client = Hanging()
        val planner = ModelDisplayPlanner(client = client, model = "m", language = "en")
        // Gone from the first check: the display was already removed when the request went out.
        planner.whileWaiting = { true }
        val started = System.nanoTime()
        val failure = assertThrows(ModelDisplayPlanner.DisplayGoneWhileWaiting::class.java) {
            runBlocking { planner.next("x", nodes, emptyList()) }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("the request was cancelled, not merely abandoned", client.cancelled)
        assertEquals(1, client.started)
        assertTrue("and it was noticed well inside a model timeout: ${elapsedMs}ms", elapsedMs < 5_000)
        assertEquals("its own type, not a provider failure", ModelDisplayPlanner.DisplayGoneWhileWaiting::class.java, failure.javaClass)
    }

    @Test
    fun aDisplayThatAnswersInFlightIsNeverCancelled() {
        // The ordinary case: the display is there, the model answers. Nothing is cancelled and the tool comes back.
        val client = Hanging(answerAfterMs = 150)
        val planner = ModelDisplayPlanner(client = client, model = "m", language = "en")
        planner.whileWaiting = { false }
        val tool = runBlocking { planner.next("x", nodes, emptyList()) }
        assertEquals(DisplayTool.Tap("n0-1"), tool)
        assertEquals(false, client.cancelled)
    }

    @Test
    fun aQueryThatFailsOnceIsNotADisplayLost() {
        // The loop's watcher treats a throwing query as "no answer", not as "gone": a binder timeout must not end a
        // healthy run. This is the seam's contract; the loop-side guard is covered by the a22 loop test.
        val client = Hanging(answerAfterMs = 150)
        val planner = ModelDisplayPlanner(client = client, model = "m", language = "en")
        var calls = 0
        planner.whileWaiting = { calls++; throw IllegalStateException("binder timeout") }
        val tool = runBlocking { planner.next("x", nodes, emptyList()) }
        assertEquals("a throwing watch does not cancel", DisplayTool.Tap("n0-1"), tool)
    }

    @Test
    fun aDisplayLostWhileTheModelThinksIsNotAskedAboutAgain() {
        // The call fails on its own just as the display goes: the retry must not start.
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val client = object : ChatClient {
            override fun start(request: ChatRequest): PendingTurn {
                starts.incrementAndGet()
                return object : PendingTurn {
                    override fun await(): Turn { Thread.sleep(600); throw LlmError.Timeout() }
                    override fun cancel() {}
                }
            }
        }
        val planner = ModelDisplayPlanner(client = client, model = "m", language = "en")
        planner.whileWaiting = { true }
        assertThrows(ModelDisplayPlanner.DisplayGoneWhileWaiting::class.java) { runBlocking { planner.next("x", nodes, emptyList()) } }
        assertEquals(1, starts.get())
    }

    @Test
    fun aFailureWhileTheDisplayIsThereIsTheProvidersOwn() {
        val client = object : ChatClient {
            override fun start(request: ChatRequest) = object : PendingTurn {
                override fun await(): Turn = throw LlmError.Http(401, "", 1)
                override fun cancel() {}
            }
        }
        val planner = ModelDisplayPlanner(client = client, model = "m", language = "en")
        planner.whileWaiting = { false }
        assertThrows(LlmError.Http::class.java) { runBlocking { planner.next("x", nodes, emptyList()) } }
    }
}
