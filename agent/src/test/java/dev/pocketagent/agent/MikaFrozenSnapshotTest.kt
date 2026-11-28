package dev.pocketagent.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import dev.pocketagent.agent.mika.MikaModelChain
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.ProviderClients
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
import dev.pocketagent.model.RoleChoice
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * R3 P1-2: the Mika factory used to read a **second** `ModelSnapshots.snapshot()` after `startEngine` froze
 * `RunModels`. A settings change during display preparation could therefore give the first model call and vision two
 * different main roles/levels inside one run.
 *
 * This drives the production chain builder and vision access with the frozen snapshot after a main/fallback/level
 * change (the old credentials remain valid), then removes the bound credential and asserts the old binding is refused
 * with no mid-run switch to the newly selected main.
 */
class MikaFrozenSnapshotTest {

    private val kv = MemoryKeyValueStore()
    private val secrets = SecretStore(kv, AesGcmCrypto())
    private val store = ProviderSettingsStore(kv, secrets)
    private val reasoning = ReasoningStore(kv)
    private val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 1_000, reasoning = false)

    private fun origin(): MockWebServer = MockWebServer().also { it.start() }

    private fun account(server: MockWebServer, id: String, vision: Boolean? = null) {
        store.write(
            store.read().let { state ->
                state.copy(
                    accounts = state.accounts + ProviderAccount(
                        id = id,
                        providerId = Providers.CUSTOM,
                        name = id,
                        flavor = ApiFlavor.OpenAi,
                        baseUrl = server.url("/").toString().trimEnd('/'),
                        visionDeclared = vision,
                    ),
                )
            },
        )
        secrets.put(ProviderCatalog.keySlot(id), "sk-$id")
    }

    private fun roles() {
        store.write(
            store.read().let { state ->
                state.copy(
                    roles = RoleChoices(
                        main = ModelRef("acc-main", "m-main"),
                        vision = RoleChoice.Model(ModelRef("acc-vision", "m-vision")),
                        mainFallbacks = listOf(ModelRef("acc-backup", "m-backup")),
                    ),
                )
            },
        )
    }

    private fun snapshots(): ModelSnapshots = ModelSnapshots(
        store = store,
        secrets = secrets,
        depthOf = { role -> if (role == dev.pocketagent.model.ModelRole.Vision) ThinkingDepth.Fast else ThinkingDepth.Deep },
        reasoningLevelOf = reasoning::level,
    )

    private fun sse() = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}\n\n" +
                "data: [DONE]\n\n",
        )

    private fun messages() = listOf(Message(Role.User, listOf(Part.Text("hi")), Author.User))

    @Test
    fun theFirstFreezeSurvivesASettingsChangeAndTheOldCredentialIsThenRefused() = runBlocking<Unit> {
        val mainA = origin()
        val backup = origin()
        val newMain = origin()
        val vision = origin()
        try {
            account(mainA, "acc-main")
            account(backup, "acc-backup")
            account(newMain, "acc-new")
            account(vision, "acc-vision", vision = true)
            roles()
            reasoning.setLevel(ModelRef("acc-main", "m-main"), ReasoningRole.Main, "high")
            reasoning.setLevel(ModelRef("acc-backup", "m-backup"), ReasoningRole.Fallback, "max")
            reasoning.setLevel(ModelRef("acc-vision", "m-vision"), ReasoningRole.Vision, "low")

            val reader = snapshots()
            val frozenSnapshot = reader.snapshot()
            val frozen = RunModels("run-1", reader, frozenSnapshot)

            // The owner changes the main role, the fallback and the main level while the display is being prepared.
            // The old accounts and their keys remain valid, so only the frozen binding prevents a mid-run switch.
            store.setMain("acc-new", "m-new")
            store.setFallback(0, ModelRef("acc-new", "m-new"))
            reasoning.setLevel(ModelRef("acc-main", "m-main"), ReasoningRole.Main, "max")

            // The factory asks by run id and must get the first freeze, not a new read.
            val same = frozenModelsFor("run-1", frozen) { error("a fresh snapshot would be the P1-2 regression") }
            assertSame("the run keeps one frozen model configuration", frozen, same)
            assertEquals("the first freeze still names the old main", "acc-main:m-main", same.snapshot.main.toString())
            assertEquals("and the old fallback", "acc-backup:m-backup", same.snapshot.fallbacks.single().toString())
            assertTrue(
                "a different run is allowed its own read",
                frozenModelsFor("run-2", frozen) { RunModels("run-2", reader, reader.snapshot()) }.runId == "run-2",
            )

            mainA.enqueue(sse())
            val built = MikaModelChain.build(
                snapshot = same.snapshot,
                credentialOf = { binding -> same.snapshots.credentialOf(binding) },
                caps = caps,
            )
            built.complete("system", messages(), emptyList())
            val request = mainA.takeRequest(5, TimeUnit.SECONDS)!!
            val body = JSONObject(request.body.readUtf8())
            assertEquals("the first Mika call uses the first main model", "m-main", body.getString("model"))
            assertEquals("and the main level the snapshot froze", "high", body.getString("reasoning_effort"))
            assertEquals("never the newly selected main", 0, newMain.requestCount)

            // Vision comes from the same freeze: its named level and model, not the current page's.
            var visionSettings: dev.pocketagent.model.ModelSettings? = null
            val access = dev.pocketagent.agent.vision.visionAccessFor(
                same.snapshots,
                same.snapshot,
                create = { settings, _ ->
                    visionSettings = settings
                    object : ChatClient {
                        override fun start(request: ChatRequest): PendingTurn = error("must not ask")
                    }
                },
            )
            val resolved = access.resolve()
            assertTrue("the frozen vision binding resolves: $resolved", resolved is dev.pocketagent.agent.vision.VisionAccess.Resolution.Ready)
            assertNotNull(visionSettings)
            assertEquals("the vision role's own model", "m-vision", visionSettings!!.model)
            assertEquals("and its own named level", "low", visionSettings!!.reasoningLevel)
            assertEquals("and its own depth", ThinkingDepth.Fast, visionSettings!!.thinkingDepth)

            // Removing the bound credential while the owner still has a new main: the frozen binding is refused and
            // the run must not borrow the new main's key or move to it.
            val mainBinding = same.snapshot.main as RoleBinding.Ready
            val fallbackBinding = same.snapshot.fallbacks.single()
            assertTrue(secrets.remove(mainBinding.keySlot!!))
            assertTrue(secrets.remove(fallbackBinding.keySlot!!))
            assertNull("the frozen pair has no credential now", same.snapshots.credentialOf(mainBinding))
            assertNull("and neither does the frozen fallback", same.snapshots.credentialOf(fallbackBinding))

            val refused = MikaModelChain.build(
                snapshot = same.snapshot,
                credentialOf = { binding -> same.snapshots.credentialOf(binding) },
                caps = caps,
            )
            val thrown = runCatching { refused.complete("system", messages(), emptyList()) }.exceptionOrNull()
            assertTrue("the run refuses instead of switching main: $thrown", thrown is ModelError.BadResponse)
            assertEquals("the old main received no second request", 1, mainA.requestCount)
            assertEquals("the frozen fallback was not dialled without a credential", 0, backup.requestCount)
            assertEquals("and the new main was never dialled", 0, newMain.requestCount)
        } finally {
            for (server in listOf(mainA, backup, newMain, vision)) runCatching { server.shutdown() }
        }
    }
}
