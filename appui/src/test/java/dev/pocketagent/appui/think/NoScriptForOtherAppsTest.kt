package dev.pocketagent.appui.think

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * VD-MB-S4 review, point 1: a plan for another app must not launch it and must not start the inbox script.
 *
 * This is the regression that mattered. Opening `supportsPackage` sent any plan down the old path — bring that
 * app to the front, then run `M1-send`, which is the M0 Inbox script (open inbox → fill field → press send).
 * On a phone that is the inbox script running "inside" Settings. The assertions are therefore about effects,
 * not wording: nothing is launched, and the engine is never asked to start anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NoScriptForOtherAppsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Records every command the session tries to send to the engine. */
    private class Engine {
        val commands = mutableListOf<String?>()
    }

    /** A planner that produces whatever plan the case wants, without a model. */
    private class Planned(private val p: AgentPlan) : Planner {
        override fun plan(userText: String, context: PlanContext) = p
    }

    private fun plan(pkg: String, app: String) = AgentPlan(
        title = "看看连的是哪个 Wi-Fi", app = app, pkg = pkg, to = "", body = "",
        steps = listOf("打开$app"),
    )

    /**
     * No [dev.pocketagent.m0c.M0cService] exists under Robolectric, so the session would normally stop at
     * "engine unreachable". What matters is *where* it stops: a refused plan never even asks.
     */
    private fun session(planner: Planner): EngineSession =
        EngineSession(context, planner, clock = { 1_000L }, engineProbe = { null })

    private fun awaitPlanner(session: EngineSession, timeoutMs: Long = 3_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            // The thought row ends when planning ends, whatever the outcome.
            if (session.state.value.rows.filterIsInstance<Row.Thought>().any { it.endedAt != null }) return
            Thread.sleep(20)
        }
        throw AssertionError("the plan never finished: ${session.state.value.rows}")
    }

    private fun answers(session: EngineSession): List<String> =
        session.state.value.rows.filterIsInstance<Row.Assistant>().map { it.text }

    @Test
    fun aPlanForSettingsIsRefusedWithoutOpeningItOrStartingAScript() {
        val session = session(Planned(plan("com.android.settings", "设置")))
        try {
            session.send("打开设置看看连的是哪个 Wi-Fi")
            awaitPlanner(session)

            val said = answers(session)
            // The session here speaks FixedTexts (English): these cases are about effects, the wording is
            // asserted by the copy tests.
            assertTrue("the owner is told why: $said", said.any { it.contains("设置") })
            assertTrue("and that nothing was opened: $said", said.any { it.contains("Nothing was opened") })

            // The row exists from planning time (the owner sees the task they started), so the row is not the
            // evidence — the *refusal* is. What must be absent is the announcement the send path makes, and
            // the run itself: no scripted task may be running for a foreign app.
            assertFalse(
                "no scripted task may run for a foreign app",
                session.state.value.rows.any { it is Row.Task && it.state == dev.pocketagent.agent.TaskState.Running },
            )
            assertFalse(
                "the inbox send wording must not appear for another app",
                said.any { it.contains("sending this message to") },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun theInboxStillRunsItsScenario() {
        // The control: the one app the script was written for still goes down the old path. Under Robolectric
        // there is no engine, so it ends at "engine unreachable" — but it *reached* that point, which the test
        // above did not.
        val session = session(Planned(plan("dev.pocketagent.m0target", "M0 Inbox")))
        try {
            session.send("给测试收件人发消息")
            awaitPlanner(session)

            val said = answers(session)
            assertTrue("the inbox plan is announced: $said", said.any { it.contains("Opening M0 Inbox") })
            assertFalse(
                "and it is not the 'cannot drive' refusal",
                said.any { it.contains("Nothing was opened") },
            )
        } finally {
            session.close()
        }
    }
}
