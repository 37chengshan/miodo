package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ProviderList
import dev.pocketagent.model.ProviderListStore
import dev.pocketagent.model.ProviderProfile
import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1e: who the picture goes to, resolved from the app's own settings with no credential in the code.
 *
 * The failure this prevents is sending a screenshot to a model that cannot see it "to find out": that is a real
 * call, a real screen out of the phone, and a protocol error the owner cannot act on. Capability is declared —
 * `vision` on a provider profile, or the preset table for the single-model setting — and an undeclared provider is
 * never tried.
 */
class VisionRuntimeTest {

    private val store = MemoryKeyValueStore()
    private val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
    private val listStore = ProviderListStore(store, secrets)
    private val config = ModelConfigStore(store)

    private class FakeClient : ChatClient {
        val requests = mutableListOf<ChatRequest>()
        override fun start(request: ChatRequest): PendingTurn {
            requests += request
            val turn = Turn("Yes", null, emptyList(), StopReason.EndTurn, Usage(1, 1, 0, 0), 1)
            return object : PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() {}
            }
        }
    }

    private class Factory {
        val created = mutableListOf<Pair<ModelSettings, String>>()
        val client = FakeClient()
        val create: (ModelSettings, String) -> ChatClient = { settings, key ->
            created += settings to key
            client
        }
    }

    private fun profile(id: String, vision: Boolean, model: String = "m-$id") = ProviderProfile(
        id = id,
        name = id,
        flavor = ApiFlavor.OpenAi,
        baseUrl = "https://$id.example/v1",
        model = model,
        vision = vision,
    )

    private fun runtime(factory: Factory = Factory()) = VisionRuntime(
        providers = listStore,
        config = config,
        secrets = secrets,
        createClient = factory.create,
    )

    private fun ready(factory: Factory = Factory()): VisionRuntime.Resolution.Ready =
        runtime(factory).resolve() as VisionRuntime.Resolution.Ready

    @Test
    fun `the first vision profile in the owners order is the one asked`() {
        val textOnly = profile("a", vision = false)
        val seeing = profile("b", vision = true)
        val alsoSeeing = profile("c", vision = true)
        listStore.write(ProviderList(listOf(textOnly, seeing, alsoSeeing)))
        listStore.putKey(seeing, "sk-secret-b")
        listStore.putKey(alsoSeeing, "sk-secret-c")
        val factory = Factory()

        val chosen = ready(factory)
        chosen.ask("where is it", ByteArray(3))

        assertEquals("b/m-b", chosen.label)
        assertEquals("https://b.example/v1", factory.created.single().first.baseUrl)
        assertEquals("m-b", factory.created.single().first.model)
        assertEquals("the key of the chosen profile, from its own store", "sk-secret-b", factory.created.single().second)
        assertEquals("m-b", factory.client.requests.single().model)
    }

    @Test
    fun `the request is one user message carrying the words and the png`() {
        val seeing = profile("b", vision = true)
        listStore.write(ProviderList(listOf(seeing)))
        listStore.putKey(seeing, "sk-secret-b")
        val factory = Factory()
        val picture = ByteArray(17) { it.toByte() }

        ready(factory).ask("find the switch", picture)

        val request = factory.client.requests.single()
        assertEquals(1, request.messages.size)
        val parts = (request.messages.single() as Message.User).parts
        assertEquals(2, parts.size)
        assertEquals("find the switch", (parts[0] as Part.Text).text)
        val image = parts[1] as Part.Image
        assertEquals("image/png", image.mime)
        assertEquals("the bytes are the screenshot, not a re-encode", picture.size, image.bytes.size)
        assertTrue(picture.contentEquals(image.bytes))
        assertTrue("one tool-less question", request.tools.isEmpty())
        assertFalse(request.stream)
        assertEquals(VisionClient.DEFAULT_TIMEOUT_MS, request.timeoutMs)
    }

    @Test
    fun `a list of text only providers sends nothing`() {
        listStore.write(ProviderList(listOf(profile("a", vision = false), profile("c", vision = false))))
        val factory = Factory()

        assertEquals(
            VisionRuntime.Resolution.None(VisionProviders.Unavailable.NO_VISION_PROVIDER),
            runtime(factory).resolve(),
        )
        assertTrue("a text-only provider is never tried with a picture", factory.created.isEmpty())
    }

    @Test
    fun `a vision profile without a readable key says no key`() {
        val seeing = profile("b", vision = true)
        listStore.write(ProviderList(listOf(seeing)))
        val factory = Factory()

        assertEquals(
            VisionRuntime.Resolution.None(VisionProviders.Unavailable.NO_KEY),
            runtime(factory).resolve(),
        )
        assertTrue(factory.created.isEmpty())
    }

    @Test
    fun `a keyless vision profile is asked without a credential`() {
        val seeing = profile("open-design", vision = true).copy(keyless = true)
        listStore.write(ProviderList(listOf(seeing)))
        val factory = Factory()

        ready(factory).ask("where", ByteArray(1))

        assertEquals("", factory.created.single().second)
    }

    @Test
    fun `the single configured vision provider is used when no list exists`() {
        config.save(Providers.OPENAI, "https://api.openai.com/v1", "gpt-4o-mini")
        secrets.put(SecretStore.LLM, "sk-legacy")
        val factory = Factory()

        val chosen = ready(factory)
        chosen.ask("where", ByteArray(1))

        assertEquals("openai/gpt-4o-mini", chosen.label)
        assertEquals("sk-legacy", factory.created.single().second)
        assertEquals("gpt-4o-mini", factory.client.requests.single().model)
    }

    @Test
    fun `the single configured text only provider is never tried with a picture`() {
        config.save(Providers.DEEPSEEK, "https://api.deepseek.com", "deepseek-chat")
        secrets.put(SecretStore.LLM, "sk-legacy")
        val factory = Factory()

        assertEquals(
            VisionRuntime.Resolution.None(VisionProviders.Unavailable.NO_VISION_PROVIDER),
            runtime(factory).resolve(),
        )
        assertTrue(factory.created.isEmpty())
    }

    @Test
    fun `nothing configured says no provider`() {
        assertEquals(
            VisionRuntime.Resolution.None(VisionProviders.Unavailable.NO_PROVIDER),
            runtime(Factory()).resolve(),
        )
    }

    @Test
    fun `no label or description carries a key`() {
        val seeing = profile("b", vision = true)
        listStore.write(ProviderList(listOf(seeing)))
        listStore.putKey(seeing, "sk-do-not-print-me")
        val chosen = ready(Factory())
        assertFalse(chosen.toString().contains("sk-do-not-print-me"))
        assertTrue(chosen.toString().contains("b/m-b"))
    }
}
