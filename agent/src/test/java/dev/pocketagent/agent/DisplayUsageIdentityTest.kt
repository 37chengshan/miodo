package dev.pocketagent.agent

import dev.pocketagent.agent.display.DisplayTool
import dev.pocketagent.agent.display.ModelDisplayPlanner
import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R3 P1-3: the Old screen loop's attempt ids used to be `runId/phase/step/attempt`, with a per-`ask` counter reset and
 * a default step of 0 — so two real `nextFromText` calls in one run minted the same id and the second row was dropped
 * as a duplicate. Two stages of one cross-app run had the same collision.
 *
 * Every actual dispatch now goes through the process-wide `UsageAttempts` counter (phase/step stay in the id for
 * trace readability), and the row is booked to the run the planner was built for, not the active field at callback
 * time.
 */
class DisplayUsageIdentityTest {

    /** A client that answers each call with a tool call and the next chosen token block. */
    private class Scripted(private val blocks: List<Pair<Int, Int>>) : ChatClient {
        private var index = 0
        override fun start(request: ChatRequest): PendingTurn = start(request, object : dev.pocketagent.llm.TurnListener {})
        override fun start(request: ChatRequest, listener: dev.pocketagent.llm.TurnListener): PendingTurn {
            val (input, output) = blocks[minOf(index++, blocks.lastIndex)]
            val turn = Turn(
                text = null,
                reasoning = null,
                toolCalls = listOf(ToolCall("c1", "done", """{"answer":"ok"}""")),
                stop = StopReason.ToolUse,
                usage = dev.pocketagent.llm.Usage(input, output, 0, 0),
                attempts = 1,
            )
            return object : PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() = Unit
            }
        }
    }

    private fun planner(
        client: ChatClient,
        samples: MutableList<ModelDisplayPlanner.UsageSample>,
        runId: String? = "run-1",
        requestId: String? = "req-1",
    ) = ModelDisplayPlanner(
        client = client,
        model = "m",
        language = "en",
        onUsage = { samples += it },
        runId = runId,
        requestId = requestId,
    )

    private fun book() = UsageBook(file = File.createTempFile("display-usage", ".json"), flushDelayMs = 3_600_000L)

    @Test
    fun twoTextCallsInOneRunAreTwoRowsUnderOneRequest() = runBlocking<Unit> {
        // The reported collision: both calls use phase screen-text and step 0; before the fix the second attempt id
        // equaled the first and UsageBook.record refused it.
        val samples = mutableListOf<ModelDisplayPlanner.UsageSample>()
        val planner = planner(Scripted(blocks = listOf(5 to 1, 7 to 2)), samples)
        assertTrue(planner.nextFromText("first", emptyList(), null, emptyList()) is DisplayTool.Done)
        assertTrue(planner.nextFromText("second", emptyList(), null, emptyList()) is DisplayTool.Done)

        assertEquals("one sample per dispatch", 2, samples.size)
        val usage = book()
        samples.forEach { sample -> usage.record(displayUsageWho(sample, runId = null, liveRequestId = null), sample.turn?.usage) }

        assertEquals("both real calls are booked", 2, usage.all().size)
        assertEquals("the same user message", 1, usage.all().map { it.who.requestId }.distinct().size)
        assertEquals("req-1", usage.all().first().who.requestId)
        assertNotEquals("and their attempt ids differ", usage.all()[0].who.attemptId, usage.all()[1].who.attemptId)
        assertEquals("different token counts survive: 6 + 9", 15, usage.summary(days = 1).today.tokens)
    }

    @Test
    fun twoStagesOfOneRunEachBookTheirOwnCall() = runBlocking<Unit> {
        // Each stage builds its own display planner, so an instance-level counter would restart at 1. The process-wide
        // issuer is what makes stage two's first call distinct from stage one's first call.
        val firstSamples = mutableListOf<ModelDisplayPlanner.UsageSample>()
        val secondSamples = mutableListOf<ModelDisplayPlanner.UsageSample>()
        assertTrue(planner(Scripted(blocks = listOf(3 to 1)), firstSamples).nextFromText("one", emptyList(), null, emptyList()) is DisplayTool.Done)
        assertTrue(planner(Scripted(blocks = listOf(4 to 2)), secondSamples).nextFromText("two", emptyList(), null, emptyList()) is DisplayTool.Done)

        val usage = book()
        (firstSamples + secondSamples).forEach { sample ->
            usage.record(displayUsageWho(sample, runId = null, liveRequestId = null), sample.turn?.usage)
        }
        assertEquals("both stages are booked", 2, usage.all().size)
        assertEquals("under one request id", 1, usage.all().map { it.who.requestId }.distinct().size)
        assertEquals("and the sum is 10", 10, usage.summary(days = 1).today.tokens)
        assertEquals("both rows name the same run", 1, usage.all().map { it.who.runId }.distinct().size)
    }

    @Test
    fun aLateReplyAfterStopIsBookedToTheRunThatSentIt() {
        // The callback may arrive after the session moved on. The sample carries the planner's run, so the row cannot
        // land on the next active run.
        val sample = ModelDisplayPlanner.UsageSample(
            model = "m",
            step = 0,
            attempt = 1,
            turn = null,
            phase = "screen-text",
            requestId = "req-1",
            runId = "run-old",
        )
        val who = displayUsageWho(sample, runId = "run-new", liveRequestId = "req-new")
        assertEquals("run-old", who.runId)
        assertEquals("req-1", who.requestId)
        assertTrue("the attempt id names the dispatching run", who.attemptId.startsWith("run-old/screen-screen-text-0/"))
    }
}
