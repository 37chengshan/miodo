package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import dev.pocketagent.agent.ModelTrace
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * F5C-B2 item 1: the trace row of a failed Mika call says *which* failure it was.
 *
 * Both VD01 runs of 2026-11-28 (`m1-00c613b0` turn 5, `m1-f9b7e210` turn 8) ended with `error: "BadResponse"` and
 * nothing else. That class name is produced by three different facts — a rare HTTP 4xx, a malformed stream and an
 * empty response — so the run could not be explained from its own evidence. The row also carries the message now.
 *
 * The test drives the real [MikaChatModel] over a failing client and through the real [ModelTrace], so it asserts
 * the string production actually writes rather than one a test constructed.
 */
class MikaTraceErrorDetailTest {

    @get:Rule val files = TemporaryFolder()

    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = true)

    private val nameSeq = java.util.concurrent.atomic.AtomicInteger()

    private class Failing(private val failure: LlmError) : ChatClient {
        override fun start(request: ChatRequest): PendingTurn = object : PendingTurn {
            override fun await(): dev.pocketagent.llm.Turn = throw failure
            override fun cancel() {}
        }
    }

    private fun traceFor(vararg failures: LlmError): Pair<ModelTrace, () -> String> {
        // A fresh name per call: TemporaryFolder refuses a second file with the same name, and one test below
        // builds two traces to compare the two failures side by side.
        val file = files.newFile("model-trace-${nameSeq.incrementAndGet()}.jsonl")
        val trace = ModelTrace(file, "run-test")
        return trace to { file.readText() }
    }

    private fun call(trace: ModelTrace, failure: LlmError, onEvent: (MikaTraceEvent) -> Unit = {}) = runBlocking {
        val model = MikaChatModel(
            client = Failing(failure), name = "fake", caps = capabilities, streams = true,
            onEvent = {
                onEvent(it)
                trace.mika("call", it)
            },
        )
        runCatching {
            model.complete(
                "sys",
                listOf(Message(Role.User, listOf(Part.Text("go")), Author.User)),
                emptyList(),
            )
        }.exceptionOrNull()
    }

    @Test
    fun anEmptyResponseIsDistinguishableFromAMalformedOne() {
        // The two failures share a class name in every earlier trace; only the message tells them apart.
        // Note: `LlmError.Empty` is no longer a failure on the Mika path (F5C-B2 item 3 makes a finished-but-empty
        // stream an empty reply), so the two failures compared here are the two that remain distinguishable by text.
        val truncated = traceFor()
        val truncatedFailure = call(truncated.first, LlmError.Truncated("stream ended before any finish_reason"))
        assertNotNull(truncatedFailure)
        val truncatedRow = JSONObject(truncated.second().trim())
        assertEquals(
            "the class alone does not say the stream was cut",
            "StreamCut: stream ended before any finish_reason", truncatedRow.getString("error"),
        )

        val malformed = traceFor()
        call(malformed.first, LlmError.Malformed("SSE data is not a JSON object"))
        val malformedRow = JSONObject(malformed.second().trim())
        assertEquals("BadResponse: SSE data is not a JSON object", malformedRow.getString("error"))
    }

    @Test
    fun aRareHttp4xxSaysItsCode() {
        val (trace, read) = traceFor()
        call(trace, LlmError.Http(400, """{"error":"bad request"}""", 1))
        val row = JSONObject(read().trim())
        assertEquals(
            "the status code is the fact that explains the failure; the class name alone is not",
            "BadResponse: HTTP 400", row.getString("error"),
        )
    }

    @Test
    fun theDetailIsRedactedLikeEveryOtherField() {
        // A provider can echo a key back inside an error; the row must never carry it.
        val (trace, read) = traceFor()
        trace.redactCredential("synthetic-token-001")
        call(trace, LlmError.Malformed("rejected Authorization: Bearer synthetic-token-001")) {
            assertEquals("BadResponse", it.errorKind)
        }
        val raw = read()
        assertFalse("the credential must not reach the trace: $raw", raw.contains("synthetic-token-001"))
        // `Authorization:` is itself a credential field, so the scrubber eats the label too; what must survive is
        // the class name and the transport's own detail, which is what makes the row diagnostic.
        assertTrue("and the readable shape survives: $raw", raw.contains("BadResponse: rejected"))
    }

    @Test
    fun aFailureWithNoDetailStillNamesItsClass() {
        // `BadResponse()` with no detail is possible; the row must not become an empty string.
        val (trace, read) = traceFor()
        call(trace, LlmError.Http(418, "", 1))
        val row = JSONObject(read().trim())
        assertEquals("BadResponse: HTTP 418", row.getString("error"))
    }
}
