package dev.pocketagent.llm.sdk

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Usage
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class SmokeTest {
    private lateinit var server: MockWebServer

    private val fixtures = File("../../fixtures").absoluteFile.normalize()

    private val tap = ToolSpec(
        "tap",
        "Tap one element of the current screen by its ref number.",
        """{"type":"object","properties":{"ref":{"type":"integer"},"why":{"type":"string"}},"required":["ref"]}""",
    )

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `replays recorded stream tool call`() {
        val sse = File(fixtures, "recorded/t1-stream-toolcall.response.sse").readText()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse)
        )

        val client = SdkChatClient(server.url("/v1/").toString(), "test-key")
        val turn = client.start(
            ChatRequest(
                model = "Opendsign/deepseek-v4.1-flash-eco",
                messages = listOf(Message.System("sys"), Message.User(listOf(Part.Text("hi")))),
                tools = listOf(tap),
                stream = true,
                timeoutMs = 10_000,
            )
        ).await()

        assertNull(turn.text)
        assertTrue(!turn.reasoning.isNullOrEmpty(), "reasoning should be captured")
        assertEquals(1, turn.toolCalls.size)
        assertEquals("call_00_tgkkz34k8kvme44t1cx8lpa9", turn.toolCalls[0].id)
        assertEquals("tap", turn.toolCalls[0].name)
        assertEquals(129, JsonMapper.builder().build().readTree(turn.toolCalls[0].argumentsJson)["ref"].asInt())
        assertEquals(StopReason.ToolUse, turn.stop)
        assertEquals(Usage(3131, 106, 3072, 44), turn.usage)
        assertEquals(1, turn.attempts)

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer test-key", recorded.getHeader("Authorization"))
        val body: JsonNode = JsonMapper.builder().build().readTree(recorded.body.readUtf8())
        assertTrue(body["stream"].asBoolean(), "createStreaming must set stream=true")
        assertTrue(body["stream_options"]["include_usage"].asBoolean())
        assertEquals("auto", body["tool_choice"].asText())
        assertEquals("tap", body["tools"][0]["function"]["name"].asText())
        assertTrue(body["tools"][0]["function"]["parameters"].isObject, "parameters must be an object")
        assertNotNull(body["messages"][1]["content"].asText())
        assertEquals("system", body["messages"][0]["role"].asText())
    }
}
