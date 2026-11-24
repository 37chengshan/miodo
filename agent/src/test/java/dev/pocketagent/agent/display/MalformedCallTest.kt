package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 a21 items 7 and 8: a broken call is not a wait, and a recovered call is a call.
 *
 * Item 7: an unknown tool or a call missing its argument used to become `DisplayTool.Wait` — a real wait, which the
 * loop counts as a look at an unchanged screen — and because the turn *had* a call the reminder counter was reset
 * first. The model was told nothing about its mistake, the "you only talked" reminder never arrived, and the run's
 * stall counters were spent on a screen nobody touched.
 *
 * Item 8: a call recovered from prose (the model printed the tool markup as text) returned without `reply.reset()`,
 * so the reminder was still armed and the next turn — one that had acted — was reminded again.
 */
class MalformedCallTest {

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

    private fun planner(client: ChatClient) = ModelDisplayPlanner(client = client, model = "m", language = "en")

    private fun userTextOf(request: ChatRequest): String = request.messages
        .filterIsInstance<dev.pocketagent.llm.Message.User>()
        .joinToString("\n") { message ->
            message.parts.filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        }

    // ---- item 7 -------------------------------------------------------------------------------------------

    @Test
    fun anUnknownToolIsReportedAsMalformedNotAsAWait() {
        val one = planner(Scripted(acted("teleport", """{"ref":"n0-1"}""")))
        val tool = runBlocking { one.next("x", nodes, emptyList()) }
        assertEquals(DisplayTool.Malformed("teleport"), tool)
    }

    @Test
    fun aCallMissingItsArgumentIsMalformedToo() {
        val one = planner(Scripted(acted("tap", """{}""")))
        assertEquals("a tap with no ref", DisplayTool.Malformed("tap"), runBlocking { one.next("x", nodes, emptyList()) })
    }

    @Test
    fun aMalformedCallDoesNotClearTheReminder() {
        // The counter is what ends a talking model. Talk, nonsense, talk, talk: a malformed turn that reset the
        // counter would need a *fifth* talk to reach GiveUp, so the fourth turn is where the two behaviours differ
        // observably — the reminder budget is spent one turn earlier when the nonsense turn does not clear it.
        val client = Scripted(
            talked("one"),
            acted("teleport", "{}"),
            talked("two"),
            talked("three"),
        )
        val one = planner(client)
        val results = runBlocking {
            listOf(
                one.next("x", nodes, emptyList()),
                one.next("x", nodes, emptyList()),
                one.next("x", nodes, emptyList()),
                one.next("x", nodes, emptyList()),
            )
        }
        assertEquals("talk", DisplayTool.NoAction(final = false), results[0])
        assertEquals("nonsense", DisplayTool.Malformed("teleport"), results[1])
        assertEquals("talk again", DisplayTool.NoAction(final = false), results[2])
        assertEquals(
            "the second talking turn after the malformed one is the model giving up, not another reminder",
            DisplayTool.NoAction(final = true),
            results[3],
        )
    }

    @Test
    fun anOrdinaryWaitIsStillAWait() {
        // The deliberate "do nothing" vocabulary must not be reclassified: `wait`, and a key/direction outside the
        // closed set, stay waits.
        val one = planner(Scripted(acted("wait", "{}")))
        assertEquals(DisplayTool.Wait, runBlocking { one.next("x", nodes, emptyList()) })
        val badKey = planner(Scripted(acted("press_key", """{"key":"home"}""")))
        assertEquals(DisplayTool.Wait, runBlocking { badKey.next("x", nodes, emptyList()) })
    }

    @Test
    fun aTapOnARealRefIsStillFine() {
        val one = planner(Scripted(acted("tap", """{"ref":"n0-1"}""")))
        assertEquals(DisplayTool.Tap("n0-1"), runBlocking { one.next("x", nodes, emptyList()) })
    }

    // ---- item 8 -------------------------------------------------------------------------------------------

    @Test
    fun aCallRecoveredFromProseClearsTheReminderEarnedByTheTalkingTurnBeforeIt() {
        // a21 item 8. The recovery path runs before `judge`, so a recovery *alone* never advances the counter — the
        // claim as stated is not observable in that direction. What is observable is that the recovery counts as an
        // action for the reminder budget: three talking turns after it must be the give-up on the third, exactly as
        // if a normal call had happened. A recovery that were counted as talk (or that left the counter armed) reaches
        // give-up one turn earlier.
        val leaked = talked("""I will tap it: <tool_call>{"name":"tap","arguments":{"ref":"n0-1"}}</tool_call>""")
        val client = Scripted(leaked, talked("one"), talked("two"), talked("three"))
        val one = planner(client)
        val results = runBlocking {
            listOf(
                one.next("x", nodes, emptyList()),
                one.next("x", nodes, emptyList()),
                one.next("x", nodes, emptyList()),
                one.next("x", nodes, emptyList()),
            )
        }
        assertEquals("the recovered call is a tap", DisplayTool.Tap("n0-1"), results[0])
        assertEquals("first talk: reminded", DisplayTool.NoAction(final = false), results[1])
        assertEquals("second talk: still reminded", DisplayTool.NoAction(final = false), results[2])
        assertEquals("third talk: the give-up turn", DisplayTool.NoAction(final = true), results[3])
    }
}
