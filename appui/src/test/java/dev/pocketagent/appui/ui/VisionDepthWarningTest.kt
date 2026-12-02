package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettingsController
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningSettings
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.RoleChoice
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import dev.pocketagent.secrets.SecretStore
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class VisionDepthWarningTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        Shaders.enabled = false
    }

    private class MapStore : KeyValueStore {
        private val map = ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String): Boolean { map[key] = value; return true }
        override fun putAll(values: Map<String, String>): Boolean { map.putAll(values); return true }
        override fun remove(key: String): Boolean = map.remove(key) != null
        override fun clear(): Boolean { map.clear(); return true }
    }

    private class PlainCrypto : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob = CipherBlob(ByteArray(12), plain)
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = ciphertext
    }

    @Test
    fun classifiesNullAndNoneAsFastAndAnyThinkingLevelAsSlow() {
        assertFalse(isVisionSlowReasoningLevel(null))
        assertFalse(isVisionSlowReasoningLevel(""))
        assertFalse(isVisionSlowReasoningLevel("none"))
        assertFalse(isVisionSlowReasoningLevel(" NONE "))
        assertTrue(isVisionSlowReasoningLevel("low"))
        assertTrue(isVisionSlowReasoningLevel("medium"))
        assertTrue(isVisionSlowReasoningLevel("high"))
        assertTrue(isVisionSlowReasoningLevel("max"))
        assertTrue(isVisionSlowReasoningLevel("budget:4096"))
    }

    @Test
    fun visionDepthPageShowsSlowWarningWhenThinkingLevelSelected() {
        val kv = MapStore()
        val secrets = SecretStore(kv, PlainCrypto())
        val store = ProviderSettingsStore(kv, secrets)
        val reasoningStore = ReasoningStore(kv)
        val account = ProviderAccount(
            id = "open-design",
            providerId = Providers.CUSTOM,
            name = "Open Design",
            flavor = ApiFlavor.OpenAi,
            baseUrl = "https://amr-link.open-design.ai/v1",
            models = listOf(CachedModel("deepseek-v4.1-flash-eco")),
            typedModels = setOf("deepseek-v4.1-flash-eco"),
            visionDeclared = true,
        )
        secrets.put(account.keySlot, "sk-test-not-real")
        store.write(
            ModelSettingsState(
                accounts = listOf(account),
                roles = RoleChoices(
                    main = ModelRef(account.id, "deepseek-v4.1-flash-eco"),
                    vision = RoleChoice.Model(ModelRef(account.id, "deepseek-v4.1-flash-eco")),
                ),
            ),
        )
        val snapshots = ModelSnapshots(store, secrets, reasoningLevelOf = { ref, role -> reasoningStore.level(ref, role) })
        val controller = ModelSettingsController(store, probe = ModelProbe(OkHttpClient()), toolProbe = dev.pocketagent.llm.probe.ToolProbe(OkHttpClient()))

        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(false),
                LocalModelSettings provides controller,
                LocalReasoningSettings provides ReasoningSettings.of(reasoningStore, snapshots),
            ) {
                ModelSettingsPage(onBack = {})
            }
        }
        compose.waitForIdle()

        // Default vision depth displays "默认（关闭）" and opens vision depth page.
        compose.onNodeWithText("默认（关闭）").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()

        // Default hint is visible, slow warning is not shown yet.
        compose.onNodeWithText("看图默认关闭思考，约 4–6 秒返回结果；开启思考会明显变慢。", substring = true).assertIsDisplayed()
        compose.onNodeWithText("当前看图已开启思考", substring = true).assertDoesNotExist()

        // Selecting "高" shows the slow warning immediately.
        compose.onNodeWithText("高").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("当前看图已开启思考，截图识别可能显著变慢甚至超时，建议切回「默认」或「关闭」。").assertIsDisplayed()

        // Switching back to "关闭" clears the warning.
        compose.onNodeWithText("关闭").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("当前看图已开启思考", substring = true).assertDoesNotExist()
    }
}
