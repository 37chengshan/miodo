package dev.pocketagent.appui.gate

import android.content.Context
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.pocketagent.appui.R
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.voice.AsrProviders
import dev.pocketagent.voice.VoiceMode
import dev.pocketagent.voice.VoiceSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** VOICE-UI: the voice settings page shows what each mode needs, and what it saves is what the engine reads. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class VoiceGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    private fun s(id: Int, vararg args: Any) = gate.context.getString(id, *args)
    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun stored() = VoiceSettings(PrefsKeyValueStore(gate.context.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE)))
    private fun tap(text: String) { compose.onAllNodes(hasClickAction() and hasText(text)).onFirst().performClick(); gate.settle(800) }

    private fun open() {
        gate.context.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        gate.launch("skipWelcome" to true, "page" to "settings")
        tap(s(R.string.settings_voice))
    }

    /** Saves go through Dispatchers.IO; give the write a moment on the real clock. */
    private fun <T> eventually(expected: T, read: () -> T): T {
        repeat(40) { if (read() == expected) return expected; Thread.sleep(50); gate.settle(16) }
        return read()
    }

    @Test fun automaticShowsCloudAndLocal() {
        open()
        assertTrue(shows(s(R.string.voice_service)))
        assertTrue(shows(s(R.string.voice_local_model)))
    }

    @Test fun thisPhoneOnlyHidesTheCloudAndSticks() {
        open()
        tap(s(R.string.voice_local))
        assertFalse("no cloud form when audio must stay on the phone", shows(s(R.string.voice_service)))
        assertTrue("says the model is needed first", shows(s(R.string.voice_local_needed)))
        assertEquals(VoiceMode.OnDevice, eventually(VoiceMode.OnDevice) { stored().mode })
    }

    @Test fun cloudHidesTheLocalModelAndSaysNoKey() {
        open()
        tap(s(R.string.voice_cloud))
        assertFalse(shows(s(R.string.voice_local_model)))
        assertTrue(shows(s(R.string.voice_cloud_needs_key)))
    }

    @Test fun deepSeekAsksNoModelButOpenAiDoes() {
        open()
        val modelField = hasSetTextAction() and hasContentDescription(s(R.string.model_name))
        assertTrue(compose.onAllNodes(modelField).fetchSemanticsNodes().isEmpty())
        tap(s(R.string.mdl_provider))
        tap("OpenAI")
        assertEquals(1, compose.onAllNodes(modelField).fetchSemanticsNodes().size)
        assertTrue(shows("api.openai.com/v1/audio/transcriptions"))
    }

    @Test fun saveWritesWhatTheEngineReads() {
        open()
        tap(s(R.string.mdl_provider))
        tap("Groq")
        compose.onNode(hasSetTextAction() and hasContentDescription(s(R.string.model_name))).performTextInput("whisper-large-v3")
        gate.settle(300)
        compose.onAllNodesWithText(s(R.string.save)).onFirst().performClick()
        gate.settle(300)
        assertEquals(AsrProviders.GROQ, eventually(AsrProviders.GROQ) { stored().provider })
        // Picking Groq already saved its default model on IO; the typed one lands after it, so wait for it too.
        assertEquals("whisper-large-v3", eventually("whisper-large-v3") { stored().model })
    }

    @Test fun everyTargetIsAtLeast48dp() {
        open()
        val small = gate.clickables().filter { it.wDp < 47.5f || it.hDp < 47.5f }
        assertTrue("under 48dp: $small", small.isEmpty())
    }
}
