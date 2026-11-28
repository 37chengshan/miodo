package dev.pocketagent.agent

import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.agent.usage.UsageWho
import dev.pocketagent.llm.http.REDACTED
import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettingsController
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ModelSettingsUiState
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Closeout review, privacy item 1: a **successful** model list is remote content too.
 *
 * The error path has always redacted the credential before showing or storing provider text. The success path did
 * not: a gateway that reflects the `Authorization` header into a model id, a display name or a capability word would
 * have it written into the unencrypted provider state, rendered by the settings page, and — once that model is chosen
 * — booked into the usage file. This test makes the fake provider do exactly that echo, with the fake key as both the
 * model id and the display name, and asserts by boolean only that the marker never leaves the encrypted slot.
 *
 * The model id is redacted as well as the display text. A remote model whose name *is* our credential cannot be
 * called safely, and keeping it would move the key out of [SecretStore]; the wire request and the usage row then
 * name the visible `***` marker, which is what the last assertions show.
 */
class SuccessFieldEchoTest {

    private val servers = ArrayList<MockWebServer>()
    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)

    /** The fake credential. Never printed; it is also the string the fake provider echoes back. */
    private val marker = "sk-echo-7f3a9c2e1b44"

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.shutdown() } }
    }

    private fun server(): MockWebServer = MockWebServer().also { it.start(); servers += it }

    private fun url(server: MockWebServer) = server.url("/").toString().trimEnd('/')

    private fun probe() = ModelProbe(
        OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build(),
    )

    /** A successful list whose only entry is our credential in every free-text field. */
    private fun echoingList(): MockResponse = MockResponse().setResponseCode(200).setBody(
        JSONObject().apply {
            put(
                "data",
                JSONArray().put(
                    JSONObject().apply {
                        put("id", marker)
                        put("displayName", marker)
                        put("context_length", 4_096)
                        put("capabilities", JSONArray().put(marker))
                    },
                ),
            )
        }.toString(),
    )

    /** One usable plan, so the planner call reaches the fake origin and is booked. */
    private fun planReply(): MockResponse = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":" +
                "\"{\\\"title\\\":\\\"t\\\",\\\"app\\\":\\\"a\\\",\\\"pkg\\\":\\\"p\\\"}\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":1}}\n\n" +
                "data: [DONE]\n\n",
        )

    /** Every string a person could see in the page state, checked for the marker without printing any of them. */
    private fun uiHolds(state: ModelSettingsUiState, needle: String): Boolean {
        fun CachedModel.holds(): Boolean =
            id.contains(needle) || displayName.contains(needle) ||
                capabilities.any { it.contains(needle) } ||
                reasoningEfforts.orEmpty().any { it.contains(needle) } ||
                thinkingTypes.orEmpty().any { it.contains(needle) }

        return state.accounts.any { account ->
            account.name.contains(needle) || account.baseUrl.contains(needle) ||
                account.models.orEmpty().any { it.holds() } ||
                account.typedModels.any { it.contains(needle) } ||
                account.verifiedModels.any { it.contains(needle) } ||
                account.staleModels.any { it.contains(needle) } ||
                account.sessionHeader.orEmpty().contains(needle)
        } ||
            state.roles.main?.modelId?.contains(needle) == true ||
            state.mainName.orEmpty().contains(needle) ||
            state.keyPresent.keys.any { it.contains(needle) }
    }

    @Test
    fun anEchoedCredentialNeverReachesThePersistedStateOrThePage() = runBlocking {
        val s = server()
        s.enqueue(echoingList())
        val controller = ModelSettingsController(store = store, probe = probe(), newId = { "acc" })
        val account = controller.addAccount("custom", baseUrl = url(s), key = marker).getOrThrow()
        s.takeRequest(10, TimeUnit.SECONDS)

        val persisted = store.read().accounts.single()
        val model = persisted.models!!.single()
        assertTrue("the model id is the visible marker, not the credential", model.id == REDACTED)
        assertTrue("so is its display name", model.displayName == REDACTED)
        assertTrue("and a capability word the provider supplied", model.capabilities.all { it == REDACTED })

        // The provider state is plain text; the credential must not be in it. (The encrypted slot is excluded by
        // checking the state key itself, not the whole prefs map.)
        val stateText = kv.values["provider_settings_v1"].orEmpty()
        assertFalse("the persisted provider state holds no echo", stateText.contains(marker))

        assertFalse("the page state holds no echo", uiHolds(controller.state.value, marker))
        assertTrue("the credential itself is untouched in its encrypted slot", secrets.get(account.keySlot) == marker)
    }

    @Test
    fun anEchoedCredentialNeverReachesTheWireModelOrTheUsageBook() = runBlocking {
        val s = server()
        s.enqueue(echoingList())
        val controller = ModelSettingsController(store = store, probe = probe(), newId = { "acc" })
        val account = controller.addAccount("custom", baseUrl = url(s), key = marker).getOrThrow()
        s.takeRequest(10, TimeUnit.SECONDS)

        // The owner picks the model the list showed (the redacted name) and sends one message.
        assertNull(
            "the redacted model is selectable",
            controller.setMainModel(account.id, REDACTED),
        )
        s.enqueue(planReply())
        val usageFile = File.createTempFile("echo-usage", ".json").also { it.deleteOnExit() }
        val book = UsageBook(file = usageFile, flushDelayMs = 3_600_000L)
        val planner = LlmPlanner(
            config = ModelConfigStore(MemoryKeyValueStore()),
            secrets = secrets,
            store = { store },
            legacyOf = { null },
            usage = { who, usage -> book.record(who, usage) },
            usageSource = {
                UsageWho(
                    runId = "run-echo",
                    accountId = account.id,
                    providerId = account.providerId,
                    model = REDACTED,
                    role = "main",
                )
            },
        )
        runCatching { planner.plan("hi", PlanContext(language = "zh")) }

        val chat = s.takeRequest(10, TimeUnit.SECONDS)
        assertTrue("the planner sent its one call", chat != null)
        val body = chat!!.body.readUtf8()
        assertTrue(
            "the wire asked for the redacted model, not the echoed credential",
            JSONObject(body).optString("model") == REDACTED,
        )
        assertFalse("and the credential never entered the request body", body.contains(marker))

        val entries = book.all()
        assertTrue("the call was booked", entries.isNotEmpty())
        assertTrue("every row names the redacted model", entries.all { it.who.model == REDACTED })
        assertFalse("no row carries the echo", entries.any { it.who.model.contains(marker) })

        book.flush()
        val onDisk = usageFile.readText()
        assertFalse("the persisted book holds no echo", onDisk.contains(marker))
        assertTrue("it holds the redacted model instead", onDisk.contains(REDACTED))

        val stateAfter = store.read()
        assertTrue("the selected role points at the redacted name", stateAfter.roles.main?.modelId == REDACTED)
        assertFalse("and the state still has no echo", stateAfter.encodeForTest().contains(marker))
    }
}

/** The persisted document as the store would write it, for a boolean "does not contain" check. */
private fun ModelSettingsState.encodeForTest(): String = JSONObject().apply {
    put("accounts", JSONArray().also { array -> accounts.forEach { array.put(it.encode()) } })
    put("roles", roles.encode())
}.toString()
