package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.PlannerUnavailable
import dev.pocketagent.agent.Row
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The thought row through the real EngineSession: inserted on send, live while planning, ended by
 * success, failure and stop (THINK clauses 5 and 7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineThoughtTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A planner that blocks until the test releases it, so the live state can be observed. */
    private class HoldingPlanner : Planner {
        private val gate = java.util.concurrent.CountDownLatch(1)
        /** Counted down once both snapshots were handed over, so a test can stop after the second one, not before. */
        val wrote = java.util.concurrent.CountDownLatch(1)
        var lastContext: PlanContext? = null
        var failWith: Throwable? = null
        val plan = AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "测试收件人", "b", listOf("s"))

        fun release() = gate.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            lastContext = context
            context.thought("先想")
            context.thought("先想一下")
            wrote.countDown()
            gate.await()
            failWith?.let { throw it }
            return plan
        }
    }

    // Robolectric has no package list, so the plan's app is "installed and launchable" by construction; these
    // tests are about the thought row, not about what is on the phone.
    private fun session(planner: Planner): EngineSession = EngineSession(
        context, planner, clock = { 1_000L },
        apps = { pkg -> dev.pocketagent.agent.InstalledApps.Result.Ready(
            dev.pocketagent.agent.LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg),
        ) },
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    )

    private fun awaitRows(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // The session updates state on Dispatchers.Main.immediate: under Robolectric that means
            // the main looper, which this test thread owns and must pump itself.
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms; rows=${lastRows()}")
    }

    private var probe: EngineSession? = null

    /**
     * Waits for a planner's latch while pumping the main looper.
     *
     * The session resolves knowledge and memory on IO before it asks the planner, and its coroutine resumes on
     * Main between the two: under Robolectric that resumption is a main-looper message this test thread owns. A
     * plain `latch.await` would hold the looper down and the planner would never be reached.
     */
    private fun awaitPlanner(latch: java.util.concurrent.CountDownLatch, what: String) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (latch.await(20, java.util.concurrent.TimeUnit.MILLISECONDS)) return
            Thread.sleep(10)
        }
        throw AssertionError("$what did not happen within 5000ms; rows=${lastRows()}")
    }
    private fun lastRows(): List<Row> = probe?.state?.value?.rows ?: emptyList()

    /**
     * Runs whatever the main looper has queued, for up to [withinMs], then stops.
     *
     * The successor to "sleep 150 ms and hope": the session does its work through `Dispatchers.Main.immediate`,
     * which under Robolectric is this thread's looper, so draining the queue is what actually lets queued work
     * run. The bound only protects against a looper that keeps producing work; it is not a wait for a condition.
     */
    private fun drainMainLooper(withinMs: Long) {
        val shadow = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        val until = System.currentTimeMillis() + withinMs
        while (System.currentTimeMillis() < until && shadow.isIdle.not()) {
            shadow.idleFor(java.time.Duration.ofMillis(10))
        }
        shadow.idle()
    }

    @Test
    fun aSendInsertsALiveThoughtRowAndSuccessEndsIt() {
        val planner = HoldingPlanner()
        val session = session(planner).also { probe = it }
        try {
            session.send("给妈妈发消息")
            awaitRows { session.state.value.rows.any { it is Row.Thought } }
            val live = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertNull("planning is in progress", live.endedAt)
            assertEquals(1_000L, live.startedAt)

            planner.release()
            awaitRows { session.state.value.rows.filterIsInstance<Row.Thought>().single().endedAt != null }
            val ended = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertEquals("both pieces are kept", "先想一下", ended.text)
            assertEquals(1_000L, ended.endedAt)
            assertNotNull("the plan still runs", session.state.value.rows.lastOrNull { it is Row.Task })
        } finally {
            session.close()
        }
    }

    @Test
    fun stoppingKeepsAPieceTheThrottleHadNotPublishedYet() {
        // The planner writes both snapshots inside one 250 ms window: only the first is ever published.
        // Stop must close the row with the buffer's text, not with the last visible slice, or the
        // second piece is gone for good (THINK-FIX1: EngineSession Stop closes the row).
        val planner = HoldingPlanner()
        val session = session(planner).also { probe = it }
        try {
            session.send("x")
            awaitRows { session.state.value.rows.filterIsInstance<Row.Thought>().single().text == "先想" }
            // The second snapshot is written on the planner's thread: under load it can still be on its way when the
            // first is published. Stop only after it was handed over — that is the case this test is about.
            awaitPlanner(planner.wrote, "the planner wrote both pieces")
            session.stop()
            val ended = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertNotNull("stop ends the row", ended.endedAt)
            assertEquals("the throttled piece is kept", "先想一下", ended.text)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun openingHistoryNeverLeavesALiveThoughtRow() {
        // Chats.startNew() keeps the still-live rows before reset(), and reopening that chat in the
        // same process passes them straight to restore(): the codec never sees them, so restore must
        // normalize or the reopened conversation shows "thinking" forever (THINK-FIX1 item 7).
        val session = session(HoldingPlanner()).also { probe = it }
        try {
            assertTrue(
                session.restore(
                    listOf(
                        Row.User(1, "x"),
                        Row.Thought(2, "先想", startedAt = 700, endedAt = null),
                    ),
                ),
            )
            val thought = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertEquals("an unfinished thought is history, ended when it started", 700L, thought.endedAt)
        } finally {
            session.close()
        }
    }

    @Test
    fun openingHistoryCapsAnOversizedThought() {
        // Same door: a row from memory (or an older build) can be longer than the row may ever be.
        val session = session(HoldingPlanner()).also { probe = it }
        try {
            val big = "中".repeat(6_000)
            session.restore(listOf(Row.Thought(1, big, startedAt = 1, endedAt = 2)))
            val thought = session.state.value.rows.single() as Row.Thought
            assertTrue(
                "bytes kept: ${thought.text.toByteArray(Charsets.UTF_8).size}",
                thought.text.toByteArray(Charsets.UTF_8).size <= Row.Thought.MAX_THOUGHT,
            )
            assertTrue(thought.text.endsWith(Row.Thought.ELLIPSIS))
        } finally {
            session.close()
        }
    }

    @Test
    fun aFailedPlanStillEndsTheThought() {
        val planner = HoldingPlanner().apply { failWith = PlannerUnavailable("no model") }
        val session = session(planner).also { probe = it }
        try {
            session.send("x")
            awaitRows { session.state.value.rows.any { it is Row.Thought } }
            planner.release()
            awaitRows { session.state.value.rows.filterIsInstance<Row.Thought>().single().endedAt != null }
            assertEquals("先想一下", session.state.value.rows.filterIsInstance<Row.Thought>().single().text)
            // The failure is the app speaking: a notice + a failed card, never an assistant row (ENGINE-1124).
            assertTrue(
                "the failure is reported",
                session.notices.value.any { it.kind == dev.pocketagent.agent.SessionNoticeKind.PLANNER_PARSE },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun stoppingMidThoughtEndsItAndCancelsTheStream() {
        val planner = HoldingPlanner()
        val session = session(planner).also { probe = it }
        try {
            session.send("x")
            awaitRows { session.state.value.rows.any { it is Row.Thought } }
            session.stop()
            val ended = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertNotNull("stop() must end the row, not leave it live", ended.endedAt)
            assertEquals(1_000L, ended.endedAt)
        } finally {
            planner.release()
            session.close()
        }
    }

    /**
     * A planner that ignores interruption, so its progress callback really does arrive after Stop
     * (that is the race the contract allows: an in-flight callback may still reach the session).
     */
    private class RacingPlanner : Planner {
        val entered = java.util.concurrent.CountDownLatch(1)
        @Volatile var go = false
        @Volatile var lateCallbackDelivered = false
        val plan = AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "测试收件人", "b", listOf("s"))

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            context.thought("before")
            entered.countDown()
            // Spin, not await(): an interrupt (the cancel) must not shorten the race window.
            while (!go) Thread.onSpinWait()
            context.thought("before after stop")
            lateCallbackDelivered = true
            return plan
        }
    }

    @Test
    fun aCallbackAlreadyInFlightWhenStopRunsNeverReachesTheRow() {
        val planner = RacingPlanner()
        val session = session(planner).also { probe = it }
        try {
            session.send("x")
            awaitPlanner(planner.entered, "the planner started")
            awaitRows { session.state.value.rows.filterIsInstance<Row.Thought>().any { it.text.isNotEmpty() } }
            session.stop()
            val atStop = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertNotNull("stop ends the row", atStop.endedAt)

            planner.go = true
            awaitRows { planner.lateCallbackDelivered }
            // The dropped publication runs on the main looper, which this test thread owns. Draining it for a
            // bounded stretch is the deterministic form of "let anything queued run": everything the session
            // posts goes through this queue, so after it has been idle the assertion is about a settled state —
            // unlike a 150 ms sleep, which bet on the machine getting there.
            drainMainLooper(withinMs = 200)
            val after = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertEquals("an ended row is never rewritten", atStop.text, after.text)
            assertEquals(1_000L, after.endedAt)
            assertTrue(
                "a stopped send must not trip the mood",
                session.state.value.mood != dev.pocketagent.agent.Mood.Tripped,
            )
            assertFalse(
                "and it must not append an error row",
                session.state.value.rows.any { it is Row.Assistant },
            )
        } finally {
            planner.go = true
            session.close()
        }
    }

    /**
     * Two pieces inside the throttle window, then a long quiet stretch (a model that has finished
     * thinking and is writing the answer): nothing else will ever arrive to publish the second one.
     */
    private class QuietAfterTwoPieces : Planner {
        private val hold = java.util.concurrent.CountDownLatch(1)
        val planning = java.util.concurrent.CountDownLatch(1)
        val plan = AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "测试收件人", "b", listOf("s"))

        fun release() = hold.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            context.thought("先想")
            context.thought("先想一下")
            planning.countDown()
            hold.await()
            return plan
        }
    }

    @Test
    fun aThrottledPieceAppearsWithoutMoreReasoning() {
        // Without a scheduled flush the row would keep "先想" for the whole quiet stretch (for a real
        // provider: the entire answer phase), although the second piece already arrived.
        val planner = QuietAfterTwoPieces()
        val session = session(planner).also { probe = it }
        try {
            session.send("x")
            awaitPlanner(planner.planning, "both snapshots were produced")
            // The flush is a coroutine delay on the main looper: advancing its clock is what fires it.
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline &&
                session.state.value.rows.filterIsInstance<Row.Thought>().none { it.text == "先想一下" }
            ) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(50))
                Thread.sleep(10)
            }
            val thought = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertEquals("the throttled piece published itself", "先想一下", thought.text)
            assertNull("and the row is still live, so it was the flush and not the end", thought.endedAt)
        } finally {
            planner.release()
            session.close()
        }
    }

    @Test
    fun aCancelledPlannerIsNotAFailure() {
        // LlmError.Cancelled is what OkHttp's await() reports for a cancelled call (not a coroutine
        // CancellationException): Stop must not turn it into "cannot plan" + Tripped.
        val planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                throw dev.pocketagent.llm.LlmError.Cancelled()
            }
        }
        val session = session(planner).also { probe = it }
        try {
            session.send("x")
            awaitRows { session.state.value.rows.any { it is Row.Thought && it.endedAt != null } }
            assertTrue(session.state.value.mood != dev.pocketagent.agent.Mood.Tripped)
            assertFalse(session.state.value.rows.any { it is Row.Assistant })
        } finally {
            session.close()
        }
    }

    @Test
    fun thePlanContextCarriesTheAppLanguage() {
        val planner = HoldingPlanner()
        val session = session(planner).also { probe = it }
        try {
            session.send("x")
            awaitRows { planner.lastContext != null }
            val language = planner.lastContext!!.language
            assertTrue("a language is always passed: '$language'", language.isNotEmpty())
        } finally {
            planner.release()
            session.close()
        }
    }
}
