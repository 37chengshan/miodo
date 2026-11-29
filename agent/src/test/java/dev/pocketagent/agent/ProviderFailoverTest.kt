package dev.pocketagent.agent

import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.Failover
import dev.pocketagent.model.FailoverDecision
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ProviderFailover
import dev.pocketagent.model.ProviderList
import dev.pocketagent.model.ProviderListStore
import dev.pocketagent.model.ProviderProfile
import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W5c's runtime half: a provider that cannot answer right now is skipped, a provider that is misconfigured is
 * reported.
 *
 * The distinction is the whole feature, and both wrong answers are expensive: walking the list on a bad key spends
 * the owner's quota to repeat the same error, while not walking it on a 429 means a task fails for a reason that
 * waiting would have fixed.
 */
class ProviderFailoverTest {

    private val PLAN = """{"title":"发消息","app":"M0 Inbox","pkg":"dev.pocketagent.m0target","to":"妈妈","body":"我七点到家","steps":["打开"]}"""

    /** The Anthropic message shape, which this repo's own tests already drive the shared adapter with. */
    private fun okResponse(): MockResponse = MockResponse().setResponseCode(200).setBody(
        JSONObject().apply {
            put("id", "msg_1")
            put("type", "message")
            put("role", "assistant")
            put("model", "m-b")
            put("content", org.json.JSONArray().put(JSONObject().apply {
                put("type", "text")
                put("text", PLAN)
            }))
            put("stop_reason", "end_turn")
            put("usage", JSONObject().apply { put("input_tokens", 9); put("output_tokens", 60) })
        }.toString(),
    )

    private fun failing(code: Int): MockResponse = MockResponse().setResponseCode(code).setBody("""{"error":"nope"}""")

    private class Servers : AutoCloseable {
        val first = MockWebServer().also { it.start() }
        val second = MockWebServer().also { it.start() }
        override fun close() {
            runCatching { first.shutdown() }
            runCatching { second.shutdown() }
        }
    }

    /** A planner whose list has two providers pointing at two servers. */
    private fun planner(
        servers: Servers,
        firstCode: Int,
        keyboard: MemoryKeyValueStore = MemoryKeyValueStore(),
    ): Pair<LlmPlanner, ProviderListStore> {
        val config = ModelConfigStore(MemoryKeyValueStore())
        val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
        val store = ProviderListStore(keyboard, secrets)
        val a = ProviderProfile(
            // A non-OpenAI flavour: the adapter then takes a plain JSON body, which is what a MockWebServer
            // response can express without hand-writing SSE chunks. Failover is flavour-agnostic — it is the same
            // list, gate and switch rule for every provider.
            id = "a", name = "A", flavor = ApiFlavor.Anthropic,
            baseUrl = servers.first.url("/").toString().trimEnd('/'), model = "m-a",
        )
        val b = ProviderProfile(
            id = "b", name = "B", flavor = ApiFlavor.Anthropic,
            baseUrl = servers.second.url("/").toString().trimEnd('/'), model = "m-b",
        )
        store.write(ProviderList(listOf(a, b)))
        store.putKey(a, "sk-key-a")
        store.putKey(b, "sk-key-b")
        // The legacy single-provider setting is what builds the first client, so it must point at provider A.
        secrets.put(SecretStore.LLM, "sk-key-a")
        config.save(Providers.CUSTOM, a.baseUrl, a.model)
        // The adapter retries 429/5xx itself up to three times, so one queued failure would leave the queue empty and
        // the final error would be a connection failure — which would exercise the adapter's retry policy rather than
        // the planner's failover. Queue enough for its own attempts.
        repeat(4) { servers.first.enqueue(failing(firstCode)) }
        repeat(2) { servers.second.enqueue(okResponse()) }
        return LlmPlanner(config, secrets, providers = store) to store
    }

    @Test
    fun aRateLimitMovesToTheNextProvider() {
        Servers().use { servers ->
            val (planner, _) = planner(servers, firstCode = 429)
            val plan = planner.plan("给妈妈发消息", PlanContext(language = "zh"))
            assertEquals("M0 Inbox", plan.app)
            // The first provider was retried by its own adapter before the planner moved on, so its exact count is
            // the adapter's retry policy, not this test's subject. What matters is that the second one answered.
            assertTrue(servers.first.requestCount >= 1)
            assertEquals(1, servers.second.requestCount)
            assertNotNull("a switch must be recorded", planner.lastSwitch)
            assertTrue(planner.lastSwitch, planner.lastSwitch!!.contains("a -> b"))
            assertTrue(planner.lastSwitch, planner.lastSwitch!!.contains("rate_limited"))
        }
    }

    @Test
    fun aServerErrorMovesOnToo() {
        Servers().use { servers ->
            val (planner, _) = planner(servers, firstCode = 503)
            planner.plan("给妈妈发消息", PlanContext(language = "zh"))
            assertEquals(1, servers.second.requestCount)
        }
    }

    @Test
    fun aWrongKeyIsReportedRatherThanWalked() {
        // The same key is wrong everywhere. Walking the list would spend the owner's quota on eight more identical
        // answers and hide the one sentence they need.
        Servers().use { servers ->
            val (planner, _) = planner(servers, firstCode = 401)
            val failure = runCatching { planner.plan("给妈妈发消息", PlanContext(language = "zh")) }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(ModelFailure.KEY, ModelFailure.of(failure!!))
            assertEquals("the second provider must not be tried", 0, servers.second.requestCount)
            assertNull("nothing switched, so nothing is recorded", planner.lastSwitch)
        }
    }

    @Test
    fun aForbiddenKeyIsReportedRatherThanWalked() {
        // 403 is the same class as 401: the key is not spendable at this provider, and walking the list would spend
        // the owner's quota on answers that are the same refusal.
        Servers().use { servers ->
            val (planner, _) = planner(servers, firstCode = 403)
            val failure = runCatching { planner.plan("给妈妈发消息", PlanContext(language = "zh")) }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(ModelFailure.KEY, ModelFailure.of(failure!!))
            assertEquals("the second provider must not be tried", 0, servers.second.requestCount)
            assertNull("nothing switched, so nothing is recorded", planner.lastSwitch)
        }
    }

    @Test
    fun anOutOfCreditAccountIsReportedRatherThanWalked() {
        Servers().use { servers ->
            val (planner, _) = planner(servers, firstCode = 402)
            val failure = runCatching { planner.plan("给妈妈发消息", PlanContext(language = "zh")) }.exceptionOrNull()
            assertNotNull(failure)
            assertEquals(ModelFailure.CREDIT, ModelFailure.of(failure!!))
            assertEquals(0, servers.second.requestCount)
        }
    }

    @Test
    fun whenEveryProviderFailsTheOriginalErrorIsReported() {
        // Not a made-up "all providers failed": the owner needs the reason, and the last one is the reason.
        Servers().use { servers ->
            servers.second.shutdown()
            val (planner, _) = planner(servers, firstCode = 429)
            val failure = runCatching { planner.plan("给妈妈发消息", PlanContext(language = "zh")) }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(
                "the reported failure must be a real one, not a wrapper: $failure",
                ModelFailure.of(failure!!) != null,
            )
        }
    }

    @Test
    fun aSingleProviderListIsTheOldBehaviour() {
        // Nowhere to switch to: one request, and the error is reported unchanged.
        Servers().use { servers ->
            val config = ModelConfigStore(MemoryKeyValueStore())
            val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
            val store = ProviderListStore(MemoryKeyValueStore(), secrets)
            val only = ProviderProfile(
                id = "only", name = "Only", flavor = ApiFlavor.Anthropic,
                baseUrl = servers.first.url("/").toString().trimEnd('/'), model = "m",
            )
            store.write(ProviderList(listOf(only)))
            store.putKey(only, "sk-only")
            secrets.put(SecretStore.LLM, "sk-only")
            config.save(Providers.CUSTOM, only.baseUrl, only.model)
            repeat(4) { servers.first.enqueue(failing(429)) }

            val planner = LlmPlanner(config, secrets, providers = store)
            val failure = runCatching { planner.plan("给妈妈发消息", PlanContext(language = "zh")) }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue("the one provider was tried", servers.first.requestCount >= 1)
            assertEquals("and there was nowhere to switch to", 0, servers.second.requestCount)
        }
    }

    @Test
    fun theSwitchLineNeverCarriesAKeyOrAUrl() {
        // It goes into the run record, which can end up in a report; a URL can carry a token in its query.
        val a = ProviderProfile("a", "A", ApiFlavor.OpenAi, "https://a.example", "m")
        val b = ProviderProfile("b", "B", ApiFlavor.OpenAi, "https://b.example", "m")
        val line = Failover.record(a, b, dev.pocketagent.model.FailureKind.TIMEOUT)
        assertTrue(line, line.contains("a"))
        assertTrue(line, line.contains("b"))
        assertTrue("no URL: $line", !line.contains("http"))
    }

    @Test
    fun theBridgesClassificationIsTheAppsOwn() {
        // One table, not two: a 401 must stay "your key" in the switch decision exactly as it does on the card.
        assertEquals(FailoverDecision.REPORT, ProviderFailover.decideFor(ModelFailure.KEY))
        assertEquals(FailoverDecision.REPORT, ProviderFailover.decideFor(ModelFailure.CREDIT))
        assertEquals(FailoverDecision.NEXT_PROVIDER, ProviderFailover.decideFor(ModelFailure.RATE))
        assertEquals(FailoverDecision.NEXT_PROVIDER, ProviderFailover.decideFor(ModelFailure.SERVER))
        assertEquals(FailoverDecision.NEXT_PROVIDER, ProviderFailover.decideFor(ModelFailure.UNREACHABLE))
        assertEquals(FailoverDecision.NEXT_PROVIDER, ProviderFailover.decideFor(ModelFailure.REPLY))
        assertNull("not a model failure at all", ProviderFailover.decideFor(null))
    }

    @Test
    fun aCancellationIsNotAModelFailureAndNeverSwitches() {
        val cancelled = dev.pocketagent.llm.LlmError.Cancelled()
        assertNull(ModelFailure.of(cancelled))
        assertNull(ProviderFailover.decideForFailure(cancelled))
    }

    @Test
    fun aThrowableThatIsNotAModelFailureKeepsItsOwnReporting() {
        // An engine refusal must not be turned into "try another provider".
        assertNull(ProviderFailover.decideForFailure(IllegalStateException("engine refused")))
    }

    @Test
    fun theModelNameFollowsTheProviderThatAnswers() {
        // Each provider has its own model; sending A's model name to B is a request B may reject.
        Servers().use { servers ->
            val (planner, _) = planner(servers, firstCode = 429)
            planner.plan("给妈妈发消息", PlanContext(language = "zh"))
            val body = JSONObject(servers.second.takeRequest().body.readUtf8())
            assertEquals("m-b", body.optString("model"))
        }
    }
}
