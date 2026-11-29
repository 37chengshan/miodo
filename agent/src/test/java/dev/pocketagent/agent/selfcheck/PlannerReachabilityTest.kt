package dev.pocketagent.agent.selfcheck

import dev.pocketagent.llm.probe.TestResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The MODEL item's reachability mapping: every status the provider can answer is carried as a status, and a transport
 * failure is carried as no status rather than invented as one.
 */
class PlannerReachabilityTest {

    @Test
    fun aSuccessfulProbeIsOkWithLatency() {
        val r = reachabilityOf(TestResult.Ok(123L), 150)
        assertTrue(r.ok)
        assertEquals(200, r.httpStatus ?: -1)
        assertEquals(150L, r.latencyMs)
        assertNull(r.failure)
    }

    @Test
    fun providerAnswersBecomeTheirHttpStatus() {
        assertEquals(401, reachabilityOf(TestResult.BadKey, 10).httpStatus ?: -1)
        assertEquals(404, reachabilityOf(TestResult.NotFound, 10).httpStatus ?: -1)
        assertEquals(429, reachabilityOf(TestResult.RateLimited, 10).httpStatus ?: -1)
        assertEquals(402, reachabilityOf(TestResult.NoCredit, 10).httpStatus ?: -1)
        assertEquals(503, reachabilityOf(TestResult.Unexpected(503), 10).httpStatus ?: -1)
    }

    @Test
    fun transportFailuresCarryNoHttpStatus() {
        assertNull(reachabilityOf(TestResult.Network, 10).httpStatus)
        assertNull(reachabilityOf(TestResult.Timeout, 10).httpStatus)
        assertNull(reachabilityOf(TestResult.Tls, 10).httpStatus)
        assertFalse(reachabilityOf(TestResult.Network, 10).ok)
        assertEquals("network", reachabilityOf(TestResult.Network, 10).failure)
    }
}
