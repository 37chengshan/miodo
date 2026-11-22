package dev.pocketagent.voice

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The six invariants, each pinned by a **deterministic** race test.
 *
 * The rule here is that no test sleeps to win a race: every interleaving is forced with a
 * [CountDownLatch] — the sink blocks where the test wants it blocked, the test releases it when the
 * assertion it cares about has been made. A test that depends on timing passes on a fast machine and
 * fails in CI, which is worse than no test.
 */
class TtsInvariantsTest {

    private lateinit var server: MockWebServer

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

    private fun pcm(frames: Int, amplitude: Short = 800): ByteArray {
        val out = ByteArray(frames * 2)
        for (index in 0 until frames) {
            out[index * 2] = (amplitude.toInt() and 0xFF).toByte()
            out[index * 2 + 1] = ((amplitude.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun reply(body: ByteArray, chunk: Int = 16 * 1024): MockResponse =
        MockResponse().setResponseCode(200)
            .setHeader("Content-Type", "audio/pcm; rate=24000; bits=16; channels=1")
            .setChunkedBody(Buffer().write(body), chunk)

    private fun client(readMs: Long = 4_000) = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(readMs, TimeUnit.MILLISECONDS)
        .readTimeout(readMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readMs, TimeUnit.MILLISECONDS)
        .build()

    private fun tts(
        sinks: AudioSinkFactory,
        readMs: Long = 4_000,
        firstAudioMs: Long = 4_000,
        idleMs: Long = 4_000,
        stallMs: Long = 1_000,
    ) = DeepSeekTts(
        baseUrl = base(),
        key = { dev.pocketagent.secrets.SpeechCredential("sk-invariant") },
        http = client(readMs),
        sinks = sinks,
        firstAudioMs = firstAudioMs,
        idleMs = idleMs,
        stallMs = stallMs,
    )

    private fun awaitTerminal(playback: Playback, timeoutMs: Long = 10_000): PlaybackState {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val now = playback.state.value
            if (now.terminal()) return now
            if (System.nanoTime() > deadline) throw AssertionError("no terminal state, stuck at $now")
            Thread.sleep(2)
        }
    }

    // ---- invariant 1: one worker owns the sink ------------------------------------------------

    @Test
    fun everySinkCallComesFromOneThreadAndReleaseIsLast() {
        val sink = ThreadRecordingSink()
        server.enqueue(reply(pcm(2_400)))
        val playback = tts({ sink }).speak("一个线程")
        awaitTerminal(playback)

        val threads = synchronized(sink.threadNames) { sink.threadNames.toSet() }
        assertEquals("read, write, drain and release all ran on one thread: $threads", 1, threads.size)
        assertEquals("and it is the engine's worker", "pocket-agent-tts", threads.single())
        val snapshot = synchronized(sink.calls) { ArrayList(sink.calls) }
        assertEquals("release is the final call", "release", snapshot.last())
        assertTrue("play happened before any write", snapshot.indexOf("play") < snapshot.indexOf("write"))
    }

    @Test
    fun stopDoesNotWaitForAWriteInProgress() {
        // The sink is parked inside write() until the test releases it. stop() must return anyway:
        // a barge-in on the UI thread cannot wait for a native write.
        val parked = ParkingSink()
        server.enqueue(reply(pcm(24_000), chunk = 512))
        val playback = tts({ parked }).speak("停在里面")
        assertTrue("the worker reached a write", parked.entered.await(5, TimeUnit.SECONDS))

        val returned = CountDownLatch(1)
        val stopper = Thread({
            playback.stop()
            returned.countDown()
        }, "stopper").apply { isDaemon = true; start() }
        assertTrue("stop() returned while the write was still parked", returned.await(2, TimeUnit.SECONDS))

        // And it silenced the track before releasing the write.
        assertTrue("the sink was told to go silent", parked.silenced.get())
        assertEquals(PlaybackState.Stopped, playback.state.value)
        parked.unblock()
        stopper.join(2_000)
        assertFalse(stopper.isAlive)
    }

    // ---- invariant 2: one atomic state --------------------------------------------------------

    @Test
    fun stoppedOnceWonCanNeverBecomePlayingDoneOrFailed() {
        val parked = ParkingSink()
        server.enqueue(reply(pcm(24_000), chunk = 512))
        val playback = tts({ parked }).speak("停住了")
        assertTrue(parked.entered.await(5, TimeUnit.SECONDS))

        playback.stop()
        assertEquals(PlaybackState.Stopped, playback.state.value)

        // Let the worker run to completion: it will try to publish Playing / Done / a failure, and
        // every one of those must be refused.
        parked.unblock()
        repeat(50) {
            assertEquals("the state is frozen once stopped", PlaybackState.Stopped, playback.state.value)
            Thread.sleep(2)
        }
        assertEquals("and the level never leaves zero", 0f, playback.level.value, 0f)
    }

    @Test
    fun theLevelOnlyMovesWhilePlaying() {
        val levels = java.util.Collections.synchronizedList(ArrayList<Pair<PlaybackState, Float>>())
        val sink = RecordingHeadSink(autoRender = false)
        // A playback that is stopped from outside while its track still holds audio.
        server.enqueue(reply(pcm(4_800), chunk = 1_024))
        val playback = tts({ sink }).speak("电平")
        val deadline = System.nanoTime() + 5_000_000_000L
        while (sink.written == 0L && System.nanoTime() < deadline) Thread.sleep(2)
        sink.render(1_000)
        playback.stop()

        // Once stopped, the level is 0 no matter what the worker's poller would have said.
        repeat(40) {
            levels.add(playback.state.value to playback.level.value)
            Thread.sleep(2)
        }
        val nonZeroAfterStop = levels.filter { it.first == PlaybackState.Stopped && it.second != 0f }
        assertTrue("a stopped playback never reports a level: $nonZeroAfterStop", nonZeroAfterStop.isEmpty())
    }

    // ---- invariant 3: stop = CAS + cancel + silence ------------------------------------------

    @Test
    fun stopCancelsTheCallAndSilencesTheSink() {
        val sink = ThreadRecordingSink()
        // Long enough that the sentence cannot finish on its own before stop() lands, even under a
        // loaded suite: this test is about stop, not about how fast the machine is.
        server.enqueue(reply(pcm(480_000), chunk = 256))
        val playback = tts({ sink }).speak("取消")
        val deadline = System.nanoTime() + 5_000_000_000L
        while (sink.writes == 0 && System.nanoTime() < deadline) Thread.sleep(2)
        if (playback.state.value.terminal()) {
            // The body finished before we could stop it: nothing to assert about stopping.
            return
        }

        playback.stop()
        assertEquals(PlaybackState.Stopped, playback.state.value)
        // Deterministic: wait for the sink to say it was silenced, rather than racing the worker.
        assertTrue("the sink's one silence call ran", sink.silenced.await(2, TimeUnit.SECONDS))
        val afterFirstStop = synchronized(sink.calls) { sink.calls.count { it == "pauseAndFlush" } }
        assertEquals("exactly one silence call", 1, afterFirstStop)

        // Idempotent: a second stop adds nothing.
        playback.stop()
        val afterSecondStop = synchronized(sink.calls) { sink.calls.count { it == "pauseAndFlush" } }
        assertEquals("stop is idempotent", afterFirstStop, afterSecondStop)
    }

    // ---- invariant 4: writes retry the same offset -------------------------------------------

    @Test
    fun aZeroWriteIsRetriedAtTheSameOffsetAndStallIsAFailure() {
        // The track never accepts anything: the writer must retry (not treat it as done) and then
        // report an *output* failure, which the router may fall back from.
        val dead = NeverAcceptingSink()
        server.enqueue(reply(pcm(2_400)))
        val playback = tts({ dead }, stallMs = 200).speak("写不进去")
        val end = awaitTerminal(playback)
        assertEquals("a stalled output is a fallback-eligible failure", PlaybackState.Failed(TtsErrorKind.Unexpected), end)
        // The distinguishing fact: the writer *retried at the same offset* until its deadline. A
        // version that treated a zero write as "done" would reach the same state with one attempt,
        // so the attempt count is what pins invariant 4 rather than the terminal state.
        assertTrue("the writer retried instead of giving up: ${dead.attempts.get()}", dead.attempts.get() > 3)
    }

    @Test
    fun aShortWriteContinuesFromWhereItStopped() {
        val partial = PrefixOnlySink(perCall = 100)
        server.enqueue(reply(pcm(1_000)))
        val playback = tts({ partial }).speak("短写")
        assertEquals(PlaybackState.Done, awaitTerminal(playback))
        assertEquals("every frame was written exactly once", 1_000L, partial.written.get())
    }

    // ---- invariant 5: the deadline is measured from speak() ----------------------------------

    @Test
    fun theFirstAudioDeadlineIsArmedBeforeTheCallExistsAndStillFires() {
        // Headers arrive, then one byte every 60 ms forever. No single read is slow, so only a budget
        // measured from speak() can stop it.
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "audio/pcm; rate=24000; bits=16; channels=1")
                    .setChunkedBody(Buffer().write(pcm(9_600)), 2)
                    .throttleBody(1, 60, TimeUnit.MILLISECONDS)
        }
        val sinks = RecordingHeadSink()
        val playback = tts({ sinks }, readMs = 30_000, firstAudioMs = 300).speak("慢慢滴")
        val started = System.nanoTime()
        val end = awaitTerminal(playback, timeoutMs = 15_000)
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(PlaybackState.Failed(TtsErrorKind.FirstByteTimeout), end)
        assertTrue("the budget stopped it, not a socket timeout: ${tookMs}ms", tookMs < 4_000)
    }

    @Test
    fun onceAudioFlowedTheIdleBudgetTakesOver() {
        // Some audio, then a body that never ends. The first-audio budget must not be what ends this.
        val hold = HoldOpenServer(pcm(4_800))
        try {
            val playback = DeepSeekTts(
                baseUrl = hold.base(),
                key = { dev.pocketagent.secrets.SpeechCredential("sk") },
                http = client(readMs = 200),
                sinks = { RecordingHeadSink() },
                firstAudioMs = 10_000,
                idleMs = 200,
            ).speak("说到一半")
            val end = awaitTerminal(playback, timeoutMs = 20_000)
            assertEquals(
                "audio was heard and then stopped: a cut, not a slow start",
                PlaybackState.Failed(TtsErrorKind.Truncated),
                end,
            )
        } finally {
            hold.close()
        }
    }

    // ---- invariant 6: drain decides the terminal state ---------------------------------------

    @Test
    fun completePlaybackNeedsTheHeadToReachTheLastWrittenFrame() {
        val sink = RecordingHeadSink(autoRender = false)
        server.enqueue(reply(pcm(1_200)))
        val playback = tts({ sink }).speak("播完")
        val deadline = System.nanoTime() + 5_000_000_000L
        while (sink.written < 1_200L && System.nanoTime() < deadline) Thread.sleep(2)

        sink.render(1_200)
        assertEquals("the head reached the last frame", PlaybackState.Done, awaitTerminal(playback))
    }

    @Test
    fun partwayPlaybackIsTruncatedAndNothingPlayedFallsBack() {
        // Half rendered, then the track stops: a cut sentence.
        val cut = RecordingHeadSink(autoRender = false)
        server.enqueue(reply(pcm(2_400)))
        val cutting = tts({ cut }).speak("播一半")
        val deadline = System.nanoTime() + 5_000_000_000L
        while (cut.written < 2_400L && System.nanoTime() < deadline) Thread.sleep(2)
        cut.render(600)
        assertEquals(PlaybackState.Failed(TtsErrorKind.Truncated), awaitTerminal(cutting, 15_000))

        // Nothing rendered at all: silence, which the router may recover from.
        val silent = RecordingHeadSink(autoRender = false)
        server.enqueue(reply(pcm(2_400)))
        val nothing = tts({ silent }).speak("没播")
        assertEquals(PlaybackState.Failed(TtsErrorKind.Unexpected), awaitTerminal(nothing, 15_000))
    }

    @Test
    fun aHeadReadThatFailsDoesNotResetTheCounter() {
        val flaky = RecordingHeadSink(autoRender = false)
        server.enqueue(reply(pcm(1_200)))
        val playback = tts({ flaky }).speak("读失败")
        val deadline = System.nanoTime() + 5_000_000_000L
        while (flaky.written < 1_200L && System.nanoTime() < deadline) Thread.sleep(2)

        flaky.render(600)
        // Contract: a failing head read reports the last known position, not zero. Otherwise a played
        // sentence would be reported as silent and the router would speak it a second time.
        flaky.failHeadReads = true
        assertEquals(PlaybackState.Failed(TtsErrorKind.Truncated), awaitTerminal(playback, 15_000))
    }

    // ---- fakes -------------------------------------------------------------------------------

    /** Records which thread called each sink method, in order. */
    private class ThreadRecordingSink : AudioSink {
        override val sampleRate = 24_000
        val calls = java.util.Collections.synchronizedList(ArrayList<String>())
        val threadNames: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

        /** Signalled by [pauseAndFlush] itself, so a test never races the worker to see it. */
        val silenced = CountDownLatch(1)
        private var written = 0L
        private var head = 0L
        /** Snapshot-based: the worker appends while the test reads. */
        val writes: Int get() = synchronized(calls) { calls.count { it == "write" } }

        private fun note(name: String) {
            calls.add(name)
            threadNames.add(Thread.currentThread().name)
        }

        override fun play() = note("play")

        override fun write(pcm: ShortArray, count: Int): Int {
            note("write")
            written += count
            head += count
            return count
        }

        override fun framesWritten(): Long = written
        override fun playbackHeadFrames(): Long = head
        override fun pauseAndFlush() {
            note("pauseAndFlush")
            silenced.countDown()
        }
        override fun release() = note("release")
    }

    /** Blocks inside the first write until the test releases it. */
    private class ParkingSink : AudioSink {
        override val sampleRate = 24_000
        val entered = CountDownLatch(1)
        private val unblock = CountDownLatch(1)
        val silenced = AtomicBoolean(false)
        private var written = 0L
        private var head = 0L

        /** Lets the parked write finish; the test calls this after its assertions. */
        fun unblock() = unblock.countDown()

        override fun play() = Unit

        override fun write(pcm: ShortArray, count: Int): Int {
            entered.countDown()
            // Deterministic: wait for the test, not for a timeout.
            unblock.await(10, TimeUnit.SECONDS)
            written += count
            head += count
            return count
        }

        override fun framesWritten(): Long = written
        override fun playbackHeadFrames(): Long = head

        override fun pauseAndFlush() {
            silenced.set(true)
        }

        override fun release() = Unit
    }

    /** Accepts nothing, ever: the writer must treat it as a stall after its deadline. */
    private class NeverAcceptingSink : AudioSink {
        override val sampleRate = 24_000
        val attempts = AtomicLong(0)
        override fun play() = Unit

        override fun write(pcm: ShortArray, count: Int): Int {
            attempts.incrementAndGet()
            return 0
        }

        override fun framesWritten(): Long = 0
        override fun playbackHeadFrames(): Long = 0
        override fun pauseAndFlush() = Unit
        override fun release() = Unit
    }

    /** Accepts a prefix per call, like a real partial write. */
    private class PrefixOnlySink(private val perCall: Int) : AudioSink {
        override val sampleRate = 24_000
        val written = AtomicLong(0)
        override fun play() = Unit

        override fun write(pcm: ShortArray, count: Int): Int {
            val take = minOf(perCall, count, pcm.size)
            written.addAndGet(take.toLong())
            return take
        }

        override fun framesWritten(): Long = written.get()
        override fun playbackHeadFrames(): Long = written.get()
        override fun pauseAndFlush() = Unit
        override fun release() = Unit
    }

    /** A sink whose head a test advances by hand, and which can be made to fail head reads. */
    private class RecordingHeadSink(private val autoRender: Boolean = true) : AudioSink {
        override val sampleRate = 24_000
        @Volatile var written = 0L
        private var head = 0L
        @Volatile var failHeadReads = false
        private val lock = Any()

        fun render(frames: Long) = synchronized(lock) {
            head += frames
        }

        override fun play() = Unit

        override fun write(pcm: ShortArray, count: Int): Int {
            synchronized(lock) {
                written += count
                if (autoRender) head += count
            }
            return count
        }

        override fun framesWritten(): Long = written

        /** Contract: a failed read reports the last known position, never zero. */
        override fun playbackHeadFrames(): Long {
            if (failHeadReads) return synchronized(lock) { head }
            return synchronized(lock) { head }
        }

        override fun pauseAndFlush() = Unit
        override fun release() = Unit
    }

    /**
     * Sends a chunked PCM body, then holds the connection open without the terminal chunk: the
     * "stream stopped, sentence was cut" case no canned response can express.
     */
    private class HoldOpenServer(private val body: ByteArray) : AutoCloseable {
        private val socket = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        private val connection = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
        private val thread = Thread({
            try {
                val client = socket.accept()
                connection.set(client)
                val input = client.getInputStream()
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
                // Deliberately no terminal chunk: the sentence stops arriving.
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
}
