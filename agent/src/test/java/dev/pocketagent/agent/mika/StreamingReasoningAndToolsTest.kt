package dev.pocketagent.agent.mika

import dev.pocketagent.agent.runui.RunUi
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.TaskRunCard
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.TurnListener
import dev.pocketagent.llm.okhttp.OkHttpChatClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies SSE reasoning_details streaming deltas and tool call projection fidelity. */
class StreamingReasoningAndToolsTest {

    @Test
    fun okHttpClientStreamsReasoningDetailsDeltasInRealTime() {
        MockWebServer().use { server ->
            server.start()
            val sse = buildString {
                append("data: {\"choices\":[{\"delta\":{\"reasoning_details\":[{\"type\":\"reasoning.text\",\"text\":\"先查一下\"}]}}]}\n\n")
                append("data: {\"choices\":[{\"delta\":{\"reasoning_details\":[{\"type\":\"reasoning.summary\",\"summary\":\"订单物流。\"}]}}]}\n\n")
                append("data: {\"choices\":[{\"delta\":{\"content\":\"好的\"},\"finish_reason\":\"stop\"}]}\n\n")
                append("data: [DONE]\n\n")
            }
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(sse),
            )
            val pieces = mutableListOf<String>()
            val client = OkHttpChatClient(
                baseUrl = server.url("/v1").toString(),
                apiKey = "synthetic-key",
            )
            val turn = client.start(
                ChatRequest("test-model", emptyList(), emptyList(), stream = true, timeoutMs = 5_000L),
                object : TurnListener {
                    override fun onReasoning(piece: String) {
                        pieces += piece
                    }
                },
            ).await()
            assertEquals(listOf("先查一下", "订单物流。"), pieces)
            assertEquals("先查一下订单物流。", turn.reasoning)
            assertEquals("好的", turn.text)
        }
    }

    @Test
    fun taskRunProjectionRetainsMultipleSequentialToolsAndThoughts() {
        var card: TaskRunCard? = RunUi.fold(
            null,
            RunUiEvent.Started("r1", 1L, 100L, "查天气", "浏览器", listOf("查天气"), taskRowId = 1L),
        )
        card = RunUi.fold(card, RunUiEvent.Thought("r1", 2L, 120L, "先打开", done = false))
        card = RunUi.fold(card, RunUiEvent.Thought("r1", 3L, 140L, "先打开浏览器搜索。", done = true))
        card = RunUi.fold(card, RunUiEvent.ToolCall("r1", 4L, 150L, "c1", "phone_launch_app", "浏览器", ToolOutcome.Running))
        card = RunUi.fold(card, RunUiEvent.ToolCall("r1", 5L, 200L, "c1", "phone_launch_app", "浏览器", ToolOutcome.Committed))
        card = RunUi.fold(card, RunUiEvent.ToolCall("r1", 6L, 210L, "c2", "web_search", "上海天气", ToolOutcome.Running))
        card = RunUi.fold(card, RunUiEvent.ToolCall("r1", 7L, 260L, "c2", "web_search", "上海天气", ToolOutcome.Committed))
        val finalCard = card!!
        assertEquals(1, finalCard.thoughts.size)
        assertTrue(finalCard.thoughts.single().done)
        assertEquals(2, finalCard.tools.size)
        assertEquals(listOf("phone_launch_app", "web_search"), finalCard.tools.map { it.name })
        assertEquals(listOf("浏览器", "上海天气"), finalCard.tools.map { it.summary })
    }
}
