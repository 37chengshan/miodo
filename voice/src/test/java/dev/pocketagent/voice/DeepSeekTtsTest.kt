package dev.pocketagent.voice

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [DeepSeekTts] against MockWebServer: streaming order, the stopping rules, status mapping,
 * truncation and the key never leaving the request header. Each test names one behaviour; the
 * mutation table in VOICE-TTS-REPORT.md says which line of the implementation it guards.
 *
 * Streaming needs control over *when* bytes arrive, which is what `setChunkedBody` +
 * `throttleBody`/`setBodyDelay`/`DISCONNECT_DURING_RESPONSE_BODY` give: a slow, paced, or cut reply.
 */
class DeepSeekTtsTest {

    private lateinit var server: MockWebServer
    private val key = "sk-tts-secret-key"
    private val audioType = "audio/pcm; rate=24000; encoding=signed-integer; bits=16; channels=1"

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

    private fun tts(
        sinks: RecordingSinks = RecordingSinks(),
        keyProvider: () -> dev.pocketagent.secrets.SpeechCredential? = { dev.pocketagent.secrets.SpeechCredential(key) },
        http: OkHttpClient = client(),
    ) = DeepSeekTts(baseUrl = base(), key = keyProvider, http = http, sinks = sinks)

    private fun pcm(frames: Int, amplitude: Short = 900): ByteArray = pcmBytes(*constantPcm(frames, amplitude))

    private fun client(readMs: Long = 4_000) = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(readMs, TimeUnit.MILLISECONDS)
        .readTimeout(readMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readMs, TimeUnit.MILLISECONDS)
        .build()

    /** One chunked reply; [bytesPerPeriod]/[periodMs] pace it, [delayMs] holds the first byte back. */
    private fun reply(
        body: ByteArray,
        rate: Int = 24_000,
        status: Int = 200,
        type: String? = null,
        delayMs: Long = 0,
        bytesPerPeriod: Long = 0,
        periodMs: Long = 50,
        truncate: Boolean = false,
    ): MockResponse {
        val contentType = type ?: "audio/pcm; rate=$rate; encoding=signed-integer; bits=16; channels=1"
        val response = MockResponse().setResponseCode(status).setHeader("Content-Type", contentType)
        if (truncate) {
            // Headers, then the socket dies inside the body: what a cut-off sentence looks like.
            return response
                .setChunkedBody(Buffer().write(body), 1024)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        response.setChunkedBody(Buffer().write(body), if (bytesPerPeriod > 0) 512 else 16 * 1024)
        if (bytesPerPeriod > 0) response.throttleBody(bytesPerPeriod, periodMs, TimeUnit.MILLISECONDS)
        if (delayMs > 0) response.setBodyDelay(delayMs, TimeUnit.MILLISECONDS)
        return response
    }

    private fun request(): RecordedRequest = server.takeRequest(10, TimeUnit.SECONDS)
        ?: throw AssertionError("no request reached the server")

    private fun json(request: RecordedRequest): JSONObject = JSONObject(request.body.readUtf8())

    @Test
    fun theRequestShapeIsTheDocumentedOne() {
        server.enqueue(reply(pcm(48)))
        awaitTerminal(tts().speak("你好，猫在这里", "tide"))

        val recorded = request()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/tools/tts", recorded.path)
        assertEquals("Bearer $key", recorded.getHeader("Authorization"))
        assertEquals("application/json; charset=utf-8", recorded.getHeader("Content-Type"))
        val body = json(recorded)
        assertEquals("你好，猫在这里", body.getString("text"))
        assertEquals("tide", body.getString("voice_id"))
        assertEquals("pcm", body.getString("format"))
    }

    @Test
    fun theVoiceDefaultsToStella() {
        server.enqueue(reply(pcm(48)))
        awaitTerminal(tts().speak("嗯"))
        assertEquals("stella", json(request()).getString("voice_id"))
    }

    @Test
    fun emptyTextFinishesWithoutARequest() {
        val sinks = RecordingSinks()
        val playback = tts(sinks).speak("   ")
        assertEquals(PlaybackState.Done, playback.state.value)
        assertEquals(0, server.requestCount)
        assertTrue(sinks.created.isEmpty())
    }

    @Test
    fun aMissingKeyIsNoKeyAndNoRequest() {
        val playback = tts(keyProvider = { null }).speak("你好")
        assertEquals(PlaybackState.Failed(TtsErrorKind.NoKey), playback.state.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theSampleRateComesFromTheContentType() {
        val sinks = RecordingSinks()
        server.enqueue(reply(pcm(240), rate = 16_000))
        awaitTerminal(tts(sinks).speak("采样率"))
        assertEquals(listOf(16_000), sinks.rates)
    }

    @Test
    fun theDocumentedTwentyFourKilohertzIsUsedWhenTheHeaderSaysSo() {
        val sinks = RecordingSinks()
        server.enqueue(reply(pcm(240), rate = 24_000))
        awaitTerminal(tts(sinks).speak("采样率"))
        assertEquals(listOf(24_000), sinks.rates)
    }

    @Test
    fun aContentTypeWithoutARateFallsBackToTheServiceDefault() {
        val sinks = RecordingSinks()
        server.enqueue(reply(pcm(96), type = "audio/pcm"))
        awaitTerminal(tts(sinks).speak("嗯"))
        assertEquals(listOf(24_000), sinks.rates)
    }

    @Test
    fun audioIsWrittenWhileItArrivesNotAfterTheWholeReply() {
        val sinks = RecordingSinks(autoRender = false)
        // 480 frames paced at half the body per period: the first half lands ~600 ms before the last.
        server.enqueue(reply(pcm(960), bytesPerPeriod = pcm(480).size.toLong(), periodMs = 600))
        val playback = tts(sinks).speak("边读边写")
        val deadline = System.nanoTime() + 6_000_000_000L
        while (sinks.created.isEmpty() || sinks.last.writtenFrames() == 0L) {
            if (System.nanoTime() > deadline) throw AssertionError("no frame reached the sink")
            Thread.sleep(2)
        }
        val partial = sinks.last.writtenFrames()
        assertTrue("the first period is in the sink while the rest is still on the wire: $partial",
            partial in 1..959)
        assertEquals(PlaybackState.Playing, playback.state.value)
        awaitTerminal(playback)
        assertEquals(960L, sinks.last.writtenFrames())
    }

    @Test
    fun levelFollowsTheRenderedPositionNotTheDownload() {
        val sinks = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(2_400, 16_000)))
        val playback = tts(sinks).speak("电平")
        awaitState(playback, description = "everything written") {
            sinks.created.isNotEmpty() && sinks.last.queuedFrames() == 2_400L
        }
        assertEquals("arrived but not rendered: the bar must stay flat", 0f, playback.level.value, 0.0001f)
        sinks.last.render(1_200)
        val deadline = System.nanoTime() + 3_000_000_000L
        while (playback.level.value <= 0f && System.nanoTime() < deadline) Thread.sleep(2)
        assertTrue("a rendered chunk moves the bar: ${playback.level.value}", playback.level.value > 0f)
        sinks.last.render(1_200)
        assertEquals(PlaybackState.Done, awaitTerminal(playback, timeoutMs = 10_000))
        assertEquals("the tail is silent again", 0f, playback.level.value, 0.0001f)
    }

    @Test
    fun stopIsIdempotentAndSilencesImmediately() {
        val sinks = RecordingSinks(autoRender = false, writeDelayMs = 5)
        server.enqueue(reply(pcm(24_000), bytesPerPeriod = 6_000, periodMs = 40))
        val playback = tts(sinks).speak("停止")
        awaitState(playback, description = "playing") { it == PlaybackState.Playing }
        val sink = sinks.last
        playback.stop()
        assertEquals(PlaybackState.Stopped, playback.state.value)
        assertEquals(1, sink.flushCount)
        playback.stop()
        playback.stop()
        assertEquals("stop is idempotent", 1, sink.flushCount)
    }

    @Test
    fun noFrameIsWrittenAfterStop() {
        val sinks = RecordingSinks(autoRender = false, writeDelayMs = 2)
        server.enqueue(reply(pcm(24_000), bytesPerPeriod = 6_000, periodMs = 40))
        val playback = tts(sinks).speak("停止后不写旧帧")
        awaitState(playback, description = "playing") { it == PlaybackState.Playing }
        val sink = sinks.last
        playback.stop()
        val writtenAtStop = sink.writtenFrames()
        Thread.sleep(300)
        assertEquals("no write may start after the flush", 0, sink.writesAfterFlush)
        assertEquals(
            "frames that landed after the flush are dropped, like a real AudioTrack",
            writtenAtStop,
            sink.writtenFrames(),
        )
        assertEquals(1, sink.flushCount)
        assertEquals(PlaybackState.Stopped, playback.state.value)
    }

    @Test
    fun stopCancelsAnHttpCallThatIsStillStreaming() {
        val sinks = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(48_000), bytesPerPeriod = 2_400, periodMs = 100))
        val playback = tts(sinks).speak("取消")
        awaitState(playback, description = "playing") { it == PlaybackState.Playing }
        val started = System.nanoTime()
        playback.stop()
        val stoppedIn = (System.nanoTime() - started) / 1_000_000L
        assertEquals(PlaybackState.Stopped, playback.state.value)
        assertTrue("stop must not wait for the server: ${stoppedIn}ms", stoppedIn < 1_000)
    }

    @Test
    fun aCutAfterAudioIsTruncatedNotUnexpected() {
        val sinks = RecordingSinks()
        server.enqueue(reply(pcm(24_000), truncate = true))
        val end = awaitTerminal(tts(sinks).speak("断流"))
        assertEquals(PlaybackState.Failed(TtsErrorKind.Truncated), end)
        assertTrue("some audio did play first", sinks.last.writtenFrames() > 0)
    }

    @Test
    fun aFirstByteTimeoutIsReportedBeforeAnyFrame() {
        server.enqueue(reply(pcm(96), delayMs = 1_500))
        val sinks = RecordingSinks()
        val playback = tts(sinks, http = client(readMs = 300)).speak("首包超时")
        assertEquals(PlaybackState.Failed(TtsErrorKind.FirstByteTimeout), awaitTerminal(playback))
        assertEquals("no frame may reach the speaker", 0L, sinks.created.sumOf { it.writtenFrames() })
    }

    @Test
    fun aPartialLastSampleIsDroppedNotGuessed() {
        val sinks = RecordingSinks()
        server.enqueue(reply(byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70)))
        awaitTerminal(tts(sinks).speak("半帧"))
        assertEquals(3L, sinks.last.writtenFrames())
        assertEquals(3, sinks.last.allSamples().size)
    }

    @Test
    fun aSampleSplitAcrossChunksIsReassembled() {
        val sinks = RecordingSinks()
        // 0x1234 and 0x7856, with the chunk boundary inside the first sample.
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", audioType)
                .setChunkedBody(Buffer().write(byteArrayOf(0x34, 0x12, 0x56, 0x78)), 1),
        )
        awaitTerminal(tts(sinks).speak("跨界样本"))
        val samples = sinks.last.allSamples()
        assertEquals(2, samples.size)
        assertEquals(0x1234.toShort(), samples[0])
        assertEquals(0x7856.toShort(), samples[1])
    }

    @Test
    fun statusCodesMapToTheKindsTheUiNames() {
        val cases = listOf(
            401 to TtsErrorKind.BadKey,
            403 to TtsErrorKind.BadKey,
            429 to TtsErrorKind.RateLimited,
            500 to TtsErrorKind.ServerError,
            503 to TtsErrorKind.ServerError,
            400 to TtsErrorKind.Unexpected,
            404 to TtsErrorKind.Unexpected,
        )
        for ((code, kind) in cases) {
            server.enqueue(
                MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
                    .setBody("""{"error":"nope"}"""),
            )
            assertEquals("HTTP $code", PlaybackState.Failed(kind, code), awaitTerminal(tts().speak("状态 $code")))
        }
    }

    @Test
    fun aJsonBodyWherePcmWasPromisedIsUnexpected() {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"error":"bad voice"}"""),
        )
        assertEquals(PlaybackState.Failed(TtsErrorKind.Unexpected, 200), awaitTerminal(tts().speak("协议")))
    }

    @Test
    fun stereoOrEightBitPcmIsRejectedRatherThanPlayedAsNoise() {
        for (type in listOf("audio/pcm; rate=24000; channels=2", "audio/pcm; rate=24000; bits=8")) {
            server.enqueue(reply(pcm(48), type = type))
            assertEquals(type, PlaybackState.Failed(TtsErrorKind.Unexpected, 200), awaitTerminal(tts().speak("格式")))
        }
    }

    @Test
    fun anUnreachableServerIsNetwork() {
        val dead = tts()
        server.shutdown()
        assertEquals(PlaybackState.Failed(TtsErrorKind.Network), awaitTerminal(dead.speak("网络")))
    }

    @Test
    fun noFailureCarriesTheKey() {
        server.enqueue(
            MockResponse().setResponseCode(401).setHeader("X-Echo", "Bearer $key")
                .setBody("""{"error":"invalid key $key"}"""),
        )
        val failed = awaitTerminal(tts().speak("脱敏")) as PlaybackState.Failed
        val text = "$failed ${failed.kind} ${failed.code}"
        assertFalse("the state must not carry the key", text.contains(key))
        assertFalse(text.contains("Bearer"))
        assertFalse(text.contains("sk-"))
    }

    @Test
    fun aKeyWithControlBytesIsNoKeyAndNeverAppearsInAnException() {
        val broken = "sk-bad\nkey"
        val end = awaitTerminal(tts(keyProvider = { dev.pocketagent.secrets.SpeechCredential(broken) }).speak("坏 key"))
        assertEquals(PlaybackState.Failed(TtsErrorKind.NoKey), end)
        assertFalse(end.toString().contains(broken))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aPastedEndpointIsNormalizedToTheBasePlusToolsTts() {
        server.enqueue(reply(pcm(48)))
        val engine = DeepSeekTts(
            baseUrl = base() + "/v1/tools/tts",
            key = { dev.pocketagent.secrets.SpeechCredential(key) },
            http = client(),
            sinks = RecordingSinks(),
        )
        awaitTerminal(engine.speak("粘贴"))
        assertEquals("/v1/tools/tts", request().path)
    }

    @Test
    fun theBaseUrlIsNormalizedTheSameWayAsTheChatPage() {
        for (raw in listOf(
            "https://api.deepseek.com",
            "https://api.deepseek.com/",
            "https://api.deepseek.com/v1",
            "https://api.deepseek.com/v1/",
            "https://api.deepseek.com/v1/tools/tts",
            "https://api.deepseek.com/tools/tts",
            "  https://api.deepseek.com  ",
            null,
            "",
        )) {
            assertEquals("$raw", "https://api.deepseek.com/v1/tools/tts", TtsEndpoint.url(raw))
        }
        assertEquals("http://10.0.2.2:8080/v1/tools/tts", TtsEndpoint.url("http://10.0.2.2:8080"))
    }

    @Test
    fun doneOnlyAfterTheLastWrittenFramePlayed() {
        val sinks = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(1_200, 400)))
        val playback = tts(sinks).speak("播完")
        awaitState(playback, description = "written, not rendered") {
            sinks.created.isNotEmpty() && sinks.last.queuedFrames() == 1_200L
        }
        Thread.sleep(80)
        assertEquals("Done must wait for the speaker", PlaybackState.Playing, playback.state.value)
        sinks.last.render(600)
        Thread.sleep(80)
        assertEquals("half rendered is still playing", PlaybackState.Playing, playback.state.value)
        sinks.last.render(600)
        assertEquals(PlaybackState.Done, awaitTerminal(playback))
        assertEquals(0f, playback.level.value, 0.0001f)
    }

    @Test
    fun aSentenceThatWasAcceptedButNeverRenderedIsNotDone() {
        // The track took every frame and rendered none: the user heard silence, so this is a
        // fallback-eligible failure, not a finished sentence. Reporting Done would leave the caller
        // believing the cat spoke.
        val sinks = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(2_400, 500)))
        val end = awaitTerminal(tts(sinks).speak("没渲染"), timeoutMs = 15_000)
        assertEquals(PlaybackState.Failed(TtsErrorKind.Unexpected), end)
        assertTrue("the frames were accepted, just not rendered", sinks.last.writtenFrames() > 0)
    }

    @Test
    fun aSentenceCutAfterItStartedRenderingIsTruncated() {
        // Half the frames render, then the track stops consuming: the sentence was heard and cut.
        val sinks = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(2_400, 500)))
        val playback = tts(sinks).speak("播一半")
        awaitState(playback, description = "written") {
            sinks.created.isNotEmpty() && sinks.last.queuedFrames() == 2_400L
        }
        sinks.last.render(800)
        val end = awaitTerminal(playback, timeoutMs = 15_000)
        assertEquals(PlaybackState.Failed(TtsErrorKind.Truncated), end)
    }

    @Test
    fun aTrackThatNeverConsumesDoesNotHoldThePlaybackOpen() {
        val frozen = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(24_000, 500)))
        val started = System.nanoTime()
        val end = awaitTerminal(tts(frozen).speak("没有输出"), timeoutMs = 10_000)
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals("silence is a failure the router may recover from", PlaybackState.Failed(TtsErrorKind.Unexpected), end)
        assertTrue("a dead output must not cost the whole drain budget: ${tookMs}ms", tookMs < 4_000)
    }

    @Test
    fun aDeadSinkFailsTheSentenceInsteadOfHanging() {
        // The device takes no audio at all (route gone, track refused): writing must end in a state,
        // not in a wedged worker thread that never publishes anything.
        server.enqueue(reply(pcm(24_000, 600)))
        val dead = RecordingSinks(autoRender = false, acceptsWrites = false)
        val started = System.nanoTime()
        val end = awaitTerminal(tts(dead).speak("没有输出"), timeoutMs = 8_000)
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(PlaybackState.Failed(TtsErrorKind.Unexpected), end)
        assertTrue("no hung thread waiting for a track that never consumes: ${tookMs}ms", tookMs < 5_000)
    }

    @Test
    fun theSinkIsReleasedOnEveryOutcome() {
        server.enqueue(reply(pcm(48)))
        val sinks = RecordingSinks()
        awaitTerminal(tts(sinks).speak("正常"))
        assertTrue("a finished sentence releases its track", sinks.last.releaseCount >= 1)
    }

    @Test
    fun aFailedAttemptReleasesTheTrackToo() {
        val sinks = RecordingSinks()
        server.enqueue(MockResponse().setResponseCode(500))
        awaitTerminal(tts(sinks).speak("失败"))
        assertTrue(sinks.created.isEmpty() || sinks.created.all { it.releaseCount >= 1 })
    }
}
