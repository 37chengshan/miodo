package dev.pocketagent.appui.ui

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.OutgoingAttachment
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.RunOptions
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ThinkingDepth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AttachmentEngineWiringTest {
    @Test fun sendingAPhotoPassesTheOptionsAndKeepsAUserPreview() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = ModelStorage.config(context)
        checkNotNull(config.save(Providers.CUSTOM, "http://localhost:1", "fixture"))
        val captured = AtomicReference<PlanContext?>()
        val planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan {
                captured.set(context)
                return AgentPlan("", "", "", "", "", emptyList(), reply = "fixture reply")
            }
        }
        val session = EngineSession(context, planner = planner, engineProbe = { null },
            care = { null }, memory = null, queue = FollowUpQueue())
        try {
            val photo = OutgoingAttachment("example.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
            session.send("看图", RunOptions(attachments = listOf(photo)))
            val until = System.nanoTime() + 4_000_000_000
            while (captured.get() == null && System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertEquals(listOf(photo), captured.get()?.attachments)
            assertEquals(listOf(photo), session.state.value.rows.filterIsInstance<Row.User>().last().photos)
        } finally {
            session.close()
        }
    }

    @Test fun ownerCanSetDeepWithoutAModelCall() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = ModelStorage.config(context)
        assertTrue(config.setThinkingDepth(ThinkingDepth.Fast))
        val planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan = error("unexpected model request")
        }
        val session = EngineSession(context, planner = planner,
            engineProbe = { null }, care = { null }, memory = null, queue = FollowUpQueue())
        try {
            session.send("想深一点")
            assertEquals(ThinkingDepth.Deep, config.thinkingDepth())
        } finally {
            session.close()
        }
    }
}
