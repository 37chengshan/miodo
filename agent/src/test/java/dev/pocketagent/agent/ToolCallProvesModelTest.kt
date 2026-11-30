package dev.pocketagent.agent

import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.VerifiedModelRecorder
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 11-29 22:00 walk: the model page said 已连通 · 工具调用未测 after runs that really used tool calls.
 *
 * [ProviderAccount.verifiedModels] was written by a real answer ([VerifiedModelRecorder.note]); the stronger
 * [ProviderAccount.toolVerifiedModels] was written only by the page's own probe. A tool call the provider returned,
 * dispatched by the run, is exactly what that probe tests, so a real one has to record it too — otherwise the page
 * keeps asking the owner to prove something the run has already proven.
 */
class ToolCallProvesModelTest {

    private class Fixture : AutoCloseable {
        val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
        val store = ProviderSettingsStore(MemoryKeyValueStore(), secrets)
        override fun close() = Unit
    }

    private fun fixture(): Fixture = Fixture().also { f ->
        f.secrets.put("llm.profile.acc", "sk-test")
        f.store.write(
            ModelSettingsState(
                accounts = listOf(
                    ProviderAccount(
                        id = "acc",
                        providerId = "custom",
                        name = "Mine",
                        flavor = ApiFlavor.Anthropic,
                        baseUrl = "https://acc.example",
                        models = listOf(CachedModel("m")),
                        typedModels = setOf("m"),
                    ),
                ),
                roles = RoleChoices(main = ModelRef("acc", "m")),
            ),
        )
    }

    private fun binding(f: Fixture): RoleBinding.Ready {
        val account = f.store.read().accounts.single()
        return RoleBinding.Ready(
            accountId = account.id,
            modelId = "m",
            keySlot = account.keySlot,
            providerId = account.wireId,
            baseUrl = account.baseUrl,
            vision = null,
            thinkingDepth = null,
            configEpoch = account.configEpoch,
        )
    }

    @Test
    fun aRealToolCallWritesTheToolProofThePageWaitsFor() {
        fixture().use { f ->
            val recorder = VerifiedModelRecorder(f.store)
            assertTrue("a tool call is a proof", recorder.noteTools(binding(f)))
            val account = f.store.read().accounts.single()
            assertTrue("the page's stronger status must be satisfied: ${account.toolVerifiedModels}", "m" in account.toolVerifiedModels)
            assertTrue("and the connection mark comes with it", "m" in account.verifiedModels)
            assertFalse("a second call in the same process writes nothing", recorder.noteTools(binding(f)))
        }
    }

    @Test
    fun proseAloneStillDoesNotClaimAToolProof() {
        fixture().use { f ->
            val recorder = VerifiedModelRecorder(f.store)
            assertTrue(recorder.note(binding(f)))
            assertTrue(
                "a text answer is not a tool proof",
                f.store.read().accounts.single().toolVerifiedModels.isEmpty(),
            )
        }
    }

    @Test
    fun theMikaPathRecordsTheToolProofFromItsOwnCallback() {
        // Wiring, not behaviour: the callback is where a real run's tool calls arrive. It must route a tool-call
        // reply to the stronger mark, or noteTools never runs in production.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val callback = source.substringAfter("onEvent = { member, event ->").substringBefore("// M9: the book's half")
        assertTrue(
            "a tool call from the real loop must record the tool proof: $callback",
            callback.contains("event.toolCalls.isNotEmpty()") && callback.contains("verification.noteTools(member)"),
        )
    }
}
