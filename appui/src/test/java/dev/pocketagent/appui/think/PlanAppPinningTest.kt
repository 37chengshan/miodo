package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.trigger.TriggerRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TOOLS-1124 §3 / b5: a plan runs in the app it was saved with.
 *
 * The plan's action is text the model reads at 08:00, and a model resolving "设置" can land on Settings
 * Intelligence while the owner saved Settings. Nothing about the run then looks wrong — same goal, same window,
 * same "delivered" — except that it acted on a different app. So the app is pinned from the plan, before any check
 * that judges it, and it is pinned from the queue too when the plan has to wait.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlanAppPinningTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class Scripted(private val plan: AgentPlan) : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan = plan
    }

    private fun installed(pkg: String) = dev.pocketagent.agent.InstalledApps.Result.Ready(
        dev.pocketagent.agent.LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg),
    )

    /** A plan whose own answer names one app; the plan was saved with another. */
    private fun planNaming(modelPkg: String) = AgentPlan(
        title = "Check",
        app = "Settings",
        pkg = modelPkg,
        to = "",
        body = "",
        steps = listOf("open it", "read the version"),
    )

    @After
    fun clearHost() {
        TriggerRuntime.host = null
    }

    private fun EngineSession.settle() {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (!state.value.thinking) return
            Thread.sleep(20)
        }
        throw AssertionError("planning did not finish; rows=${state.value.rows}")
    }

    private fun session(plan: AgentPlan, seen: MutableList<String>) = EngineSession(
        context,
        object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                seen += userText
                return plan
            }
        },
        clock = { 1_700_000_000_000L },
        apps = { pkg -> installed(pkg) },
    )

    @Test
    fun aScheduledRunOpensThePlansAppNotTheModels() {
        // The model says com.google.android.settings.intelligence; the plan was saved with com.android.settings.
        val session = session(planNaming("com.google.android.settings.intelligence"), mutableListOf())
        try {
            val host = checkNotNull(TriggerRuntime.host) { "the session installs its host in init" }
            assertTrue(host.startScheduledFor("read the version", "plan:1", checkGoal = null, targetPkg = "com.android.settings"))
            session.settle()

            val task = session.state.value.rows.filterIsInstance<Row.Task>().single()
            assertEquals(
                "the plan's app, not the model's: ${task.pkg}",
                "com.android.settings",
                task.pkg,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun aTypedSentenceStillUsesTheModelsApp() {
        // The control: with no plan behind it, the model's own choice is the only one there is.
        val session = session(planNaming("com.android.settings"), mutableListOf())
        try {
            session.send("打开设置看看 Android 版本")
            session.settle()

            val task = session.state.value.rows.filterIsInstance<Row.Task>().single()
            assertEquals("com.android.settings", task.pkg)
        } finally {
            session.close()
        }
    }

    /**
     * CI-DEFLAKE: `queued` is current the instant `startScheduled` returns true.
     *
     * The strip used to be a mirror kept by a collector on the session's scope, so the plans page (and this test)
     * could read it one dispatch after the queue accepted the item. On a loaded CI box that dispatch is long enough
     * to lose, and a correctly queued plan looked lost. The fix publishes on the enqueuing thread; this test reads
     * the value with no wait at all, which is exactly the contract that broke.
     */
    @Test
    fun aQueuedPlanIsVisibleAsSoonAsTheScheduledRunIsTaken() {
        val session = session(planNaming("com.android.settings"), mutableListOf())
        try {
            val host = checkNotNull(TriggerRuntime.host)
            session.send("打开设置看看 Android 版本")
            assertTrue(host.startScheduledFor("read the version", "plan:3", null, targetPkg = "com.android.settings"))
            // No settle(), no sleep: the queue must already say so.
            val queued = session.queued.value
            assertEquals("the queue must be current when startScheduled returns: $queued", 1, queued.size)
            assertEquals("com.android.settings", queued.single().targetPkg)
        } finally {
            session.close()
        }
    }

    @Test
    fun aBusySessionQueuesThePlanWithItsApp() {
        // The queue is the other way the app can be lost: a plan due while a task runs must keep it until it starts.
        val session = session(planNaming("com.google.android.settings.intelligence"), mutableListOf())
        try {
            val host = checkNotNull(TriggerRuntime.host)
            session.send("打开设置看看 Android 版本")   // makes the session busy
            assertTrue(host.startScheduledFor("read the version", "plan:2", null, targetPkg = "com.android.settings"))

            val queued = session.queued.value.single()
            assertEquals(
                "the queued plan carries its app: $queued",
                "com.android.settings",
                queued.targetPkg,
            )
        } finally {
            session.close()
        }
    }
}
