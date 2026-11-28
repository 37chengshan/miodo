package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import dev.pocketagent.agent.usage.MikaUsageRecord
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelRunSnapshot
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * P1-2 of the closeout review: **the production Mika construction walks the snapshot's chain**.
 *
 * Before this the session's run factory built one `MikaChatModel` for `snapshot.main`. The page could draw two
 * fallback slots, the snapshot could resolve them with their own keys and levels, and a real task would still stop at
 * the first 429 because nothing ever asked the backup. The builder here is the one the factory calls; the wiring test
 * (`MikaPathWiringTest`) pins that it is the factory's construction rather than a second path.
 *
 * Two fake origins, no real key: a 429 on main must reach the backup **with the backup's own reasoning level and
 * credential**, and a 401 on main must stop the run without charging the backup.
 */
class MikaModelChainTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val reasoning = ReasoningStore(kv)

    private val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 1_000, reasoning = false)

    private fun origin(): MockWebServer = MockWebServer().also { it.start() }

    /** Every HTTP attempt gets a 429, so the transport's two internal retries cannot borrow the backup's answer. */
    private fun MockWebServer.alwaysRateLimited() {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).setBody("""{"error":"slow down"}""")
        }
    }

    private fun MockWebServer.base(): String = url("/").toString().trimEnd('/')

    /** One account at [server], with a key in its own slot. */
    private fun account(server: MockWebServer, id: String) {
        store.write(
            store.read().let { state ->
                state.copy(
                    accounts = state.accounts + ProviderAccount(
                        id = id,
                        providerId = Providers.CUSTOM,
                        name = id,
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = server.base(),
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

    private fun snapshots(): ModelSnapshots =
        ModelSnapshots(store = store, secrets = secrets, reasoningLevelOf = reasoning::level)

    private fun sse(text: String = "ok") = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"$text\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2}}\n\n" +
                "data: [DONE]\n\n",
        )

    private fun request(server: MockWebServer): RecordedRequest =
        requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))

    private fun body(request: RecordedRequest): JSONObject = JSONObject(request.body.readUtf8())

    private fun messages() = listOf(Message(Role.User, listOf(Part.Text("hi")), Author.User))

    /** The row the production session's callback feeds the book: same inputs, same mapping. */
    private fun usageOf(
        member: RoleBinding.Ready,
        event: MikaTraceEvent,
        snapshot: ModelRunSnapshot,
    ) = MikaUsageRecord.of(
        event = event,
        fallbackRunId = "run-1",
        accountId = member.accountId,
        providerId = member.providerId,
        role = MikaModelChain.roleOf(member, snapshot),
    )

    @Test
    fun aRateLimitedMainMovesToTheFallbackWithItsOwnLevelAndCredential() = runBlocking<Unit> {
        val main = origin()
        val backup = origin()
        try {
            account(main, "acc-main")
            account(backup, "acc-backup")
            roles("acc-main:m-main", "acc-backup:m-backup")
            reasoning.setLevel(ModelRef("acc-main", "m-main"), ReasoningRole.Main, "high")
            reasoning.setLevel(ModelRef("acc-backup", "m-backup"), ReasoningRole.Fallback, "max")
            val snapshot = snapshots().snapshot()
            assertEquals(
                "the snapshot the page drew is the one the run walks",
                listOf("acc-main:m-main", "acc-backup:m-backup"),
                snapshot.chain.map { "${it.accountId}:${it.modelId}" },
            )

            main.alwaysRateLimited()
            backup.enqueue(sse())

            val events = mutableListOf<Pair<RoleBinding.Ready, MikaTraceEvent>>()
            val usage = mutableListOf<Pair<RoleBinding.Ready, MikaTraceEvent>>()
            val built = MikaModelChain.build(
                snapshot = snapshot,
                credentialOf = { snapshots().credentialOf(it) },
                caps = caps,
                onEvent = { member, event -> events += member to event },
                onUsage = { member, event -> usage += member to event },
            )

            built.complete("system", messages(), emptyList())

            val mainRequest = request(main)
            val mainBody = body(mainRequest)
            assertEquals("the main request named main's model", "m-main", mainBody.getString("model"))
            assertEquals("and carried main's own level", "high", mainBody.getString("reasoning_effort"))
            assertEquals("with main's own key", "Bearer sk-acc-main", mainRequest.getHeader("Authorization"))

            val backupRequest = request(backup)
            val backupBody = body(backupRequest)
            assertEquals("the fallback that answered is its own model", "m-backup", backupBody.getString("model"))
            assertEquals("and its own level, not main's", "max", backupBody.getString("reasoning_effort"))
            // The credential slots are distinct; reusing main's client here would bill the wrong account.
            assertEquals("the fallback's own key", "Bearer sk-acc-backup", backupRequest.getHeader("Authorization"))

            assertEquals("one row per real request", 2, events.size)
            val answered = events.last().first
            assertEquals("the answering member is the backup", "acc-backup:m-backup", "${answered.accountId}:${answered.modelId}")
            assertEquals(
                "the usage callback names the same answering member, not the chain's first entry",
                "acc-backup:m-backup",
                "${usage.last().first.accountId}:${usage.last().first.modelId}",
            )
            assertEquals("the switch names the member that ran", "acc-backup:m-backup", built.lastUsed?.fingerprint())
            assertTrue(
                "and a switch was recorded: ${built.lastSwitch}",
                built.lastSwitch?.contains("acc-backup:m-backup") == true,
            )

            // P1-3's Mika half: the row the book receives is the answering member's, not a legacy ModelPair re-read.
            val row = usageOf(usage.last().first, usage.last().second, snapshot)
            assertNotNull("the answering call is a recordable row", row)
            assertEquals("acc-backup", row!!.first.accountId)
            assertEquals("custom", row.first.providerId)
            assertEquals("m-backup", row.first.model)
            assertEquals("fallback", row.first.role)
            assertEquals(9, row.second.tokens)
        } finally {
            runCatching { main.shutdown() }
            runCatching { backup.shutdown() }
        }
    }

    @Test
    fun anAuthFailureIsReportedAndNeverWalksTheChain() = runBlocking<Unit> {
        val main = origin()
        val backup = origin()
        try {
            account(main, "acc-main")
            account(backup, "acc-backup")
            roles("acc-main:m-main", "acc-backup:m-backup")
            val snapshot = snapshots().snapshot()
            main.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"bad key"}"""))
            backup.enqueue(sse())

            val built = MikaModelChain.build(
                snapshot = snapshot,
                credentialOf = { snapshots().credentialOf(it) },
                caps = caps,
            )

            val thrown = runCatching { built.complete("system", messages(), emptyList()) }.exceptionOrNull()
            assertTrue("a wrong key is terminal: $thrown", thrown is com.wangzan101.mika.core.model.ModelError.Auth)
            assertEquals("the backup was never charged", 0, backup.requestCount)
            assertEquals("only main's endpoint saw a request", 1, main.requestCount)
        } finally {
            runCatching { main.shutdown() }
            runCatching { backup.shutdown() }
        }
    }
}
