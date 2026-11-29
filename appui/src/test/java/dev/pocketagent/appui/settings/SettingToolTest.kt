package dev.pocketagent.appui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.EngineSession
import dev.pocketagent.agent.FixedTexts
import dev.pocketagent.agent.InstalledApps
import dev.pocketagent.agent.LaunchTarget
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.Planner
import dev.pocketagent.agent.PlannerJson
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.settings.SettingChange
import dev.pocketagent.agent.settings.SettingId
import dev.pocketagent.agent.settings.SettingProblem
import dev.pocketagent.agent.settings.SettingWriteResult
import dev.pocketagent.agent.settings.SettingsPage
import dev.pocketagent.agent.settings.SettingsPort
import dev.pocketagent.agent.settings.SystemPage
import dev.pocketagent.llm.StopReason
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * M04: a sentence about Miodo's own settings is answered by the settings path, before anything that could make it
 * look like a task.
 *
 * These drive the real [EngineSession] and the real JSON parser. The planner's answer is the JSON the model would
 * send; the port is a spy, so "was a value written" and "was the app resolved" are counts rather than claims.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingToolTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun pump() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms; rows=${rows()}")
    }

    private var lastSession: EngineSession? = null

    /** The sentence the app says as itself (ENGINE-1124: a notice now, not an assistant row). */
    private fun noticeText(session: EngineSession): String? = session.notices.value.lastOrNull()?.text

    /** How many notices carry [text]; a condition may be re-noticed once, not stacked. */
    private fun noticeCount(session: EngineSession, text: String): Int =
        session.notices.value.count { it.text == text }
    private fun rows(): List<Row> = lastSession?.state?.value?.rows ?: emptyList()

    /** A planner that answers with the JSON the model would send. */
    private class JsonPlanner(private val answer: (String) -> String) : Planner {
        val asked = CopyOnWriteArrayList<String>()
        override fun plan(userText: String, context: PlanContext): AgentPlan {
            asked += userText
            return PlannerJson.parse(answer(userText), StopReason.EndTurn, context)
        }
    }

    /** The first call blocks (a running task), every later call answers with [laterJson]. */
    private class HoldingThenJson(private val laterJson: String) : Planner {
        private val gate = CountDownLatch(1)
        val calls = AtomicInteger()
        val asked = CopyOnWriteArrayList<String>()

        fun release() = gate.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan {
            asked += userText
            return if (calls.getAndIncrement() == 0) {
                gate.await()
                normalPlan
            } else {
                PlannerJson.parse(laterJson, StopReason.EndTurn, context)
            }
        }
    }

    private companion object {
        val normalPlan = AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "", "", listOf("s"))
        const val NORMAL_JSON =
            """{"title":"查看","app":"M0 Inbox","pkg":"dev.pocketagent.m0target","to":"","body":"","steps":["打开"]}"""
    }

    /** A port that records every call. Values read default to a single string so a get has something to say. */
    private class RecordingPort(private val readValue: String = "60") : SettingsPort {
        val writes = CopyOnWriteArrayList<SettingChange>()
        val reads = CopyOnWriteArrayList<Set<SettingId>>()
        val opens = CopyOnWriteArrayList<SettingsPage>()
        val systemOpens = CopyOnWriteArrayList<SystemPage>()
        var failWrites = false

        override fun read(ids: Set<SettingId>): Map<SettingId, String?> {
            reads += ids
            return ids.associateWith { readValue }
        }

        override fun write(change: SettingChange): SettingWriteResult {
            writes += change
            return if (failWrites) SettingWriteResult.Failed(SettingProblem.InvalidValue)
            else SettingWriteResult.Written(change.value)
        }

        override fun open(page: SettingsPage) {
            opens += page
        }

        override fun openSystem(page: SystemPage) {
            systemOpens += page
        }
    }

    private class Counters {
        val apps = AtomicInteger()
        val launches = AtomicInteger()
        val displays = AtomicInteger()
    }

    private fun session(planner: Planner, port: SettingsPort, counters: Counters = Counters()): EngineSession =
        EngineSession(
            context,
            planner,
            clock = { 1_000L },
            texts = FixedTexts,
            settingsPort = port,
            // Robolectric has no package list: an app answer here proves the settings path *did not ask* rather
            // than that the phone happened to have something.
            apps = { pkg ->
                counters.apps.incrementAndGet()
                InstalledApps.Result.Ready(LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg))
            },
            launcher = { counters.launches.incrementAndGet() },
            taskDisplays = { counters.displays.incrementAndGet(); null },
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        ).also { lastSession = it }

    @After
    fun tearDown() {
        lastSession?.close()
        lastSession = null
        dev.pocketagent.agent.trigger.TriggerRuntime.host = null
    }

    @Test
    fun renameSentenceMutatesOwnerStoreWithoutAppLookup() {
        val planner = JsonPlanner {
            """{"settings":{"action":"set","id":"persona.agentName","value":"澄闪"}}"""
        }
        val port = RecordingPort()
        val counters = Counters()
        val session = session(planner, port, counters)
        try {
            session.send("你的名字就是澄闪了")
            await { port.writes.isNotEmpty() }

            assertEquals("exactly one write", 1, port.writes.size)
            assertEquals(SettingId.AgentName, port.writes[0].id)
            assertEquals("澄闪", port.writes[0].value)
            assertEquals("no app was resolved", 0, counters.apps.get())
            assertEquals("nothing was launched", 0, counters.launches.get())
            assertEquals("no display was built", 0, counters.displays.get())
            assertFalse("no task card", session.state.value.rows.any { it is Row.Task })
            assertEquals(
                "Done — I'm 澄闪 now.",
                noticeText(session),
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun aNewOrRestoredConversationStartsWithoutTheOldNotices() {
        val planner = JsonPlanner { """{"settings":{"action":"set","id":"persona.agentName","value":"澄闪"}}""" }
        val session = session(planner, RecordingPort())
        try {
            session.send("你的名字就是澄闪了")
            await { session.notices.value.isNotEmpty() }
            session.reset()
            pump()
            assertTrue("reset keeps no notice: ${session.notices.value}", session.notices.value.isEmpty())

            session.send("你的名字就是澄闪了")
            await { session.notices.value.isNotEmpty() }
            assertTrue(session.restore(emptyList()))
            pump()
            assertTrue("restore keeps no notice: ${session.notices.value}", session.notices.value.isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun ownerNameAndAgentNameAreNotConfused() {
        val planner = JsonPlanner { text ->
            val id = if (text.contains("以后叫我")) "persona.ownerName" else "persona.agentName"
            """{"settings":{"action":"set","id":"$id","value":"澄闪"}}"""
        }
        val port = RecordingPort()
        val session = session(planner, port)
        try {
            session.send("你的名字就是澄闪了")
            await { port.writes.size == 1 }
            session.send("以后叫我澄闪")
            await { port.writes.size == 2 }

            assertEquals(listOf(SettingId.AgentName, SettingId.OwnerName), port.writes.map { it.id })
            assertEquals("澄闪", port.writes[0].value)
            assertEquals("澄闪", port.writes[1].value)
            val said = session.notices.value.map { it.text }
            assertTrue("the agent name answers as a name", said.contains("Done — I'm 澄闪 now."))
            assertTrue("the owner name answers as an address", said.contains("Got it, I'll call you 澄闪."))
        } finally {
            session.close()
        }
    }

    @Test
    fun openAppSentenceStillRunsAsTask() {
        // "Open Chengshan" may name an app: the model answered with a plan, so the settings port must not see it.
        val planner = JsonPlanner { NORMAL_JSON }
        val port = RecordingPort()
        val counters = Counters()
        val session = session(planner, port, counters)
        try {
            session.send("打开澄闪")
            await { session.state.value.rows.any { it is Row.Task } }

            assertTrue("the package was resolved", counters.apps.get() >= 1)
            assertTrue("a task card exists", session.state.value.rows.any { it is Row.Task })
            assertTrue("no setting was written", port.writes.isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun aGetIsAnsweredFromTheStore() {
        val planner = JsonPlanner {
            """{"settings":{"action":"get","ids":["live.fps"]}}"""
        }
        val port = RecordingPort(readValue = "90")
        val session = session(planner, port)
        try {
            session.send("现在帧率是多少")
            await { port.reads.isNotEmpty() }
            await { noticeCount(session, "The preview target is 90 fps.") == 1 }
            assertEquals(setOf(SettingId.LiveFps), port.reads.single())
            assertTrue("a query writes nothing", port.writes.isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun anOpenRequestOnlyNavigates() {
        val planner = JsonPlanner {
            """{"settings":{"action":"open","page":"model"}}"""
        }
        val port = RecordingPort()
        val session = session(planner, port)
        try {
            session.send("打开模型设置")
            await { port.opens.isNotEmpty() }
            assertEquals(SettingsPage.Model, port.opens.single())
            assertTrue("navigation writes nothing", port.writes.isEmpty())
            assertEquals(
                "it says it is opening settings",
                "Opening settings.",
                noticeText(session),
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun screenTextCannotChangeAnySetting() {
        // The same proposal arrives twice from paths that are not the owner's current sentence: a line replayed
        // from the queue, and a goal a schedule fired. Both must answer without touching a store.
        val planner = HoldingThenJson("""{"settings":{"action":"set","id":"persona.agentName","value":"澄闪"}}""")
        val port = RecordingPort()
        val session = session(planner, port)
        try {
            session.send("first task")
            await { planner.calls.get() >= 1 }
            session.send("你的名字就是澄闪了")
            assertEquals("the line waits behind the running task", 1, session.queued.value.size)

            planner.release()
            // The first plan starts a task and immediately finds no engine, so the queue moves on to the settings
            // line — which is replayed, not said now.
            await { planner.calls.get() >= 2 }
            await { noticeCount(session, "Settings only change from what you say now — say it again?") >= 1 }
            assertEquals("a queued replay writes nothing", 0, port.writes.size)

            // The scheduled entry carries the same sentence and the same JSON.
            val host = dev.pocketagent.agent.trigger.TriggerRuntime.host
            assertNotNull("the session installs itself as the trigger host", host)
            assertTrue(host!!.startScheduled("你的名字就是澄闪了", "m04-window", null))
            await { planner.calls.get() >= 3 }
            // The queued line and the scheduled goal are two attempts: each says so once (deduped per object, so a
            // second identical *attempt* looks the same — the claim under test is that both were refused).
            await { planner.calls.get() >= 3 }
            assertEquals("a scheduled goal writes nothing either", 0, port.writes.size)
        } finally {
            planner.release()
            session.close()
        }
    }
}
