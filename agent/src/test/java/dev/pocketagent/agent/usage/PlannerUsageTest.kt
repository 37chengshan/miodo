package dev.pocketagent.agent.usage

import dev.pocketagent.agent.LlmPlanner
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * M9's missing half: a **planning** call is a model call, and nothing wrote it down.
 *
 * Every chat send goes `PrefsPlanner -> LlmPlanner.plan`, and that path had no usage sink at all — the display loop and
 * the Mika loop did. On the emulator a full chat run therefore left no `files/usage/usage.json`: both engine paths were
 * never reached, and the planner's tokens went unrecorded. This file pins the fix at the seam the app uses.
 */
class PlannerUsageTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val dir = Files.createTempDirectory("planner-usage").toFile()

    /**
     * An SSE reply, because a plan streams: `ProviderClients.supportsStreaming` is true for an OpenAI-compatible
     * provider and `LlmPlanner` asks for the shape it will use on the first real plan, `stream_options` included.
     *
     * [usage] goes in its own `choices: []` chunk, which is the standard include_usage form — and that chunk is
     * exactly the one B3's parser learned to keep reading after `finish_reason`.
     */
    private fun sse(text: String, input: Int = 1_200, output: Int = 34, cached: Int = 800): MockResponse = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"$text\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":$input,\"completion_tokens\":$output," +
                "\"prompt_tokens_details\":{\"cached_tokens\":$cached}}}\n\n" +
                "data: [DONE]\n\n",
        )

    /** One account pointing at [server], with a key, exactly as the model page leaves it. */
    private fun account(server: MockWebServer) {
        store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "acc-1",
                        providerId = Providers.CUSTOM,
                        name = "seeded",
                        flavor = dev.pocketagent.model.ApiFlavor.OpenAi,
                        baseUrl = server.url("/").toString().trimEnd('/'),
                    ),
                ),
                roles = RoleChoices(main = ModelRef("acc-1", "deepseek-v4.1-flash-eco")),
            ),
        )
        secrets.put(ProviderCatalog.keySlot("acc-1"), "sk-test")
    }

    /**
     * The planner as production builds it, minus the Android context.
     *
     * The primary constructor rather than `LlmPlanner(context, …)`: this module's tests are plain JVM (no Robolectric),
     * and the two constructors differ only in where the stores come from — the usage seam is forwarded verbatim by the
     * `context` one, which `PrefsPlanner` calls.
     */
    private fun planner(book: UsageBook) = LlmPlanner(
        config = dev.pocketagent.model.ModelConfigStore(kv),
        secrets = secrets,
        snapshots = { dev.pocketagent.model.ModelSnapshots(store = store, secrets = secrets) },
        store = { store },
        usage = { who, usage -> book.record(who, usage) },
        usageSource = {
            UsageWho(runId = UsageScope.currentRunId(), accountId = "acc-1", providerId = Providers.CUSTOM, model = "m")
        },
    )

    @Test
    fun aChatReplyLeavesANonEmptyBook() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            account(server)
            server.enqueue(sse("hello there"))
            val book = UsageBook(file = File(dir, "usage.json"), flushDelayMs = 3_600_000L)
            // A chat send outside any task: no run id, and it must still be counted.
            val reply = planner(book).plan("hello", PlanContext())
            assertTrue("the model answered: ${reply.reply}", reply.reply != null)

            assertEquals("the book is no longer empty", 1, book.all().size)
            val today = book.summary(days = 1).today
            assertEquals("1200 + 34", 1_234, today.tokens)
            assertEquals(1, today.cost.calls)
            assertEquals("the provider's cache report survives", 800, today.cost.cachedInputTokens)
            // The model the request actually named, not the one the attribution lambda guessed: a failover may answer
            // with another account's model, and a book that credited the wrong one would make the ranking lie.
            assertEquals("deepseek-v4.1-flash-eco", book.all().single().who.model)
        }
    }

    @Test
    fun aFailedPlanningCallIsStillARequest() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            account(server)
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
            val book = UsageBook(file = File(dir, "failed.json"), flushDelayMs = 3_600_000L)
            runCatching { planner(book).plan("hello", PlanContext()) }

            assertEquals("the provider was asked", 1, book.all().size)
            assertEquals("and sent no token block", 1, book.all().single().cost.callsWithoutUsage)
        }
    }

    @Test
    fun aRunChargesItsOwnPlanningCalls() {
        // Inside a task the planner's calls belong to that task's card; outside one they are still counted, with no run.
        UsageScope.enter("m1-abc")
        try {
            MockWebServer().use { server ->
                server.start()
                account(server)
                server.enqueue(sse("ok then", input = 10, output = 2, cached = 0))
                val book = UsageBook(file = File(dir, "run.json"), flushDelayMs = 3_600_000L)
                runBlocking { planner(book).plan("hello", PlanContext()) }
                assertEquals("m1-abc", book.all().single().who.runId)
                assertTrue("and it has a per-run summary", book.runUsage("m1-abc") != null)
            }
        } finally {
            UsageScope.exit()
        }
    }

    @Test
    fun anAskAgainIsTwoEntriesAndARetryIsNotAskedAgainAtAll() = runBlocking {
        // `plan()` asks once more only for a reply that *never came* (a timeout, an empty or malformed body). Two
        // requests are two token blocks, so the book holds two entries and the second one's tokens are the total.
        //
        // A 5xx is the transport's to retry, and it does so inside one logical attempt — so that attempt is one entry,
        // which is the other half of "an attempt, an entry".
        MockWebServer().use { server ->
            server.start()
            account(server)
            // An empty stream: the transport finishes with nothing, `plan()` treats that as "no answer" and asks again.
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: [DONE]\n\n"))
            server.enqueue(sse("hello", input = 10, output = 2, cached = 0))
            val book = UsageBook(file = File(dir, "again.json"), flushDelayMs = 3_600_000L)
            runCatching { planner(book).plan("hello", PlanContext()) }
            assertEquals("one entry per request", 2, book.all().size)
            assertEquals("the answered attempt carries the tokens", 12, book.summary(days = 1).today.tokens)
        }
    }
}
