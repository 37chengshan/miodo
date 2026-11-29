package dev.pocketagent.agent

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.queue.FollowUpQueue
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlannerThoughtIsolationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("condition not reached", condition())
    }

    @Test fun rawPlannerMetadataNeverBecomesTheLiveThought() {
        val emitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = EngineSession(context, object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                context.reasoning("Title: \"Check connected WiFi\"")
                emitted.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return AgentPlan("", "", "", "", "", emptyList(), reply = "answer")
            }
        }, foregroundStart = { AgentRunService.ForegroundAwait.Ready }, texts = FixedTexts,
            memory = null, queue = FollowUpQueue(), engineProbe = { null }, care = { null })
        try {
            session.send("check wifi")
            await { emitted.count == 0L }
            assertTrue(session.state.value.rows.any { it is Row.Thought && it.endedAt == null })
            assertTrue("the planner's structural reasoning is not user-visible progress",
                session.state.value.rows.filterIsInstance<Row.Thought>().all { it.text.isEmpty() })
        } finally { release.countDown(); session.close() }
    }

    @Test fun explicitProgressIsLiveAndALateSnapshotCannotRewriteStoppedThoughts() {
        val emitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        var received: PlanContext? = null
        val session = EngineSession(context, object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                received = context
                context.reasoning("Title: \"Check connected WiFi\"")
                context.thought("Read the connected Wi-Fi")
                emitted.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return AgentPlan("", "", "", "", "", emptyList(), reply = "answer")
            }
        }, foregroundStart = { AgentRunService.ForegroundAwait.Ready }, texts = FixedTexts,
            memory = null, queue = FollowUpQueue(), engineProbe = { null }, care = { null })
        try {
            session.send("check wifi")
            await { emitted.count == 0L && session.state.value.rows.filterIsInstance<Row.Thought>().any { it.text == "Read the connected Wi-Fi" } }
            session.stop()
            val ended = session.state.value.rows.filterIsInstance<Row.Thought>().single()
            assertNotNull(ended.endedAt)
            received!!.thought("late metadata")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ended, session.state.value.rows.filterIsInstance<Row.Thought>().single())
        } finally { release.countDown(); session.close() }
    }
}
