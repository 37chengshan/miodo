package dev.pocketagent.agent

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.agent.runui.TaskRunHold
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.m0c.M0cService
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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * C4 through the real session: a line typed during a run carries an attachment, its bytes survive until the queue
 * drains, and the Mika run's first user message is what the adapter made of them.
 *
 * The old session kept the bytes in a process-local map; the queue file only carried a flag. Here the write is on
 * disk (the same store a restart reads), the drain takes it, and the model request is the proof that the first-turn
 * injection is wired — not a separate notice and not silently dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QueuedAttachmentSeamTest {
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
            "data: [DONE]\n\n",
    )

    @Test
    fun aQueuedLinesAttachmentReachesTheNextRunsFirstMessage() {
        val firstHold = CountDownLatch(1)
        val requests = AtomicInteger()
        val bodies = AtomicReference<String>()
        val server = MockWebServer().also { it.start() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = requests.incrementAndGet()
                if (n == 1) {
                    assertTrue("the first run's request is held", firstHold.await(20, TimeUnit.SECONDS))
                }
                if (n >= 2) bodies.set(request.body.readUtf8())
                return sse()
            }
        }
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
            usageBook = dev.pocketagent.agent.usage.UsageBook(file = File.createTempFile("c4-seam", ".json"), flushDelayMs = 3_600_000L),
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
        try {
            session.send("first task", RunOptions())
            assertTrue("the first run started", await { session.state.value.busy && requests.get() >= 1 })
            val attachment = OutgoingAttachment("notes.txt", "text/plain", "你好 from file".toByteArray())
            session.send("read the attachment", RunOptions(attachments = listOf(attachment)))
            assertTrue(
                "the line is queued, not started",
                await { session.queued.value.any { it.text == "read the attachment" && !it.claimed } },
            )
            firstHold.countDown()

            assertTrue("the queued line drained into a second run", await { requests.get() >= 2 })
            assertTrue("and its run ended", await { !session.state.value.busy })
            val body = bodies.get()
            assertTrue("the attachment text is in the model request: $body", body.contains("notes.txt"))
            assertTrue("with the file's own text", body.contains("你好 from file"))
            assertTrue(
                "the bytes were taken, not left behind",
                !queuedFiles().any { it.name.endsWith(".queued-attachment") },
            )
            assertEquals("one message per run", 2, requests.get())
        } finally {
            session.close()
            TaskRunHold.clear()
            runCatching { server.shutdown() }
        }
    }

    private fun queuedFiles(): List<File> =
        File(context.filesDir, "queued_attachments").walkTopDown().filter { it.isFile }.toList()
}
