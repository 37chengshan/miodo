package dev.pocketagent.agent

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.agent.runui.TaskRunHold
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.llm.Turn
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelRunSnapshot
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.RoleChoice
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.asCoroutineDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RunSnapshotOwnershipTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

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

    private fun sse() = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
        "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}\n\n" +
            "data: [DONE]\n\n",
    )

    @Test
    fun aStaleRunCannotOverwriteTheNextRunsFrozenModels() {
        val server = MockWebServer().also { it.start() }
        val kv = MemoryKeyValueStore()
        val secrets = SecretStore(kv, AesGcmCrypto())
        val store = ProviderSettingsStore(kv, secrets)
        val reasoning = ReasoningStore(kv)
        val url = server.url("/").toString().trimEnd('/')
        store.write(
            dev.pocketagent.model.ModelSettingsState(
                accounts = listOf(ProviderAccount("acc", Providers.CUSTOM, "acc", ApiFlavor.OpenAi, url)),
                roles = RoleChoices(main = ModelRef("acc", "m0"), vision = RoleChoice.SameAsMain),
            ),
        )
        secrets.put(ProviderCatalog.keySlot("acc"), "sk")
        reasoning.setLevel(ModelRef("acc", "m0"), ReasoningRole.Main, "high")
        val snapshots = ModelSnapshots(store, secrets, depthOf = { ThinkingDepth.Deep }, reasoningLevelOf = reasoning::level)
        val book = UsageBook(file = File.createTempFile("r4race", ".json"), flushDelayMs = 3_600_000L)
        val service = Robolectric.buildService(M0cService::class.java).create().get()
        TaskRunHold.install(TaskRunLedger(clock = { 1_000L }))

        val hookCalls = AtomicInteger()
        val aHold = CountDownLatch(1); val aRelease = CountDownLatch(1)
        val bHold = CountDownLatch(1); val bRelease = CountDownLatch(1)
        var runA = ""
        var runB = ""
        val pool = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
        val planner = object : Planner {
            override fun plan(userText: String, context: PlanContext): AgentPlan = AgentPlan(
                title = "t", app = "A", pkg = "pkg.a", to = "", body = "", steps = listOf("open"),
            )
        }
        val session = EngineSession(
            context = context,
            foregroundStart = { AgentRunService.ForegroundAwait.Ready },
            planner = planner,
            clock = { 1_000L },
            texts = FixedTexts,
            runModePreference = { RunMode.Foreground },
            engineProbe = { service },
            care = { null },
            memory = null,
            queue = FollowUpQueue(),
            usageBook = book,
            apps = { pkg -> InstalledApps.Result.Ready(LaunchTarget.Resolved(pkg, ".x", null)) },
            launcher = {},
            chatVisible = { true },
            enginePreference = { EngineChoice.Mika },
            snapshotsFactory = { snapshots },
            loopDispatcher = pool,
            confirmTargetLaunch = false,
            taskDisplays = { mode -> TaskDisplay(mode, { true }, { null }, { error("no") }, { _, _, _ -> true }, { _, _ -> }, DisplaySpec(320, 470, 160)) },
            beforeMikaModels = { id ->
                when (hookCalls.incrementAndGet()) {
                    1 -> { runA = id; aHold.countDown(); aRelease.await(10, TimeUnit.SECONDS) }
                    2 -> { runB = id; bHold.countDown(); bRelease.await(10, TimeUnit.SECONDS) }
                }
            },
        )
        try {
            server.enqueue(sse()); server.enqueue(sse())
            session.send("A", RunOptions())
            assertTrue("A reached the pre-Mika hold", await(30_000) { aHold.count == 0L })
            assertEquals("A's freeze is stored", "m0", session.frozenModelsForRun(runA)!!.snapshot.main.toString().substringAfter(':'))
            session.stop()
            assertTrue("A's entry is cleared by Stop", await { session.frozenModelsForRun(runA) == null })

            assertTrue("session idle after stop", await { !session.state.value.busy })
            session.send("B", RunOptions())
            assertTrue("B reached the pre-Mika hold", await(10_000) { bHold.count == 0L })
            val modelsB = session.frozenModelsForRun(runB)!!
            assertEquals("B froze m0", "acc:m0", modelsB.snapshot.main.toString())

            // The owner changes the model and its level while B is held. Old credentials stay valid.
            store.setMain("acc", "m1")
            reasoning.setLevel(ModelRef("acc", "m1"), ReasoningRole.Main, "low")

            var visionSettings: dev.pocketagent.model.ModelSettings? = null
            val vision = dev.pocketagent.agent.vision.visionAccessFor(modelsB.snapshots, modelsB.snapshot) { s, _ ->
                visionSettings = s
                object : dev.pocketagent.llm.ChatClient {
                    override fun start(request: dev.pocketagent.llm.ChatRequest): dev.pocketagent.llm.PendingTurn = error("no")
                }
            }
            assertTrue("B's frozen vision resolves", vision.resolve() is dev.pocketagent.agent.vision.VisionAccess.Resolution.Ready)
            assertEquals("B vision model stays B0", "m0", visionSettings!!.model)
            assertEquals("B vision level stays B0", "high", visionSettings!!.reasoningLevel)

            aRelease.countDown()
            Thread.sleep(300)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("A made no request after Stop", 0, server.requestCount)
            assertEquals(
                "A cannot republish B's frozen main",
                "acc:m0",
                session.frozenModelsForRun(runB)!!.snapshot.main.toString(),
            )
            assertEquals(
                "nor B's frozen level",
                "high",
                (session.frozenModelsForRun(runB)!!.snapshot.main as RoleBinding.Ready).reasoningLevel,
            )
            bRelease.countDown()
            assertTrue("B's first request arrived", await(10_000) { server.requestCount >= 1 })
            val bBody = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("B's first request uses B0", "m0", bBody.getString("model"))
            assertEquals("and B0's level", "high", bBody.getString("reasoning_effort"))

            session.stop()
            assertTrue("session idle after B", await { !session.state.value.busy })
            val beforeC = server.requestCount
            session.send("C", RunOptions())
            assertTrue("C's request arrived", await(10_000) { server.requestCount > beforeC })
            val cBody = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("the next new run uses B1", "m1", cBody.getString("model"))
            assertEquals("and B1's level", "low", cBody.getString("reasoning_effort"))
        } finally {
            session.close()
            pool.close()
            TaskRunHold.clear()
            runCatching { server.shutdown() }
        }
    }
}
