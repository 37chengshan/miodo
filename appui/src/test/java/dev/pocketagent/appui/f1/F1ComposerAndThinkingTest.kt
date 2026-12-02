package dev.pocketagent.appui.f1

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.Composer
import dev.pocketagent.appui.ui.HOLD_TO_ALLOW_MS
import dev.pocketagent.appui.ui.HoldToAllowButton
import dev.pocketagent.appui.ui.LocalNames
import dev.pocketagent.appui.ui.LocalReasoningSettings
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.ReasoningDisplayMode
import dev.pocketagent.appui.ui.ThoughtRow
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.rememberNames
import dev.pocketagent.appui.ui.thinkingDepthToWire
import dev.pocketagent.appui.ui.wireToThinkingDepth
import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.llm.probe.ToolProbe
import dev.pocketagent.model.ModelSettingsController
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.ReasoningSettings
import dev.pocketagent.model.ReasoningStore
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.secrets.CipherBlob
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.SecretCrypto
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class F1ComposerAndThinkingTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun disableShaders() {
        Shaders.enabled = false
    }

    private class MemKv : KeyValueStore {
        private val values = ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String): Boolean { values[key] = value; return true }
        override fun putAll(values: Map<String, String>): Boolean { this.values.putAll(values); return true }
        override fun remove(key: String): Boolean = values.remove(key) != null
        override fun clear(): Boolean { values.clear(); return true }
    }

    private class TestCrypto : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob = CipherBlob(ByteArray(12), plain)
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = ciphertext
    }

    @Test
    fun thinkingDepthWireConversionMapsStandardLaddersAndBudgets() {
        val levels = listOf("low", "medium", "high")
        assertEquals("low", thinkingDepthToWire(ThinkingDepth.Fast, levels))
        assertEquals("medium", thinkingDepthToWire(ThinkingDepth.Standard, levels))
        assertEquals("high", thinkingDepthToWire(ThinkingDepth.Deep, levels))

        assertEquals(ThinkingDepth.Fast, wireToThinkingDepth("low", levels))
        assertEquals(ThinkingDepth.Standard, wireToThinkingDepth("medium", levels))
        assertEquals(ThinkingDepth.Deep, wireToThinkingDepth("high", levels))

        val budgets = listOf("budget:1024", "budget:8192", "budget:24576")
        assertEquals(ThinkingDepth.Fast, wireToThinkingDepth("budget:1024", budgets))
        assertEquals(ThinkingDepth.Standard, wireToThinkingDepth("budget:8192", budgets))
        assertEquals(ThinkingDepth.Deep, wireToThinkingDepth("budget:24576", budgets))

        // Custom/eco models with no fixed ladder map Fast->none, Standard->low, Deep->high.
        assertEquals("none", thinkingDepthToWire(ThinkingDepth.Fast, emptyList()))
        assertEquals("low", thinkingDepthToWire(ThinkingDepth.Standard, emptyList()))
        assertEquals("high", thinkingDepthToWire(ThinkingDepth.Deep, emptyList()))
        assertEquals(ThinkingDepth.Fast, wireToThinkingDepth("none", emptyList()))
        assertEquals(ThinkingDepth.Standard, wireToThinkingDepth("low", emptyList()))
        assertEquals(ThinkingDepth.Deep, wireToThinkingDepth("high", emptyList()))
    }

    @Test
    fun reasoningDisplayModePersistsAcrossSharedPreferences() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(ReasoningDisplayMode.SingleLineTicker, ReasoningDisplayMode.read(ctx))
        ReasoningDisplayMode.write(ctx, ReasoningDisplayMode.Expanded)
        assertEquals(ReasoningDisplayMode.Expanded, ReasoningDisplayMode.read(ctx))
        ReasoningDisplayMode.write(ctx, ReasoningDisplayMode.Compact)
        assertEquals(ReasoningDisplayMode.Compact, ReasoningDisplayMode.read(ctx))
        assertEquals(3, ReasoningDisplayMode.entries.size)
    }

    @Test
    fun liveThoughtRowCanBeExpandedWhileRunning() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                ThoughtRow(
                    text = "第一步检查网络。第二步准备动作。",
                    startedAt = 0L,
                    endedAt = null,
                    now = { 3_000L },
                    displayMode = ReasoningDisplayMode.SingleLineTicker,
                )
            }
        }
        compose.mainClock.advanceTimeBy(200)
        compose.onNode(hasClickAction()).performClick()
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("第一步检查网络。", substring = true).assertExists()
    }

    @Test
    fun composerBusySubmitDefaultsToSteerAndUpdatesReasoningSettings() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val reasoningStore = ReasoningStore(MemKv())
        val secrets = SecretStore(MemKv(), TestCrypto())
        val providerStore = ProviderSettingsStore(MemKv(), secrets)
        val fakeHttp = Interceptor { chain ->
            val json = """{"object":"list","data":[{"id":"deepseek-chat"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json.toResponseBody("application/json".toMediaType())).build()
        }
        val client = OkHttpClient.Builder().addInterceptor(fakeHttp).build()
        val controller = ModelSettingsController(providerStore, toolProbe = ToolProbe(client), probe = ModelProbe(client))
        runBlocking {
            val acc = controller.addAccount("deepseek", key = "sk-synthetic").getOrThrow()
            controller.setMainModel(acc.id, "deepseek-chat")
        }
        val snapshots = ModelSnapshots(providerStore, secrets, reasoningLevelOf = { ref, role -> reasoningStore.level(ref, role) })
        val settings = ReasoningSettings.of(reasoningStore, snapshots)

        var steered: String? = null
        var queued: String? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(false),
                LocalNames provides rememberNames(),
                LocalReasoningSettings provides settings,
            ) {
                Composer(
                    draft = "改发测试",
                    onDraft = {},
                    busy = true,
                    backdrop = rememberLayerBackdrop(),
                    attachments = emptyList(),
                    onAttach = {},
                    onRemove = {},
                    send = {},
                    stop = {},
                    talk = {},
                    onSteer = { steered = it },
                    onQueue = { queued = it },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(ctx.getString(R.string.cd_steer)).performClick()
        assertEquals("改发测试", steered)
        assertEquals(null, queued)

        compose.onNodeWithContentDescription(ctx.getString(R.string.cd_add)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.plus_deep)).performClick()
        compose.waitForIdle()
        assertEquals("high", settings.forRole(ReasoningRole.Main)?.level(ReasoningRole.Main))
    }

    @Test
    fun holdToAllowResetsOnEarlyCancelAndAllowsOnFullHold() {
        var allowed = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                HoldToAllowButton("按住允许", "允许", Color.Blue, Color.White, Modifier, true, 99L) {
                    allowed++
                }
            }
        }
        compose.onNodeWithContentDescription("允许").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(350)
        compose.onNodeWithContentDescription("允许").performTouchInput { cancel() }
        compose.mainClock.advanceTimeBy(400)
        assertEquals(0, allowed)

        compose.onNodeWithContentDescription("允许").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_ALLOW_MS + 100L)
        compose.onNodeWithContentDescription("允许").performTouchInput { up() }
        assertTrue(allowed == 1)
    }
}
