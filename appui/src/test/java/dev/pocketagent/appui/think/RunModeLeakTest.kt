package dev.pocketagent.appui.think

import android.content.Context
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.RunOptions
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * VD-MB-S4 review, point 2: a long-press choice must not leak into the next task.
 *
 * `frozenMode` was only assigned on the `send(text, options)` path, so a plain `send(text)` after a
 * long-pressed send kept the previous task's mode — the owner's next ordinary message would silently run in
 * Foreground (or VirtualOnly) because of a choice made once, minutes ago. Each task resolves its own mode now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RunModeLeakTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A planner that never finishes: these cases are about the mode a task starts with. */
    private class Holding : Planner {
        override fun plan(userText: String, planContext: PlanContext) = AgentPlan(
            title = "t", app = "a", pkg = "dev.pocketagent.m0target", to = "", body = "", steps = listOf("s"),
        )
    }

    private fun session(preference: RunMode, seen: MutableList<RunMode>): EngineSession =
        EngineSession(
            context,
            Holding(),
            clock = { 1_000L },
            // The stored preference: the host passes RunModePref::get here.
            runModePreference = {
                seen += preference
                preference
            },
            engineProbe = { null },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )

    @Test
    fun aPlainSendAfterALongPressedOneGoesBackToTheStoredPreference() {
        // The reported defect: Foreground chosen once, then an ordinary send inherited it.
        var preference = RunMode.Auto
        // Written on the session's planning thread, read here.
        val reads: MutableList<RunMode> = java.util.concurrent.CopyOnWriteArrayList()
        val session = EngineSession(
            context,
            Holding(),
            clock = { 1_000L },
            runModePreference = { reads += preference; preference },
            engineProbe = { null },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        try {
            session.send("first", RunOptions(RunMode.Foreground))
            assertEquals("the long-pressed choice is the one this task runs in", RunMode.Foreground, session.activeRunMode)
            preference = RunMode.Auto // unchanged storage: the override was for one task only
            // The first task is over: a line sent while it runs is queued, and resolves when it starts.
            session.stop()
            session.send("second")

            // One resolution per task, and the second is the stored preference again — both what was read
            // and what the task will actually run in.
            assertEquals("one mode resolution per task", 2, reads.size)
            assertEquals(listOf(RunMode.Auto, RunMode.Auto), reads)
            assertEquals("the next task must not inherit the long-press", RunMode.Auto, session.activeRunMode)
        } finally {
            session.close()
        }
    }

    @Test
    fun everySendResolvesItsOwnMode() {
        // Written on the session's planning thread, read here.
        val reads: MutableList<RunMode> = java.util.concurrent.CopyOnWriteArrayList()
        val session = session(RunMode.VirtualOnly, reads)
        try {
            session.send("a")
            session.stop()
            session.send("b", RunOptions(RunMode.Foreground))
            session.stop()
            session.send("c")
            assertEquals("three tasks, three resolutions", 3, reads.size)
            assertEquals("the plain send used the stored preference", RunMode.VirtualOnly, session.activeRunMode)
            assertEquals(listOf(RunMode.VirtualOnly, RunMode.VirtualOnly, RunMode.VirtualOnly), reads)
        } finally {
            session.close()
        }
    }
}
