package dev.pocketagent.appui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.RunOptions
import dev.pocketagent.appui.ui.RunModePref
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The mode the owner picked is the mode the engine runs: the switch was shown and stored, and never read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineHostTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val never = object : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan { java.util.concurrent.CountDownLatch(1).await(); error("unreached") }
    }

    @Test
    fun `each stored mode is the mode a send runs in`() = RunMode.entries.forEach { mode ->
        RunModePref.set(app, mode)
        val session = engineSession(app, never,
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        session.send("open Clock")
        assertEquals(mode, session.activeRunMode)
        session.close()
    }

    @Test
    fun `a one-off choice wins for that send, and a queued line does not change it`() {
        RunModePref.set(app, RunMode.Auto)
        val session = engineSession(app, never,
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        session.send("open Clock", RunOptions(RunMode.Foreground))
        assertEquals(RunMode.Foreground, session.activeRunMode)
        session.send("then Settings")
        assertEquals(RunMode.Foreground, session.activeRunMode)
        session.close()
    }

    /**
     * c17: a line queued behind a running task starts in the mode the owner chose **with that line**.
     *
     * The bug this pins: `send(text, RunOptions(mode))` during a run went into the queue as text only, so the
     * long-press "this one in the foreground" was replaced by the stored preference when the queue drained. The
     * preference here is deliberately a different mode from the one the line asks for.
     */
    @Test
    fun `a queued line drains in the mode chosen with it`() {
        RunModePref.set(app, RunMode.VirtualOnly)
        val session = engineSession(app, never,
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        )
        // The first send is running (the planner blocks), so this one is queued.
        session.send("open Clock")
        session.send("then Settings", RunOptions(RunMode.Foreground))
        assertEquals(
            "the first run is the preference",
            RunMode.VirtualOnly,
            session.activeRunMode,
        )
        // The queued line's own mode is what it carries, not the stored preference.
        assertEquals(
            "the queued line keeps its own choice",
            RunMode.Foreground,
            session.queued.value.getOrNull(0)?.modeOverride,
        )
        session.close()
    }
}
