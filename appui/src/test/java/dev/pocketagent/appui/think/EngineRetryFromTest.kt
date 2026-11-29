package dev.pocketagent.appui.think

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.InstalledApps
import dev.pocketagent.agent.LaunchTarget
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.RetryFrom
import dev.pocketagent.agent.RetryRefusal
import dev.pocketagent.agent.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * C5 "从这里重问" through the real session.
 *
 * The question is not "did a row appear" — the sentence is already there — but whether asking again **sent the same
 * sentence a second time, with its attachments, while keeping every earlier row**, and whether it refused, with a
 * reason, when the conversation belonged to a running task.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineRetryFromTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Records what each plan was asked, so a re-send is visible as a second call with the same words. */
    private class RecordingPlanner : Planner {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val gate = java.util.concurrent.CountDownLatch(1)
        var hold = false

        fun release() = gate.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            asked += userText
            if (hold) gate.await()
            return AgentPlan(
                title = "", app = "", pkg = "", to = "", body = "", steps = emptyList(),
                reply = "收到了：$userText",
            )
        }
    }

    private var probe: EngineSession? = null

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

    @Test
    fun theSameSentenceIsSentAgainAndTheHistoryStays() {
        val planner = RecordingPlanner()
        val session = session(planner)
        try {
            session.send("给妈妈发消息")
            await { session.state.value.busy.not() && session.state.value.rows.any { it is Row.Assistant } }
            val first = session.state.value.rows.filterIsInstance<Row.User>().single()
            val rowsBefore = session.state.value.rows.size

            val asked = session.retryFrom(first.id)
            assertTrue("allowed: $asked", asked is RetryFrom.Asked)
            await { planner.asked.size == 2 && session.state.value.busy.not() }

            assertEquals("the same words, twice", listOf("给妈妈发消息", "给妈妈发消息"), planner.asked.toList())
            assertEquals(
                "and a second user row of the same sentence",
                2,
                session.state.value.rows.filterIsInstance<Row.User>().count { it.text == "给妈妈发消息" },
            )
            // The history is kept: everything that was there is still there (the first user row included).
            assertEquals("nothing was dropped", true, session.state.value.rows.contains(first))
            assertTrue("rows only grew", session.state.value.rows.size >= rowsBefore)
        } finally {
            session.close()
        }
    }

    @Test
    fun theAttachmentsTravelWithTheSentence() {
        val planner = RecordingPlanner()
        val session = session(planner)
        val photo = OutgoingAttachment("a.png", "image/png", byteArrayOf(1, 2, 3))
        try {
            session.send("看看这张图")
            await { session.state.value.busy.not() && session.state.value.rows.any { it is Row.User } }
            val owner = session.state.value.rows.filterIsInstance<Row.User>().single()
            // The row a restore would hand back carries the attachment; this is what must be re-sent. (Restoring
            // replaces the conversation and asks nothing.)
            session.restore(listOf(owner.copy(photos = listOf(photo))))
            assertEquals("the restore asked nothing", 1, planner.asked.size)

            val asked = session.retryFrom(owner.id)
            assertTrue("allowed: $asked", asked is RetryFrom.Asked)
            await { planner.asked.size == 2 && session.state.value.busy.not() }

            assertEquals("the same words", listOf("看看这张图", "看看这张图"), planner.asked.toList())
            // What this method owns is that the *row* keeps its picture and the retry is a send of that same row: the
            // provider-side filter (`attachmentsForModel`) then decides what reaches the model, exactly as for a line
            // the owner types with a picture attached. That filter needs a configured vision provider, which this
            // hermetic session does not have, so it is not asserted here.
            assertEquals(
                "both attempts carry the picture",
                listOf(listOf("image/png"), listOf("image/png")),
                session.state.value.rows.filterIsInstance<Row.User>().map { row -> row.photos.map { it.mime } },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun askingAgainWhileTheTaskRunsIsRefusedWithAReason() {
        val planner = RecordingPlanner().also { it.hold = true }
        val session = session(planner)
        try {
            session.send("给妈妈发消息")
            await { planner.asked.size == 1 }
            val owner = session.state.value.rows.filterIsInstance<Row.User>().single()

            val refused = session.retryFrom(owner.id)
            assertTrue("a running task owns the conversation: $refused", refused is RetryFrom.Refused)
            assertEquals(RetryRefusal.Running, (refused as RetryFrom.Refused).reason)
            assertEquals("nothing was sent", listOf("给妈妈发消息"), planner.asked.toList())

            session.stop()
            planner.release()
        } finally {
            session.close()
        }
    }

    @Test
    fun aReplyCannotBeAskedAgain() {
        val planner = RecordingPlanner()
        val session = session(planner)
        try {
            session.send("你好")
            await { session.state.value.busy.not() && session.state.value.rows.any { it is Row.Assistant } }
            val reply = session.state.value.rows.filterIsInstance<Row.Assistant>().first()

            val refused = session.retryFrom(reply.id)
            assertTrue("a reply has no words of its own: $refused", refused is RetryFrom.Refused)
            assertEquals(RetryRefusal.NotAnOwnerMessage, (refused as RetryFrom.Refused).reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun anUnknownRowIdChangesNothing() {
        val planner = RecordingPlanner()
        val session = session(planner)
        try {
            val refused = session.retryFrom(424242L)
            assertTrue("$refused", refused is RetryFrom.Refused)
            assertEquals(0, planner.asked.size)
            assertEquals(0, session.state.value.rows.size)
        } finally {
            session.close()
        }
    }

    @Test
    fun everyAskCountsOnceEvenIfTheOwnerDoubleTaps() {
        // Two taps on the same menu item are one intent. The first send starts a task, so the second call meets the
        // running rule — the row is not sent twice by a double tap.
        val planner = RecordingPlanner()
        val session = session(planner)
        try {
            session.send("给妈妈发消息")
            await { session.state.value.busy.not() && session.state.value.rows.any { it is Row.Assistant } }
            val owner = session.state.value.rows.filterIsInstance<Row.User>().single()

            val first = session.retryFrom(owner.id)
            val second = session.retryFrom(owner.id)
            assertTrue("first: $first", first is RetryFrom.Asked)
            assertTrue("second: $second", second is RetryFrom.Refused)
            await { planner.asked.size == 2 }
            Thread.sleep(50)
            pump()
            assertEquals("exactly one extra send", 2, planner.asked.size)
        } finally {
            session.close()
        }
    }
}
