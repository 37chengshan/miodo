package dev.pocketagent.model

import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.llm.probe.TestResult
import dev.pocketagent.llm.probe.ToolProbe
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * P1-4 and P1-5: what a "test connection" proves, and to which configuration it applies.
 *
 * The first is a gap in what the test *is*: the page's probe sends an empty `tools` array, so an endpoint can answer
 * perfectly and never emit a call — and every step of a run is a call, so that setup would be shown green and fail on
 * the first task. The second is a race: the version check and the "verified" mark used to be two separate lock
 * acquisitions, so a probe could be measured against one configuration and mark another.
 */
class ConnectionTestVerdictTest {

    private val servers = ArrayList<MockWebServer>()
    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)

    @After
    fun tearDown() { servers.forEach { runCatching { it.shutdown() } } }

    private fun server(): MockWebServer = MockWebServer().also { it.start(); servers += it }
    private fun url(s: MockWebServer) = s.url("/").toString().trimEnd('/')

    private fun probe() = ModelProbe(OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build())

    private fun controller() = ModelSettingsController(
        store = store, probe = probe(), toolProbe = ToolProbe(
            OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build(),
        ),
        clock = { 1_000L }, newId = { "acc" },
    )

    /**
     * An OpenAI-compatible reply as SSE, with or without a tool call.
     *
     * SSE rather than one JSON document because the OpenAI adapter streams, and the probe deliberately sends the shape
     * a plan sends: a server that answered with a plain body would fail the probe on its own streaming choice.
     */
    private fun reply(toolName: String? = null, arguments: String = """{"x":1}"""): MockResponse =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            if (toolName == null) {
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"pong\"}," +
                    "\"finish_reason\":null}]}\n\n" +
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n"
            } else {
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[" +
                    "{\"index\":0,\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"$toolName\"," +
                    "\"arguments\":\"" + arguments.replace("\"", "\\\"") + "\"}}]}," +
                    "\"finish_reason\":null}]}\n\n" +
                    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                    "datan\n"
            },
        )

    /** An account on a fake server whose key is stored. */
    private fun accountOn(s: MockWebServer): ProviderAccount = runBlocking {
        s.enqueue(replyTextOnly())
        val a = controller().addAccount("custom", baseUrl = url(s), key = "sk-test", model = "m").getOrThrow()
        s.takeRequest(10, TimeUnit.SECONDS)
        a
    }

    private fun replyTextOnly() = MockResponse().setResponseCode(200).setBody(
        JSONObject().apply {
            put("data", org.json.JSONArray().put(JSONObject().put("id", "m")))
        }.toString(),
    )

    // ---------------------------------------------------------------- P1-4: the tools leg

    @Test
    fun aModelThatCallsTheProbesToolWorks() = runBlocking {
        val s = server()
        val account = accountOn(s)
        // Leg 1 (connectivity) then leg 2 (the tool request).
        s.enqueue(reply())
        s.enqueue(reply(toolName = "get_time"))

        val result = controller().testTools(account.id, "m")

        assertEquals("works", ProbeVerdict.Works::class, result.verdict?.let { it::class })
        assertTrue("and the plain result still says the endpoint answered", result.ok)
        assertTrue("the model is marked verified", store.read().account(account.id)!!.verifiedModels.contains("m"))
        assertTrue(
            "and the probe's stronger claim is its own field",
            store.read().account(account.id)!!.toolVerifiedModels.contains("m"),
        )
    }

    @Test
    fun aModelThatAnswersInProseIsConnectedButCannotDriveATask() = runBlocking {
        // The defect: this used to light green, because the probe never sent a tool at all.
        val s = server()
        val account = accountOn(s)
        s.enqueue(reply())
        s.enqueue(reply())  // prose, no call

        val result = controller().testTools(account.id, "m")

        val verdict = result.verdict
        assertTrue("connected-but-no-tools: $verdict", verdict is ProbeVerdict.ToolsFailed)
        assertEquals(ToolsFailure.NoToolCall, (verdict as ProbeVerdict.ToolsFailed).detail)
        assertFalse(
            "and nothing is marked verified — a model with no calls fails on the first task",
            store.read().account(account.id)!!.verifiedModels.contains("m"),
        )
        assertFalse(
            "nor may prose claim the tool proof",
            store.read().account(account.id)!!.toolVerifiedModels.contains("m"),
        )
    }

    @Test
    fun aCallForAnotherToolOrWithBrokenArgumentsIsNotAToolCall() = runBlocking {
        val s = server()
        val account = accountOn(s)
        s.enqueue(reply())
        s.enqueue(reply(toolName = "send_email"))

        val wrongName = controller().testTools(account.id, "m")
        assertEquals(ToolsFailure.WrongTool, (wrongName.verdict as ProbeVerdict.ToolsFailed).detail)

        s.enqueue(reply())
        s.enqueue(reply(toolName = "get_time", arguments = "not json"))
        val badArgs = controller().testTools(account.id, "m")
        assertEquals(ToolsFailure.MalformedArguments, (badArgs.verdict as ProbeVerdict.ToolsFailed).detail)
    }

    @Test
    fun aWrongKeyIsStillAWrongKeyAndNotAMissingTool() = runBlocking {
        // The order matters: a single combined probe would report a 401 as "no tool call", which is the wrong sentence
        // for the owner to act on.
        val s = server()
        val account = accountOn(s)
        repeat(4) { s.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"nope"}""")) }

        val result = controller().testTools(account.id, "m")

        assertTrue("fails, not tools: ${result.verdict}", result.verdict is ProbeVerdict.Fails)
        assertEquals(TestResult.BadKey, (result.verdict as ProbeVerdict.Fails).result)
        assertEquals(1, s.requestCount - 1)
    }

    @Test
    fun aPlainConnectivityPressIsNotAToolProof() = runBlocking {
        // "It answers" and "it can drive a task" are two proofs; only the tool probe writes the second. A green
        // mark from prose must not be read as "the first screen step will work" (review R2 P1).
        val s = server()
        val account = accountOn(s)
        s.enqueue(reply())
        runCatching { controller().testConnection(account.id, "m") }

        assertTrue("the endpoint answered", store.read().account(account.id)!!.verifiedModels.contains("m"))
        assertFalse(
            "but no tool call was ever observed",
            store.read().account(account.id)!!.toolVerifiedModels.contains("m"),
        )
    }

    @Test
    fun aKeyChangeClearsTheGreenMarkItWasNotMeasuredWith() = runBlocking {
        // The mark belongs to the pair that was tested. Keeping it after the owner replaced the key would show
        // "verified" for a credential no probe ever used (review P1-5, the store half).
        val s = server()
        val account = accountOn(s)
        s.enqueue(reply())
        s.enqueue(reply(toolName = "get_time"))
        controller().testTools(account.id, "m")
        assertTrue(store.read().account(account.id)!!.verifiedModels.contains("m"))

        s.enqueue(replyTextOnly())
        controller().updateAccount(account.id, key = "sk-replaced")

        assertFalse(
            "the new key has not been proven",
            store.read().account(account.id)!!.verifiedModels.contains("m"),
        )
    }

    // ---------------------------------------------------------------- P1-5: the result's target

    @Test
    fun theResultNamesTheConfigurationItMeasured() = runBlocking {
        val s = server()
        val account = accountOn(s)
        s.enqueue(reply())
        val before = store.version()

        val result = controller().testConnection(account.id, "m")

        assertTrue(result.ok)
        assertEquals("the account", account.id, result.accountId)
        assertEquals("the address", url(s) + "/v1", result.baseUrl)
        assertEquals("the model", "m", result.modelId)
        assertEquals("and the version it applies to", before, result.configVersion)
        assertEquals("and the account epoch the pair was on", account.configEpoch, result.configEpoch)
    }

    @Test
    fun aResultCarriesTheAccountEpochItWasTakenOnAndASaveMovesIt() = runBlocking {
        // Review R2: the page's stale-result check must be the account's own epoch, not the global version (another
        // account's save bumps that without saying anything about this pair).
        val s = server()
        val account = accountOn(s)
        s.enqueue(reply())
        val measured = controller().testConnection(account.id, "m")

        s.enqueue(replyTextOnly())
        controller().updateAccount(account.id, key = "sk-replaced")
        val now = store.read().account(account.id)!!.configEpoch

        assertTrue("the key change moved the account's epoch", now != measured.configEpoch)
        assertTrue("so the old result no longer names the stored pair", measured.configEpoch != now)
    }

    @Test
    fun aResultMeasuredOnAnOldConfigurationDoesNotMarkTheNewOne() = runBlocking {
        // The page can compare `configVersion` with the store and drop a stale result; and the store must not be marked
        // either way.
        val s = server()
        val account = accountOn(s)
        val gate = java.util.concurrent.CountDownLatch(1)
        val arrived = java.util.concurrent.CountDownLatch(1)
        s.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                arrived.countDown()
                gate.await()
                return reply()
            }
        }

        val flight = kotlin.concurrent.thread { runBlocking { controller().testConnection(account.id, "m") } }
        arrived.await(10, TimeUnit.SECONDS)
        // The owner saves a different key while the probe is in flight.
        runBlocking { controller().updateAccount(account.id, key = "sk-replaced") }
        val afterSave = store.version()
        gate.countDown()
        flight.join(15_000)

        assertTrue(
            "a success measured before the save did not mark the new pair",
            !store.read().account(account.id)!!.verifiedModels.contains("m"),
        )
        assertTrue("the save really moved the version", afterSave > 0)
    }

    @Test
    fun theToolsFailureResultCarriesTheAccountEpochAfterAnEdit() = runBlocking {
        // P1-1: testTools' main return used the ModelProbeResult default (0), so an account edited once
        // (configEpoch >= 1) had its verdict filtered out by the page.
        val s = server()
        val account = accountOn(s)
        s.enqueue(replyTextOnly()) // the update's automatic list fetch
        assertNull(controller().updateAccount(account.id, key = "sk-replacement"))
        val edited = store.read().account(account.id)!!
        assertTrue("the edit moved the epoch", edited.configEpoch >= 1)

        repeat(4) { s.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"nope"}""")) }
        val failed = controller().testTools(account.id, "m")
        assertEquals("the result belongs to the stored pair", edited.configEpoch, failed.configEpoch)
        assertEquals(TestResult.BadKey, (failed.verdict as ProbeVerdict.Fails).result)
    }

    @Test
    fun theToolsProseResultCarriesTheAccountEpochAfterAnEdit() = runBlocking {
        val s = server()
        val account = accountOn(s)
        s.enqueue(replyTextOnly()) // the update's automatic list fetch
        assertNull(controller().updateAccount(account.id, key = "sk-replacement"))
        val edited = store.read().account(account.id)!!

        repeat(2) { s.enqueue(reply()) } // connectivity, then a prose tool leg
        val prose = controller().testTools(account.id, "m")
        assertEquals("the prose verdict keeps the edit's epoch", edited.configEpoch, prose.configEpoch)
        assertEquals(ToolsFailure.NoToolCall, (prose.verdict as ProbeVerdict.ToolsFailed).detail)
    }

    @Test
    fun aRefusedSaveKeepsTheAddressAndTheKeyTogether() = runBlocking {
        // A real refused write: the state store applies its in-memory map and reports failure, as commit(false) does.
        // Nothing may be reported as saved, and the old address/key pair must be the one a reader still sees.
        val kv = RefusingPutAllStore()
        val secrets = SecretStore(kv, AesGcmCrypto())
        val failingStore = ProviderSettingsStore(kv, secrets)
        val s = server()
        s.enqueue(replyTextOnly())
        val controller = ModelSettingsController(
            store = failingStore,
            probe = probe(),
            toolProbe = ToolProbe(OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build()),
            clock = { 1_000L }, newId = { "acc-refused" },
        )
        val account = controller.addAccount("custom", baseUrl = url(s), key = "sk-old", model = "m").getOrThrow()
        s.takeRequest(10, TimeUnit.SECONDS)
        val beforeVersion = failingStore.version()

        kv.refusePutAll = true
        val problem = controller.updateAccount(account.id, baseUrl = "https://b.example.com/v1", key = "sk-new")
        kv.refusePutAll = false

        assertEquals("the save says it did not land", ModelSettingsProblem.NotSaved, problem)
        val after = failingStore.read().account(account.id)!!
        assertEquals("the address did not move", account.baseUrl, after.baseUrl)
        assertEquals("and the old key is still the one a request would send", "sk-old", secrets.get(after.keySlot))
        assertEquals("no new version was minted", beforeVersion, failingStore.version())
    }

    /** Delegates every write; [putAll] can apply to memory and still report failure, as SharedPreferences does. */
    private class RefusingPutAllStore(val inner: MemoryKeyValueStore = MemoryKeyValueStore()) : dev.pocketagent.secrets.KeyValueStore by inner {
        @Volatile
        var refusePutAll = false

        override fun putAll(values: Map<String, String>): Boolean {
            inner.putAll(values)
            return !refusePutAll
        }
    }
}
