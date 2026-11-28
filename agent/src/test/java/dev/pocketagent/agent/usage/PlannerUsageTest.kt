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
import org.junit.Assert.assertNotEquals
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
    /**
     * [attempts] is injectable so a test can be a second *process*: `UsageAttempts()` starts its own counter at 1 with
     * its own boot tag, which is what a real restart does.
     */
    private fun planner(
        book: UsageBook,
        attempts: UsageAttempts = UsageAttempts.current,
    ) = LlmPlanner(
        config = dev.pocketagent.model.ModelConfigStore(kv),
        secrets = secrets,
        snapshotsDelegate = { dev.pocketagent.model.ModelSnapshots(store = store, secrets = secrets) },
        store = { store },
        usage = { who, usage -> book.record(who, usage) },
        attempts = attempts,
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
    fun twoSendsThroughTwoPlannersAreTwoEntriesAndSurviveARestart() = runBlocking {
        // The device finding: `PrefsPlanner` builds a **fresh** `LlmPlanner` per plan, and the attempt id's send counter
        // lived on that instance — so every later chat send restarted at `no-run/planner/1/1`, the book refused it as
        // a duplicate, and the file held one entry for the day. Worse, the book reloads its seen ids from the file, so
        // even the first send after a restart collided with yesterday's file.
        //
        // The id has to be unique per call across instances **and** restarts, while a transport retry stays one entry
        // and ask-again stays two.
        MockWebServer().use { server ->
            server.start()
            account(server)
            server.enqueue(sse("first", input = 100, output = 10, cached = 0))
            server.enqueue(sse("second", input = 200, output = 20, cached = 0))
            server.enqueue(sse("third", input = 300, output = 30, cached = 0))

            val file = File(dir, "two-sends.json")
            val book = UsageBook(file = file, flushDelayMs = 3_600_000L)
            // Two independent planners over one book, as production does: PrefsPlanner makes one per plan.
            planner(book).plan("first", PlanContext())
            planner(book).plan("second", PlanContext())
            assertEquals("a second send is not a duplicate of the first", 2, book.all().size)
            assertEquals("and both token blocks are counted", 330, book.summary(days = 1).today.tokens)
            assertEquals(2, book.all().map { it.who.attemptId }.distinct().size)

            // The restart: a new book over the same file reloads every id it has ever written, and a fresh process's
            // counter — which starts at 1 again, exactly what collided on the device after a relaunch — must still
            // mint ids the file has not seen.
            book.flush()
            val reloaded = UsageBook(file = file, flushDelayMs = 3_600_000L)
            assertEquals("the file replays into the new book", 2, reloaded.all().size)
            // A *real* second process: its own boot tag AND its own counter starting at 1. Without the tag both
            // processes mint `no-run/planner/1/1` and the file's own ids swallow the new send — the device report.
            val secondProcess = dev.pocketagent.agent.usage.UsageAttempts()
            planner(reloaded, attempts = secondProcess).plan("third", PlanContext())
            assertEquals("a send after a restart is not a duplicate either", 3, reloaded.all().size)
            assertEquals(660, reloaded.summary(days = 1).today.tokens)
        }
    }

    @Test
    fun twoProcessesCannotMintOneId() {
        // The restart half, asserted on the contract rather than simulated through a book: two processes each start
        // their counter at 1, so only the boot tag keeps `no-run/planner/<tag>-1/1` apart. A book cannot show this —
        // one JVM's counter never goes back — but the ids can, and they are what the file stores.
        val first = UsageAttempts()
        val second = UsageAttempts()
        val a = first.next(runId = null, role = "planner", withinSend = 1)
        val b = second.next(runId = null, role = "planner", withinSend = 1)
        assertNotEquals("two processes, two ids", a, b)

        // Within one process the counter alone is enough, and it rises for every call.
        val one = first.next(runId = null, role = "planner", withinSend = 1)
        val two = first.next(runId = null, role = "planner", withinSend = 1)
        assertNotEquals(one, two)
        // The retry half stays the caller's: `withinSend` is the only part the planner varies within one send, and
        // the boot tag is what every id of one process shares.
        val retry = first.next(runId = null, role = "planner", withinSend = 2)
        assertNotEquals(one, retry)
        assertEquals(
            "every id of one process carries its own boot tag",
            one.substringAfter("planner/").substringBefore('-'),
            retry.substringAfter("planner/").substringBefore('-'),
        )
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
