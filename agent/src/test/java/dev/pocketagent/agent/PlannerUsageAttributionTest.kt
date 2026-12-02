package dev.pocketagent.agent

import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.agent.usage.UsageWho
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.RoleBinding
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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * P1-3 of the closeout review: the usage book is charged to **the attempt that ran**, not to the main model the page
 * happens to show when the answer arrives.
 *
 * The scenario is the review's own: main A answers 429, the backup B is answering (held at the fake origin), and the
 * owner switches the main role to C meanwhile. The book must hold A's failure and B's success; C was never called, so
 * nothing is written for it. Before the fix, `recordPlannerUsage` re-read the current main binding at record time, so
 * the 429 was A's but the successful call was written to C with A's model name — and the verified mark went to A.
 */
class PlannerUsageAttributionTest {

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

    private fun sse(input: Int) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":" +
                "\"{\\\"title\\\":\\\"t\\\",\\\"app\\\":\\\"a\\\",\\\"pkg\\\":\\\"p\\\",\\\"steps\\\":[\\\"open\\\"]}\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":$input,\"completion_tokens\":1}}\n\n" +
                "data: [DONE]\n\n",
        )

    /**
     * The pair the production `PrefsPlanner` would report, re-read at the moment it is asked.
     *
     * It is deliberately the *current* main: before the fix, the planner called this at record time, after the
     * owner's switch, and every attempt inherited C.
     */
    private fun currentMain(): UsageWho {
        val bound = ModelSnapshots(store = store, secrets = secrets).snapshot().main as? RoleBinding.Ready
        return UsageWho(
            runId = "run-p13",
            accountId = bound?.accountId.orEmpty(),
            providerId = bound?.providerId.orEmpty(),
            model = bound?.modelId.orEmpty(),
        )
    }

    private fun planner(book: UsageBook) = LlmPlanner(
        config = dev.pocketagent.model.ModelConfigStore(kv),
        secrets = secrets,
        snapshotsDelegate = {
            dev.pocketagent.model.ModelSnapshots(
                store = store,
                secrets = secrets,
                reasoningLevelOf = reasoning::level,
            )
        },
        store = { store },
        reasoning = reasoning,
        usage = { who, usage -> book.record(who, usage) },
        usageSource = { currentMain() },
    )

    @Test
    fun aFailureAndTheAnswerAreBookedToTheirOwnAttemptsWhileThePageMoves() {
        val a = origin()
        val b = origin()
        val c = origin()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            account(a, "acc-a")
            account(b, "acc-b")
            account(c, "acc-c")
            store.setMain("acc-a", "m-a")
            store.setFallback(0, ModelRef("acc-b", "m-b"))
            reasoning.setLevel(ModelRef("acc-a", "m-a"), ReasoningRole.Main, "high")
            reasoning.setLevel(ModelRef("acc-b", "m-b"), ReasoningRole.Fallback, "max")

            // Every HTTP attempt on A is a 429. The transport retries twice inside one logical attempt, so a single
            // queued 429 would make the retry consume the next response — here, it must not reach B at all.
            a.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
            }
            // Held until the owner has switched to C: the answer arrives after the page changed.
            b.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    check(release.await(10, TimeUnit.SECONDS)) { "the test never released the backup" }
                    return sse(input = 22)
                }
            }
            c.enqueue(sse(input = 99))

            val book = UsageBook(file = File.createTempFile("attribution", ".json"), flushDelayMs = 3_600_000L)
            val pool = Executors.newSingleThreadExecutor()
            val future = pool.submit<Any?> {
                runCatching { planner(book).plan("hi", PlanContext()) }
            }
            try {
                assertTrue("the backup was reached after main's 429", arrived.await(10, TimeUnit.SECONDS))
                // Mid-flight: the owner's new main is C. It was never requested.
                store.setMain("acc-c", "m-c")
                release.countDown()
                future.get(15, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }

            val entries = book.all()
            assertEquals("one failed attempt and one answered attempt", 2, entries.size)
            assertEquals("two distinct attempts", 2, entries.map { it.who.attemptId }.distinct().size)

            val failed = entries.first { it.who.accountId == "acc-a" }
            assertEquals("the 429 was charged to main's model", "m-a", failed.who.model)
            assertEquals("and to main's chain role", "main", failed.who.role)
            assertEquals("a refused request still counts", 1, failed.cost.calls)
            assertEquals("with no token block", 1, failed.cost.callsWithoutUsage)

            val answered = entries.first { it.who.accountId == "acc-b" }
            assertEquals("the answer was charged to the backup's model", "m-b", answered.who.model)
            assertEquals("and to its own chain role", "fallback", answered.who.role)
            assertEquals("with the provider's token block", 23, answered.cost.tokens)
            assertEquals("the run id was read once at plan start", "run-p13", answered.who.runId)

            assertTrue(
                "nothing was charged to the model the page switched to",
                entries.none { it.who.accountId == "acc-c" },
            )
            assertEquals("and C was never called", 0, c.requestCount)

            val state = store.read()
            assertTrue(
                "the verified mark belongs to the model that answered",
                state.account("acc-b")!!.verifiedModels.contains("m-b"),
            )
            assertTrue(
                "main failed, so it was not proven",
                state.account("acc-a")!!.verifiedModels.isEmpty(),
            )
            assertTrue(
                "the model the page switched to never ran, so it is not proven either",
                state.account("acc-c")!!.verifiedModels.isEmpty(),
            )
        } finally {
            for (server in listOf(a, b, c)) runCatching { server.shutdown() }
        }
    }
}
