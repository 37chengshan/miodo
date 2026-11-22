package dev.pocketagent.voice

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Both cloud shapes against MockWebServer: DeepSeek (one `file` part, no model) and the
 * OpenAI-compatible Whisper shape (`file` + `model` + `response_format`), plus the limits and the
 * error mapping. No test ever needs a real key.
 */
class CloudAsrTest {

    private lateinit var server: MockWebServer
    private val key = "sk-test-asr-key"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun base() = server.url("/").toString().trimEnd('/')

    private fun deepSeek(
        keyProvider: () -> dev.pocketagent.secrets.SpeechCredential? = { dev.pocketagent.secrets.SpeechCredential(key) },
        timeoutMs: Long = 5_000,
    ) = CloudAsr(AsrProviders.DEEPSEEK, base(), null, keyProvider, timeoutMs = timeoutMs)

    private fun openAi(
        provider: String = AsrProviders.OPENAI,
        model: String? = null,
        keyProvider: () -> dev.pocketagent.secrets.SpeechCredential? = { dev.pocketagent.secrets.SpeechCredential(key) },
    ) = CloudAsr(provider, base(), model, keyProvider)

    private fun pcm(milliseconds: Int = 400): ShortArray =
        ShortArray(Wav.RATE * milliseconds / 1000) { (it % 1000 - 500).toShort() }

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)

    /** The one failure a suspend call raised, or a test failure when it succeeded. */
    private suspend fun failure(block: suspend () -> Unit): AsrError {
        try {
            block()
        } catch (e: AsrError) {
            return e
        }
        throw AssertionError("expected an AsrError")
    }

    @Test
    fun deepSeekSendsOnlyTheFilePart() = runBlocking {
        server.enqueue(ok("""{"request_id":"r1","text":"打开微信","duration_ms":900}"""))
        val result = deepSeek().transcribe(pcm())
        assertEquals("打开微信", result.text)
        assertEquals(AsrEngineKind.Cloud(AsrProviders.DEEPSEEK), result.engine)
        assertTrue(result.ms >= 0)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/tools/asr", recorded.path)
        assertEquals("Bearer $key", recorded.getHeader("Authorization"))
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("name=\"file\""))
        assertTrue(body.contains("filename=\"audio.wav\""))
        assertTrue("deepseek takes no model field", !body.contains("name=\"model\""))
        assertTrue("deepseek takes no response_format", !body.contains("name=\"response_format\""))
        assertTrue(body.contains("RIFF"))
    }

    @Test
    fun theOpenAiShapeSendsFileModelAndFormat() = runBlocking {
        server.enqueue(ok("""{"text":"open settings"}"""))
        val result = openAi(model = "whisper-large-v3-turbo", provider = AsrProviders.GROQ).transcribe(pcm())
        assertEquals("open settings", result.text)
        assertEquals(AsrEngineKind.Cloud(AsrProviders.GROQ), result.engine)

        val recorded = server.takeRequest()
        assertEquals("/v1/audio/transcriptions", recorded.path)
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("name=\"file\""))
        assertTrue(body.contains("name=\"model\""))
        assertTrue(body.contains("whisper-large-v3-turbo"))
        assertTrue(body.contains("name=\"response_format\""))
        assertTrue(body.contains("json"))
    }

    @Test
    fun theProviderDefaultModelIsUsedWhenNoneIsSet() = runBlocking {
        server.enqueue(ok("""{"text":"x"}"""))
        openAi(provider = AsrProviders.SILICONFLOW, model = null).transcribe(pcm())
        assertTrue(server.takeRequest().body.readUtf8().contains("FunAudioLLM/SenseVoiceSmall"))
    }

    @Test
    fun limitsAreCheckedBeforeAnyRequest() = runBlocking {
        val tooLong = ShortArray(AsrLimits.MAX_SAMPLES + 1)
        assertEquals(AsrError.TooLong, failure { deepSeek().transcribe(tooLong) })
        assertEquals(0, server.requestCount)

        val empty = deepSeek().transcribe(ShortArray(0))
        assertEquals("", empty.text)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aMissingKeyIsNotConfigured() = runBlocking {
        assertEquals(AsrError.NotConfigured, failure { deepSeek(keyProvider = { null }).transcribe(pcm()) })
        assertEquals(AsrError.NotConfigured, failure { deepSeek(keyProvider = { dev.pocketagent.secrets.SpeechCredential("  ") }).transcribe(pcm()) })
        assertEquals(0, server.requestCount)
    }

    @Test
    fun badKeysMapToBadKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(AsrError.BadKey, failure { deepSeek().transcribe(pcm()) })
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(AsrError.BadKey, failure { deepSeek().transcribe(pcm()) })
    }

    @Test
    fun aKeyWithANewlineIsBadKeyAndNeverEchoesIt() = runBlocking {
        val badKey = "$key\nINJECTED"
        val error = failure { deepSeek(keyProvider = { dev.pocketagent.secrets.SpeechCredential(badKey) }).transcribe(pcm()) }
        assertEquals(AsrError.BadKey, error)
        assertFalse(error.message.orEmpty().contains("sk-test"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun tooLargeMapsToTooLong() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(413))
        assertEquals(AsrError.TooLong, failure { deepSeek().transcribe(pcm()) })
    }

    @Test
    fun rateLimitRetriesOnceThenSucceeds() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        server.enqueue(ok("""{"text":"second time"}"""))
        assertEquals("second time", deepSeek().transcribe(pcm()).text)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun serverErrorsRetryOnce() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(ok("""{"text":"recovered"}"""))
        assertEquals("recovered", deepSeek().transcribe(pcm()).text)
        assertEquals(2, server.requestCount)

        repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
        assertEquals(503, (failure { deepSeek().transcribe(pcm()) } as AsrError.Unexpected).code)
    }

    @Test
    fun aClientErrorIsNotRetried() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"bad audio"}"""))
        assertEquals(400, (failure { deepSeek().transcribe(pcm()) } as AsrError.Unexpected).code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aSlowServerIsATimeout() = runBlocking {
        server.enqueue(ok("""{"text":"late"}""").setBodyDelay(2, TimeUnit.SECONDS))
        assertEquals(AsrError.Timeout, failure { deepSeek(timeoutMs = 300).transcribe(pcm()) })
    }

    @Test
    fun anUnreachableServerIsNetwork() = runBlocking {
        val port = server.port
        server.shutdown()
        val error = failure {
            CloudAsr(AsrProviders.DEEPSEEK, "http://127.0.0.1:$port", null, { dev.pocketagent.secrets.SpeechCredential(key) }).transcribe(pcm())
        }
        assertEquals(AsrError.Network, error)
        assertFalse(error.message.orEmpty().contains(key))
    }

    @Test
    fun aReplyWithoutTextIsUnexpected() = runBlocking {
        server.enqueue(ok("""{"request_id":"r1"}"""))
        assertEquals(200, (failure { deepSeek().transcribe(pcm()) } as AsrError.Unexpected).code)
        server.enqueue(ok("not json"))
        assertEquals(200, (failure { deepSeek().transcribe(pcm()) } as AsrError.Unexpected).code)
    }

    @Test
    fun aServerEchoingTheKeyLeaksNothing() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"Bearer $key rejected"}"""))
        val error = failure { deepSeek().transcribe(pcm()) }
        assertFalse(error.message.orEmpty().contains(key))
        assertFalse(error.toString().contains(key))
    }

    @Test
    fun cancellingTheCallStopsIt() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"text":"x"}""").setBodyDelay(5, TimeUnit.SECONDS)
        }
        val job = launch { deepSeek().transcribe(pcm()) }
        delay(150)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test
    fun theDefaultCloudClientNeverFollowsRedirects() {
        assertFalse(DEFAULT_CLOUD_HTTP.followRedirects)
        assertFalse(DEFAULT_CLOUD_HTTP.followSslRedirects)
    }
}
