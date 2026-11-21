package dev.pocketagent.appui.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.voice.TtsInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Walkthrough 11-20: the voice-call page stored its choices in a file the call never read. What the page sets
 * must be what [TtsInput] speaks with.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallPrefsLinkTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun theVoiceAndTheFallbackThePageSetsAreTheOnesTheCallReads() {
        val page = CallPrefs(ctx)
        page.voice = CallVoice.Tide
        page.systemFallback = false
        val call = TtsInput.settings(ctx)
        assertEquals("tide", call.voice)
        assertFalse(call.systemFallback)

        call.voice = "stella"
        call.systemFallback = true
        assertEquals(CallVoice.Stella, CallPrefs(ctx).voice)
        assertTrue(CallPrefs(ctx).systemFallback)
    }
}
