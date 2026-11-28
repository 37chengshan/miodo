package dev.pocketagent.appui.closeout

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.CrossAppPrompt
import dev.pocketagent.agent.CrossAppRunner
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.FixedTexts
import dev.pocketagent.agent.InstalledApps
import dev.pocketagent.agent.LaunchTarget
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.RunOptions
import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.agent.usage.UsageCost
import dev.pocketagent.agent.usage.UsageWho
import dev.pocketagent.agent.queue.FollowUpQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R3 P1-1 through the real session: an approved cross-app task is **one user message**, so the planner row and the
 * stage's row share its request id and the page's "requests today" grows by one.
 *
 * The old code declared a second `requestId` in the approval branch (the card's UUID) and passed it to
 * `startCrossApp`, which wrote it into `activeRequestId`; the planner had already booked the send under the first
 * id. This drives `EngineSession.send`, the real cross-app gate and a fake plan that needs the card, then replaces
 * only the device stage launch with [CrossAppRunner] so the id handoff is what is observed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrossAppRequestCountingTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** A fake model: it answers the plan and books its own row exactly as the real planner does, from PlanContext. */
    private class RecordingPlanner(private val book: UsageBook) : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan {
            book.record(
                UsageWho(
                    runId = null,
                    requestId = context.requestId,
                    accountId = "acc",
                    providerId = "custom",
                    model = "m",
                    role = "planner",
                    attemptId = "planner-1",
                ),
                UsageCost(inputTokens = 8, outputTokens = 3, calls = 1),
            )
            return crossAppPlan()
        }
    }

    /** Polls the main looper because the session runs its planner and gate callbacks through it. */
    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return true
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return condition()
    }

    @Test
    fun anApprovedCrossAppSendBooksPlannerAndStageUnderOneRequestId() {
        val book = UsageBook(file = File.createTempFile("cross-request", ".json"), flushDelayMs = 3_600_000L)
        var started: Pair<String, String>? = null
        val runnerCalls = CountDownLatch(1)
        val session = EngineSession(
            context = context,
            planner = RecordingPlanner(book),
            clock = { 1_000L },
            texts = FixedTexts,
            engineProbe = { null },
            care = { null },
            memory = null,
            queue = FollowUpQueue(),
            usageBook = book,
            apps = { pkg ->
                InstalledApps.Result.Ready(LaunchTarget.Resolved(pkg, "activity", null))
            },
            launcher = {},
            chatVisible = { true },
            crossAppRunner = CrossAppRunner { runId, _, _, _, _, requestId ->
                // The stage's real model call is covered by the display tests; here the id it is handed is the
                // observation: it must be the message's id, not the approval card's token.
                book.record(
                    UsageWho(
                        runId = runId,
                        requestId = requestId,
                        accountId = "acc",
                        providerId = "custom",
                        model = "m",
                        role = "stage",
                        attemptId = "stage-1",
                    ),
                    UsageCost(inputTokens = 4, outputTokens = 2, calls = 1),
                )
                started = runId to requestId
                runnerCalls.countDown()
            },
        )
        try {
            session.send("打开 A 再复制到 B", RunOptions())
            assertTrue(
                "the cross-app card appeared",
                await { session.state.value.crossApp?.state == CrossAppPrompt.State.AwaitingOwner },
            )
            val prompt = requireNotNull(session.state.value.crossApp)
            assertEquals("the card was answered", dev.pocketagent.agent.CrossAppAnswer.Approved, session.approveCrossApp(prompt.requestId))
            assertTrue("the stage was handed off", runnerCalls.await(5, TimeUnit.SECONDS))
            await { book.all().size >= 2 }

            val plannerRow = book.all().first { it.who.role != "stage" }
            val stageRow = book.all().first { it.who.role == "stage" }
            val messageId = plannerRow.who.requestId
            assertNotNull("the planner row carries the message id", messageId)
            assertEquals("the stage inherits the same message id", messageId, stageRow.who.requestId)
            assertEquals("the handoff received the message id", messageId, started!!.second)
            assertNotEquals("the approval token is a different value", prompt.requestId, messageId)
            assertEquals("one user message, one request", 1, book.distinctRequests(days = 1))
            assertNull("the planner row belongs to no run yet", plannerRow.who.runId)
            assertEquals("the stage row names the approved run", started!!.first, stageRow.who.runId)
        } finally {
            session.close()
        }
    }
}

private fun crossAppPlan(): AgentPlan = AgentPlan(
    title = "t",
    app = "A",
    pkg = "pkg.a",
    to = "",
    body = "",
    steps = listOf("first"),
    subtasks = listOf(
        dev.pocketagent.agent.Subtask(title = "one", app = "A", pkg = "pkg.a"),
        dev.pocketagent.agent.Subtask(title = "two", app = "B", pkg = "pkg.b"),
    ),
)
