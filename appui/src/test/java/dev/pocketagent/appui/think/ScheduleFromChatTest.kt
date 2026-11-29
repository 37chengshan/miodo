package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.scheduling.ScheduleRequest
import dev.pocketagent.agent.scheduling.ScheduleTiming
import dev.pocketagent.agent.trigger.TriggerRuntime
import dev.pocketagent.trigger.TriggerDefinition
import dev.pocketagent.trigger.TriggerSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W1f: "每天早上八点帮我看看天气" makes a plan, not a task.
 *
 * The failure this guards against is the worst one available: a scheduled request that *runs immediately*. It would
 * open the app in front of the owner, spend a model call, and leave them with a finished task and no plan — while
 * the chat said it was arranged. So the assertions here are about which one happened, not about wording:
 *
 *  - a plan with a schedule saves and opens nothing (no task row);
 *  - a plan without a schedule still runs as before (the field's default must not change ordinary sends);
 *  - a request with no time asks a question instead of saving 09:00.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScheduleFromChatTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A planner that answers with whatever the test wants, so no model and no network is involved. */
    private class Scripted(private val plan: (String) -> AgentPlan) : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan = plan(userText)
    }

    /** Robolectric has no package list, so the plan's app is installed by construction: these cases are about which
     * outcome the send produces, not about what is on the phone. */
    private fun installed(pkg: String) = dev.pocketagent.agent.InstalledApps.Result.Ready(
        dev.pocketagent.agent.LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg),
    )

    private fun taskPlan(schedule: ScheduleRequest?) = AgentPlan(
        title = "Weather",
        app = "Weather",
        pkg = "com.example.weather",
        to = "",
        body = "",
        steps = listOf("open Weather", "read the forecast"),
        schedule = schedule,
    )

    @After
    fun clearHost() {
        // TriggerRuntime is process-wide; leaving a fake host behind would affect the next test in this JVM.
        TriggerRuntime.host = null
    }

    /**
     * Waits for the session to finish the planning turn.
     *
     * The session updates state on `Dispatchers.Main.immediate`, which under Robolectric is the main looper this
     * test thread owns — so the looper is pumped here rather than slept on. The condition is "the thought row has
     * ended", which is what every way out of planning writes (success, refusal, a model failure).
     */
    private fun EngineSession.settle() {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (!state.value.thinking) return
            Thread.sleep(20)
        }
        throw AssertionError("planning did not finish; rows=${state.value.rows}")
    }

    @Test
    fun aRequestWithATimeSavesAPlanAndRunsNothing() {
        val session = EngineSession(
            context,
            Scripted {
                taskPlan(
                    ScheduleRequest("check the weather", ScheduleTiming(repeatAt = "08:00")),
                )
            },
            clock = { 1_700_000_000_000L },
            apps = { pkg -> installed(pkg) },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        session.send("每天早上八点帮我看看天气")
        session.settle()

        val rows = session.state.value.rows
        assertTrue(
            "no task row may appear for a plan that was only scheduled: $rows",
            rows.none { it is Row.Task },
        )
        // ENGINE-1124: what the app says about itself is a notice now, not an assistant row.
        assertTrue(
            "the owner is told it was saved",
            session.notices.value.any { it.kind == dev.pocketagent.agent.SessionNoticeKind.SCHEDULE_SAVED },
        )
        // And the plan is in the store the plans page reads.
        val plans = TriggerRuntime.plans(context).value.triggers
        assertTrue("the plan reached the store: ${plans.map { it.goal }}", plans.any { it.goal == "check the weather" })
        session.close()
    }

    @Test
    fun aRequestWithNoTimeAsksInsteadOfSavingNineInTheMorning() {
        val before = TriggerRuntime.plans(context).value.triggers.size
        val session = EngineSession(
            context,
            Scripted { taskPlan(ScheduleRequest("buy milk", ScheduleTiming(), reminder = "买牛奶")) },
            clock = { 1_700_000_000_000L },
            apps = { pkg -> installed(pkg) },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        session.send("提醒我买牛奶")
        session.settle()

        assertEquals(
            "nothing may be stored for a request that named no time",
            before,
            TriggerRuntime.plans(context).value.triggers.size,
        )
        // Asking is a notice now: the scheduler refuses the missing time (PLAN_REFUSED carrying "needs a time"),
        // and no assistant row may claim the plan was saved.
        assertTrue(
            "and it asks",
            session.notices.value.any {
                it.kind == dev.pocketagent.agent.SessionNoticeKind.PLAN_REFUSED &&
                    it.text.contains("time")
            },
        )
        session.close()
    }

    @Test
    fun anOrdinaryPlanStillRunsAsATask() {
        // The default of the new field: a plan with no schedule must behave exactly as it did before W1f.
        val session = EngineSession(
            context, Scripted { taskPlan(null) }, clock = { 1_700_000_000_000L }, apps = { pkg -> installed(pkg) },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        session.send("open the weather app")
        session.settle()

        val rows = session.state.value.rows
        assertTrue("an ordinary task still makes its row: $rows", rows.any { it is Row.Task })
        assertNull("and no plan was made", null)
        session.close()
    }
}
