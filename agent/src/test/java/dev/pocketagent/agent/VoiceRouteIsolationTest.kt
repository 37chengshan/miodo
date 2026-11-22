package dev.pocketagent.agent

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelPairState
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.ModelKeys
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretStore
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M09: a speech key never travels on a planning, vision or probe request.
 *
 * The leak this prevents is not a crash but a *bill*: a request authorised with the wrong key still goes out, and
 * the first sign of it is a provider rejecting a call or the speech vendor being charged for a plan.
 *
 * The test spies the transport rather than a wrapper, so what it reads is exactly what would have left the phone:
 * URL, headers and body of every request a plan (with an image, i.e. the vision call) and a connection probe
 * would send. The two keys are distinct strings and the speech one is checked for in the whole recording.
 */
class VoiceRouteIsolationTest {

    private val planKey = "sk-PLAN-aaa-111"
    private val speechKey = "sk-SPEECH-bbb-222"

    /** Records every request, then refuses it: nothing leaves, and the recording is what the test reads. */
    private class Spy : Interceptor {
        class Seen(val url: String, val auth: String?, val headers: String, val body: String)

        val seen = mutableListOf<Seen>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val body = request.body?.let { writer ->
                Buffer().also { writer.writeTo(it) }.readUtf8()
            }.orEmpty()
            seen += Seen(request.url.toString(), request.header("Authorization"), request.headers.toString(), body)
            throw IOException("spy: the request was recorded and never sent")
        }

        fun everything(): String = seen.joinToString("\n---\n") { "${it.url}\n${it.headers}\n${it.body}" }
    }

    private fun secrets(): SecretStore {
        val store = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
        store.put(SecretStore.LLM, planKey)
        store.put(SecretStore.ASR, speechKey)
        return store
    }

    private fun config(baseUrl: String): ModelConfigStore {
        val prefs = MemoryKeyValueStore()
        val config = ModelConfigStore(prefs)
        config.save(Providers.CUSTOM, baseUrl, "test-model")
        return config
    }

    @Test
    fun voiceSecretNeverLeavesViaPlannerClient() {
        val secrets = secrets()
        // The two slots are readable, and they are different keys — the rest of the test would pass vacuously
        // otherwise.
        assertEquals(planKey, secrets.get(SecretStore.LLM))
        assertEquals(speechKey, secrets.get(SecretStore.ASR))

        val spy = Spy()
        val wire = OkHttpClient.Builder().addInterceptor(spy).build()
        val config = config("https://planner.example.invalid/v1")
        // The production path: the pair comes from the two stores, and the credential is whatever the pair
        // carries — not a string this test chose.
        val ready = ModelPair.state(config, secrets) as ModelPairState.Ready
        assertEquals("the pair carries the planning slot", planKey, ready.pair.key.value)
        val pair = ready.pair
        val client = ProviderClients.create(pair.settings, pair.key, wire = wire)

        // A plan-shaped request with an image part: the same client is what the vision path uses.
        val request = ChatRequest(
            model = pair.settings.model,
            messages = listOf(
                Message.System("system"),
                Message.User(listOf(Part.Text("look at this"), Part.Image(byteArrayOf(1, 2, 3)))),
            ),
            tools = emptyList(),
            stream = false,
        )
        runCatching { client.start(request).await() }

        assertTrue("the request must have been recorded", spy.seen.isNotEmpty())
        val recorded = spy.everything()
        assertFalse("the speech key must never be on a planning request", recorded.contains(speechKey))
        // The positive half, read from the header field itself: a recording empty of credentials must not let the
        // assertion above pass for the wrong reason.
        assertEquals("the planning key authorises the plan", "Bearer $planKey", spy.seen.first().auth)
        assertFalse("no header carries the speech key", spy.seen.first().headers.contains(speechKey))
        assertFalse("no body carries the speech key", spy.seen.first().body.contains(speechKey))

        // The probe (the settings page's "test connection") is built from the same slot.
        val credential = ModelKeys.planner(secrets)
        assertNotNull("a readable chat slot yields a planning credential", credential)
        assertEquals(planKey, credential!!.value)
        val spec = ProviderClients.requestSpec(Providers.spec(pair.settings.provider), credential)
        val builder = Request.Builder()
        spec.applyHeaders(builder)
        val probeBody = spec.encode(request)
        val probe = builder.url("https://probe.example.invalid/${spec.endpointPath(pair.settings.model)}").build()
        assertFalse("the probe URL must not carry it", probe.url.toString().contains(speechKey))
        assertFalse("the probe body must not carry it", probeBody.contains(speechKey))
        // Read the header itself: OkHttp's `Headers.toString()` masks Authorization (that is also why the
        // recording above compares the header value rather than the printed map).
        assertEquals("the probe is authorised with the planning key", "Bearer $planKey", probe.header("Authorization"))
        assertEquals("and never with the speech one", "Bearer $planKey", probe.header("Authorization"))
    }

    @Test
    fun aSpeechCredentialIsItsOwnTypeAndPrintsNothing() {
        // The type is the isolation: a speech key cannot be handed to anything that takes a planning credential.
        // What this pins is that neither type ever prints its value, so a log line cannot leak one either.
        assertFalse(
            "a planning credential must not print its value",
            PlannerCredential(planKey).toString().contains(planKey),
        )
        assertFalse(
            "a speech credential must not print its value",
            dev.pocketagent.secrets.SpeechCredential(speechKey).toString().contains(speechKey),
        )
        assertEquals(planKey, PlannerCredential(planKey).value)
    }
}
