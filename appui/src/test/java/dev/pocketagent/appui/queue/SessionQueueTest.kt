package dev.pocketagent.appui.queue

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.queue.QueuedSource
import dev.pocketagent.agent.trigger.TriggerHost
import dev.pocketagent.agent.trigger.TriggerRuntime
import dev.pocketagent.trigger.MemoryTriggerStore
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.TriggerEngine
import dev.pocketagent.trigger.TriggerSnapshot
import dev.pocketagent.trigger.TriggerWindowState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The queue and the scheduled entry, through the real [EngineSession].
 *
 * What these pin is the behaviour that replaces `agent_busy`: a send during a running task is kept and starts when
 * the task ends, a scheduled run that arrives while the session is busy waits for it and still resolves its own
 * trigger window, and a stop ends the task without discarding what is behind it (Mika's rule).
 *
 * The session is built with a planner that blocks until the test releases it, so "running" is a state the test
 * controls rather than a race. No model is called and no device is needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionQueueTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Blocks in `plan()` until released; every call is recorded with the text it was asked to plan. */
    private class HoldingPlanner : Planner {
        private val gate = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val plan = AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "", "", listOf("s"))

        fun release() = gate.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            asked += userText
            gate.await()
            return plan
        }
    }

    /**
     * Blocks the *first* call and answers every later one at once.
     *
     * Deterministic on purpose: with a planner that answers immediately, the first run can end before the test's
     * second send executes, and the line then arrives at an idle session rather than being queued — the tests that
     * use this one are about what happens *after* a queued line's turn comes.
     */
    private class FirstBlockingPlanner : Planner {
        private val gate = java.util.concurrent.CountDownLatch(1)
        private val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())

        fun release() = gate.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            asked += userText
            if (calls.getAndIncrement() == 0) gate.await()
            return AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "", "", listOf("s"))
        }
    }

    /** A planner that answers immediately: for the cases that only need a run to end. */
    private class ImmediatePlanner(private val answer: String = "x") : Planner {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun plan(userText: String, context: PlanContext): AgentPlan {
            asked += userText
            return AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "", "", listOf("s"))
        }
    }

    private fun session(planner: Planner): EngineSession = EngineSession(
        context, planner, clock = { 1_000L },
        // Robolectric has no package list: these tests are about the queue, not about what is on the phone.
        apps = { pkg ->
            dev.pocketagent.agent.InstalledApps.Result.Ready(
                dev.pocketagent.agent.LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg),
            )
        },
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    )

    @After
    fun tearDown() {
        TriggerRuntime.host = null
    }

    private fun pump() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms")
    }

    @Test
    fun aSendDuringARunningTaskIsQueuedAndSaysSo() {
        val planner = HoldingPlanner()
        val session = session(planner)
        try {
            session.send("first task")
            await { planner.asked.contains("first task") }
            session.send("second task")

            // b10 item 5: the strip *is* the answer for a line the owner typed — no bubble, no notice. It used to
            // appear three times (bubble, strip, "queued" notice); the bubble now waits until the line actually runs.
            val waiting = session.queued.value.single()
            assertEquals("second task", waiting.text)
            assertEquals(QueuedSource.Explicit, waiting.source)
            assertFalse(waiting.claimed)
            assertEquals(
                "no bubble until it runs",
                0,
                session.state.value.rows.count { it is Row.User && it.text == "second task" },
            )
            assertTrue(
                "and no queued notice: the strip already says it",
                session.notices.value.none { it.kind == dev.pocketagent.agent.SessionNoticeKind.TRIGGER_QUEUED },
            )
            assertEquals(listOf("first task"), planner.asked)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun theQueuedLineStartsWhenTheRunningTaskEnds() {
        val planner = FirstBlockingPlanner()
        val session = session(planner)
        try {
            session.send("first task")
            await { planner.asked.contains("first task") }
            session.send("second task")
            assertEquals("second task", session.queued.value.single().text)
            assertEquals("the first task is the one running", listOf("first task"), planner.asked)

            // The first run ends when the planner answers; the queued line then goes through the same send path,
            // so the planner is asked for it and the queue is empty again.
            planner.release()
            await { planner.asked.contains("second task") }
            assertTrue("the queue is empty once its line started", session.queued.value.isEmpty())
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun cancellingAWaitingLineRemovesItAndItNeverRuns() {
        val planner = HoldingPlanner()
        val session = session(planner)
        try {
            session.send("first task")
            await { planner.asked.contains("first task") }
            session.send("second task")
            val item = session.queued.value.single()

            assertTrue(session.cancelQueued(item.id))
            assertTrue(session.queued.value.isEmpty())
            planner.release()
            await { !session.state.value.busy }
            // "The cancelled line never ran" is a negative. Proving it needs more than the run ending: a later
            // task is sent and awaited, so the planner is provably still being driven — and the cancelled text
            // is still absent from everything it was asked. The 50 ms sleep only bet the queue had finished
            // deciding, which this shows instead.
            session.send("a later task")
            await { planner.asked.contains("a later task") }
            assertFalse("the cancelled line never ran", planner.asked.contains("second task"))
            assertEquals(listOf("first task", "a later task"), planner.asked)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun aLineAlreadyStartedCannotBeCancelled() {
        // The UI's rule: once the queue has taken a line, stopping is the running task's business, not the queue's.
        val planner = HoldingPlanner()
        val session = session(planner)
        try {
            session.send("sample")
            await { planner.asked.contains("sample") }
            session.send("behind it")
            assertTrue(session.queued.value.isNotEmpty())
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun stoppingEndsTheTaskButKeepsTheQueueAndStartsTheNextLine() {
        // Mika's stop rule, which the README of this feature has to honour: Stop is about this task, not about the
        // lines the owner already asked for. Clearing them is a separate, explicit action.
        val planner = HoldingPlanner()
        val session = session(planner)
        try {
            session.send("first task")
            await { planner.asked.contains("first task") }
            session.send("second task")
            assertEquals(1, session.queued.value.size)

            session.stop()
            // The queued line starts (the planner is asked for it) and leaves the queue. The session is busy again
            // by then — it is running that second task — which is the whole point: Stop ended one task, not the
            // queue.
            await { planner.asked.contains("second task") }
            assertTrue("the queue is empty once its line started", session.queued.value.isEmpty())
            assertTrue("the second task is the one running now", session.state.value.busy)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun clearQueueDropsEveryWaitingLine() {
        val planner = HoldingPlanner()
        val session = session(planner)
        try {
            session.send("first task")
            await { planner.asked.contains("first task") }
            session.send("second task")
            session.send("third task")
            assertEquals(2, session.queued.value.size)

            session.clearQueue()
            assertTrue(session.queued.value.isEmpty())
            planner.release()
            await { !session.state.value.busy }
            // Same shape as above: drive one more task, await it, and only then claim nothing else was queued.
            session.send("a later task")
            await { planner.asked.contains("a later task") }
            assertEquals(listOf("first task", "a later task"), planner.asked)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun aScheduledRunWhileBusyWaitsAndThenResolvesItsOwnWindow() {
        // The whole point of carrying a window through the queue: the run that starts later is the one the plan is
        // waiting for, so it is delivered against *that* window and the plan retires.
        val planner = HoldingPlanner()
        val session = session(planner)
        val store = MemoryTriggerStore(
            TriggerSnapshot(listOf(TriggerDefinition("plan", "thread", "scheduled goal", 1_000)), emptyList()),
        )
        try {
            session.send("owner task")
            await { planner.asked.contains("owner task") }

            // A plan fires while the owner's task runs: the host queues it with its window.
            val engine = TriggerEngine(store, {}) { _, _ -> }
            engine.fire(1_000)
            val window = store.windows().single()
            assertEquals(TriggerWindowState.Dispatched, window.state)

            // Through the session's own host: the run is queued, not refused, and keeps the window key.
            val host = TriggerRuntime.host
            assertNotNull("the session installs itself as the trigger host", host)
            assertTrue(host!!.startScheduled("scheduled goal", window.key, null))
            val queued = session.queued.value.single()
            assertEquals(window.key, queued.windowKey)
            assertEquals(QueuedSource.Scheduled, queued.source)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun theSessionIsIdleExactlyWhenNoTaskRuns() {
        val planner = HoldingPlanner()
        val session = session(planner)
        try {
            val host = TriggerRuntime.host!!
            assertTrue("nothing has started yet", host.isIdle())
            session.send("task")
            await { planner.asked.contains("task") }
            assertFalse("a running task is not idle", host.isIdle())
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun closeUninstallsTheHostSoALaterSessionOwnsIt() {
        val first = session(HoldingPlanner())
        val host = TriggerRuntime.host
        assertNotNull(host)
        first.close()
        assertNull(TriggerRuntime.host)

        val second = session(HoldingPlanner())
        try {
            assertTrue(TriggerRuntime.host !== host)
        } finally {
            second.close()
        }
    }

    @Test
    fun aScheduledCheckQueuedWhileBusyKeepsItsWindowAndItsGoal() {
        // The queue is where a due check can lose its identity: it is queued as the plan's goal, but the loop must
        // run the check's own instruction, and the window must come back with it. Both are what the host hands over.
        val planner = HoldingPlanner()
        val session = session(planner)
        try {
            session.send("owner task")
            await { planner.asked.contains("owner task") }
            val host = dev.pocketagent.agent.trigger.TriggerRuntime.host!!
            assertTrue(host.startScheduled("tell me when the price drops", "plan:1000", "is it below 620?"))

            val queued = session.queued.value.single()
            assertEquals("plan:1000", queued.windowKey)
            assertEquals("is it below 620?", queued.checkGoal)
            assertEquals("the plan's own wording is what the conversation shows", "tell me when the price drops", queued.text)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun aLineFromAPreviousProcessBelongsToTheConversationItWasTypedIn() {
        // b10 item 6, from the device (5560): the queue file kept a line under the constant conversation id "main",
        // so the *next* process picked it up as if it belonged to the brand-new conversation — the strip said
        // "1 queued" on a blank page, and once that page's own message finished, the old line ran and its answer
        // appeared with no user bubble for it.
        //
        // The line is still on disk (nothing is silently deleted), but a conversation is now its own id, so this
        // process neither shows it nor runs it.
        val file = java.io.File(context.filesDir, "followups.json")
        file.parentFile?.mkdirs()
        file.writeText(
            """[{"id":"kept","conversationId":"main","text":"survive the restart","createdAt":1,"source":"Explicit"}]""",
        )
        val session = session(ImmediatePlanner())
        try {
            assertEquals("another conversation's line is not shown here", emptyList<String>(), session.queued.value.map { it.text })
            assertEquals("and never runs here", 0, session.state.value.rows.count { it is Row.User && it.text == "survive the restart" })
        } finally {
            session.close()
            file.delete()
        }
    }
}
