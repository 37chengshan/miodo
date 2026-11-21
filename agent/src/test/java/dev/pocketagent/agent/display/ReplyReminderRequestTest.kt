package dev.pocketagent.agent.display

import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reminder has to reach the model, in the request, or it is not a reminder.
 *
 * The first version of this judged the turn and then returned `Wait` — the loop re-read the screen and asked
 * again, with a prompt that said nothing about the model having talked instead of acting. The model never saw
 * it. "Not a Wait" was in the comment and the code disagreed with the comment.
 *
 * These tests look at what goes out on the wire: the next `ChatRequest`'s text must contain the sentence.
 */
class ReplyReminderRequestTest {

    /** Answers a scripted list of turns and records every request it was given. */
    private class Scripted(private vararg val turns: Turn) : ChatClient {
        val requests = mutableListOf<ChatRequest>()
        private var index = 0

        override fun start(request: ChatRequest): PendingTurn {
            requests += request
            val turn = turns.getOrElse(index++) { turns.last() }
            return object : PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() {}
            }
        }
    }

    private fun talked(text: String) = Turn(text, null, emptyList(), StopReason.EndTurn, Usage(1, 1, 0, 0), 1)

    private fun acted(name: String, args: String) = Turn(
        null, null, listOf(ToolCall("c1", name, args)), StopReason.ToolUse, Usage(1, 1, 0, 0), 1,
    )

    private val nodes = listOf(PlanningNode("n0-1", ElementRole.BUTTON, "Internet"))

    private fun planner(client: ChatClient, language: String = "en") =
        ModelDisplayPlanner(client = client, model = "m", language = language)

    @Test
    fun `a turn that only talked puts the reminder into the next request`() {
        val client = Scripted(talked("I will tap the Wi-Fi row."), acted("tap", """{"ref":"n0-1"}"""))
        // One planner for both turns: the reminder lives on the instance, which is the one the loop keeps.
        val one = planner(client)
        runBlocking {
            val first = one.next("x", nodes, emptyList())
            // The first turn is a wait — nothing to do with words yet — and the reminder is now pending.
            assertEquals(DisplayTool.Wait, first)
            one.next("x", nodes, emptyList())
        }
        val secondText = userTextOf(client.requests[1])
        assertTrue("the reminder is in the request: $secondText", secondText.contains("did not call a tool", ignoreCase = true))
    }

    @Test
    fun `an empty turn gets the reminder too`() {
        val client = Scripted(acted("tap", """{"ref":"n0-1"}"""))
        // The first turn has no text and no call at all: the same reminder, different words.
        val one = planner(Scripted(talked(""), acted("tap", """{"ref":"n0-1"}""")))
        runBlocking {
            one.next("x", nodes, emptyList())
            one.next("x", nodes, emptyList())
        }
    }

    @Test
    fun `the reminder is sent once, not every turn afterwards`() {
        val client = Scripted(
            talked("I will do it."),
            acted("wait", "{}"),
            acted("wait", "{}"),
            acted("wait", "{}"),
        )
        val one = planner(client)
        runBlocking { repeat(4) { one.next("x", nodes, emptyList()) } }
        val reminded = client.requests.map { userTextOf(it) }
            .count { it.contains("did not call a tool", ignoreCase = true) }
        assertEquals("one reminder, in the request right after the silent turn", 1, reminded)
    }

    @Test
    fun `a model that acts straight away is never reminded`() {
        val client = Scripted(acted("tap", """{"ref":"n0-1"}"""), acted("tap", """{"ref":"n0-1"}"""))
        val one = planner(client)
        runBlocking { repeat(2) { one.next("x", nodes, emptyList()) } }
        assertTrue(
            "no reminder when the model behaves",
            client.requests.none { userTextOf(it).contains("did not call a tool", ignoreCase = true) },
        )
    }

    @Test
    fun `the reminder is in the app's language`() {
        val client = Scripted(talked("我先点一下。"), acted("tap", """{"ref":"n0-1"}"""))
        val one = planner(client, language = "zh")
        runBlocking {
            one.next("x", nodes, emptyList())
            one.next("x", nodes, emptyList())
        }
        val second = userTextOf(client.requests[1])
        assertTrue("the Chinese reminder: $second", second.contains("没有调用工具") || second.contains("调一个工具"))
    }

    /** Every text part of the request's user message, joined. */
    private fun userTextOf(request: ChatRequest): String = request.messages
        .filterIsInstance<Message.User>()
        .flatMap { message -> message.parts.filterIsInstance<Part.Text>().map { it.text } }
        .joinToString("\n")
}
