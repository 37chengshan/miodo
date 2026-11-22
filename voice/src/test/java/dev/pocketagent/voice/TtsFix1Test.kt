package dev.pocketagent.voice

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * FIX1: the seven high findings from the OCR review of `e5c4b86`.
 *
 * Each test names the defect it exists to catch, and the mutation table in the report says what stops
 * working when the corresponding fixing line is removed.
 */
class TtsFix1Test {

    private lateinit var server: MockWebServer
    private val key = "sk-fix1"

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

    private fun client(readMs: Long = 4_000) = okhttp3.OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(readMs, TimeUnit.MILLISECONDS)
        .readTimeout(readMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readMs, TimeUnit.MILLISECONDS)
        .build()

    private fun pcm(frames: Int, amplitude: Short = 800): ByteArray = pcmBytesOf(constantPcm(frames, amplitude))

    private fun pcmBytesOf(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (index in samples.indices) {
            out[index * 2] = (samples[index].toInt() and 0xFF).toByte()
            out[index * 2 + 1] = ((samples[index].toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun reply(body: ByteArray, delayMs: Long = 0, chunk: Int = 16 * 1024): MockResponse {
        val response = MockResponse().setResponseCode(200)
            .setHeader("Content-Type", "audio/pcm; rate=24000; bits=16; channels=1")
            .setChunkedBody(Buffer().write(body), chunk)
        if (delayMs > 0) response.setBodyDelay(delayMs, TimeUnit.MILLISECONDS)
        return response
    }

    private fun tts(sinks: AudioSinkFactory, http: okhttp3.OkHttpClient = client()) =
        DeepSeekTts(baseUrl = base(), key = { dev.pocketagent.secrets.SpeechCredential(key) }, http = http, sinks = sinks)

    // ---- high 1: stop() must not wait for writeLock -----------------------------------------

    @Test
    fun stopReturnsImmediatelyEvenWhenTheSinkIsStalledInsideAWrite() {
        // A sink whose write blocks for 2 s: the old stop() held writeLock around it and could not
        // cancel, flush or publish until the write returned.
        val stalled = StallingSink(blockMs = 2_000)
        server.enqueue(reply(pcm(48_000), chunk = 512))
        val playback = tts({ stalled }).speak("卡住的写")
        while (!stalled.writing) Thread.sleep(2)

        val started = System.nanoTime()
        playback.stop()
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(PlaybackState.Stopped, playback.state.value)
        assertTrue("stop must not wait for the sink: ${tookMs}ms", tookMs < 500)
        assertEquals("the flush still happened", 1, stalled.flushes)
    }

    @Test
    fun aStoppedPlaybackCanNeverBecomeDoneOrPlaying() {
        val sinks = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(96_000), chunk = 512))
        val playback = tts(sinks).speak("停止后不再变")
        awaitState(playback, description = "playing") { it == PlaybackState.Playing }
        playback.stop()
        // Whatever the worker was doing, none of these may appear afterwards.
        repeat(40) {
            Thread.sleep(5)
            val state = playback.state.value
            assertFalse("state became $state after stop", state == PlaybackState.Done)
            assertFalse("state became $state after stop", state == PlaybackState.Playing)
            assertTrue("state became $state after stop", state is PlaybackState.Failed || state == PlaybackState.Stopped)
        }
        assertEquals(PlaybackState.Stopped, playback.state.value)
        assertEquals("a stopped playback never leaves a level", 0f, playback.level.value, 0f)
    }

    // ---- high 2: the playback head is cumulative and wraps at 2^32 ---------------------------

    @Test
    fun aSentenceLongerThanOneBufferStillTracksItsHead() {
        val sinks = RecordingSinks(autoRender = false)
        // 4 buffers' worth in the fake (its head advances with render()); the counter must not stop.
        server.enqueue(reply(pcm(4_000, 300)))
        val playback = tts(sinks).speak("长句")
        awaitState(playback, description = "written") {
            sinks.created.isNotEmpty() && sinks.last.queuedFrames() == 4_000L
        }
        sinks.last.render(4_000)
        assertEquals(PlaybackState.Done, awaitTerminal(playback, timeoutMs = 10_000))
        assertEquals(4_000L, sinks.last.headFrames())
    }

    // ---- high 3: a short write must not drop the suffix -------------------------------------

    @Test
    fun aShortWriteIsRetriedWithTheUnwrittenSuffix() {
        // The sink accepts at most 100 frames per call: every chunk needs several calls, and a driver
        // that advanced past the unwritten part would silently drop most of the sentence.
        val short = ShortWritingSink(maxPerCall = 100)
        server.enqueue(reply(pcm(1_000, 400)))
        val playback = tts({ short }).speak("短写")
        assertEquals(PlaybackState.Done, awaitTerminal(playback, timeoutMs = 10_000))
        assertEquals("every frame reached the sink", 1_000L, short.framesWritten())
        assertEquals(1_000, short.allSamples().size)
    }

    @Test
    fun aDeadTrackIsAFailureNotAShortWrite() {
        // A negative write result means the track is gone (route change, revoked output). Calling that
        // a finished sentence would report success for audio nobody heard.
        val dead = FailingSink()
        server.enqueue(reply(pcm(2_400, 500)))
        val end = awaitTerminal(tts({ dead }).speak("死轨"), timeoutMs = 10_000)
        assertTrue("expected a failure, got $end", end is PlaybackState.Failed)
    }

    @Test
    fun aPartlyRenderedSentenceIsCutNotComplete() {
        // The head advances, then stops short of what was written: audio was heard and cut off. A drain
        // that calls this "Complete" would report a half sentence as a finished one.
        val sinks = RecordingSinks(autoRender = false)
        server.enqueue(reply(pcm(2_400, 500)))
        val playback = tts(sinks).speak("播一半")
        awaitState(playback, description = "written") {
            sinks.created.isNotEmpty() && sinks.last.queuedFrames() == 2_400L
        }
        sinks.last.render(600)
        val end = awaitTerminal(playback, timeoutMs = 15_000)
        assertEquals(PlaybackState.Failed(TtsErrorKind.Truncated), end)
    }

    // ---- high 4: 4 s is a deadline to the first playable frame, not a socket timeout -------

    @Test
    fun aSlowDribbleThatNeverReachesAFrameHitsTheFirstAudioDeadline() {
        // Headers arrive at once; the body dribbles one byte every 150 ms. Per-read timeouts never
        // fire, so only a wall-clock budget can stop it.
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val response = MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "audio/pcm; rate=24000; bits=16; channels=1")
                    .setChunkedBody(Buffer().write(pcm(9_600)), 2)
                response.throttleBody(1, 150, TimeUnit.MILLISECONDS)
                return response
            }
        }
        val playback = DeepSeekTts(
            baseUrl = base(),
            key = { dev.pocketagent.secrets.SpeechCredential(key) },
            http = client(readMs = 30_000),
            sinks = RecordingSinks(),
            firstAudioMs = 400,
            idleMs = 30_000,
        ).speak("慢慢来")
        val started = System.nanoTime()
        val end = awaitTerminal(playback, timeoutMs = 20_000)
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(PlaybackState.Failed(TtsErrorKind.FirstByteTimeout), end)
        assertTrue("the budget, not the read timeout, ended it: ${tookMs}ms", tookMs < 3_000)
    }

    @Test
    fun anIdleStreamAfterAudioStartedIsNotReportedAsAFirstAudioTimeout() {
        // A hand-written server, because the shape under test is "chunks arrive, then the connection
        // simply stays open" — a canned MockWebServer response can delay or drop, not hold forever.
        val hold = HoldOpenServer(pcm(9_600))
        try {
            val playback = DeepSeekTts(
                baseUrl = hold.base(),
                key = { dev.pocketagent.secrets.SpeechCredential(key) },
                http = client(readMs = 300),
                sinks = RecordingSinks(),
                firstAudioMs = 5_000,
                idleMs = 300,
            ).speak("说到一半")
            val end = awaitTerminal(playback, timeoutMs = 20_000)
            val failed = end as? PlaybackState.Failed ?: throw AssertionError("expected a failure, got $end")
            assertEquals("audio was heard, so it is a cut", TtsErrorKind.Truncated, failed.kind)
        } finally {
            hold.close()
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    /**
     * A server that sends a chunked PCM body, then holds the connection open forever without the
     * terminal chunk: the "stream stopped, sentence was cut" case, which no canned response can
     * express. It never touches the network — loopback only.
     */
    private class HoldOpenServer(private val body: ByteArray) : AutoCloseable {
        private val socket = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        private val connection = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
        private val thread = Thread({
            try {
                val client = socket.accept()
                connection.set(client)
                val input = client.getInputStream()
                // Drain the request headers so the client can finish sending.
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) {
                    val next = input.read()
                    if (next < 0) return@Thread
                    head.append(next.toChar())
                }
                val length = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE)
                    .find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                repeat(length) { input.read() }
                val out = client.getOutputStream()
                out.write(
                    (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: audio/pcm; rate=24000; bits=16; channels=1\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n"
                        ).toByteArray(),
                )
                out.write("${Integer.toHexString(body.size)}\r\n".toByteArray())
                out.write(body)
                out.write("\r\n".toByteArray())
                out.flush()
                // Deliberately no terminal chunk: the sentence simply stops arriving.
                Thread.sleep(30_000)
            } catch (e: Exception) {
                // The test closing us is the expected path.
            }
        }, "hold-open").apply { isDaemon = true; start() }

        fun base(): String = "http://127.0.0.1:${socket.localPort}"

        override fun close() {
            runCatching { connection.get()?.close() }
            runCatching { socket.close() }
            thread.interrupt()
        }
    }

    /** A sink whose write blocks, to prove stop() does not wait on it. */
    private class StallingSink(private val blockMs: Long) : AudioSink {
        override val sampleRate = 24_000
        @Volatile var writing = false
        var flushes = 0
            private set

        override fun play() = Unit

        override fun write(pcm: ShortArray, count: Int): Int {
            writing = true
            try {
                Thread.sleep(blockMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return count
        }

        override fun framesWritten(): Long = 0
        override fun playbackHeadFrames(): Long = 0
        override fun pauseAndFlush() {
            flushes++
        }
        override fun release() = Unit
    }

    /** A sink whose track is already gone: every write reports the platform's error code. */
    private class FailingSink : AudioSink {
        override val sampleRate = 24_000
        override fun play() = Unit
        override fun write(pcm: ShortArray, count: Int): Int = -1
        override fun framesWritten(): Long = 0
        override fun playbackHeadFrames(): Long = 0
        override fun pauseAndFlush() = Unit
        override fun release() = Unit
    }

    /** A sink that accepts a prefix per call, like a real partial `AudioTrack.write`. */
    private class ShortWritingSink(private val maxPerCall: Int) : AudioSink {
        override val sampleRate = 24_000
        private val chunks = ArrayList<ShortArray>()
        private var written = 0L
        private var head = 0L

        override fun play() = Unit

        override fun write(pcm: ShortArray, count: Int): Int {
            val take = minOf(maxPerCall, count)
            chunks.add(pcm.copyOf(take))
            written += take
            // The fake renders what it accepted: this test is about the writer, not the drain.
            head += take
            return take
        }

        override fun framesWritten(): Long = written
        override fun playbackHeadFrames(): Long = head
        override fun pauseAndFlush() = Unit
        override fun release() = Unit

        fun allSamples(): ShortArray {
            val total = chunks.sumOf { it.size }
            val out = ShortArray(total)
            var at = 0
            for (chunk in chunks) {
                chunk.copyInto(out, at)
                at += chunk.size
            }
            return out
        }
    }
}
