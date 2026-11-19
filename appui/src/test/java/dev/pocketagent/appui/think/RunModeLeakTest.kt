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
        )

    @Test
    fun aPlainSendAfterALongPressedOneGoesBackToTheStoredPreference() {
        // The reported defect: Foreground chosen once, then an ordinary send inherited it.
        var preference = RunMode.Auto
        val reads = mutableListOf<RunMode>()
        val session = EngineSession(
            context,
            Holding(),
            clock = { 1_000L },
            runModePreference = { reads += preference; preference },
            engineProbe = { null },
        )
        try {
            session.send("first", RunOptions(RunMode.Foreground))
            preference = RunMode.Auto // unchanged storage: the override was for one task only
            session.send("second")

            // One resolution per task, and the second is the stored preference again.
            assertEquals("one mode resolution per task", 2, reads.size)
            assertEquals(listOf(RunMode.Auto, RunMode.Auto), reads)
        } finally {
            session.close()
        }
    }

    @Test
    fun everySendResolvesItsOwnMode() {
        val reads = mutableListOf<RunMode>()
        val session = session(RunMode.VirtualOnly, reads)
        try {
            session.send("a")
            session.send("b", RunOptions(RunMode.Foreground))
            session.send("c")
            assertEquals("three tasks, three resolutions", 3, reads.size)
            assertEquals(listOf(RunMode.VirtualOnly, RunMode.VirtualOnly, RunMode.VirtualOnly), reads)
        } finally {
            session.close()
        }
    }
}
