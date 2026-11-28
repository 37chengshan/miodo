package dev.pocketagent.agent.usage

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import dev.pocketagent.agent.mika.MikaChatModel
import dev.pocketagent.agent.mika.MikaRunContext
import dev.pocketagent.agent.mika.MikaTraceEvent
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.Usage
import dev.pocketagent.llm.TurnListener
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * M9's wiring layer: a real [MikaChatModel] over a scripted transport writes into a real [UsageBook].
 *
 * The unit tests in [UsageBookTest] pin the book's arithmetic. This file pins the two things a book cannot check about
 * itself: **who tells it** (the adapter's own trace callback, so the book and the trace can never disagree) and **how
 * often** (one attempt, one entry, even though a call reaches [MikaChatModel.record] via a success path and a loop
 * may report the same attempt again).
 */
class UsageWiringTest {

    private val dir = Files.createTempDirectory("usage-wiring").toFile()
    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = true)

    private fun book() = UsageBook(
        file = File(dir, "usage.json"),
        flushDelayMs = 3_600_000L,
        zone = { java.time.ZoneId.of("UTC") },
    )

    /** A transport that answers one scripted turn (or throws one scripted error). */
    private class Scripted(private val answer: () -> dev.pocketagent.llm.Turn) : ChatClient {
        var calls = 0
        override fun start(request: ChatRequest): PendingTurn = start(request, object : TurnListener {})
        override fun start(request: ChatRequest, listener: TurnListener): PendingTurn {
            calls++
            return object : PendingTurn {
                override fun await() = answer()
                override fun cancel() {}
            }
        }
    }

    private fun model(
        client: ChatClient,
        events: MutableList<MikaTraceEvent> = mutableListOf(),
        usage: UsageBook? = null,
        context: () -> MikaRunContext = { MikaRunContext(runId = "run-9", turn = 1, phase = "screen", attempt = 1) },
    ) = MikaChatModel(
        client = client,
        name = "deepseek-chat",
        caps = capabilities,
        context = context,
        onEvent = { events += it },
        onUsage = { event ->
            usage?.let { b ->
                val entry = MikaUsageRecord.of(
                    event = event,
                    fallbackRunId = "run-9",
                    accountId = "acct-deepseek",
                    providerId = "deepseek",
                )
                if (entry != null) b.record(entry.first, entry.second)
            }
        },
    )

    private fun user(text: String) = Message(Role.User, listOf(Part.Text(text)), com.wangzan101.mika.core.model.Author.User)

    @Test
    fun oneCallIsOneEntryWithTheProvidersOwnTokens() = runBlocking {
        val usage = book()
        val reply = dev.pocketagent.llm.Turn(
            text = "ok",
            reasoning = null,
            toolCalls = emptyList(),
            stop = dev.pocketagent.llm.StopReason.EndTurn,
            usage = Usage(inputTokens = 1_500, outputTokens = 300, cachedInputTokens = 900, reasoningTokens = 120),
            attempts = 1,
        )
        val m = model(Scripted { reply }, usage = usage)
        m.complete("SYSTEM", listOf(user("hi")), emptyList())

        val run = usage.runUsage("run-9")!!
        assertEquals(1, run.cost.calls)
        assertEquals(1_500, run.cost.inputTokens)
        assertEquals(300, run.cost.outputTokens)
        assertEquals("a subset of output, never added to it", 180, run.cost.visibleOutputTokens)
        assertEquals(1_800, run.tokens)
        assertEquals(0, run.cost.callsWithoutUsage)
    }

    @Test
    fun aFailedCallStillCountsAsARequest() = runBlocking {
        val usage = book()
        val client = Scripted { throw LlmError.Http(503, "down", 2) }
        val m = model(client, usage = usage)
        runCatching { m.complete("SYSTEM", listOf(user("hi")), emptyList()) }

        val run = usage.runUsage("run-9")!!
        assertEquals("the provider was asked", 1, run.cost.calls)
        assertEquals("and sent no token block", 1, run.cost.callsWithoutUsage)
        assertEquals(0, run.tokens)
    }

    @Test
    fun aCancelledRequestIsCountedAsARequestWithNoTokenBlock() {
        // A Stop during a request leaves a request in flight. The adapter emits the row (no reply, no error, no
        // usage), and the book counts it as a call that reported no usage — not as zero spend and not as nothing.
        val usage = book()
        val row = dev.pocketagent.agent.mika.MikaTraceEvent(
            runId = "run-9", turn = 1, phase = "screen", attempt = 1, model = "deepseek-chat",
            firstTokenMs = null, durationMs = 0, reasoning = null, reply = null, toolCalls = emptyList(),
            callIds = emptyList(), usage = null, error = null, httpAttempts = 0,
        )
        val entry = MikaUsageRecord.of(row, "run-9", "acct-deepseek", "deepseek")!!
        assertTrue(usage.record(entry.first, entry.second))
        val run = usage.runUsage("run-9")!!
        assertEquals(1, run.cost.calls)
        assertEquals(1, run.cost.callsWithoutUsage)
        assertEquals(0, run.tokens)
    }

    @Test
    fun aRetryIsASecondAttemptAndASecondEntry() = runBlocking {
        val usage = book()
        var attempt = 0
        val m = model(
            Scripted {
                attempt++
                dev.pocketagent.llm.Turn(
                    "ok", null, emptyList(), dev.pocketagent.llm.StopReason.EndTurn,
                    Usage(inputTokens = 100 * attempt, outputTokens = 10 * attempt, cachedInputTokens = 0, reasoningTokens = 0),
                    1,
                )
            },
            usage = usage,
            context = { MikaRunContext(runId = "run-9", turn = 1, phase = "screen", attempt = attempt + 1) },
        )
        m.complete("SYSTEM", listOf(user("first")), emptyList())
        m.complete("SYSTEM", listOf(user("second")), emptyList())

        val run = usage.runUsage("run-9")!!
        assertEquals(2, run.cost.calls)
        assertEquals("100 + 200", 300, run.cost.inputTokens)
        assertEquals("10 + 20", 30, run.cost.outputTokens)
    }

    @Test
    fun theSameTraceRowReportedTwiceIsStillOneEntry() = runBlocking {
        val usage = book()
        val seen = mutableListOf<MikaTraceEvent>()
        val reply = dev.pocketagent.llm.Turn(
            "ok", null, emptyList(), dev.pocketagent.llm.StopReason.EndTurn,
            Usage(500, 50, 0, 0), 1,
        )
        val m = model(Scripted { reply }, events = seen, usage = usage)
        m.complete("SYSTEM", listOf(user("hi")), emptyList())

        // The loop's terminal callback reports the same row (a success callback and an end callback are one attempt).
        val event = seen.single()
        val entry = MikaUsageRecord.of(event, "run-9", "acct-deepseek", "deepseek")!!
        assertFalse("one attempt, one entry", usage.record(entry.first, entry.second))
        assertEquals(1, usage.all().size)
        assertEquals(550, usage.runUsage("run-9")!!.tokens)
    }

    @Test
    fun bothEnginesWriteIntoOneBook() = runBlocking {
        // The plan's requirement is "新旧两个引擎都要记账", and one book — two books would each show half a total.
        // The old engine's seam is a pure function of its sample, so this pins the *union*: a Mika row and a display
        // sample in one file, summed together, and a run that used both engines still has one summary.
        val usage = book()
        val m = model(
            Scripted {
                dev.pocketagent.llm.Turn(
                    "ok", null, emptyList(), dev.pocketagent.llm.StopReason.EndTurn,
                    Usage(200, 20, 0, 0), 1,
                )
            },
            usage = usage,
        )
        m.complete("SYSTEM", listOf(user("hi")), emptyList())

        // What the session's old-engine seam writes for one display step.
        usage.record(
            UsageWho(
                runId = "run-9", accountId = "deepseek", providerId = "deepseek",
                model = "deepseek-chat", role = "main", attemptId = "run-9/screen/3/1",
            ),
            Usage(300, 30, 0, 0),
        )

        assertEquals(2, usage.all().size)
        val run = usage.runUsage("run-9")!!
        assertEquals("one summary across both engines", 550, run.tokens)
        assertEquals(2, run.cost.calls)
        assertEquals("both engines used the same model here", 1, run.models.size)
    }

    @Test
    fun theTraceAndTheBookNameTheSameModel() = runBlocking {
        val usage = book()
        val seen = mutableListOf<MikaTraceEvent>()
        val m = model(
            Scripted {
                dev.pocketagent.llm.Turn(
                    "ok", null, emptyList(), dev.pocketagent.llm.StopReason.EndTurn,
                    Usage(10, 2, 0, 0), 1,
                )
            },
            events = seen,
            usage = usage,
        )
        m.complete("SYSTEM", listOf(user("hi")), emptyList())
        assertEquals(seen.single().model, usage.all().single().who.model)
        assertTrue(usage.all().single().who.attemptId.startsWith("run-9/1/1"))
    }
}
