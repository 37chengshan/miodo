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
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.settings.SettingId
import dev.pocketagent.llm.StopReason
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelRunSnapshotFactory
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.secrets.SecretState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * M5's and M9's **agent-native** half: the planner reads and writes them through the one `settings` object.
 *
 * The settings page and the model page are the UI's. What this file proves is that a sentence reaches the same store
 * the page reads ([ModelConfigStore.reasoning] — one prefs file), that a level the model's protocol cannot carry is
 * refused rather than stored, that a queued line writes nothing (M04's rule, unchanged), and that usage is readable
 * and not writable.
 *
 * It lives in `appui` because it needs Robolectric (the agent module's tests are plain JVM), and next to
 * [SettingsBatch2Test] because it exercises the same path: a sentence → `SettingsJson` → `EngineSession`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReasoningSettingsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var session: EngineSession? = null

    private class JsonPlanner(private val json: String) : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan =
            PlannerJson.parse(json, StopReason.EndTurn, context)
    }

    /** The first call blocks; every later call answers with [laterJson] — the queue test's shape. */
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

    private fun session(planner: Planner): EngineSession = EngineSession(
        context,
        planner,
        clock = { 1_000L },
        texts = FixedTexts,
        // The real port: the whole point is that the store the page writes is the one the sentence reaches.
        settingsPort = AppSettingsPort(context, canDrawOverlays = { true }),
        apps = { pkg -> InstalledApps.Result.Ready(LaunchTarget.Resolved(pkg, "$pkg.MainActivity", pkg)) },
        foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
    ).also { session = it }

    @After
    fun tearDown() {
        session?.close()
        session = null
        dev.pocketagent.agent.trigger.TriggerRuntime.host = null
        config().reasoning.setLevel(ref(), ReasoningRole.Main, null)
    }

    private fun config(): ModelConfigStore = ModelStorage.config(context)

    /**
     * The main role's ref, as the run that sends it will key it.
     *
     * Read from the snapshot, not from `ModelConfigStore.ref(provider, model)`: after SMC-M a run's main model is the
     * account's pair, and a test that guessed the pair would pass while the real request read another key.
     *
     * Robolectric has no accounts, so the snapshot resolves the *legacy* single-provider binding first; the test then
     * makes it callable (a key in the chat slot) so the role is [RoleBinding.Ready] rather than `NoKey`. Written
     * through the same store the app uses, so nothing below reaches into a private field.
     */
    /**
     * The key the page writes and the run reads.
     *
     * Deliberately not "the level in force": these tests are about **where** a level lives, and Robolectric holds no
     * credential with which a role could resolve to `Ready`. The pair is decided by the same reader a run uses
     * ([ReasoningSettings.forRole] over [ModelSnapshots]), so asserting on it is asserting on the bug: the page and the
     * request must never disagree about the key, whether or not a key happens to be readable in this JVM.
     */
    private fun ref(): ModelRef =
        dev.pocketagent.model.ReasoningSettings.forApp(context).forRole(ReasoningRole.Main)?.ref
            ?: ModelRef(dev.pocketagent.model.ModelRunSnapshotFactory.LEGACY_ACCOUNT, "deepseek-chat")

    /** The level the model page binds to, read through the one entry point both it and a run use. */
    private fun levelInForce(): String? =
        dev.pocketagent.model.ReasoningSettings.forApp(context).forRole(ReasoningRole.Main)
            ?.level(ReasoningRole.Main)

    /** Robolectric's main looper is paused; a session answers on Main, so the test must let it run. */
    private fun pump() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pump()
            if (condition()) return
            Thread.sleep(10)
        }
    }

    private fun notice(s: EngineSession): String = s.notices.value.lastOrNull()?.text.orEmpty()

    private fun set(id: String, value: String): EngineSession {
        val json = JSONObject().put("settings", JSONObject().put("action", "set").put("id", id).put("value", value))
        val s = session(JsonPlanner(json.toString()))
        s.send("set it")
        await { s.notices.value.isNotEmpty() }
        return s
    }

    @Test
    fun aLevelSentenceReachesTheStoreThePageReads() {
        assertEquals(null, levelInForce())
        val s = set(SettingId.ReasoningLevel.wire, "high")
        try {
            println("DBG identity=" + dev.pocketagent.model.ReasoningSettings.forApp(context).identity(ReasoningRole.Main)?.ref +
                " provider=" + dev.pocketagent.model.ReasoningSettings.forApp(context).identity(ReasoningRole.Main)?.providerId +
                " store=" + config().reasoning.level(ref(), ReasoningRole.Main) +
                " refRead=" + ref())
            // The *same* object the run is built from, keyed by the same ref — not a second copy under another key.
            assertEquals("high", levelInForce())
            assertTrue("a receipt was said: ${notice(s)}", notice(s).contains("high"))
        } finally {
            s.close()
        }
    }

    @Test
    fun aLevelTheProtocolCannotCarryIsRefusedAndNothingIsStored() {
        // DeepSeek's effort field takes none/low/high/max, so `ultra` (Mika's OpenAI tier) is not a level here. It is
        // refused at the parser, before a store is reached: the id is known, the value is not one any protocol takes.
        val s = set(SettingId.ReasoningLevel.wire, "ultra")
        try {
            assertEquals(null, levelInForce())
            assertEquals(FixedTexts.text(TextKey.SettingsUnclear), notice(s))
        } finally {
            s.close()
        }
        // A value the parser accepts and the *protocol* refuses gets one step further: a number on an effort field.
        val budget = set(SettingId.ReasoningLevel.wire, "budget:8192")
        try {
            assertEquals("an effort field does not take a budget", null, levelInForce())
            assertEquals(FixedTexts.text(TextKey.SettingsFailed), notice(budget))
        } finally {
            budget.close()
        }
    }

    @Test
    fun anEmptyValueRestoresTheProviderDefault() {
        assertTrue(config().reasoning.setLevel(ref(), ReasoningRole.Main, "max"))
        val s = set(SettingId.ReasoningLevel.wire, "")
        try {
            assertEquals("no field is sent again", null, levelInForce())
            // The receipt names the state rather than printing an empty string, which would read as a bug.
            assertTrue(notice(s).contains(FixedTexts.text(TextKey.SettingsReasoningAuto)))
        } finally {
            s.close()
        }
    }

    @Test
    fun aNumberReachesABudgetProtocolAsABudget() {
        // Anthropic's field is a token budget: the same sentence that is `high` on DeepSeek is a number here.
        config().save(Providers.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-5")
        val ref = config().ref(Providers.ANTHROPIC, "claude-sonnet-4-5")
        try {
            val s = set(SettingId.ReasoningLevel.wire, "budget:8192")
            // A number no model can carry is refused; 8192 is inside Claude's documented 1024..32000.
            assertEquals("budget:8192", config().reasoning.level(ref(), ReasoningRole.Main))

            val bad = set(SettingId.ReasoningLevel.wire, "budget:10")
            assertEquals("below the documented floor", "budget:8192", config().reasoning.level(ref(), ReasoningRole.Main))
            assertEquals(FixedTexts.text(TextKey.SettingsFailed), notice(bad))
            s.close()
            bad.close()
        } finally {
            config().reasoning.setLevel(ref, ReasoningRole.Main, null)
            config().save(Providers.DEEPSEEK, "https://api.deepseek.com", "deepseek-chat")
        }
    }

    @Test
    fun theKeyIsReadableByThePlanner() {
        assertTrue(config().reasoning.setLevel(ref(), ReasoningRole.Main, "max"))
        val json = JSONObject().put("settings", JSONObject().put("action", "get").put("ids", JSONArray().put(SettingId.ReasoningLevel.wire)))
        val s = session(JsonPlanner(json.toString()))
        try {
            s.send("what thinking level is set?")
            await { s.notices.value.isNotEmpty() }
            val said = notice(s)
            assertTrue("answers with the stored level: $said", said.contains("max"))
            assertTrue("and says which setting it is: $said", said.contains(FixedTexts.text(TextKey.SettingsLabelReasoning)))
        } finally {
            s.close()
        }
    }

    @Test
    fun aQueuedSentenceCannotWriteALevel() {
        // M04's rule, which M5 must not have reopened: only what the owner said in this run may change a setting.
        val planner = HoldingThenJson("""{"settings":{"action":"set","id":"model.reasoningLevel","value":"high"}}""")
        val s = session(planner)
        try {
            assertEquals(null, levelInForce())
            s.send("first task")
            await { planner.calls.get() >= 1 }
            s.send("以后思考深度都用高")
            assertEquals("the settings line waits its turn", 1, s.queued.value.size)
            planner.release()
            await { planner.calls.get() >= 2 }
            await { s.notices.value.any { it.text == FixedTexts.text(TextKey.SettingsNotOwnTurn) } }
            assertEquals("a queued replay writes nothing", null, levelInForce())
        } finally {
            s.close()
        }
    }

    @Test
    fun usageIsReadableAndNotWritable() {
        // Two refusals, both honest and both one sentence: the id exists but takes no value at all, so the parser
        // asks; and a write that reaches the runtime is a policy refusal rather than a failure. Neither invents an
        // assistant row, and neither changes a store.
        val json = JSONObject().put("settings", JSONObject().put("action", "set").put("id", "usage.summary").put("value", "0"))
        val s = session(JsonPlanner(json.toString()))
        try {
            s.send("set my usage to zero")
            await { s.notices.value.isNotEmpty() }
            assertEquals(FixedTexts.text(TextKey.SettingsUnclear), notice(s))
            assertFalse("no assistant row was invented for it", s.state.value.rows.any { it is Row.Assistant })
        } finally {
            s.close()
        }
        // And the runtime's own answer for the same write, through the port: a measurement is not a preference.
        val port = AppSettingsPort(context, canDrawOverlays = { true })
        val written = port.write(dev.pocketagent.agent.settings.SettingChange(SettingId.UsageSummary, ""))
        assertEquals(
            dev.pocketagent.agent.settings.SettingProblem.PolicyLocked,
            (written as dev.pocketagent.agent.settings.SettingWriteResult.Failed).problem,
        )
    }

    @Test
    fun theUsageAnswerIsASentenceWithNumbers() {
        val json = JSONObject().put("settings", JSONObject().put("action", "get").put("ids", JSONArray().put("usage.summary")))
        val s = session(JsonPlanner(json.toString()))
        try {
            s.send("how much have I used today?")
            await { s.notices.value.isNotEmpty() }
            val said = notice(s)
            // Whatever the book holds, the sentence must be the usage line, not "that didn't save".
            assertTrue("answers with the usage line: $said", said.contains("tokens") && said.contains("calls"))
            assertFalse("and not a failure", said == FixedTexts.text(TextKey.SettingsFailed))
        } finally {
            s.close()
        }
    }
}
