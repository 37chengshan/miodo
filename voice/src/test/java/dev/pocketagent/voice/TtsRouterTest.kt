package dev.pocketagent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TtsRouter]: cloud first, system second, and the one line that matters — a cut sentence is never
 * replayed from the start on another engine.
 */
class TtsRouterTest {

    private fun router(
        cloud: FakeTtsEngine? = FakeTtsEngine(),
        system: FakeTtsEngine? = FakeTtsEngine(),
        fallback: Boolean = true,
    ) = TtsRouter(cloud, system) { fallback }

    @Test
    fun aWorkingCloudNeedsNoFallback() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("你好", "tide")
        cloud.driven.single().emit(PlaybackState.Playing)
        cloud.driven.single().emit(PlaybackState.Done)
        assertEquals(PlaybackState.Done, awaitTerminal(playback))
        assertTrue("the system engine must stay silent", system.texts.isEmpty())
        assertEquals(listOf<String?>("tide"), cloud.voices)
    }

    @Test
    fun aNetworkFailureBeforeAnyAudioFallsBackToTheSystemVoice() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("你好")
        cloud.driven.single().emit(PlaybackState.Failed(TtsErrorKind.Network))
        val end = awaitState(playback, description = "system taking over") { system.driven.size == 1 }
        assertNotEquals(PlaybackState.Failed(TtsErrorKind.Network), end)
        assertEquals(listOf("你好"), system.texts)
        assertEquals("the dead cloud attempt is silenced", 1, cloud.driven.single().stops)
        system.driven.single().emit(PlaybackState.Playing)
        system.driven.single().emit(PlaybackState.Done)
        assertEquals(PlaybackState.Done, awaitTerminal(playback))
    }

    @Test
    fun everyUnheardFailureFallsBack() {
        val kinds = listOf(
            TtsErrorKind.NoKey,
            TtsErrorKind.Network,
            TtsErrorKind.BadKey,
            TtsErrorKind.RateLimited,
            TtsErrorKind.ServerError,
            TtsErrorKind.FirstByteTimeout,
            TtsErrorKind.Unexpected,
        )
        for (kind in kinds) {
            val cloud = FakeTtsEngine()
            val system = FakeTtsEngine()
            val playback = router(cloud, system).speak("回退")
            cloud.driven.single().emit(PlaybackState.Failed(kind, 500))
            awaitState(playback, description = "fallback for $kind") { system.driven.size == 1 }
            assertEquals("$kind falls back", listOf("回退"), system.texts)
        }
    }

    @Test
    fun theSystemHandoverDropsTheCloudVoiceId() {
        // `stella` is a DeepSeek voice, not an Android one. Passing it to setVoice fails before
        // speak() is reached, which would defeat the entire fallback.
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("回退", "stella")
        assertEquals(listOf<String?>("stella"), cloud.voices)
        cloud.driven.single().emit(PlaybackState.Failed(TtsErrorKind.Network))
        awaitState(playback, description = "system speaking") { system.driven.size == 1 }
        assertEquals("the platform call gets no cloud id", listOf<String?>(null), system.voices)
    }

    @Test
    fun aTruncatedSentenceIsReportedAndNeverReplayed() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("说到一半就断了")
        cloud.driven.single().emit(PlaybackState.Playing)
        cloud.driven.single().emit(PlaybackState.Failed(TtsErrorKind.Truncated))
        val end = awaitTerminal(playback)
        assertEquals(PlaybackState.Failed(TtsErrorKind.Truncated), end)
        Thread.sleep(80)
        assertTrue("replaying the sentence would say it twice: ${system.texts}", system.texts.isEmpty())
        assertEquals("a truncated attempt is not even stopped by the router", 0, cloud.driven.single().stops)
    }

    @Test
    fun aUserStopIsNotAFailureAndNeverFallsBack() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("打断")
        cloud.driven.single().emit(PlaybackState.Playing)
        playback.stop()
        assertEquals(PlaybackState.Stopped, playback.state.value)
        Thread.sleep(80)
        assertEquals(PlaybackState.Stopped, playback.state.value)
        assertTrue("no second voice after a barge-in: ${system.texts}", system.texts.isEmpty())
    }

    @Test
    fun stopIsIdempotentThroughTheRouter() {
        val cloud = FakeTtsEngine()
        val playback = router(cloud, FakeTtsEngine()).speak("停止")
        cloud.driven.single().emit(PlaybackState.Playing)
        playback.stop()
        playback.stop()
        assertEquals(1, cloud.driven.single().stops)
        assertEquals(PlaybackState.Stopped, playback.state.value)
    }

    @Test
    fun theFallbackSwitchIsObeyed() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system, fallback = false).speak("不回退")
        cloud.driven.single().emit(PlaybackState.Failed(TtsErrorKind.ServerError, 502))
        assertEquals(PlaybackState.Failed(TtsErrorKind.ServerError, 502), awaitTerminal(playback))
        assertTrue(system.texts.isEmpty())
    }

    @Test
    fun withNoCloudTheSystemEngineSpeaksDirectly() {
        val system = FakeTtsEngine()
        val playback = router(cloud = null, system = system).speak("只有系统")
        system.driven.single().emit(PlaybackState.Done)
        assertEquals(PlaybackState.Done, awaitTerminal(playback))
        assertEquals(listOf("只有系统"), system.texts)
    }

    @Test
    fun withNeitherEngineThePlaybackFailsWithoutThrowing() {
        val playback = TtsRouter(null, null).speak("都没有")
        assertEquals(PlaybackState.Failed(TtsErrorKind.NoVoice), playback.state.value)
    }

    @Test
    fun theSystemEnginesOwnFailureIsFinal() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("双层失败")
        cloud.driven.single().emit(PlaybackState.Failed(TtsErrorKind.Network))
        awaitState(playback, description = "system speaking") { system.driven.size == 1 }
        system.driven.single().emit(PlaybackState.Failed(TtsErrorKind.NoVoice))
        assertEquals(PlaybackState.Failed(TtsErrorKind.NoVoice), awaitTerminal(playback))
        assertEquals("only one cloud attempt", 1, cloud.texts.size)
    }

    private fun awaitLevel(playback: Playback, expected: Float) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (kotlin.math.abs(playback.level.value - expected) > 0.0001f && System.nanoTime() < deadline) Thread.sleep(2)
        assertEquals(expected, playback.level.value, 0.0001f)
    }

    @Test
    fun theLevelOfWhicheverEngineIsPlayingReachesTheCaller() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("电平")
        cloud.driven.single().emitLevel(0.6f)
        // The router mirrors levels from its own coroutine, so this is a wait, not an instant read.
        awaitLevel(playback, 0.6f)
        cloud.driven.single().emit(PlaybackState.Failed(TtsErrorKind.Network))
        awaitState(playback, description = "system speaking") { system.driven.size == 1 }
        assertEquals("the dead attempt's level does not linger", 0f, playback.level.value, 0.0001f)
        system.driven.single().emitLevel(0.3f)
        awaitLevel(playback, 0.3f)
    }

    @Test
    fun anEmptyTextStillReachesTheCloudOnce() {
        val cloud = FakeTtsEngine()
        cloud.immediate = PlaybackState.Done
        val playback = router(cloud, FakeTtsEngine()).speak(" ")
        // A synchronous *success* is final and visible at once: only a fallback-eligible failure is
        // held back (see aSynchronousFailureIsNotPublishedAsTerminalBeforeTheFallback).
        assertEquals(PlaybackState.Done, playback.state.value)
        assertEquals(listOf(" "), cloud.texts)
    }

    @Test
    fun aSynchronousFailureIsNotPublishedAsTerminalBeforeTheFallback() {
        val cloud = FakeTtsEngine()
        cloud.immediate = PlaybackState.Failed(TtsErrorKind.NoKey)
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("回退")
        // The cloud handle failed before speak() returned; if that were visible as terminal, a caller
        // would clear its handle and never hear the fallback.
        assertNotEquals(PlaybackState.Failed(TtsErrorKind.NoKey), playback.state.value)
        assertEquals(PlaybackState.Buffering, playback.state.value)
        val end = awaitState(playback, description = "system taking over") { system.driven.size == 1 }
        assertNotEquals(PlaybackState.Failed(TtsErrorKind.NoKey), end)
        system.driven.single().emit(PlaybackState.Done)
        assertEquals(PlaybackState.Done, awaitTerminal(playback))
    }

    @Test
    fun aFailedCloudPlaybackDoesNotStopALateSystemPlaybackTwice() {
        val cloud = FakeTtsEngine()
        val system = FakeTtsEngine()
        val playback = router(cloud, system).speak("停止")
        cloud.driven.single().emit(PlaybackState.Failed(TtsErrorKind.Network))
        awaitState(playback, description = "system speaking") { system.driven.size == 1 }
        playback.stop()
        assertEquals(1, system.driven.single().stops)
        playback.stop()
        assertEquals(1, system.driven.single().stops)
    }
}
