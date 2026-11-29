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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * C4: an attachment the run cannot read is a notice naming the file and the adapter's stable code — never a silent
 * drop and never a prompt with an empty attachment. Driven through a real Mika run, because the notice is published
 * where the adapter is built (inside the run's factory).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AttachmentProblemNoticeTest {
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
    fun anUnsupportedAttachmentIsANamedNoticeNotASilentDrop() {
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
            server.enqueue(sse())
            session.send(
                "read this archive",
                RunOptions(attachments = listOf(OutgoingAttachment("archive.bin", "application/zip", byteArrayOf(1, 2, 3)))),
            )
            assertTrue(
                "the run's own adapter reports the file by name and code",
                await {
                    session.notices.value.any {
                        it.kind == SessionNoticeKind.ATTACHMENT_PROBLEM &&
                            it.text.contains("archive.bin") &&
                            it.text.contains("format_not_supported")
                    }
                },
            )
            assertEquals(
                "one notice for one unreadable file",
                1,
                session.notices.value.count { it.kind == SessionNoticeKind.ATTACHMENT_PROBLEM },
            )
        } finally {
            session.close()
            TaskRunHold.clear()
            runCatching { server.shutdown() }
        }
    }
}
