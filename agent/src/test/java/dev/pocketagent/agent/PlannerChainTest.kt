package dev.pocketagent.agent

import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.agent.usage.UsageWho
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * P1-1 of the closeout review: the derived chain the old planner walks.
 *
 * Three things were wrong at once, and each one is its own host-level claim because each has its own capture:
 *
 *  - **client reuse was decided by a legacy provider string** (`current.id == config.read().provider`). A derived id is
 *    `accountId:modelId` and never equals a provider id, so the main client was *always* rebuilt for a derived entry —
 *    and, worse, an entry whose key could not be read fell back to `firstClient`, sending the **fallback model name to
 *    the main origin**.
 *  - **the independent vision service joined the text chain**, so a main 429 tried the vision account next.
 *  - **every derived entry read the Fallback level**, including entry one, so a normal run dropped the main level.
 *
 * The test is three fake origins with their own capturers: hosts, models and the native reasoning field each request
 * carried are asserted, and nothing here needs a real key.
 */
class PlannerChainTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val reasoning = ReasoningStore(kv)

    private fun origin(): MockWebServer = MockWebServer().also { it.start() }

    /**
     * Every request gets a 429.
     *
     * The transport retries 429 twice **inside one logical attempt** (three HTTP requests) before the planner sees the
     * failure. A queue with one 429 and then an SSE would therefore let the retry succeed on main, and the failover
     * being tested would never happen.
     */
    private fun MockWebServer.alwaysRateLimited() {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
        }
    }

    /** One account pointing at [server], with a readable key unless [key] is false. */
    private fun account(server: MockWebServer, id: String, readable: Boolean = true, vision: Boolean? = null) {
        val url = server.url("/").toString().trimEnd('/')
        store.write(
            store.read().let { state ->
                state.copy(
                    accounts = state.accounts + ProviderAccount(
                        id = id,
                        providerId = Providers.CUSTOM,
                        name = id,
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = url,
                        visionDeclared = vision,
                    ),
                )
            },
        )
        if (readable) secrets.put(ProviderCatalog.keySlot(id), "sk-$id")
    }

    private fun roles(main: String, vision: dev.pocketagent.model.RoleChoice = dev.pocketagent.model.RoleChoice.Off) {
        store.setMain(main.substringBefore(':'), main.substringAfter(':'))
        store.setVision(vision)
    }

    /** One SSE body a fake origin answers with; [input] distinguishes which origin answered in the book. */
    private fun sse(input: Int, text: String = "{\"title\":\"t\",\"app\":\"a\",\"pkg\":\"p\"}") = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            // `JSONObject.quote` is the escaping: the content is itself a JSON plan, and interpolating its quotes raw
            // made the SSE frame invalid — the transport then reported Malformed and plan() asked a second time.
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":" +
                JSONObject.quote(text) + "},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":$input,\"completion_tokens\":1}}\n\n" +
                "data: [DONE]\n\n",
        )

    private fun planner(
        book: UsageBook = UsageBook(file = java.io.File.createTempFile("chain", ".json")),
        /** True when the snapshot carries the levels, as production's does; false leaves the old store read to fill them. */
        levelsInSnapshot: Boolean = true,
        /** Counts / wraps client construction, to observe whether the main entry was rebuilt or reused. */
        create: ((ModelSettings, PlannerCredential) -> ChatClient)? = null,
    ) = LlmPlanner(
        config = dev.pocketagent.model.ModelConfigStore(kv),
        secrets = secrets,
        snapshotsDelegate = {
            dev.pocketagent.model.ModelSnapshots(
                store = store,
                secrets = secrets,
                reasoningLevelOf = if (levelsInSnapshot) reasoning::level else { _, _ -> null },
            )
        },
        store = { store },
        reasoning = reasoning,
        usage = { who, usage -> book.record(who, usage) },
        usageSource = { UsageWho() },
        createClient = create ?: { settings, key -> dev.pocketagent.llm.ProviderClients.create(settings, key) },
    )

    @Test
    fun malformedPlanDoesNotVerifyTheModelAndRateLimitedRepairUsesTheBackup() {
        MockWebServer().use { main ->
            MockWebServer().use { backup ->
                account(main, "acc-main")
                account(backup, "acc-backup")
                roles("acc-main:m-main")
                store.setFallback(0, ModelRef("acc-backup", "m-backup"))
                val requests = mutableListOf<String>()
                var mainCalls = 0
                val plan = planner(create = { settings, _ ->
                    object : ChatClient {
                        override fun start(request: dev.pocketagent.llm.ChatRequest): dev.pocketagent.llm.PendingTurn {
                            requests += request.model
                            return object : dev.pocketagent.llm.PendingTurn {
                                override fun await(): dev.pocketagent.llm.Turn {
                                    val text = if (settings.model == "m-main") {
                                        if (++mainCalls == 2) {
                                            assertTrue(store.read().accounts.first { it.id == "acc-main" }.verifiedModels.isEmpty())
                                            throw dev.pocketagent.llm.LlmError.Http(429, "", 1)
                                        }
                                        "{\"broken\":"
                                    } else """{"reply":"Recovered"}"""
                                    return dev.pocketagent.llm.Turn(text, null, emptyList(), dev.pocketagent.llm.StopReason.EndTurn, null, 1)
                                }
                                override fun cancel() = Unit
                            }
                        }
                    }
                }).plan("hi", PlanContext())
                assertEquals("Recovered", plan.reply)
                assertEquals(listOf("m-main", "m-main", "m-backup"), requests)
                assertTrue("m-backup" in store.read().accounts.first { it.id == "acc-backup" }.verifiedModels)
            }
        }
    }

    @Test
    fun exhaustedRepairFailoverSurfacesUnderlyingRateLimitInsteadOfPlannerUnavailable() {
        MockWebServer().use { main ->
            account(main, "acc-main")
            roles("acc-main:m-main")
            var calls = 0
            val err = runCatching {
                planner(create = { _, _ ->
                    object : ChatClient {
                        override fun start(request: dev.pocketagent.llm.ChatRequest): dev.pocketagent.llm.PendingTurn =
                            object : dev.pocketagent.llm.PendingTurn {
                                override fun await(): dev.pocketagent.llm.Turn {
                                    if (++calls == 2) {
                                        throw dev.pocketagent.llm.LlmError.Http(429, "rate_limit", 1)
                                    }
                                    return dev.pocketagent.llm.Turn(
                                        "{\"broken\":",
                                        null,
                                        emptyList(),
                                        dev.pocketagent.llm.StopReason.EndTurn,
                                        null,
                                        1,
                                    )
                                }
                                override fun cancel() = Unit
                            }
                    }
                }).plan("hi", PlanContext())
            }.exceptionOrNull()
            assertTrue("expected LlmError.Http(429) rather than PlannerUnavailable, got $err", err is dev.pocketagent.llm.LlmError.Http)
            assertEquals(429, (err as dev.pocketagent.llm.LlmError.Http).code)
            assertTrue(store.read().accounts.first { it.id == "acc-main" }.verifiedModels.isEmpty())
        }
    }

    @Test
    fun theMainRequestCarriesTheMainLevelAndTheMainOrigin() {
        // Entry one is the main account; its own chip has to be the one on the wire. Before the fix every derived entry
        // read the Fallback level, so a normal run silently dropped the main level.
        MockWebServer().use { main ->
            account(main, "acc-main")
            roles("acc-main:m-main")
            reasoning.setLevel(ModelRef("acc-main", "m-main"), ReasoningRole.Main, "high")
            reasoning.setLevel(ModelRef("acc-main", "m-main"), ReasoningRole.Fallback, "low")
            main.enqueue(sse(input = 11))

            runCatching { planner().plan("hi", PlanContext()) }
            val body = JSONObject(main.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("the main origin answered the first request", "m-main", body.getString("model"))
            assertEquals("and it carried the main role's chip", "high", body.getString("reasoning_effort"))
        }
    }

    @Test
    fun aMainFourTwoNineMovesToTheFallbackAndNotToTheVisionService() {
        val main = origin()
        val vision = origin()
        val backup = origin()
        try {
            account(main, "acc-main")
            account(vision, "acc-vision")
            account(backup, "acc-backup")
            // The vision service is an *independent* model: it answers pictures, and joining it to the text chain made a
            // main 429 spend a request on it (and, worse, marked it verified for text).
            roles(
                main = "acc-main:m-main",
                vision = dev.pocketagent.model.RoleChoice.Model(ModelRef("acc-vision", "m-vision")),
            )
            store.setFallback(0, ModelRef("acc-backup", "m-backup"))
            reasoning.setLevel(ModelRef("acc-main", "m-main"), ReasoningRole.Main, "high")
            reasoning.setLevel(ModelRef("acc-backup", "m-backup"), ReasoningRole.Fallback, "max")

            // The transport retries a 429 twice inside one logical attempt; a single queued 429 would let the retry
            // consume the backup's SSE on the main origin and never fail over.
            main.alwaysRateLimited()
            backup.enqueue(sse(input = 22))
            vision.enqueue(sse(input = 99))

            runCatching { planner().plan("hi", PlanContext()) }
            val fallbackBody = JSONObject(backup.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("the fallback's own model", "m-backup", fallbackBody.getString("model"))
            assertEquals("and the fallback's own chip", "max", fallbackBody.getString("reasoning_effort"))
            assertEquals("the vision service was never asked for text", 0, vision.requestCount)
        } finally {
            for (server in listOf(main, vision, backup)) runCatching { server.shutdown() }
        }
    }

    @Test
    fun aFallbackWithoutAKeyNeverSendsItsModelToTheMainOrigin() {
        // The third defect, and the worst one: `clientFor` returned null when the account's slot was empty, the loop
        // fell back to `firstClient`, and `withModel` then rewrote the request to the *fallback's* model name — so the
        // main origin (and the main account's key) was asked for a model it does not serve. A click through the page
        // could therefore bill the wrong vendor; here it is one captured request.
        MockWebServer().use { main ->
            account(main, "acc-main")
            // A fallback account with no credential at all.
            store.write(
                store.read().let { state ->
                    state.copy(
                        accounts = state.accounts + ProviderAccount(
                            id = "acc-keyless",
                            providerId = Providers.CUSTOM,
                            name = "keyless",
                            flavor = ApiFlavor.OpenAi,
                            baseUrl = main.url("/").toString().trimEnd('/'),
                        ),
                    )
                },
            )
            roles("acc-main:m-main")
            store.setFallback(0, ModelRef("acc-keyless", "m-backup"))
            // Main's one logical attempt is three HTTP requests (two transport retries); the keyless fallback must be
            // skipped without ever sending its model name — to main or anywhere else.
            main.alwaysRateLimited()

            runCatching { planner().plan("hi", PlanContext()) }
            val requests = (0 until main.requestCount).map {
                main.takeRequest(5, TimeUnit.SECONDS)!!
            }
            assertTrue("main was attempted", requests.isNotEmpty())
            val models = requests.map { JSONObject(it.body.readUtf8()).getString("model") }
            assertTrue(
                "every request stayed main's own model: $models",
                models.all { it == "m-main" },
            )
            assertTrue(
                "and every one carried main's own key",
                requests.all { it.getHeader("Authorization") == "Bearer sk-acc-main" },
            )
        }
    }

    @Test
    fun theMainEntryReusesTheOneClientTheSnapshotBuilt() {
        // The old predicate compared a derived `account:model` id with a provider string, which can never be equal: a
        // normal run built entry one a second time, from a fresh store read. Counting constructions pins the reuse —
        // a request capture cannot, because both clients would send the same bytes.
        var built = 0
        MockWebServer().use { main ->
            account(main, "acc-reuse")
            roles("acc-reuse:m-reuse")
            reasoning.setLevel(ModelRef("acc-reuse", "m-reuse"), ReasoningRole.Main, "high")
            main.enqueue(sse(input = 12))

            runCatching {
                planner(
                    levelsInSnapshot = true,
                    create = { settings, key ->
                        built++
                        dev.pocketagent.llm.ProviderClients.create(settings, key)
                    },
                ).plan("hi", PlanContext())
            }

            assertEquals("plan()'s own snapshot pair is the one client: no derived entry rebuilt it", 1, built)
        }
    }

    @Test
    fun aNewMessageStartsAtMainAgainAfterAFallbackWorked() {
        // Gemini P1-2: preferredBinding was set on a fallback success and never reset. One 429 on main made every
        // later message start on the fallback, and when the fallback failed there was no retry of index 0.
        val main = origin()
        val backup = origin()
        try {
            account(main, "acc-main")
            account(backup, "acc-backup")
            roles("acc-main:m-main")
            store.setFallback(0, ModelRef("acc-backup", "m-backup"))
            val plan = """{"title":"t","app":"a","pkg":"p","to":"","body":"","steps":["open"]}"""
            val mainCalls = java.util.concurrent.atomic.AtomicInteger()
            main.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (mainCalls.incrementAndGet() <= 3) {
                        MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
                    } else {
                        sse(input = 11, text = plan)
                    }
            }
            val backupCalls = java.util.concurrent.atomic.AtomicInteger()
            backup.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (backupCalls.incrementAndGet() == 1) {
                        sse(input = 22, text = plan)
                    } else {
                        MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
                    }
            }
            // ONE planner instance, as the session keeps it, and two user messages with their own request ids.
            val planner = planner()

            val first = runCatching { planner.plan("one", PlanContext(requestId = "msg-1")) }
            assertTrue("the first message failed over and answered: $first", first.isSuccess)

            val second = runCatching { planner.plan("two", PlanContext(requestId = "msg-2")) }
            assertTrue("the second message must start at main again: $second", second.isSuccess)
            assertEquals("main was retried for the new message", 4, main.requestCount)
            assertEquals("the fallback was not consulted a second time", 1, backup.requestCount)
            val last = JSONObject(main.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("the second message actually ran on main", "m-main", last.getString("model"))
        } finally {
            runCatching { main.shutdown() }
            runCatching { backup.shutdown() }
        }
    }

    @Test
    fun anImageIsNeverSentToATextOnlyFallback() {
        // R6 P1-3: a 429 on the vision-capable main must not silently hand the same picture to a fallback the
        // catalogue says cannot see images. With no image-capable fallback, the run gets the unsupported-image outcome.
        val main = origin()
        val backup = origin()
        try {
            account(main, "acc-main", vision = true)
            account(backup, "acc-backup", vision = false)
            roles("acc-main:m-main")
            store.setFallback(0, ModelRef("acc-backup", "m-backup"))
            main.alwaysRateLimited()
            backup.enqueue(sse(input = 22))

            val result = runCatching {
                planner().plan("look", PlanContext(attachments = listOf(image())))
            }
            assertTrue("the run fails as unsupported images: $result", result.exceptionOrNull() is ImageAttachmentsUnsupported)
            assertEquals("the text-only fallback received no request", 0, backup.requestCount)
        } finally {
            runCatching { main.shutdown() }
            runCatching { backup.shutdown() }
        }
    }

    private fun image() = OutgoingAttachment("photo.jpg", "image/jpeg", byteArrayOf(1, 2, 3))

    @Test
    fun aFallbackOnTheSameOriginAndModelStillUsesItsOwnAccountKey() {
        // Two accounts of one vendor can share an address and a model name and still be two credentials. Deciding reuse
        // by address+model (let alone by provider string) would send the fallback's request with the main account's
        // key — a charge to the wrong account, invisible in the body.
        MockWebServer().use { server ->
            account(server, "acc-main")
            account(server, "acc-backup")
            roles("acc-main:m-shared")
            store.setFallback(0, ModelRef("acc-backup", "m-shared"))
            reasoning.setLevel(ModelRef("acc-main", "m-shared"), ReasoningRole.Main, "high")
            reasoning.setLevel(ModelRef("acc-backup", "m-shared"), ReasoningRole.Fallback, "high")
            // Three 429s are one logical attempt on main (the transport retries twice); the fourth request is the
            // fallback's. Both accounts share this origin and model name, so only the credential tells them apart.
            val served = java.util.concurrent.atomic.AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (served.incrementAndGet() <= 3) {
                        MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
                    } else {
                        sse(input = 22, text = """{"title":"t","app":"a","pkg":"p","steps":["Open a"]}""")
                    }
            }

            val plan = planner(levelsInSnapshot = true).plan("hi", PlanContext())
            assertEquals(listOf("Open a"), plan.steps)

            val requests = (0 until server.requestCount).map {
                server.takeRequest(5, TimeUnit.SECONDS)!!
            }
            val looks = requests.map { it.getHeader("Authorization") to JSONObject(it.body.readUtf8()).optString("model") }
            assertEquals("main's logical attempt (3 HTTP requests), then the fallback's: $looks", 4, requests.size)
            looks.dropLast(1).forEach { (key, _) ->
                assertEquals("main's attempts used the main account's key: $looks", "Bearer sk-acc-main", key)
            }
            assertEquals("the fallback used the fallback account's key: $looks", "Bearer sk-acc-backup", looks.last().first)
            assertEquals("both named the same model: $looks", "m-shared", looks.last().second)
        }
    }
}
