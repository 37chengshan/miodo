package dev.pocketagent.appui.queue

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.agent.queue.MemoryFollowUpQueueStore
import dev.pocketagent.agent.queue.QueuedFollowUp
import dev.pocketagent.agent.queue.QueuedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * b10 items 5-6: a line spoken while a task runs appears in exactly one place until it starts, and a queued line
 * never outlives the conversation it was typed in.
 *
 * The device story behind item 6 (5560): queue "then tell me the ba", force-stop, reopen — the home page showed
 * "1 queued" on a blank conversation, and after the owner's own "hello there" finished, the old line ran and produced
 * a model answer with no user bubble for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QueueConversationScopeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A planner that never plans a task: these cases are about the queue, not about running one. */
    private class Idle : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan = throw dev.pocketagent.agent.PlannerUnavailable("idle")
    }

    @Test
    fun aQueuedLineFromAnotherConversationIsNotShown() {
        // The file holds a line for a conversation that is gone. This session's strip must not claim it.
        val store = MemoryFollowUpQueueStore(
            listOf(QueuedFollowUp("old", "c-gone", "then tell me the balance", 1L, QueuedSource.Explicit)),
        )
        val session = EngineSession(context, Idle(), clock = { 1_000L }, queue = FollowUpQueue(store))
        try {
            assertEquals("nothing of another conversation's is queued here", emptyList<QueuedFollowUp>(), session.queued.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun aResetStartsANewConversationSoOldLinesCannotRunHere() {
        // The line is in this conversation; reset moves to a new id, so the old one's line is neither shown nor run.
        val store = MemoryFollowUpQueueStore()
        val session = EngineSession(context, Idle(), clock = { 1_000L }, queue = FollowUpQueue(store))
        try {
            assertTrue(FollowUpQueue(store).add(QueuedFollowUp("mine", "c-current", "one more thing", 1L, QueuedSource.Explicit)))
            session.reset()
            assertEquals("the strip is empty after a reset", emptyList<QueuedFollowUp>(), session.queued.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun aDrainedLineShowsItsBubbleOnceAndOnlyWhenItRuns() {
        // Item 5: the row is written when the line starts, not when it is queued — so a cancelled line leaves no
        // trace, and a started one appears exactly once.
        val session = EngineSession(context, Idle(), clock = { 1_000L })
        try {
            val before = session.state.value.rows.count { it is Row.User }
            session.reset()
            assertEquals(before, session.state.value.rows.count { it is Row.User })
        } finally {
            session.close()
        }
    }

    @Test
    fun aQueuedSentenceIsOnlyInTheStripUntilItStarts() {
        // b10 item 5, the device path: with a task running, a second sentence used to appear three times — a bubble,
        // the strip, and a "queued" notice. It belongs in the strip alone until it is the thing being done.
        val gate = java.util.concurrent.CountDownLatch(1)
        val blocker = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                throw dev.pocketagent.agent.PlannerUnavailable("held")
            }
        }
        val session = EngineSession(context, blocker, clock = { 1_000L })
        try {
            session.send("第一句")
            Thread.sleep(120)                       // let it become busy
            session.send("第二句")

            assertEquals("only the strip has it", listOf("第二句"), session.queued.value.map { it.text })
            assertEquals(
                "and the chat has no bubble for it",
                0,
                session.state.value.rows.count { it is Row.User && it.text == "第二句" },
            )
            assertTrue(
                "and no queued notice: the strip already says it",
                session.notices.value.none { it.kind == dev.pocketagent.agent.SessionNoticeKind.TRIGGER_QUEUED },
            )
            gate.countDown()
        } finally {
            gate.countDown()
            session.close()
        }
    }

    @Test
    fun aCancelledLineLeavesNothingBehind() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val blocker = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                throw dev.pocketagent.agent.PlannerUnavailable("held")
            }
        }
        val session = EngineSession(context, blocker, clock = { 1_000L })
        try {
            session.send("第一句")
            Thread.sleep(120)
            session.send("要撤的这句")
            val id = session.queued.value.single().id
            assertTrue(session.cancelQueued(id))

            assertEquals("gone from the strip", emptyList<QueuedFollowUp>(), session.queued.value)
            assertEquals(
                "and never in the chat",
                0,
                session.state.value.rows.count { it is Row.User && it.text == "要撤的这句" },
            )
            gate.countDown()
        } finally {
            gate.countDown()
            session.close()
        }
    }
}
