package dev.pocketagent.agent

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.queue.FollowUpQueue
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelConfigStore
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
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Gemini P1-3: the chat attachment gate read the legacy single-provider configuration, so a multi-provider main that
 * declared vision had its images stripped, while a legacy form that claimed vision let images through to a text-only
 * new main. The gate must read the same snapshot the send plans with.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AttachmentVisionTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun planner(captured: AtomicReference<List<OutgoingAttachment>>, seen: CountDownLatch) = object : Planner {
        override fun plan(userText: String, context: PlanContext): AgentPlan {
            captured.set(context.attachments)
            seen.countDown()
            return AgentPlan("t", "a", "dev.pocketagent.m0target", "", "", emptyList(), reply = "ok")
        }
    }

    /** The session with nothing but the planner and the given snapshots; a reply ends the send before any engine. */
    private fun session(
        snapshotFactory: () -> ModelSnapshots,
        planner: Planner,
    ) = EngineSession(
        context = context,
            foregroundStart = { AgentRunService.ForegroundAwait.Ready },
        planner = planner,
        clock = { 1_000L },
        texts = FixedTexts,
        runModePreference = { RunMode.Foreground },
        engineProbe = { null },
        memory = null,
        queue = FollowUpQueue(),
        snapshotsFactory = { snapshotFactory() },
        apps = { _ -> InstalledApps.Result.Refused(LaunchTarget.Refusal.NOT_INSTALLED) },
    )

    private fun await(seen: CountDownLatch) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (seen.await(10, TimeUnit.MILLISECONDS)) return
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the planner was asked", seen.await(10, TimeUnit.MILLISECONDS))
    }

    private fun image() = OutgoingAttachment("shot.png", "image/png", byteArrayOf(1, 2, 3))

    @Test
    fun aVisionCapableMultiProviderMainReceivesTheImageWithNoLegacyConfig() {
        context.getSharedPreferences(ModelConfigStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        val kv = MemoryKeyValueStore()
        val secrets = SecretStore(kv, AesGcmCrypto())
        val store = ProviderSettingsStore(kv, secrets)
        val account = ProviderAccount(
            id = "main", providerId = Providers.CUSTOM, name = "main",
            flavor = ApiFlavor.OpenAi, baseUrl = "https://main.example", visionDeclared = true,
        )
        store.write(ModelSettingsState(accounts = listOf(account), roles = RoleChoices(main = ModelRef("main", "m"))))
        secrets.put(ProviderCatalog.keySlot("main"), "sk-test")

        val captured = AtomicReference<List<OutgoingAttachment>>(emptyList())
        val seen = CountDownLatch(1)
        session({ ModelSnapshots(store, secrets) }, planner(captured, seen))
            .send("what is this", RunOptions(attachments = listOf(image())))
        await(seen)

        assertEquals("the new main's own declaration wins", 1, captured.get().count { it.isImage })
    }

    @Test
    fun aPresetGeminiPlannerRequestCarriesTheImage() {
        val server = MockWebServer().also { it.start() }
        try {
            val kv = MemoryKeyValueStore()
            val secrets = SecretStore(kv, AesGcmCrypto())
            val store = ProviderSettingsStore(kv, secrets)
            val account = ProviderAccount(
                id = "gemini", providerId = Providers.GEMINI, name = "Gemini",
                flavor = ApiFlavor.Gemini, baseUrl = server.url("/tenant-a").toString().trimEnd('/'),
            )
            store.write(ModelSettingsState(accounts = listOf(account), roles = RoleChoices(main = ModelRef("gemini", "gemini-2.5-flash"))))
            secrets.put(ProviderCatalog.keySlot("gemini"), "sk-test")
            val snapshots = ModelSnapshots(store, secrets)
            val planner = LlmPlanner(
                config = ModelConfigStore(kv),
                secrets = secrets,
                snapshotsDelegate = { snapshots },
                store = { store },
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"candidates":[{"content":{"role":"model","parts":[{"text":"not a plan"}]},"finishReason":"STOP"}]}""",
                ),
            )

            runCatching { planner.plan("look", PlanContext(attachments = listOf(image()))) }
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("the request keeps the tenant prefix", "/tenant-a/v1beta/models/gemini-2.5-flash:generateContent", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertTrue(
                "the first Gemini request carries the image bytes",
                body.toString().contains("\"inline_data\""),
            )
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun aPresetWithoutADeclarationFallsBackToTheCatalogVision() {
        // R6 P1-3: official Gemini/OpenAI presets leave visionDeclared null. Reading the raw declaration treated
        // "not declared" as "cannot see images" and stripped the attachment before any request.
        val kv = MemoryKeyValueStore()
        val secrets = SecretStore(kv, AesGcmCrypto())
        val store = ProviderSettingsStore(kv, secrets)
        val account = ProviderAccount(
            id = "gemini", providerId = Providers.GEMINI, name = "Google Gemini",
            flavor = ApiFlavor.Gemini, baseUrl = "https://generativelanguage.googleapis.com", visionDeclared = null,
        )
        store.write(ModelSettingsState(accounts = listOf(account), roles = RoleChoices(main = ModelRef("gemini", "gemini-2.5-flash"))))
        secrets.put(ProviderCatalog.keySlot("gemini"), "sk-test")

        val snapshots = ModelSnapshots(store, secrets)
        val main = snapshots.snapshot().main as dev.pocketagent.model.RoleBinding.Ready
        assertTrue("the preset resolves its catalogue vision", main.vision == true)

        val captured = AtomicReference<List<OutgoingAttachment>>(emptyList())
        val seen = CountDownLatch(1)
        session({ snapshots }, planner(captured, seen))
            .send("what is this", RunOptions(attachments = listOf(image())))
        await(seen)

        assertEquals("the first planner request carries the image", 1, captured.get().count { it.isImage })
    }

    @Test
    fun aLegacyVisionClaimCannotSendAnImageToATextOnlyMain() {
        // The old form says OpenAI (vision-capable in the catalogue); the new main is a custom text-only account.
        ModelConfigStore(PrefsKeyValueStore(context.getSharedPreferences(ModelConfigStore.PREFS, Context.MODE_PRIVATE)))
            .save("openai", "https://legacy.example", "gpt-4o-mini")
        val kv = MemoryKeyValueStore()
        val secrets = SecretStore(kv, AesGcmCrypto())
        val store = ProviderSettingsStore(kv, secrets)
        val account = ProviderAccount(
            id = "main", providerId = Providers.CUSTOM, name = "main",
            flavor = ApiFlavor.OpenAi, baseUrl = "https://main.example", visionDeclared = false,
        )
        store.write(ModelSettingsState(accounts = listOf(account), roles = RoleChoices(main = ModelRef("main", "m"))))
        secrets.put(ProviderCatalog.keySlot("main"), "sk-test")

        val captured = AtomicReference<List<OutgoingAttachment>>(emptyList())
        val seen = CountDownLatch(1)
        session({ ModelSnapshots(store, secrets) }, planner(captured, seen))
            .send("what is this", RunOptions(attachments = listOf(image())))
        await(seen)

        assertEquals("the text-only main must not be shown the image", 0, captured.get().count { it.isImage })
    }
}
