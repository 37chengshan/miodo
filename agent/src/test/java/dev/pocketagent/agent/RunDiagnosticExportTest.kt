package dev.pocketagent.agent

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.agent.runui.TaskRunHold
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * D1 through the real seam: one Mika run really ends, and the session writes the release summary by itself.
 *
 * The test is a host harness (MockWebServer as the model, the app's own service, a real usage book) rather than a
 * builder test, because the wiring being checked is "every run end reaches the exporter", not "the JSON has fields".
 * The application is made non-debuggable on purpose, so `ModelTrace` is absent exactly as in a release build: the
 * turns in the summary must then come from the session's own record of the calls, which is the point of the adapter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RunDiagnosticExportTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun await(timeoutMs: Long = 20_000, condition: () -> Boolean): Boolean {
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

    private class Harness(
        val session: EngineSession,
        val server: MockWebServer,
        val close: () -> Unit,
    )

    private fun harness(debuggable: Boolean): Harness {
        if (!debuggable) {
            context.applicationInfo.flags =
                context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        }
        val server = MockWebServer().also { it.start() }
        val kv = MemoryKeyValueStore()
        val secrets = SecretStore(kv, AesGcmCrypto())
        val store = ProviderSettingsStore(kv, secrets)
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount("acc", Providers.CUSTOM, "acc", ApiFlavor.OpenAi, server.url("/").toString().trimEnd('/')),
                ),
                roles = RoleChoices(main = ModelRef("acc", "m0")),
            ),
        )
        secrets.put(ProviderCatalog.keySlot("acc"), "sk")
        val snapshots = ModelSnapshots(store, secrets)
        val service = Robolectric.buildService(M0cService::class.java).create().get()
        TaskRunHold.install(TaskRunLedger(clock = { 1_000L }))
        val book = UsageBook(file = File.createTempFile("d1-export", ".json"), flushDelayMs = 3_600_000L)
        val session = EngineSession(
            context = context,
            foregroundStart = { AgentRunService.ForegroundAwait.Ready },
            planner = object : Planner {
                override fun plan(userText: String, context: PlanContext): AgentPlan =
                    AgentPlan("t", "A", "pkg.a", "", "", listOf("open"))
            },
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
            confirmTargetLaunch = false,
            taskDisplays = { mode ->
                TaskDisplay(mode, { true }, { null }, { error("no") }, { _, _, _ -> true }, { _, _ -> }, DisplaySpec(320, 470, 160))
            },
        )
        return Harness(session, server) {
            session.close()
            TaskRunHold.clear()
            runCatching { server.shutdown() }
        }
    }

    private fun diagnosticsFiles(): List<File> =
        context.getExternalFilesDir(null)?.resolve("diagnostics")?.listFiles()?.toList().orEmpty()

    @Test
    fun aRunEndWritesTheReleaseSummaryWithoutADebugTrace() {
        val h = harness(debuggable = false)
        try {
            h.server.enqueue(sse())
            h.session.send("open settings", RunOptions())
            assertTrue("the run reached a task row", await { h.session.state.value.rows.any { it is Row.Task } })
            assertTrue("the run ended", await { !h.session.state.value.busy })
            val task = h.session.state.value.rows.lastOrNull { it is Row.Task } as Row.Task
            assertEquals(TaskState.Done, task.state)
            assertTrue("the producer card eventually reaches its final state", await {
                TaskRunHold.current()?.card(task.id)?.phase == dev.pocketagent.agent.runui.TaskRunPhase.Result
            })
            assertEquals(dev.pocketagent.agent.runui.RunResult.Done, TaskRunHold.current()?.card(task.id)?.result)

            assertTrue("the run end wrote a summary by itself", await { diagnosticsFiles().any { it.name.startsWith("summary-") } })
            val file = diagnosticsFiles().last { it.name.startsWith("summary-") }
            val run = JSONObject(file.readText()).getJSONObject("run")
            assertEquals("mika", run.getString("engine"))
            assertEquals("Done", run.getString("finalState"))
            assertTrue("the run's own id is in the file", run.getString("runId").startsWith("m1-"))
            assertTrue("the adapter's calls became turns without the debug trace", run.getJSONArray("turns").length() >= 1)
            assertFalse("this application really has no debug trace", run.getJSONObject("evidence").getBoolean("modelTrace"))
        } finally {
            h.close()
        }
    }

    @Test
    fun thePublicExportIsTheSessionMethodTheUiCalls() {
        val h = harness(debuggable = true)
        try {
            h.server.enqueue(sse())
            h.session.send("open settings", RunOptions())
            assertTrue(
                "the run's card is Done",
                await { (h.session.state.value.rows.lastOrNull { it is Row.Task } as? Row.Task)?.state == TaskState.Done },
            )
            assertTrue("the session keeps the summary after the run", await { h.session.latestRunDiagnostic() != null })
            val file = h.session.exportProblemLog()
            assertNotNull("the session offers the owner's export", file)
            val run = JSONObject(file!!.readText()).getJSONObject("run")
            assertEquals("Done", run.getString("finalState"))
            assertTrue("the file is the pullable protocol document", file.name.startsWith("summary-${run.getString("runId")}-"))
            assertTrue("no task text without asking", !run.has("taskText"))
        } finally {
            h.close()
        }
    }
}
