package dev.pocketagent.agent

import dev.pocketagent.agent.usage.UsageBook
import dev.pocketagent.agent.usage.UsageRequestIds
import dev.pocketagent.agent.usage.UsageWho
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

/**
 * The round-2 "today N requests" rule, through the real id issuers.
 *
 * One user message may spend two planner attempts (main 429, backup answers) and then a follow-on run. All three
 * carry the **same** request id, so the page counts that message once; a second independent chat gets its own id and
 * counts once more. Tokens still sum every attempt, because dedup is about the request, not the bill.
 *
 * The run row goes through [displayUsageWho], the function `EngineSession.recordDisplayUsage` uses; the planner rows
 * through `LlmPlanner.plan`; the ids through `UsageRequestIds.current.next()` — the issuer `sendInternal` calls.
 */
class RequestCountingTest {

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

    private fun alwaysRateLimited(server: MockWebServer) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
        }
    }

    private fun sse(input: Int, output: Int) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":" +
                JSONObject.quote("""{"title":"t","app":"a","pkg":"p","steps":["Open a"]}""") +
                "},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":$input,\"completion_tokens\":$output}}\n\n" +
                "data: [DONE]\n\n",
        )

    private fun planner(book: UsageBook) = LlmPlanner(
        config = dev.pocketagent.model.ModelConfigStore(kv),
        secrets = secrets,
        store = { store },
        reasoning = reasoning,
        usage = { who, usage -> book.record(who, usage) },
        usageSource = { UsageWho() },
    )

    @Test
    fun oneMessageWithTwoAttemptsAndAFollowOnRunIsOneRequest() {
        val main = origin()
        val backup = origin()
        val secondChat = origin()
        try {
            account(main, "acc-main")
            account(backup, "acc-backup")
            account(secondChat, "acc-second")
            store.setMain("acc-main", "m-main")
            store.setFallback(0, ModelRef("acc-backup", "m-backup"))
            reasoning.setLevel(ModelRef("acc-main", "m-main"), ReasoningRole.Main, "high")
            reasoning.setLevel(ModelRef("acc-backup", "m-backup"), ReasoningRole.Fallback, "max")

            val book = UsageBook(file = File.createTempFile("requests", ".json"), flushDelayMs = 3_600_000L)
            val firstRequest = UsageRequestIds.current.next()
            val secondRequest = UsageRequestIds.current.next()

            alwaysRateLimited(main)
            backup.enqueue(sse(input = 22, output = 1))
            val firstPlan = planner(book).plan("hi", PlanContext(requestId = firstRequest))
            assertEquals(listOf("Open a"), firstPlan.steps)

            // The task that follows the plan: one screen call, same request id, its own run id.
            val runTurn = Turn(
                text = """{"tool":"wait"}""",
                reasoning = null,
                toolCalls = emptyList(),
                stop = StopReason.EndTurn,
                usage = dev.pocketagent.llm.Usage(inputTokens = 11, outputTokens = 3, cachedInputTokens = 0, reasoningTokens = 0),
                attempts = 1,
            )
            book.record(
                displayUsageWho(
                    dev.pocketagent.agent.display.ModelDisplayPlanner.UsageSample(
                        model = "m-backup",
                        step = 1,
                        attempt = 1,
                        turn = runTurn,
                        requestId = firstRequest,
                        accountId = "acc-backup",
                        providerId = Providers.CUSTOM,
                        role = "fallback",
                    ),
                    runId = "m1-run",
                    liveRequestId = firstRequest,
                ),
                runTurn.usage,
            )

            // A second, independent chat.
            store.setMain("acc-second", "m-second")
            secondChat.enqueue(sse(input = 33, output = 1))
            val secondPlan = planner(book).plan("again", PlanContext(requestId = secondRequest))
            assertEquals(listOf("Open a"), secondPlan.steps)

            val runRow = book.all().first { it.who.runId == "m1-run" }
            assertEquals("the run row names the member that ran", "acc-backup", runRow.who.accountId)
            assertEquals("its wire format", Providers.CUSTOM, runRow.who.providerId)
            assertEquals("its model", "m-backup", runRow.who.model)
            assertEquals("its chain role", "fallback", runRow.who.role)

            assertEquals("four attempts across the two messages", 4, book.all().size)
            assertEquals("two user messages", 2, book.distinctRequests(days = 1))
            assertEquals(
                "tokens sum every attempt: 23 + 14 + 34",
                71,
                book.summary(days = 1).today.tokens,
            )
            assertNotNull("every row is attributed to a message", book.all().first { it.who.requestId == firstRequest })
            assertEquals(
                "the first message's rows share one id",
                3,
                book.all().count { it.who.requestId == firstRequest },
            )
        } finally {
            for (server in listOf(main, backup, secondChat)) runCatching { server.shutdown() }
        }
    }
}
