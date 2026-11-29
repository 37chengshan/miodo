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
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.settings.SettingChange
import dev.pocketagent.agent.settings.SettingId
import dev.pocketagent.agent.settings.SettingProblem
import dev.pocketagent.agent.settings.SettingWriteResult
import dev.pocketagent.agent.settings.SettingsPage
import dev.pocketagent.agent.settings.SystemPage
import dev.pocketagent.appui.LiveOverlay
import dev.pocketagent.appui.ui.RunModePref
import dev.pocketagent.llm.StopReason
import dev.pocketagent.m0c.HandsOffPref
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.voice.TtsInput
import dev.pocketagent.voice.VoiceMode
import dev.pocketagent.voice.VoiceSettings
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
 * M04b: the second batch of settings, against the real stores and the real [EngineSession].
 *
 * Each case is one rule a sentence could otherwise break: a write round-trips through the store a page writes;
 * loosening an approval never happens by sentence; tightening does; a system permission is navigated, not faked;
 * and a replayed/scheduled line cannot write at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsBatch2Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class JsonPlanner(private val answer: (String) -> String) : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan =
            PlannerJson.parse(answer(userText), StopReason.EndTurn, context)
    }

    /** The first call blocks (a running task); every later call answers with [laterJson]. */
    private class HoldingThenJson(private val laterJson: String) : Planner {
        private val gate = CountDownLatch(1)
        val calls = AtomicInteger()

        fun release() = gate.countDown()

        override fun plan(userText: String, context: PlanContext): AgentPlan =
            if (calls.getAndIncrement() == 0) {
                gate.await()
                AgentPlan("t", "M0 Inbox", "dev.pocketagent.m0target", "", "", listOf("s"))
            } else {
                PlannerJson.parse(laterJson, StopReason.EndTurn, context)
            }
    }

    private var session: EngineSession? = null

    private fun session(planner: Planner, port: AppSettingsPort): EngineSession = EngineSession(
        context,
        planner,
        clock = { 1_000L },
        texts = FixedTexts,
        settingsPort = port,
        // Robolectric has no package list; the queue test needs the first task to reach its (absent) engine.
        apps = { pkg -> InstalledApps.Result.Ready(LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg)) },
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    ).also { session = it }

    @After
    fun tearDown() {
        session?.close()
        session = null
        dev.pocketagent.agent.trigger.TriggerRuntime.host = null
    }

    private fun pump() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms; rows=${session?.state?.value?.rows}")
    }

    /** The sentence the app says as itself (ENGINE-1124: it is a notice now, not an assistant row). */
    private fun noticeText(s: EngineSession, kind: dev.pocketagent.agent.SessionNoticeKind? = null): String? =
        s.notices.value.lastOrNull { kind == null || it.kind == kind }?.text

    private fun voice() = VoiceSettings(PrefsKeyValueStore(context.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)))

    @Test
    fun eachNewIdRoundTrips() {
        // Every second-batch id is accepted, stored in its existing store, and reads back as the same wire word.
        val port = AppSettingsPort(context, canDrawOverlays = { true })
        val writable = listOf(
            SettingId.AsrMode to "offline",
            SettingId.TtsVoice to "tide",
            SettingId.TtsSystemFallback to "false",
            SettingId.ApprovalMode to "every",          // tightening is the writable direction
            SettingId.ApprovalSendPreview to "true",    // on is the only writable direction
            SettingId.RunMode to "virtual_only",        // the mode that never takes the main screen
            SettingId.LiveOverlay to "false",
            SettingId.KeepAwake to "false",
            SettingId.MuteTaskApp to "false",
            SettingId.AccessibilityRepair to "ask_first",
        )
        for ((id, value) in writable) {
            val result = port.write(SettingChange(id, value))
            assertTrue("$id rejected $value: $result", result is SettingWriteResult.Written)
            assertEquals("$id did not read back", value, port.read(setOf(id))[id])
        }
        // And the stores are the ones the pages read.
        assertEquals(VoiceMode.OnDevice, voice().mode)
        assertEquals("tide", TtsInput.settings(context).voice)
        assertFalse(TtsInput.settings(context).systemFallback)
        assertFalse(HandsOffPref.get(context))
        assertEquals(RunMode.VirtualOnly, RunModePref.get(context))
        assertFalse(LiveOverlay.enabled(context))
        assertFalse(dev.pocketagent.m0c.care.CareSettings(context).keepAwakeEnabled)
    }

    @Test
    fun looseningApprovalNeedsOwner() {
        val opened = CopyOnWriteArrayList<SettingsPage>()
        val port = AppSettingsPort(context, openPage = { opened += it }, canDrawOverlays = { true })
        val s = session(
            JsonPlanner { """{"settings":{"action":"set","id":"approval.mode","value":"hands_off"}}""" },
            port,
        )
        assertFalse("hands-off starts off", HandsOffPref.get(context))
        s.send("以后不用问我，直接批准")
        await { opened.isNotEmpty() }
        assertEquals("the owner is taken to the approval page", SettingsPage.Approval, opened.single())
        assertFalse("nothing was written", HandsOffPref.get(context))
        // Was an assistant row; ENGINE-1124 moved the app's own sentence to a notice. The safety claim above
        // (nothing was written, the page was opened) is unchanged.
        assertEquals(
            FixedTexts.text(dev.pocketagent.agent.TextKey.SettingsNeedsOwner),
            noticeText(s, dev.pocketagent.agent.SessionNoticeKind.SETTINGS_NEEDS_OWNER),
        )
    }

    @Test
    fun tighteningApprovalApplies() {
        HandsOffPref.set(context, true)
        val opened = CopyOnWriteArrayList<SettingsPage>()
        val port = AppSettingsPort(context, openPage = { opened += it }, canDrawOverlays = { true })
        val s = session(
            JsonPlanner { """{"settings":{"action":"set","id":"approval.mode","value":"every"}}""" },
            port,
        )
        s.send("每次都先问我")
        await { !HandsOffPref.get(context) }
        assertFalse("tightening takes effect immediately", HandsOffPref.get(context))
        assertTrue("tightening needs no page", opened.isEmpty())
        val text = noticeText(s) ?: ""
        assertTrue("and it says what is now true: $text", text.contains("approval mode"))
    }

    @Test
    fun overlayWithoutPermissionOpensGrantPage() {
        LiveOverlay.setEnabled(context, false)
        val systemPages = CopyOnWriteArrayList<SystemPage>()
        val port = AppSettingsPort(
            context,
            openSystemPage = { systemPages += it },
            canDrawOverlays = { false },
        )
        val s = session(
            JsonPlanner { """{"settings":{"action":"set","id":"live.overlay","value":"true"}}""" },
            port,
        )
        s.send("把实时小窗打开")
        await { systemPages.isNotEmpty() }
        assertEquals(SystemPage.OverlayPermission, systemPages.single())
        assertFalse("the switch was not faked on", LiveOverlay.enabled(context))
        assertEquals(
            FixedTexts.text(dev.pocketagent.agent.TextKey.SettingsOverlayPermission),
            noticeText(s, dev.pocketagent.agent.SessionNoticeKind.SETTINGS_OVERLAY_PERMISSION),
        )
    }

    @Test
    fun nonOwnerTurnCannotWrite() {
        // The same sentence from a queued line: it is replayed, not said now, and the store must not move.
        val planner = HoldingThenJson("""{"settings":{"action":"set","id":"asr.mode","value":"offline"}}""")
        val port = AppSettingsPort(context, canDrawOverlays = { true })
        val s = session(planner, port)
        assertEquals(VoiceMode.Auto, voice().mode)
        s.send("first task")
        await { planner.calls.get() >= 1 }
        s.send("把语音改成本机识别")
        assertEquals("the settings line waits its turn", 1, s.queued.value.size)
        planner.release()
        await { planner.calls.get() >= 2 }
        await {
            s.notices.value.any {
                it.text == FixedTexts.text(dev.pocketagent.agent.TextKey.SettingsNotOwnTurn)
            }
        }
        assertEquals("a queued replay writes nothing", VoiceMode.Auto, voice().mode)
    }

    @Test
    fun aLockedSendPreviewCannotBeTurnedOff() {
        val port = AppSettingsPort(context, canDrawOverlays = { true })
        val result = port.write(SettingChange(SettingId.ApprovalSendPreview, "false"))
        assertTrue("the policy is locked: $result", result is SettingWriteResult.Failed)
        assertEquals(SettingProblem.PolicyLocked, (result as SettingWriteResult.Failed).problem)
        assertTrue("the flag is still on", dev.pocketagent.m0c.SendPreviewPref.get(context))
    }
}
