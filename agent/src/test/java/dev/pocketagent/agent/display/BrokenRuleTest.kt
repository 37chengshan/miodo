package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Test

class BrokenRuleTest {
    private fun rule(detail: String) = ModelDisplayPlanner.brokenRule(detail)

    @Test
    fun `broken tool arguments say how they broke, without the call's id`() {
        assertEquals("tool arguments - empty input", rule("tool call call_00_79o8dmaoxoun0m2upd7w98jy arguments: empty input"))
    }

    @Test
    fun `what the model wrote is not in the log`() {
        assertEquals("tool arguments - duplicate object key ", rule("tool call c1 arguments: duplicate object key \"secret\""))
        assertEquals("response body is not a JSON object", rule("response body is not a JSON object: secret"))
    }
}
