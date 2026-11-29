package dev.pocketagent.appui

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.TaskRunHold
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.appui.proto.FakeSession
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RetainedRunLedgerTest {
    @After fun clear() { SessionHolder.resetForTest() }

    @Test fun aColdSessionAndRecreatedActivityKeepTheProducersToolUpdates() {
        SessionHolder.resetForTest()
        val coldLedger = TaskRunHold.getOrCreate()
        val coldSession = FakeSession()
        SessionHolder.installForTest(coldSession)
        coldLedger.publish(RunUiEvent.Started("cold-run", 1, 1_000, "cold task", "app", emptyList(), 42))
        coldLedger.publish(RunUiEvent.ToolCall("cold-run", 2, 1_001, "call", "read", "reading", ToolOutcome.Running))
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent(context, MainActivity::class.java).putExtra("fake", true)).setup()
        try {
            controller.recreate()
            coldLedger.publish(RunUiEvent.ToolCall("cold-run", 3, 1_002, "call", "read", "complete", ToolOutcome.Committed))
            val field = MainActivity::class.java.getDeclaredField("runLedger").apply { isAccessible = true }
            val activityLedger = field.get(controller.get()) as dev.pocketagent.agent.runui.TaskRunLedger
            assertSame(coldSession, SessionHolder.session)
            assertSame(coldLedger, activityLedger)
            assertEquals(ToolOutcome.Committed, activityLedger.card(42)!!.tools.single().outcome)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun concurrentServiceAndActivityAcquisitionCannotCreateTwoLedgers() {
        TaskRunHold.clear()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..32).map { pool.submit<dev.pocketagent.agent.runui.TaskRunLedger> { start.await(); TaskRunHold.getOrCreate() } }
            start.countDown()
            val ledgers = results.map { it.get(5, TimeUnit.SECONDS) }
            ledgers.forEach { assertSame(ledgers.first(), it) }
        } finally { pool.shutdownNow() }
    }
}
