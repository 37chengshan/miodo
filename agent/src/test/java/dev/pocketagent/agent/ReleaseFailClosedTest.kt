package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseFailClosedTest {
    @Test fun engineHasNoCrossPackageFallback() {
        val src = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("no cross-package broadcast may exist", "sendBroadcast" !in src)
        assertTrue("no CommandReceiver fallback may exist", "CommandReceiver" !in src)
        assertFalse(AgentLogic.engineReachable(localServicePresent = false))
        assertTrue(AgentLogic.engineReachable(localServicePresent = true))
    }

    @Test fun lostRateLimitAndIOExceptionClassification() {
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(429, "", 1)))
        assertEquals(PlannerFailureKind.RATE_LIMITED, AgentLogic.plannerFailureKind(dev.pocketagent.llm.LlmError.Http(503, "", 1)))
        assertEquals(PlannerFailureKind.NETWORK, AgentLogic.plannerFailureKind(java.io.IOException("dns")))
        assertEquals(PlannerFailureKind.PARSE, AgentLogic.plannerFailureKind(PlannerUnavailable("bad json")))
        val zh = java.io.File("src/main/res/values/strings.xml").readText()
        val en = java.io.File("src/main/res/values-en/strings.xml").readText()
        assertTrue(zh.contains("agent_planner_rate_limited"))
        assertTrue(en.contains("agent_planner_rate_limited"))
    }
}
