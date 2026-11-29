package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.InstalledApps
import dev.pocketagent.agent.LaunchTarget
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * C1 (chat message refactor): the answer appears while it is being written, in **one** row that grows.
 *
 * The old plan request answers in a single JSON document, so the session sees the answer as a field of a document
 * that is still arriving ([dev.pocketagent.agent.PartialPlanReply]) and pushes each snapshot into the same
 * `Row.Assistant`. What this asserts, in the order it matters:
 *
 *  - the text grows in place — the row id never changes, so the UI animates nothing and loses no selection;
 *  - a Stop mid-stream keeps the words already received (the owner read them);
 *  - what was streamed equals what the finished parse yields, once — never twice, never truncated;
 *  - a task plan publishes no answer at all (its JSON is not a sentence).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineReplyStreamTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /**
     * A planner that hands [pieces] to the context's reply callback while the test holds it, then returns [plan].
     *
     * It deliberately calls `onReply` the way the real planner does — on the transport's worker thread, from inside
     * `plan` — so the session's own thread-hopping is exercised rather than bypassed.
     */
    private class WritingPlanner(
        private val pieces: List<String>,
        private val plan: (String) -> AgentPlan,
    ) : Planner {
        val wrote = CountDownLatch(1)
        private val gate = CountDownLatch(1)
        var partialDocument = ""

        fun release() = gate.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            for (piece in pieces) {
                partialDocument += piece
                val visible = dev.pocketagent.agent.PartialPlanReply.visible(partialDocument)
                if (visible != null) context.reply(visible)
            }
            wrote.countDown()
            gate.await()
            return plan(partialDocument)
        }
    }

    private var probe: EngineSession? = null
    private var liveIds = mutableListOf<Long>()

    private fun session(planner: Planner): EngineSession = EngineSession(
        context, planner, clock = { 1_000L },
        apps = { pkg -> InstalledApps.Result.Ready(LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg)) },
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    ).also { probe = it }

    private fun pump() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms; rows=${probe?.state?.value?.rows}")
    }

    private fun awaitPlanner(latch: CountDownLatch, what: String) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (latch.await(20, TimeUnit.MILLISECONDS)) return
            Thread.sleep(10)
        }
        throw AssertionError("$what did not happen within 5000ms; rows=${probe?.state?.value?.rows}")
    }

    /** The assistant rows as `id=text`, which is how "the same row grew" reads. */
    private fun assistants(): List<Pair<Long, String>> =
        probe?.state?.value?.rows.orEmpty().filterIsInstance<Row.Assistant>().map { it.id to it.text }

    @Test
    fun theAnswerGrowsInOneRowAndEndsWithTheParsedText() {
        val planner = WritingPlanner(
            pieces = listOf("{\"rep", "ly\":\"", "今天", "晴", "\"}"),
            plan = { AgentPlan(title = "", app = "", pkg = "", to = "", body = "", steps = emptyList(), reply = "今天晴") },
        )
        val session = session(planner)
        try {
            session.send("天气如何")
            awaitPlanner(planner.wrote, "the planner writing")

            // While it is still arriving: one row, already showing the words.
            val live = assistants()
            assertEquals("one answer row, not one per snapshot", 1, live.size)
            assertEquals("今天晴", live.single().second)
            val liveId = live.single().first

            planner.release()
            await { assistants().size == 1 && probe?.state?.value?.busy == false }
            val final = assistants().single()
            assertEquals("the same row, not republished", liveId, final.first)
            assertEquals("the parsed answer is what the stream produced", "今天晴", final.second)
            assertEquals("no second copy of the same answer", 1, assistants().size)
        } finally {
            session.close()
        }
    }

    @Test
    fun stoppingKeepsTheTextAlreadyReceived() {
        val planner = WritingPlanner(
            pieces = listOf("{\"reply\":\"", "已经", "收到"),
            plan = { AgentPlan(title = "", app = "", pkg = "", to = "", body = "", steps = emptyList(), reply = "已经收到很多") },
        )
        val session = session(planner)
        try {
            session.send("说点什么")
            awaitPlanner(planner.wrote, "the planner writing")
            await { assistants().singleOrNull()?.second == "已经收到" }

            session.stop()
            val kept = assistants()
            assertEquals("Stop does not erase a word the owner read", listOf("已经收到"), kept.map { it.second })
        } finally {
            session.close()
        }
    }

    @Test
    fun aTaskPlanPublishesNoAnswerText() {
        val planner = WritingPlanner(
            pieces = listOf("{\"title\":\"发", "消息\",\"app\":\"微信\""),
            plan = { callUser ->
                assertTrue("a task's JSON never becomes an answer row", assistants().isEmpty())
                AgentPlan("发消息", "微信", "com.tencent.mm", "妈妈", "hi", listOf("打开微信"))
            },
        )
        val session = session(planner)
        try {
            session.send("给妈妈发微信")
            awaitPlanner(planner.wrote, "the planner writing")
            planner.release()
            await { probe?.state?.value?.rows?.any { it is Row.Task } == true }
            assertEquals("only the task card explains a task", 0, assistants().size)
        } finally {
            session.close()
        }
    }

    @Test
    fun aClarifyingQuestionStreamsTheSameWayItIsPublished() {
        val planner = WritingPlanner(
            pieces = listOf("{\"clarify\":\"要发给", "谁？\"}"),
            plan = { AgentPlan(title = "", app = "", pkg = "", to = "", body = "", steps = emptyList(), clarify = "要发给谁？") },
        )
        val session = session(planner)
        try {
            session.send("帮我发个消息")
            awaitPlanner(planner.wrote, "the planner writing")
            assertEquals(listOf("要发给谁？"), assistants().map { it.second })
            planner.release()
            await { probe?.state?.value?.busy == false }

            val answer = assistants().single()
            assertNotNull("one row, kept", answer)
            assertEquals("要发给谁？", answer.second)
        } finally {
            session.close()
        }
    }

    @Test
    fun aFailedPlanLeavesNothingLookingLive() {
        val planner = WritingPlanner(
            pieces = listOf("{\"rep", "ly\":\"半句"),
            plan = { throw dev.pocketagent.llm.LlmError.Timeout() },
        )
        val session = session(planner)
        try {
            session.send("问点什么")
            awaitPlanner(planner.wrote, "the planner writing")
            planner.release()
            await { probe?.state?.value?.busy == false }

            // The failure is the app's to report (a notice); the words the model had produced are still the model's,
            // so they stay. Either way the row must not stay live.
            val answer = assistants().singleOrNull()
            assertEquals("半句", answer?.second)
            assertTrue("the failure is reported as the app speaking", session.notices.value.isNotEmpty())
            assertFalse("and nothing is left thinking", probe?.state?.value?.thinking == true)
        } finally {
            session.close()
        }
    }
}
