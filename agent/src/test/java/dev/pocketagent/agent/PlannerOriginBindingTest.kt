package dev.pocketagent.agent

import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * P0-1a of the round-2 review: a fallback is dispatched only through the binding the plan froze, never an old
 * profile address paired with a credential re-read from a slot that now belongs to another origin.
 *
 * The failure path: the main request is held at its fake origin; while it waits, the fallback account is moved
 * A→B and B's key is stored; the main then answers 429. Under the old code the planner built the fallback's client
 * from `ProviderProfile`'s old address and read the slot at dispatch, so A received B's credential. Here the frozen
 * binding's `credentialOf` sees the stored pair no longer matches and skips the entry entirely.
 *
 * A second, explicit plan after the save may use B: the owner changed the configuration, and the never-before-used
 * target is not an old address with a new key.
 */
class PlannerOriginBindingTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val reasoning = ReasoningStore(kv)

    private fun origin(): MockWebServer = MockWebServer().also { it.start() }

    private fun account(server: MockWebServer, id: String) {
        store.write(
            store.read().let { state ->
                state.copy(
                    accounts = state.accounts + ProviderAccount(
                        id = id,
                        providerId = Providers.CUSTOM,
                        name = id,
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = server.url("/").toString().trimEnd('/'),
                    ),
                )
            },
        )
        secrets.put(ProviderCatalog.keySlot(id), "sk-$id")
    }

    private fun roles(main: String, fallback: String) {
        store.write(
            store.read().let { state ->
                state.copy(
                    roles = RoleChoices(
                        main = ModelRef(main.substringBefore(':'), main.substringAfter(':')),
                        mainFallbacks = listOf(ModelRef(fallback.substringBefore(':'), fallback.substringAfter(':'))),
                    ),
                )
            },
        )
    }

    private fun planner() = LlmPlanner(
        config = dev.pocketagent.model.ModelConfigStore(kv),
        secrets = secrets,
        store = { store },
        reasoning = reasoning,
    )

    private fun sse(input: Int = 7) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":" +
                JSONObject.quote("""{"title":"t","app":"a","pkg":"p"}""") +
                "},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":$input,\"completion_tokens\":1}}\n\n" +
                "data: [DONE]\n\n",
        )

    /** Every HTTP attempt on the main origin waits for [release] and then refuses. */
    private fun holdThen429(server: MockWebServer, arrived: CountDownLatch, release: CountDownLatch) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "the test never released main" }
                return MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
            }
        }
    }

    @Test
    fun aFallbackMovedMidFlightIsNeverDialledAtItsOldOrigin() {
        val main = origin()
        val a = origin()
        val b = origin()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            account(main, "acc-main")
            account(a, "acc-f")
            roles("acc-main:m-main", "acc-f:m-f")
            reasoning.setLevel(ModelRef("acc-f", "m-f"), ReasoningRole.Fallback, "max")
            holdThen429(main, arrived, release)

            val pool = Executors.newSingleThreadExecutor()
            val future = pool.submit<Any?> {
                runCatching { planner().plan("hi", PlanContext()) }
            }
            try {
                assertTrue("main was reached", arrived.await(10, TimeUnit.SECONDS))
                // A→B while main is still in flight. B is a different origin and has its own credential.
                val fallback = store.read().account("acc-f")!!
                store.saveAccount(
                    fallback.copy(baseUrl = b.url("/").toString().trimEnd('/')),
                    typedKey = "sk-typed-for-b",
                )
                release.countDown()
                future.get(15, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }

            assertEquals("A received no request from the frozen binding", 0, a.requestCount)
            assertEquals("B received none either: the owner had not retried with the new config", 0, b.requestCount)
        } finally {
            for (s in listOf(main, a, b)) runCatching { s.shutdown() }
        }
    }

    @Test
    fun aNewPlanAfterTheSaveMayUseBWithBsKey() {
        val main = origin()
        val b = origin()
        try {
            account(main, "acc-main")
            account(b, "acc-f")
            roles("acc-main:m-main", "acc-f:m-f")
            reasoning.setLevel(ModelRef("acc-f", "m-f"), ReasoningRole.Fallback, "max")
            main.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
            }
            b.enqueue(sse())

            runCatching { planner().plan("hi", PlanContext()) }

            val request = b.takeRequest(5, TimeUnit.SECONDS)
            assertTrue("the explicitly configured target was used", request != null)
            assertEquals("and with the key typed for that origin", "Bearer sk-acc-f", request!!.getHeader("Authorization"))
            assertEquals(
                "the fallback's own level reached the wire",
                "max",
                JSONObject(request.body.readUtf8()).getString("reasoning_effort"),
            )
        } finally {
            for (s in listOf(main, b)) runCatching { s.shutdown() }
        }
    }

}
