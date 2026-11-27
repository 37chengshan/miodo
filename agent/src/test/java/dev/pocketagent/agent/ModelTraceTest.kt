package dev.pocketagent.agent

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelTraceTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun recordsTheTurnAndRedactsCredentialsAndQueries() {
        val file = files.newFile("model-trace.jsonl")
        val trace = ModelTrace(file, "run-test")
        trace.redactCredential("synthetic-token-001")
        val request = ChatRequest(
            "fake-model", listOf(Message.System("Choose one tool"), Message.User(listOf(
                Part.Text("Search example https://example.test?q=private-query with Bearer synthetic-token-001"),
            ))), listOf(ToolSpec("tap", "", "{}")), stream = true,
        )
        val attempt = trace.begin("screen", request)
        attempt.onReasoning("Look for search")
        attempt.finish(Turn(
            "I found it", "Look for search", listOf(ToolCall("a", "tap", """{"ref":"1"}""")),
            StopReason.ToolUse, null, 1,
        ))

        val raw = file.readText()
        assertFalse(raw.contains("synthetic-token-001"))
        assertFalse(raw.contains("private-query"))
        val row = JSONObject(raw)
        assertEquals("run-test", row.getString("runId"))
        assertEquals(1, row.getInt("turn"))
        assertEquals("Look for search", row.getString("reasoning"))
        assertEquals("tap", row.getJSONArray("tools").getString(0))
        assertTrue(row.getLong("firstTokenMs") >= 0)
    }
}
