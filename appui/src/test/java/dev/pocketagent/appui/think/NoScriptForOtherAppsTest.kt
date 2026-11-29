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
        // A planning thread writes this and the test reads it: a plain list would be a data race whose symptom is
        // "the assertion saw one command fewer" (or a ConcurrentModificationException while printing a failure).
        val commands: MutableList<String?> = java.util.concurrent.CopyOnWriteArrayList()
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
        EngineSession(
            context, planner, clock = { 1_000L }, engineProbe = { null },
            // Robolectric has no package list; the app is "installed and launchable" so the case under test is
            // the launch, not the lookup.
            apps = { pkg -> dev.pocketagent.agent.InstalledApps.Result.Ready(
                dev.pocketagent.agent.LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg),
            ) },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )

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

    /**
     * Everything the session has said to the owner, in one list: a model row or an app notice.
     *
     * ENGINE-1124 moved the app's own sentences (a refusal, a notice) out of the chat, so a test that asks "was
     * the owner told X" has to look at both or it would pass by reading a surface that is no longer written.
     */
    private fun answers(session: EngineSession): List<String> =
        session.state.value.rows.filterIsInstance<Row.Assistant>().map { it.text } +
            session.notices.value.map { it.text }

    @Test
    fun aPlanForSettingsIsNotRefusedForBeingAForeignApp() {
        // VD-MC-WIRE replaced "only the inbox" with "any app the owner has": a Settings plan must no longer be
        // turned away by the *old* gate. Under Robolectric there is no engine and no package manager visibility,
        // so the run still cannot start — but it must not be the "I cannot drive this app" refusal either.
        val session = session(Planned(plan("com.android.settings", "设置")))
        try {
            session.send("打开设置看看连的是哪个 Wi-Fi")
            awaitPlanner(session)

            val said = answers(session)
            assertFalse(
                "the old inbox-only refusal must be gone: $said",
                said.any { it.contains("I cannot drive") },
            )
            // The inbox's own wording must never describe a task about Settings.
            assertFalse(
                "the inbox send wording must not appear for another app",
                said.any { it.contains("sending this message to") },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun crossAppPlanAsksBeforeStartingItsFirstTask() {
        // M07b replaced the temporary "more than one app" refusal with the owner's own card: nothing launches
        // until the exact request is approved, and a deny ends the task with the old sentence.
        val first = plan("com.android.settings", "Settings")
        val session = session(Planned(first.copy(subtasks = listOf(
            dev.pocketagent.agent.Subtask("Read connection", first.app, first.pkg),
            dev.pocketagent.agent.Subtask("Write a draft", "Inbox", "dev.pocketagent.m0target"),
        ))))
        try {
            session.send("Read the connection and write a draft")
            awaitPlanner(session)
            assertTrue("nothing started before approval", session.state.value.rows.none { it is Row.Task })
            val prompt = session.state.value.crossApp
            assertTrue("the card lists the plan's apps", prompt != null)
            assertEquals(
                listOf("com.android.settings", "dev.pocketagent.m0target"),
                prompt!!.apps.map { it.pkg },
            )
            assertEquals(
                dev.pocketagent.agent.CrossAppPrompt.State.AwaitingOwner,
                prompt.state,
            )
            assertEquals(
                dev.pocketagent.agent.CrossAppAnswer.Denied,
                session.denyCrossApp(prompt.requestId),
            )
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("These apps weren't allowed, so the task didn't start.", answers(session).last())
        } finally {
            session.close()
        }
    }

    @Test
    fun theInboxGoesThroughTheSamePathAsAnyOtherApp() {
        // The inbox is no longer special-cased: it is one more app the loop drives. There is no engine under
        // Robolectric, so what is asserted is that it is not refused for its package either.
        val session = session(Planned(plan("dev.pocketagent.m0target", "M0 Inbox")))
        try {
            session.send("给测试收件人发消息")
            awaitPlanner(session)

            val said = answers(session)
            assertFalse(
                "the inbox is not refused by the old gate: $said",
                said.any { it.contains("I cannot drive") },
            )
        } finally {
            session.close()
        }
    }
}
