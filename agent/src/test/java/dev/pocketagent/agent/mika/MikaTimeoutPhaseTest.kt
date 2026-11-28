package dev.pocketagent.agent.mika

import dev.pocketagent.llm.LlmError
import com.wangzan101.mika.core.model.ModelError as MikaError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5C item 2: a timeout in the trace says *which* deadline expired.
 *
 * Measured on VD01 20261128-144751 turn 15: one call, 34 875 ms, `firstTokenMs: null`, `reply: ""`, retried once and
 * then fine. The row said `Network: timeout` — the same text a whole-call budget, a mid-body silence and a late
 * first byte all produce, so "was it slow, silent or dead" could not be answered from the file.
 *
 * `LlmError.Timeout` keeps its type (every catch and every retry decision is unchanged) and its phase lives in the
 * message, which is what `ModelTrace` records.
 */
class MikaTimeoutPhaseTest {

    /** The phase travels on the cause: `ModelError.Network`'s own message is translated copy, not evidence. */
    private fun trace(err: LlmError): String? = MikaChatModel.toMikaError(err).cause?.message

    @Test
    fun eachDeadlineNamesItself() {
        assertEquals("whole-call budget", "timeout", trace(LlmError.Timeout()))
        assertEquals("provider went silent mid-body", "timeout (idle)", trace(LlmError.Timeout("idle")))
        assertEquals("headers long before the body", "timeout (first-byte)", trace(LlmError.Timeout("first-byte")))
        assertEquals("a retry that could not fit", "timeout (backoff)", trace(LlmError.Timeout("backoff")))
    }

    @Test
    fun theyAreAllStillNetworkFailures() {
        // The phase must not have changed how the loop treats it: all four remain retryable `Network`.
        for (phase in listOf("total", "idle", "first-byte", "backoff")) {
            val mapped = MikaChatModel.toMikaError(LlmError.Timeout(phase))
            assertTrue("$phase is still a Network failure, was $mapped", mapped is MikaError.Network)
        }
    }

    @Test
    fun theFailureNamesItInTheTraceText() {
        // What `MikaChatModel.describeFailure` writes into `error`: "Network: <the cause's message>".
        val mapped = MikaChatModel.toMikaError(LlmError.Timeout("idle"))
        assertEquals("Network: timeout (idle)", "Network: " + mapped.cause?.message)
    }
}
