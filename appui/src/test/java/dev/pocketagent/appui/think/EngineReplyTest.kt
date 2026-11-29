package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.InstalledApps
import dev.pocketagent.agent.LaunchTarget
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * M10a: a reply and a clarify end the send as one assistant line, before anything is resolved, opened or drawn.
 *
 * The counters are the point: "no task card" is not enough if a package was still resolved or a display was
 * still built on the way past. A question is an answer too — it must not spend a run to find out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineReplyTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class FixedAnswerPlanner(private val answer: (String) -> AgentPlan) : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan = answer(userText)
    }

    private class Counters {
        val apps = AtomicInteger()
        val launches = AtomicInteger()
        val displays = AtomicInteger()
    }

    private var session: EngineSession? = null

    private fun session(planner: Planner, counters: Counters = Counters()): EngineSession = EngineSession(
        context,
        planner,
        clock = { 1_000L },
        apps = { pkg ->
            counters.apps.incrementAndGet()
            InstalledApps.Result.Ready(LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg))
        },
        launcher = { counters.launches.incrementAndGet() },
        taskDisplays = { counters.displays.incrementAndGet(); null },
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    ).also { session = it }

    @After
    fun tearDown() {
        session?.close()
        session = null
    }

    private fun pump() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms; rows=${session?.state?.value?.rows}")
    }

    @Test
    fun replyCreatesNoDisplayNoTaskCard() {
        val counters = Counters()
        val s = session(FixedAnswerPlanner { AgentPlan("", "", "", "", "", emptyList(), reply = "你好呀，我是喵办。") }, counters)
        s.send("你好")
        await { s.state.value.rows.filterIsInstance<Row.Assistant>().any { it.text == "你好呀，我是喵办。" } }

        assertEquals("the answer is one assistant line", 1, s.state.value.rows.filterIsInstance<Row.Assistant>().size)
        assertTrue("the thought row ended with the answer", s.state.value.rows.filterIsInstance<Row.Thought>().single().endedAt != null)
        assertFalse("no task card", s.state.value.rows.any { it is Row.Task })
        assertEquals("no app was resolved", 0, counters.apps.get())
        assertEquals("nothing was launched", 0, counters.launches.get())
        assertEquals("no display was built", 0, counters.displays.get())
        assertEquals("the session is idle", false, s.state.value.busy)
    }

    @Test
    fun clarifyAsksTheQuestionAndRunsNothing() {
        val counters = Counters()
        val s = session(FixedAnswerPlanner { AgentPlan("", "", "", "", "", emptyList(), clarify = "要发给谁？") }, counters)
        s.send("帮我发个消息")
        await { s.state.value.rows.filterIsInstance<Row.Assistant>().any { it.text == "要发给谁？" } }

        assertFalse("no task card for a question", s.state.value.rows.any { it is Row.Task })
        assertEquals("no app was resolved", 0, counters.apps.get())
        assertEquals("nothing was launched", 0, counters.launches.get())
        assertEquals("no display was built", 0, counters.displays.get())
    }
}
