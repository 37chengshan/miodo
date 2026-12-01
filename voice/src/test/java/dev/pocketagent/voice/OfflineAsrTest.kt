package dev.pocketagent.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [OfflineAsr] without the native library: the recognizer is a fake, so loading policy, sample
 * conversion, limits and release are exercised on a JVM. The sherpa call itself is device-only.
 */
class OfflineAsrTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeRecognizer(private val text: String) : OnDeviceRecognizer {
        var opens = 0
        var closes = 0
        var lastSamples: FloatArray? = null

        override fun recognize(samples: FloatArray): String {
            lastSamples = samples
            return text
        }

        override fun close() {
            closes++
        }
    }

    private fun model(): File = temp.newFile("model.int8.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    private fun tokens(): File = temp.newFile("tokens.txt").apply { writeText("a b c") }

    private suspend fun failure(block: suspend () -> Unit): AsrError {
        try {
            block()
        } catch (e: AsrError) {
            return e
        }
        throw AssertionError("expected an AsrError")
    }

    @Test
    fun aMissingModelIsModelMissing() = runBlocking {
        val dir = temp.newFolder()
        val asr = OfflineAsr(File(dir, "model.int8.onnx"), File(dir, "tokens.txt")) { _, _ ->
            throw AssertionError("must not load")
        }
        assertEquals(AsrError.ModelMissing, failure { asr.transcribe(ShortArray(16)) })
    }

    @Test
    fun anEmptyRecordingDoesNotLoadTheModel() = runBlocking {
        val fake = FakeRecognizer("x")
        var opens = 0
        val asr = OfflineAsr(model(), tokens()) { _, _ ->
            opens++
            fake
        }
        val result = asr.transcribe(ShortArray(0))
        assertEquals("", result.text)
        assertEquals(0, opens)
    }

    @Test
    fun theRecognizerIsOpenedOnceAndReused() = runBlocking {
        val fake = FakeRecognizer("你好")
        var opens = 0
        val asr = OfflineAsr(model(), tokens()) { _, _ ->
            opens++
            fake
        }
        assertEquals("你好", asr.transcribe(ShortArray(8)).text)
        assertEquals("你好", asr.transcribe(ShortArray(8)).text)
        assertEquals(1, opens)
    }

    @Test
    fun samplesAreScaledToUnitFloat() = runBlocking {
        val fake = FakeRecognizer("ok")
        val asr = OfflineAsr(model(), tokens()) { _, _ -> fake }
        asr.transcribe(shortArrayOf(16384, -32768, 0))
        val samples = fake.lastSamples!!
        assertEquals(0.5f, samples[0], 0.0001f)
        assertEquals(-1f, samples[1], 0.0001f)
        assertEquals(0f, samples[2], 0.0001f)
    }

    @Test
    fun textIsTrimmedAndTheEngineIsMarkedOffline() = runBlocking {
        val asr = OfflineAsr(model(), tokens()) { _, _ -> FakeRecognizer("  打开微信\n") }
        val result = asr.transcribe(ShortArray(8))
        assertEquals("打开微信", result.text)
        assertEquals(AsrEngineKind.Offline, result.engine)
        assertTrue(result.ms >= 0)
    }

    @Test
    fun closeReleasesAndTheNextCallReopens() = runBlocking {
        val first = FakeRecognizer("one")
        val second = FakeRecognizer("two")
        val queue = ArrayDeque(listOf(first, second))
        val asr = OfflineAsr(model(), tokens()) { _, _ -> queue.removeFirst() }
        assertEquals("one", asr.transcribe(ShortArray(4)).text)
        asr.close()
        assertEquals(1, first.closes)
        assertEquals("two", asr.transcribe(ShortArray(4)).text)
        asr.close()
        assertEquals(1, second.closes)
    }

    @Test
    fun aZeroLengthModelFileCountsAsMissing() = runBlocking {
        val empty = temp.newFile("empty.onnx")
        val asr = OfflineAsr(empty, tokens()) { _, _ -> FakeRecognizer("x") }
        assertEquals(AsrError.ModelMissing, failure { asr.transcribe(ShortArray(4)) })
    }

    @Test
    fun theSingletonIsOnePerDirectory() {
        val dir = temp.newFolder()
        OfflineAsr.clearSingletons()
        val a = OfflineAsr.singleton(dir, File(dir, "m"), File(dir, "t"))
        val b = OfflineAsr.singleton(dir, File(dir, "m"), File(dir, "t"))
        assertTrue(a === b)
        OfflineAsr.clearSingletons()
        assertFalse(a === OfflineAsr.singleton(dir, File(dir, "m"), File(dir, "t")))
    }

    @Test
    fun closeWhileRecognizeIsRunningWaitsForCallsMutexAndPreventsUseAfterFree() = runBlocking {
        val entered = CountDownLatch(1)
        val releaseRecognize = CountDownLatch(1)
        val inRecognize = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val concurrentCloseDetected = AtomicBoolean(false)
        val uafDetected = AtomicBoolean(false)
        val closes = AtomicInteger(0)

        val lockingRecognizer = object : OnDeviceRecognizer {
            override fun recognize(samples: FloatArray): String {
                if (closed.get()) uafDetected.set(true)
                inRecognize.set(true)
                entered.countDown()
                releaseRecognize.await(5, TimeUnit.SECONDS)
                if (closed.get()) uafDetected.set(true)
                inRecognize.set(false)
                return "第一句"
            }

            override fun close() {
                if (inRecognize.get()) concurrentCloseDetected.set(true)
                closed.set(true)
                closes.incrementAndGet()
            }
        }
        val reopenRecognizer = FakeRecognizer("第二句")
        var callIndex = 0
        val asr = OfflineAsr(model(), tokens()) { _, _ ->
            if (callIndex++ == 0) lockingRecognizer else reopenRecognizer
        }

        val job = async(Dispatchers.Default) { asr.transcribe(ShortArray(16)) }
        assertTrue("recognize entered", entered.await(5, TimeUnit.SECONDS))

        val closeReturned = CountDownLatch(1)
        val closer = Thread({
            asr.close()
            closeReturned.countDown()
        }, "closer").apply {
            isDaemon = true
            start()
        }

        // close() must wait for recognize() holding the `calls` Mutex rather than releasing mid-decode.
        assertFalse("close must not overtake active recognize", closeReturned.await(100, TimeUnit.MILLISECONDS))
        releaseRecognize.countDown()

        assertEquals("第一句", job.await().text)
        assertTrue("close finishes once recognize releases calls Mutex", closeReturned.await(5, TimeUnit.SECONDS))
        closer.join(2_000)

        assertFalse("close must never run concurrently with recognize", concurrentCloseDetected.get())
        assertFalse("recognize must never observe closed recognizer (UAF)", uafDetected.get())
        assertEquals(1, closes.get())
        assertEquals("第二句", asr.transcribe(ShortArray(16)).text)
    }
}
