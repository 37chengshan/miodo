package dev.pocketagent.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replies do not overlap.
 *
 * Mika 291cdda9: an interrupted reply is still cleaning up (its player is being silenced, the session is
 * handing the echo tail back) when the next line is already ready to be spoken. Without a barrier the two
 * play at once, and the older reply's cleanup then detaches the session state the newer one had just
 * attached — "two sentences" for the owner, and a speaker the conversation no longer tracks.
 *
 * All timings here are events, not durations: playbacks are finished by the test, and the assertions
 * read what the engine was actually asked to speak.
 */
class VoiceReplySerializationTest {

    private class ScriptedSource : FrameSource {
        override val config = DuplexConfig.DEFAULT
        @Volatile override var effects = EffectStates(EffectState.Unavailable, EffectState.Unavailable)
        private val _running = kotlinx.coroutines.flow.MutableStateFlow(false)
        override val running: kotlinx.coroutines.flow.StateFlow<Boolean> = _running
        override fun start(): Boolean { _running.value = true; return true }
        override fun stop() { _running.value = false }
        override fun read(pcm: ShortArray): Int = 0
    }

    /** Records each line as the engine is asked to speak it, and lets the test end each playback. */
    private class RecordingTts : TtsEngine {
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val playbacks = java.util.concurrent.CopyOnWriteArrayList<TestPlayback>()
        override fun speak(text: String, voice: String?): Playback {
            lines.add(text)
            val playback = TestPlayback(PlaybackState.Buffering)
            playbacks.add(playback)
            return playback
        }
    }

    private fun conversation(tts: TtsEngine) = VoiceConversation(
        config = DuplexConfig.DEFAULT,
        source = ScriptedSource(),
        asr = RecordingAsr(),
        tts = tts,
        onUserSaid = { null },
        clock = { 0L },
        confirmTimeoutMs = 1_000,
    )

    private fun <T> background(block: suspend () -> T): java.util.concurrent.Future<T> {
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "reply-test").apply { isDaemon = true }
        }
        return pool.submit<T> { runBlocking { block() } }
    }

    private fun await(event: String, timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!predicate()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for $event")
            Thread.sleep(1)
        }
    }

    @Test
    fun aNewReplyStopsTheOneItReplacesBeforeSpeaking() {
        val tts = RecordingTts()
        val conversation = conversation(tts)
        conversation.start()
        val first = background { conversation.speakOnly("第一句") }
        await("the first line reached the engine") { tts.playbacks.size == 1 }
        // The first sentence is still playing: the user has not heard it out, and the session still holds it.
        val firstPlayback = tts.playbacks[0]

        val second = background { conversation.speakOnly("第二句") }
        await("the second line reached the engine") { tts.lines.size == 2 }

        // The replaced sentence must be silenced first, not left playing under the new one.
        assertEquals("the replaced sentence was not stopped", 1, firstPlayback.stops)
        assertEquals(PlaybackState.Stopped, firstPlayback.state.value)
        assertEquals(
            "a replaced reply ends as 'interrupted', not as 'spoken'",
            VoiceConversation.Turn.Silent,
            first.get(5, java.util.concurrent.TimeUnit.SECONDS),
        )

        tts.playbacks[1].finish()
        assertEquals(VoiceConversation.Turn.Spoken, second.get(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun theInterruptedReplysCleanupCannotTakeTheNewerReplyBackToListening() {
        val tts = RecordingTts()
        val conversation = conversation(tts)
        conversation.start()
        val first = background { conversation.speakOnly("第一句") }
        await("the first line reached the engine") { tts.playbacks.size == 1 }
        val second = background { conversation.speakOnly("第二句") }
        await("the second line reached the engine") { tts.lines.size == 2 }

        // The old reply is unwinding: end it now, the way a real player reports its terminal state. Its
        // tail must not move the conversation out of the sentence the newer reply is already speaking.
        tts.playbacks[0].finish()
        first.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("the newer reply is the one speaking", ConvState.Speaking("第二句"), conversation.state.value)

        tts.playbacks[1].finish()
        second.get(5, java.util.concurrent.TimeUnit.SECONDS)
        await("the conversation returns to listening") { conversation.state.value is ConvState.Listening }
    }

    @Test
    fun aFinishedReplyLeavesNothingBehindForTheNextOne() {
        // The un-raced path must still work: one line speaks and finishes, then the next one is spoken.
        val tts = RecordingTts()
        val conversation = conversation(tts)
        conversation.start()
        val first = background { conversation.speakOnly("第一句") }
        await("the first line reached the engine") { tts.playbacks.size == 1 }
        tts.playbacks[0].finish()
        assertTrue(first.get(5, java.util.concurrent.TimeUnit.SECONDS) == VoiceConversation.Turn.Spoken)
        await("listening again") { conversation.state.value is ConvState.Listening }

        val second = background { conversation.speakOnly("第二句") }
        await("the second line reached the engine") { tts.playbacks.size == 2 }
        tts.playbacks[1].finish()
        assertEquals(VoiceConversation.Turn.Spoken, second.get(5, java.util.concurrent.TimeUnit.SECONDS))
    }
}
