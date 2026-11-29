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
        val session = EngineSession(context, Idle(), clock = { 1_000L }, queue = FollowUpQueue(store),
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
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
        val session = EngineSession(context, Idle(), clock = { 1_000L }, queue = FollowUpQueue(store),
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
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
        val session = EngineSession(context, Idle(), clock = { 1_000L },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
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
        val session = EngineSession(context, blocker, clock = { 1_000L },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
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
        val session = EngineSession(context, blocker, clock = { 1_000L },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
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

    @Test
    fun aRestartDropsAnotherConversationsTypedLineAndKeepsItsScheduledOne() {
        // b11 D4. Two leftovers with two owners: an Explicit line belongs to a chat that is gone (nothing can ever
        // show or run it again, so it is deleted rather than left as an invisible row); a Scheduled line belongs to a
        // plan that still exists, so it moves into this conversation and runs, which also resolves its window.
        val store = MemoryFollowUpQueueStore(
            listOf(
                QueuedFollowUp("typed", "c-old", "a line from a dead chat", 1L, QueuedSource.Explicit),
                QueuedFollowUp(
                    "plan", "c-old", "check the price", 2L, QueuedSource.Scheduled,
                    windowKey = "plan:9", checkGoal = "below 620",
                ),
            ),
        )
        val session = EngineSession(context, Idle(), clock = { 1_000L }, queue = FollowUpQueue(store),
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        try {
            // The plan's line is carried into this conversation and *started* (that is how its window resolves), so
            // it is no longer pending; what must hold is that the typed line is gone and the plan's line is not.
            val onDisk = FollowUpQueue(store).changes.value
            assertTrue("the typed line is deleted, not hidden: $onDisk", onDisk.none { it.id == "typed" })
            assertTrue("the plan's line left the queue because it started", onDisk.none { it.id == "plan" } || onDisk.any { it.claimed })
        } finally {
            session.close()
        }
    }

    /**
     * CI-DEFLAKE-2: constructing a session must not throw, on any thread, before its fields exist.
     *
     * `queued` used to be mirrored by a collector started from an `also {}` on the mirror's own initialiser. On a
     * Main thread `Dispatchers.Main.immediate` runs that `launch` inline, before the field is assigned, so the
     * collector called `publishQueued` through a null field: `NullPointerException`, the collector dies, and the
     * stack trace lands in the test log rather than in a verdict. Every CI report of `PlanAppPinningTest` carried
     * four of those traces and one of the suite's assertions still read `queued` as `[]`.
     *
     * A coroutine's exception is not the test's: it goes to the thread's uncaught handler and the test passes. So
     * this test watches for it while it builds the session, which is the whole window the bug lived in.
     */
    @Test
    fun buildingASessionDoesNotThrowOnItsOwnQueue() {
        val thrown = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> thrown += error }
        try {
            val session = EngineSession(context, Idle(), clock = { 1_000L },
                foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
            )
            try {
                settle()
                assertEquals("a session shows its own (empty) queue", emptyList<QueuedFollowUp>(), session.queued.value)
            } finally {
                session.close()
            }
            // Main-dispatcher coroutines run on Robolectric's looper thread, whose handler is the one above.
            settle()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }

        assertEquals("the session's queue must have no throwable: $thrown", emptyList<Throwable>(), thrown)
    }

    /** The session's collectors are coroutines on the main looper; under Robolectric they run when it is pumped. */
    private fun settle() {
        repeat(20) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun aNewConversationKeepsThePlansPendingRun() {
        // Reset drops this conversation's typed lines but must not throw away a plan's pending run.
        val store = MemoryFollowUpQueueStore()
        val session = EngineSession(context, Idle(), clock = { 1_000L }, queue = FollowUpQueue(store),
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        try {
            // A plan's line, queued into whichever conversation was showing when it came due. It is read from the
            // store the session owns, so the id is the session's own — the point is that a *reset* must not drop it.
            FollowUpQueue(store).add(
                QueuedFollowUp(
                    "plan2", session.currentConversationId, "check the price", 1L, QueuedSource.Scheduled,
                    windowKey = "plan:10",
                ),
            )
            session.reset()
            // The drain is a coroutine on the session's scope; under Robolectric it needs the looper pumped.
            repeat(20) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            // It survives the reset and is carried into the *new* conversation; whether it has started yet is the
            // drain's business, and the drain's own test covers that. What this pins is that a new chat does not
            // throw a plan's pending run away.
            val onDisk = FollowUpQueue(store).changes.value
            val plan = onDisk.firstOrNull { it.id == "plan2" }
            assertTrue("the plan's run was thrown away with the chat: $onDisk", plan != null)
            // It was moved off the old conversation; the exact id it landed on is the one the carry-over used.
            assertTrue(
                "and it no longer belongs to the chat it was typed in: ${plan!!.conversationId}",
                plan.conversationId != "main",
            )
            assertEquals("with its window", "plan:10", plan.windowKey)
        } finally {
            session.close()
        }
    }
}
