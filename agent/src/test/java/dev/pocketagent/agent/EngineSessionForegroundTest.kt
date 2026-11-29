package dev.pocketagent.agent

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.queue.FollowUpQueue
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineSessionForegroundTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun session(ready: CompletableDeferred<AgentRunService.ForegroundAwait>, calls: AtomicInteger) = EngineSession(
        context = context,
        planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                calls.incrementAndGet()
                return AgentPlan("reply", "", "", "", "", emptyList(), reply = "ok")
            }
        },
        memory = null,
        texts = FixedTexts,
        queue = FollowUpQueue(),
        engineProbe = { null },
        runModePreference = { RunMode.Foreground },
        foregroundStart = { ready.await() },
    )
    private fun pumpUntil(done: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!done() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(done())
    }

    @Test fun planningDoesNotStartUntilForegroundIsProven() {
        val ready = CompletableDeferred<AgentRunService.ForegroundAwait>()
        val calls = AtomicInteger()
        val session = session(ready, calls)
        try {
            session.send("hello")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, calls.get())
            ready.complete(AgentRunService.ForegroundAwait.Ready)
            pumpUntil { calls.get() == 1 }
        } finally { session.close() }
    }

    @Test fun failureAndTimeoutNeverSpendAModelRequest() {
        for (result in listOf(AgentRunService.ForegroundAwait.Failed("permission"), AgentRunService.ForegroundAwait.TimedOut)) {
            val ready = CompletableDeferred<AgentRunService.ForegroundAwait>().also { it.complete(result) }
            val calls = AtomicInteger()
            val session = session(ready, calls)
            try {
                session.send("hello")
                pumpUntil { !session.state.value.thinking }
                assertEquals(0, calls.get())
                assertTrue(session.latestRunDiagnostic()?.startFailure?.startsWith("fgs_") == true)
            } finally { session.close() }
        }
    }
}
