package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.agent.RunMode
import dev.pocketagent.appui.R
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.model.ThinkingDepth
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w360dp-h720dp")
class PlusMenuUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun selectingSettingsKeepsTheMenuOpenAndStoresBothPreferences() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        RunModePref.set(context, RunMode.Auto)
        ModelStorage.config(context).setThinkingDepth(ThinkingDepth.Deep)
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false), LocalNames provides rememberNames()) {
                Composer("", {}, false, rememberLayerBackdrop(),
                    attachments = emptyList(), onAttach = {}, onRemove = {}, send = {}, stop = {}, talk = {})
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.cd_add)).performClick()
        compose.onNodeWithText(context.getString(R.string.plus_photos)).assertExists()
        compose.onNodeWithText(context.getString(runModeName(RunMode.Foreground))).performClick()
        compose.onNodeWithText(context.getString(R.string.plus_fast)).performClick()
        compose.onNodeWithText(context.getString(R.string.plus_files)).assertExists()
        assertEquals(RunMode.Foreground, RunModePref.get(context))
        assertEquals(ThinkingDepth.Fast, ModelStorage.config(context).thinkingDepth())
    }
}
