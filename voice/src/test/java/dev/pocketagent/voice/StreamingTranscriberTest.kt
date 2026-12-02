package dev.pocketagent.voice

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingTranscriberTest {

    @Test
    fun mergeStreamingPrefixDeduplicatesOverlappingWordsAndCharacters() {
        assertEquals(
            "Remind me to call Maya tomorrow",
            StreamingTranscriber.mergeStreamingPrefix("Remind me to call", "to call Maya tomorrow"),
        )
        assertEquals(
            "帮我打开微信发消息给妈妈",
            StreamingTranscriber.mergeStreamingPrefix("帮我打开微信", "打开微信发消息给妈妈"),
        )
        assertEquals(
            "Hello world",
            StreamingTranscriber.mergeStreamingPrefix("Hello", "world"),
        )
    }

    @Test
    fun segmenterAndDuplexSessionExposeNonDestructiveLiveSnapshot() {
        val config = DuplexConfig.DEFAULT
        val duplex = DuplexSession(config)
        val loudFrame = ShortArray(config.frameSamples) { 6_000 }
        repeat(config.startFrames + 3) {
            duplex.onFrame(loudFrame, loudFrame.size)
        }
        assertTrue("utterance should be actively collecting", duplex.liveSamples() > 0)
        val snap = duplex.liveSnapshot(maxSamples = config.frameSamples * 2)
        assertEquals(config.frameSamples * 2, snap.size)
        assertTrue(snap.all { it == 6_000.toShort() })
        assertTrue(duplex.liveSamples() >= snap.size)
    }

    @Test
    fun streamingTranscriberPublishesIncrementalPartialsAndResetsOnStop() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val currentSamples = AtomicReference(ShortArray(0))
        val engineCalls = AtomicInteger(0)

        try {
            val transcriber = StreamingTranscriber(
                scope = scope,
                engine = { pcm ->
                    engineCalls.incrementAndGet()
                    "words_${pcm.size}"
                },
                pollIntervalMs = 20L,
                minSamplesToStart = 1_000,
                minStepSamples = 500,
                dispatcher = Dispatchers.Default,
            )

            transcriber.start(snapshot = { currentSamples.get() })
            currentSamples.set(ShortArray(400) { 4_000 })
            Thread.sleep(65L)
            assertEquals(0, engineCalls.get())
            assertEquals("", transcriber.partial.value)

            currentSamples.set(ShortArray(2_000) { 5_000 })
            val deadline1 = System.currentTimeMillis() + 2_000L
            while (transcriber.partial.value != "words_2000" && System.currentTimeMillis() < deadline1) {
                Thread.sleep(10L)
            }
            assertEquals("words_2000", transcriber.partial.value)
            assertEquals(1, engineCalls.get())

            // Below minStepSamples -> debounced
            currentSamples.set(ShortArray(2_200) { 5_000 })
            Thread.sleep(65L)
            assertEquals(1, engineCalls.get())

            // Enough new speech -> updated partial
            currentSamples.set(ShortArray(3_200) { 5_000 })
            val deadline2 = System.currentTimeMillis() + 2_000L
            while (transcriber.partial.value != "words_3200" && System.currentTimeMillis() < deadline2) {
                Thread.sleep(10L)
            }
            assertEquals("words_3200", transcriber.partial.value)
            assertEquals(2, engineCalls.get())

            transcriber.stop()
            assertEquals("", transcriber.partial.value)
            currentSamples.set(ShortArray(5_000) { 5_000 })
            Thread.sleep(65L)
            assertEquals(2, engineCalls.get())
        } finally {
            scope.cancel()
        }
    }
}
