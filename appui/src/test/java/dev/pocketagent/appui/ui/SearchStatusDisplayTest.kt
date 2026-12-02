package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.pocketagent.agent.mika.capabilities.SearchBackend
import dev.pocketagent.appui.glass.Shaders
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class SearchStatusDisplayTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        Shaders.enabled = false
    }

    @Test
    fun displaysDeepSeekWhenSearchKeyActive() {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                WebSearchStatusRow(backend = SearchBackend.DeepSeek)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("搜索").assertIsDisplayed()
        compose.onNodeWithText("DeepSeek").assertIsDisplayed()
        compose.onNodeWithText("DeepSeek 搜索主源 · 免费源兜底").assertIsDisplayed()
    }

    @Test
    fun displaysFreeFallbackWhenNoSearchKey() {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                WebSearchStatusRow(backend = SearchBackend.Free)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("搜索").assertIsDisplayed()
        compose.onNodeWithText("免费源").assertIsDisplayed()
        compose.onNodeWithText("You.com · 维基百科兜底").assertIsDisplayed()
    }
}
