package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C5 "从这里重问" (Mika `ChatScreen.kt:690-770`, `ChatBranch.kt:47-52`): which message may be asked again, and the
 * one sentence the owner reads when it cannot.
 *
 * The rule is a pure function because it is the whole of the feature's safety: asking again re-sends a sentence that
 * may reach a person, so it must be refused while anything is running, and it must refuse a row that is not an
 * owner's sentence (a reply, a thought, a task card has no words of its own to ask again).
 */
class RetryFromRulesTest {

    private val owner = Row.User(id = 7, text = "给妈妈发消息", at = 1_000)
    private val reply = Row.Assistant(id = 8, text = "好的")
    private val idle = AgentUiState(rows = listOf(owner, reply))

    @Test
    fun theOwnersSentenceCanBeAskedAgain() {
        assertEquals(RetryFromPlan.Ask(owner), RetryFromRules.plan(id = owner.id, state = idle))
    }

    @Test
    fun aRowThatIsNotTheOwnersSentenceIsRefused() {
        for ((id, rows) in listOf(
            reply.id to idle.rows,
            // A row id this conversation does not have at all.
            999L to idle.rows,
        )) {
            val plan = RetryFromRules.plan(id = id, state = AgentUiState(rows = rows))
            assertTrue("$id must be refused, got $plan", plan is RetryFromPlan.Refused)
        }
        val thought = Row.Thought(id = 9, text = "想", startedAt = 1, endedAt = 2)
        val plan = RetryFromRules.plan(id = thought.id, state = idle.copy(rows = idle.rows + thought))
        assertTrue("a thought row has no sentence to ask again", plan is RetryFromPlan.Refused)
    }

    @Test
    fun aRunningTaskRefusesWithItsOwnReason() {
        val running = idle.copy(
            rows = idle.rows + Row.Task(
                10, "t", "M0 Inbox", "dev.pocketagent.m0target", emptyList(), emptyList(), TaskState.Running, 1L,
            ),
        )
        val plan = RetryFromRules.plan(id = owner.id, state = running)
        assertTrue("a running task owns the conversation", plan is RetryFromPlan.Refused)
        assertEquals(RetryRefusal.Running, (plan as RetryFromPlan.Refused).reason)
    }

    @Test
    fun aFrozenWaitAlsoRefuses() {
        // The card is up and the run is inside a task: a second send would queue behind a question nobody answered.
        val waiting = idle.copy(
            thinking = true,
            waiting = Waiting.Approve("M0 Inbox", "妈妈", "hi"),
        )
        val plan = RetryFromRules.plan(id = owner.id, state = waiting)
        assertEquals(RetryRefusal.Running, (plan as RetryFromPlan.Refused).reason)
    }

    @Test
    fun anEmptySentenceIsRefusedRatherThanSent() {
        val blank = Row.User(id = 11, text = "   ")
        val plan = RetryFromRules.plan(id = blank.id, state = AgentUiState(rows = listOf(blank)))
        assertEquals(RetryRefusal.Blank, (plan as RetryFromPlan.Refused).reason)
    }

    @Test
    fun aDecidedWaitDoesNotRefuseAnEmptySentenceForTheRunningReason() {
        // Order matters: an empty row is refused for what it is, not for the state it is in, so the owner is told
        // something they can act on.
        val asking = idle.copy(waiting = Waiting.Approve("M0 Inbox", "妈妈", "hi"))
        val blank = Row.User(id = 12, text = "")
        val plan = RetryFromRules.plan(id = blank.id, state = asking.copy(rows = asking.rows + blank))
        assertEquals(RetryRefusal.Blank, (plan as RetryFromPlan.Refused).reason)
    }

    @Test
    fun theAnswerCarriesTheSentenceAndItsAttachments() {
        val withPhoto = Row.User(
            id = 13, text = "看看这张图", at = 5L,
            photos = listOf(OutgoingAttachment("a.png", "image/png", byteArrayOf(1, 2, 3))),
        )
        val plan = RetryFromRules.plan(id = withPhoto.id, state = AgentUiState(rows = listOf(withPhoto))) as RetryFromPlan.Ask
        assertEquals("看看这张图", plan.row.text)
        assertEquals("the attachment travels with the sentence", 1, plan.row.photos.size)
        assertEquals(5L, plan.row.at)
    }

    @Test
    fun askingAgainKeepsTheHistory() {
        // The plan is a *new* send of an existing sentence, so it says what it must not do: no row removal, no reset.
        val plan = RetryFromRules.plan(id = owner.id, state = idle) as RetryFromPlan.Ask
        assertEquals("the same row, still in place", owner, plan.row)
        assertNull("nothing is dropped", plan.dropRows)
        assertTrue("nothing is reset", !plan.clearNotices)
    }
}
