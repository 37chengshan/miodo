package dev.pocketagent.model

import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.llm.probe.TestResult
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * M2: the model settings controller — accounts, the fetched list, and the roles.
 *
 * Every test here is about a rule someone will otherwise break by simplifying: a failed refresh must not empty the
 * picker, a typed model must survive a refresh, a model a role still uses must survive one too, and a response for
 * an older configuration must not overwrite a newer one.
 */
class ModelSettingsControllerTest {

    private lateinit var server: MockWebServer
    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private var now = 1_000_000L

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun start(dispatcher: Dispatcher? = null) {
        server = MockWebServer()
        if (dispatcher != null) server.dispatcher = dispatcher
        server.start()
    }

    private fun url() = server.url("/").toString().trimEnd('/')

    private fun controller() = ModelSettingsController(
        store = store,
        probe = ModelProbe(
            OkHttpClient.Builder().retryOnConnectionFailure(false).callTimeout(5, TimeUnit.SECONDS).build(),
        ),
        clock = { now },
        newId = { "acc-" + seq.incrementAndGet() },
    )

    private val seq = AtomicInteger()

    /** An OpenAI-compatible model list with two entries, one of which carries a context window. */
    private fun modelList(vararg ids: String) = MockResponse().setResponseCode(200).setBody(
        JSONObject().apply {
            put(
                "data",
                org.json.JSONArray().also { array ->
                    ids.forEach { id ->
                        array.put(
                            JSONObject().apply {
                                put("id", id)
                                put("context_length", 131_072)
                            },
                        )
                    }
                },
            )
        }.toString(),
    )

    // ---------------------------------------------------------------- M2: fetch

    @Test(timeout = 60_000)
    fun addingAnAccountFetchesItsModelsImmediately() = runBlocking {
        start()
        server.enqueue(modelList("deepseek-chat", "deepseek-reasoner"))
        val llm = controller()
        val created = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()

        // "Add a provider, then pick a model" is one gesture: the list is already there.
        assertEquals(2, llm.state.value.account(created.id)?.models?.size)
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), llm.state.value.account(created.id)?.knownModels)
        val recorded = server.takeRequest(10, TimeUnit.SECONDS)
        assertEquals("GET", recorded?.method)
        assertTrue("the probe lists models off /v1/models: ${recorded?.path}", recorded?.path?.endsWith("/models") == true)
        assertTrue("and the account's key is what it sends", recorded?.getHeader("Authorization") == "Bearer sk-test-key")
        assertEquals(1, server.requestCount)
    }

    @Test(timeout = 60_000)
    fun theFetchStateIsAFunctionOfWhatHappenedNotOfAHope() = runBlocking {
        start()
        server.enqueue(modelList("m-one"))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        val fetch = llm.state.value.fetch(account.id)
        assertTrue("the page can say when the list was fetched: $fetch", fetch is ModelFetch.Ok)
        assertEquals(1, (fetch as ModelFetch.Ok).count)
        assertEquals(now, fetch.atMs)
        assertFalse("nothing is in flight after it answered", llm.state.value.busy)
    }

    @Test(timeout = 60_000)
    fun aFailedRefreshKeepsThePreviousList() = runBlocking {
        // "The provider had a bad minute" must not empty the picker under the owner's finger.
        start()
        server.enqueue(modelList("m-one", "m-two"))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        assertEquals(2, llm.state.value.account(account.id)?.models?.size)

        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
        val failed = llm.fetchModels(account.id)

        assertTrue("the failure is reported: $failed", failed is ModelFetch.Failed)
        assertEquals(2, (failed as ModelFetch.Failed).previousCount)
        assertEquals("and the list is still the last good one", 2, llm.state.value.account(account.id)?.models?.size)
        assertEquals("the timestamp did not move", now, llm.state.value.account(account.id)?.fetchedAtMs)
    }

    @Test(timeout = 60_000)
    fun aRefreshedListCarriesTheCapabilityHintsTheProviderSent() = runBlocking {
        start()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                JSONObject().apply {
                    put(
                        "data",
                        org.json.JSONArray().put(
                            JSONObject().apply {
                                put("id", "qwen3-8b")
                                put("context_length", 262_144)
                                put("supported_parameters", org.json.JSONArray().put("tools").put("reasoning"))
                            },
                        ),
                    )
                }.toString(),
            ),
        )
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        val cached = llm.state.value.account(account.id)!!.cached("qwen3-8b")!!
        assertEquals(262_144, cached.contextWindow)
        assertEquals("the list's own word for tools", true, cached.toolCalls)
        assertEquals(listOf("reasoning"), cached.reasoningEfforts)
    }

    @Test(timeout = 60_000)
    fun aTypedModelSurvivesEveryRefresh() = runBlocking {
        // The owner typed it because the list did not have it. Dropping it on refresh breaks their setup.
        start()
        server.enqueue(modelList("m-one"))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        assertNull(llm.addTypedModel(account.id, "my-gateway-route"))

        server.enqueue(modelList("m-one", "m-three"))
        llm.fetchModels(account.id)

        val after = llm.state.value.account(account.id)!!
        assertEquals(listOf("m-one", "m-three", "my-gateway-route"), after.models?.map { it.id })
        assertTrue(after.isTyped("my-gateway-route"))
        assertFalse("and it is not mistaken for a listed model", after.missingFromList("my-gateway-route"))
    }

    @Test(timeout = 60_000)
    fun aModelARoleStillUsesSurvivesAndIsMarkedMissing() = runBlocking {
        // Deleting it would silently break that role, so the entry stays and the page marks it instead.
        start()
        server.enqueue(modelList("m-one", "retiring"))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        assertNull(llm.setMainModel(account.id, "retiring"))

        server.enqueue(modelList("m-one"))
        llm.fetchModels(account.id)

        val after = llm.state.value.account(account.id)!!
        assertTrue("the model the main role uses is still there", after.knownModels.contains("retiring"))
        assertTrue("and marked as no longer offered", after.missingFromList("retiring"))
        assertEquals("the role is untouched", ModelRef(account.id, "retiring"), llm.state.value.roles.main)
    }

    @Test(timeout = 60_000)
    fun dailyRefreshIsPerAccountAndOnlyWhenTheListIsStale() = runBlocking {
        start()
        server.enqueue(modelList("m-one"))
        server.enqueue(modelList("m-two"))
        val llm = controller()
        val first = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        // Two accounts against one server: both were just fetched, so opening the page fetches nothing.
        server.enqueue(modelList("m-one"))
        llm.addAccount("deepseek", name = "b", baseUrl = url(), key = "sk-test-key").getOrThrow()
        val before = server.requestCount

        llm.refreshIfStale()
        assertEquals("nothing is due", before, server.requestCount)

        // A day later, both are due.
        now += ModelSettingsController.DAY_MS + 1
        server.enqueue(modelList("m-one"))
        server.enqueue(modelList("m-one"))
        val fetched = llm.refreshIfStale()
        assertEquals(2, fetched.size)
        assertEquals("both were refetched", before + 2, server.requestCount)
        assertEquals("a busy fetch reports its own state", true, fetched.all { it is ModelFetch.Ok })
        assertNotNullAccount(llm, first.id)
    }

    private fun assertNotNullAccount(llm: ModelSettingsController, id: String) {
        assertTrue("the first account is still configured", llm.state.value.account(id) != null)
    }

    @Test(timeout = 60_000)
    fun anAccountThatTurnedDailyChecksOffIsNeverFetchedByRefreshIfStale() = runBlocking {
        start()
        server.enqueue(modelList("m-one"))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        llm.updateAccount(account.id, autoRefreshDaily = false)
        now += ModelSettingsController.DAY_MS * 3
        val before = server.requestCount

        assertEquals("not due while the switch is off", 0, llm.refreshIfStale().size)
        assertEquals(before, server.requestCount)
        // An explicit pull-to-refresh still is.
        llm.refreshIfStale(ignoreAutoRefresh = true)
        assertEquals("the owner asked", before + 1, server.requestCount)
    }

    @Test(timeout = 60_000)
    fun changingTheAddressOrKeyInvalidatesTheListAndFetchesAgain() = runBlocking {
        start()
        server.enqueue(modelList("from-a"))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()

        // A second server stands in for "a different endpoint".
        val other = MockWebServer().also { it.start() }
        try {
            other.enqueue(modelList("from-b"))
            assertNull(llm.updateAccount(account.id, baseUrl = other.url("/").toString().trimEnd('/'), key = "sk-new"))
            val after = llm.state.value.account(account.id)!!
            assertEquals("the list describes the new endpoint", listOf("from-b"), after.knownModels)
            assertEquals("and the new key is what it sends", "Bearer sk-new", other.takeRequest(10, TimeUnit.SECONDS)?.getHeader("Authorization"))
        } finally {
            other.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun aLocalAccountWithNoKeyIsStillFetched() = runBlocking {
        // M8: insisting on a key here is the defect that made Ollama unusable.
        start()
        server.enqueue(modelList("llama3.1"))
        val llm = controller()
        val created = llm.addAccount("ollama", baseUrl = url(), key = null).getOrThrow()
        val account = llm.state.value.account(created.id)!!
        assertEquals("ollama", account.providerId)
        assertFalse("no key is required", account.needsKey)
        assertEquals(listOf("llama3.1"), account.knownModels)
        assertNull("and nothing was sent as an Authorization header", server.takeRequest(10, TimeUnit.SECONDS)?.getHeader("Authorization"))
    }

    @Test(timeout = 60_000)
    fun aKeyedAccountWithNoKeySaysSoWithoutASingleRequest() = runBlocking {
        start()
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        secrets.remove("llm.profile." + account.id)
        // The add fetched once with the key; drain that, then prove that *without* a key nothing is sent.
        server.takeRequest(10, TimeUnit.SECONDS)
        val before = server.requestCount
        val fetch = llm.fetchModels(account.id)
        assertEquals("bad key is the page's word for it", ProbeFailure.BadKey, (fetch as ModelFetch.Failed).cause)
        assertEquals("and not one request was made", before, server.requestCount)
    }

    @Test(timeout = 60_000)
    fun aCancelledFetchIsNotLeftLoading() = runBlocking {
        // Review P2-1: leaving the page while /models is in flight cancels the fetch. The old catch dropped the
        // flight but never cleared ModelFetch.Loading, so re-entering showed "loading" and disabled refresh forever.
        start()
        server.enqueue(modelList("m-one"))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        server.takeRequest(10, TimeUnit.SECONDS)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val flight = launch(Dispatchers.IO) {
            runCatching { llm.fetchModels(account.id) }
        }
        withTimeout(10_000) {
            while (llm.state.value.fetch(account.id) !is ModelFetch.Loading) delay(10)
        }
        flight.cancelAndJoin()

        assertFalse("a cancelled fetch must not stay Loading", llm.state.value.fetch(account.id) is ModelFetch.Loading)
        assertFalse("so the page is not left busy", llm.state.value.busy)
    }

    @Test(timeout = 60_000)
    fun aFlavorChangeNormalisesWithTheNewProtocolAndDropsTheOldList() = runBlocking {
        // Review P2-2: updateLocked normalised with the OLD flavor and kept the model list when only the flavor moved.
        start()
        server.enqueue(modelList("m-one"))
        val llm = controller()
        val account = llm.addAccount("custom", baseUrl = url(), key = "sk-test-key", model = "m-one").getOrThrow()
        server.takeRequest(10, TimeUnit.SECONDS)
        server.enqueue(MockResponse().setResponseCode(404))

        // An Anthropic base URL must not keep OpenAI's '/v1': its adapter adds /v1/messages itself.
        assertNull(llm.updateAccount(account.id, baseUrl = url() + "/v1", flavor = ApiFlavor.Anthropic, key = "sk-new"))
        val after = llm.state.value.account(account.id)!!
        assertEquals("the new protocol normalised the address", url(), after.baseUrl)
        assertEquals(ApiFlavor.Anthropic, after.flavor)
        assertNull("the old protocol's list describes another endpoint", after.models)
    }

    @Test(timeout = 60_000)
    fun aProbeThatFinishesAfterTheKeyChangedProvesNothingAboutTheNewOne() = runBlocking {
        // The review's P0 item 3: a probe's result belongs to the configuration it was started on.
        val gate = CompletableDeferred<Unit>()
        val arrived = CompletableDeferred<Unit>()
        start(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                when {
                    request.path?.endsWith("/models") == true -> return modelList("m-one")
                    else -> {
                        arrived.complete(Unit)
                        runBlocking { gate.await() }
                        return MockResponse().setResponseCode(200)
                            .setBody("""{"choices":[{"message":{"content":"pong"},"finish_reason":"stop"}]}""")
                    }
                }
            }
        })
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        server.takeRequest(10, TimeUnit.SECONDS)

        val flight = kotlin.concurrent.thread { runBlocking { llm.testConnection(account.id, "m-one") } }
        withTimeout(5_000) { arrived.await() }
        // The owner replaces the key while the probe is in flight: the answer describes the old credential.
        llm.updateAccount(account.id, key = "sk-replaced")
        gate.complete(Unit)
        flight.join(10_000)

        assertFalse(
            "a success measured on the old key did not mark the new one verified",
            llm.state.value.account(account.id)!!.verifiedModels.contains("m-one"),
        )
    }

    // ---------------------------------------------------------------- races

    @Test(timeout = 60_000)
    fun anAnswerForAnOlderConfigurationCannotOverwriteANewerOne() = runBlocking {
        // The review's P0 item 4: an old address's response must not land on the new state. The server holds the
        // answer until the account is already gone, which is the exact interleaving a slow provider produces.
        val gate = CompletableDeferred<Unit>()
        val arrived = CompletableDeferred<Unit>()
        start(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.complete(Unit)
                runBlocking { gate.await() }
                return modelList("stale-model")
            }
        })
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        // The add already fetched once; drain that request so the next one is the held one.
        server.takeRequest(5, TimeUnit.SECONDS)

        val flight = kotlin.concurrent.thread { runBlocking { llm.fetchModels(account.id) } }
        withTimeout(5_000) { arrived.await() }
        assertTrue(llm.removeAccount(account.id))
        gate.complete(Unit)
        flight.join(10_000)

        assertNull("the deleted account did not come back with a stale list", llm.state.value.account(account.id))
        assertNull("and nothing was written under its id", store.read().account(account.id))
    }

    // ---------------------------------------------------------------- roles

    @Test(timeout = 60_000)
    fun threeRolesCanBeSetAndReadBackWithTheirOwnAddresses() = runBlocking {
        val state = ModelSettingsState(
            accounts = listOf(
                ProviderAccount("a", "deepseek", "A", ApiFlavor.OpenAi, "https://a.example", models = listOf(CachedModel("m-a")), typedModels = setOf("m-a")),
                ProviderAccount("b", "deepseek", "B", ApiFlavor.OpenAi, "https://b.example", models = listOf(CachedModel("m-b")), typedModels = setOf("m-b")),
                ProviderAccount("c", "deepseek", "C", ApiFlavor.OpenAi, "https://c.example", models = listOf(CachedModel("m-c")), typedModels = setOf("m-c")),
            ),
        ).also { store.write(it) }
        assertTrue(state.accounts.size == 3)
        listOf("a", "b", "c").forEach { secrets.put("llm.profile.$it", "sk-$it") }
        val llm = controller()

        assertNull(llm.setMainModel("a", "m-a"))
        assertNull(llm.setVisionRole(RoleChoice.Model(ModelRef("b", "m-b"))))
        assertNull(llm.setFallback(0, ModelRef("c", "m-c")))

        val snapshot = ModelRunSnapshotFactory.resolve(llm.state.value.let { ModelSettingsState(it.accounts, it.roles) }, store.version(), secrets)
        assertEquals("a:m-a", (snapshot.main as RoleBinding.Ready).let { "${it.accountId}:${it.modelId}" })
        assertEquals("b:m-b", (snapshot.vision as RoleBinding.Ready).let { "${it.accountId}:${it.modelId}" })
        assertEquals("c:m-c", snapshot.fallbacks.single().let { "${it.accountId}:${it.modelId}" })
    }

    @Test(timeout = 60_000)
    fun aFallbackChainHoldsTwoModelsAndNeverMain() = runBlocking {
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount("a", "deepseek", "A", ApiFlavor.OpenAi, "https://a.example"),
                    ProviderAccount("b", "deepseek", "B", ApiFlavor.OpenAi, "https://b.example"),
                    ProviderAccount("c", "deepseek", "C", ApiFlavor.OpenAi, "https://c.example"),
                ),
            ),
        )
        val llm = controller()
        llm.setMainModel("a", "m")
        assertNull(llm.setFallback(0, ModelRef("b", "m")))
        assertNull(llm.setFallback(1, ModelRef("c", "m")))
        // Main can never be its own fallback: that would re-try the provider that just failed.
        assertNull(llm.setFallback(0, ModelRef("a", "m")))
        assertEquals(listOf(ModelRef("b", "m"), ModelRef("c", "m")), llm.state.value.roles.mainFallbacks)
        // A third slot does not exist.
        assertEquals(ModelSettingsProblem.NotSaved, llm.setFallback(2, ModelRef("a", "m")))
    }

    @Test(timeout = 60_000)
    fun deletingAnAccountTakesItsRolesBackToTheirDefaults() = runBlocking {
        start()
        server.enqueue(modelList("m-a"))
        server.enqueue(modelList("m-b"))
        val llm = controller()
        val a = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        val b = llm.addAccount("deepseek", name = "b", baseUrl = url(), key = "sk-test-key").getOrThrow()
        llm.setMainModel(a.id, "m-a")
        llm.setVisionRole(RoleChoice.SameAsMain)
        llm.setFallback(0, ModelRef(b.id, "m-b"))

        secrets.put("llm.profile." + b.id, "sk-b")
        assertTrue(llm.removeAccount(b.id))

        val roles = llm.state.value.roles
        assertEquals("main was not the deleted account", ModelRef(a.id, "m-a"), roles.main)
        assertEquals("the chain dropped it", emptyList<ModelRef>(), roles.mainFallbacks)
        assertNull("and its key went with it", secrets.get("llm.profile." + b.id))
    }

    @Test(timeout = 60_000)
    fun aDeletionSaysWhichRolesItTookDown() = runBlocking {
        // P0 item 6: the owner is about to discover a run with no model, so what the deletion changed is reported
        // rather than inferred from a page that quietly stopped showing a model.
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount("a", "deepseek", "A", ApiFlavor.OpenAi, "https://a.example"),
                    ProviderAccount("b", "deepseek", "B", ApiFlavor.OpenAi, "https://b.example"),
                ),
            ),
        )
        val llm = controller()
        llm.setMainModel("a", "m-a")
        llm.setVisionRole(RoleChoice.Model(ModelRef("a", "m-a")))
        llm.setFallback(0, ModelRef("b", "m-b"))

        val removed = llm.removeAccountReporting("a")
        assertTrue(removed.removed)
        assertTrue("main pointed at it", removed.mainCleared)
        assertEquals("and so did the vision role", RoleChoice.Model(ModelRef("a", "m-a")), removed.visionChange)
        assertEquals("no fallback slot referenced it", 0, removed.fallbacksFreed)

        val again = llm.removeAccountReporting("a")
        assertFalse("deleting twice is not an error, and changes nothing", again.removed)
        assertFalse(again.mainCleared)

        val fallbackGone = llm.removeAccountReporting("b")
        assertTrue(fallbackGone.removed)
        assertEquals("the fallback slot was freed", 1, fallbackGone.fallbacksFreed)
        assertFalse("main was on another account", fallbackGone.mainCleared)
    }

    @Test(timeout = 60_000)
    fun deletingTheMainAccountLeavesNoRolePointingAtIt() = runBlocking {
        start()
        server.enqueue(modelList("m-a"))
        val llm = controller()
        val a = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        llm.setMainModel(a.id, "m-a")
        llm.setVisionRole(RoleChoice.SameAsMain)

        assertTrue(llm.removeAccount(a.id))
        assertTrue("main is not set", llm.state.value.roles.main == null)
        assertEquals("and the vision role did not keep following it", RoleChoice.Off, llm.state.value.roles.vision)
    }

    // ---------------------------------------------------------------- key hints

    @Test(timeout = 60_000)
    fun aPastedKeySuggestsItsProviderWithoutChangingAnything() = runBlocking {
        val llm = controller()
        val hint = llm.suggestProvider("sk-ant-api03-abcdefghijklmnop")!!
        assertEquals("anthropic", hint.providerId)
        assertTrue(hint.confident)
        assertEquals("https://api.anthropic.com", hint.baseUrl)
        assertNull("nothing was written by suggesting", llm.state.value.account("anthropic"))
    }

    // ---------------------------------------------------------------- probe

    @Test(timeout = 60_000)
    fun aProbeRecordsTheModelThatAnswered() = runBlocking {
        start()
        server.enqueue(modelList("m-one"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"pong"},"finish_reason":"stop"}]}"""))
        val llm = controller()
        val account = llm.addAccount("deepseek", baseUrl = url(), key = "sk-test-key").getOrThrow()
        val result = llm.testConnection(account.id, "m-one")
        assertTrue("expected Ok, got $result", result.ok)
        assertEquals("the probe names the account it measured", account.id, result.accountId)
        assertEquals("and the model", "m-one", result.modelId)
        assertEquals(
            "and the address a request would go to, so a reader can check it against the run",
            url() + "/v1",
            result.baseUrl,
        )
        assertTrue("the probe's answer is recorded", llm.state.value.account(account.id)!!.verifiedModels.contains("m-one"))
    }
}
