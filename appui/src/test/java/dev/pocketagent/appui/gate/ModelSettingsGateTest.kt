package dev.pocketagent.appui.gate

import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.onAllNodesWithText
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.LocalModelSettings
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.ModelSettingsPage
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ModelSettingsController
import dev.pocketagent.model.ProviderSettingsStore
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
import org.robolectric.annotation.GraphicsMode

/**
 * Model settings, Figma A (tt 11-28), drawn from SMC-M's real controller over memory stores and a probe whose HTTP
 * is answered in-process — nothing leaves the JVM and no key is real. Shots: build/gate-shots/model-*.png.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class ModelSettingsGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private class MapStore : KeyValueStore {
        private val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String): Boolean { values[key] = value; return true }
        override fun putAll(values: Map<String, String>): Boolean { this.values.putAll(values); return true }
        override fun remove(key: String): Boolean = values.remove(key) != null
        override fun clear(): Boolean { values.clear(); return true }
    }

    private class PlainCrypto : SecretCrypto {
        override fun encrypt(plain: ByteArray): CipherBlob = CipherBlob(ByteArray(12), plain)
        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = ciphertext
    }

    /** A provider that lists five models and answers every chat request. */
    /** A model that answers in prose and never calls a tool. */
    private var proseOnly = false
    private val fake = Interceptor { chain ->
        val path = chain.request().url.encodedPath
        val body = if (path.endsWith("/models")) {
            """{"object":"list","data":[{"id":"deepseek-v4"},{"id":"deepseek-v4-flash"},{"id":"deepseek-r2"},{"id":"deepseek-v3.2"},{"id":"deepseek-coder-v3"}]}"""
        } else if (chain.request().body?.let { b -> okio.Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty().contains("get_time")) {
            if (proseOnly) "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"It is noon.\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n" else
            // The tool leg of the connection test: a model that calls the probe's tool.
"data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"get_time\",\"arguments\":\"{}\"}}]},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
        } else {
            """{"id":"x","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody((if (body.startsWith("data:")) "text/event-stream" else "application/json").toMediaType())).build()
    }

    private lateinit var providerStore: ProviderSettingsStore
    private lateinit var secrets: SecretStore
    private val reasoningStore = dev.pocketagent.model.ReasoningStore(MapStore())

    /** The same stores the controller writes, read the way a run reads them (levels included). */
    private fun snapshots() = dev.pocketagent.model.ModelSnapshots(providerStore, secrets, reasoningLevelOf = { ref, role -> reasoningStore.level(ref, role) })

    private fun controller(withAccount: Boolean): ModelSettingsController {
        secrets = SecretStore(MapStore(), PlainCrypto())
        providerStore = ProviderSettingsStore(MapStore(), secrets)
        val store = providerStore
        val client = OkHttpClient.Builder().addInterceptor(fake).build()
        val c = ModelSettingsController(store, probe = ModelProbe(client), toolProbe = dev.pocketagent.llm.probe.ToolProbe(client))
        if (withAccount) runBlocking {
            val a = c.addAccount("deepseek", key = "sk-test-not-real").getOrThrow()
            c.setMainModel(a.id, "deepseek-v4")
            c.setFallback(0, ModelRef(a.id, "deepseek-v4-flash"))
        }
        return c
    }

    private fun show(c: ModelSettingsController, dark: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(dark),
                LocalModelSettings provides c,
                dev.pocketagent.appui.ui.LocalReasoningSettings provides dev.pocketagent.model.ReasoningSettings.of(reasoningStore, snapshots()),
            ) { ModelSettingsPage(onBack = {}) }
        }
        compose.waitForIdle()
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/model-$name.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun rolesShowTheChainThePlannerWalks() {
        val c = controller(true)
        show(c)
        compose.onAllNodes(androidx.compose.ui.test.hasText("deepseek-v4"))[0].assertExists()
        compose.onAllNodes(androidx.compose.ui.test.hasText("deepseek-v4-flash"))[0].assertExists()
        shot("roles")
    }

    @Test fun depthIsChosenPerRoleAndReachesTheRun() {
        val c = controller(true)
        show(c)
        compose.onNodeWithText("思考深度").performScrollTo()
        shot("roles-depth")
        compose.onAllNodes(androidx.compose.ui.test.hasText("主模型"))[1].performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("默认").assertExists()
        compose.onNodeWithText("高").performClick()
        compose.waitForIdle()
        val main = c.state.value.roles.main!!
        assertEquals("high", reasoningStore.level(main, dev.pocketagent.model.ReasoningRole.Main))
        // The level the page wrote is the one the run's main binding carries.
        assertEquals("high", (snapshots().snapshot().main as dev.pocketagent.model.RoleBinding.Ready).reasoningLevel)
        // A fallback keeps its own level: the main model's choice does not leak into it.
        assertEquals(null, reasoningStore.level(c.state.value.roles.mainFallbacks[0], dev.pocketagent.model.ReasoningRole.Fallback))
        shot("depth")
        compose.onNodeWithText("自己填写").performClick()
        compose.waitForIdle()
        assertTrue(reasoningStore.custom(main) != null)
        compose.onNodeWithText("加一档").performScrollTo()
        compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction())[0].performTextInput("medium")
        compose.onNodeWithText("添加").performClick()
        compose.waitForIdle()
        assertTrue(reasoningStore.custom(main)!!.contains("medium"))
        shot("depth-manual")
        compose.onNodeWithText("自动匹配").performClick()
        compose.waitForIdle()
        assertEquals(null, reasoningStore.custom(main))
    }

    @Test fun eachFallbackSlotHasItsOwnDepth() {
        val c = controller(true)
        val acc = c.state.value.accounts.single()
        runBlocking { c.setFallback(1, ModelRef(acc.id, "deepseek-r2")) }
        show(c)
        // The slot names appear twice: once in the roles, once under 思考深度.
        assertEquals(2, compose.onAllNodes(androidx.compose.ui.test.hasText("备用 2")).fetchSemanticsNodes().size)
        compose.onAllNodes(androidx.compose.ui.test.hasText("备用 2"))[1].performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("deepseek-r2").assertExists()
        compose.onNodeWithText("高").performClick()
        compose.waitForIdle()
        assertEquals("high", reasoningStore.level(ModelRef(acc.id, "deepseek-r2"), dev.pocketagent.model.ReasoningRole.Fallback))
        assertEquals(null, reasoningStore.level(ModelRef(acc.id, "deepseek-v4-flash"), dev.pocketagent.model.ReasoningRole.Fallback))
    }

    @Test fun aModelThatAnswersInProseIsConnectedButCannotRunTasks() {
        // Every chat gets "ok" and no tool call: the probe connects, the tool leg does not pass.
        proseOnly = true
        val c = controller(true)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("测试").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("连上了，但它不调用工具，没法执行任务").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("能用", substring = true).assertDoesNotExist()
        assertTrue("prose is not a verified model", c.state.value.accounts.single().verifiedModels.isEmpty())
    }

    @Test fun testingAfterAnEditShowsTheFreshVerdict() {
        // The green-test audit's epoch case: the page drops a result whose configEpoch is not the account's. Press
        // "test" after a key edit (epoch >= 1), so the result must carry the edit's epoch or disappear.
        proseOnly = true
        val c = controller(true)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("密钥").performClick()
        compose.waitForIdle()
        field("密钥").performTextClearance()
        field("密钥").performTextInput("sk-replaced-not-real")
        compose.onAllNodesWithText("保存")[0].performClick()
        compose.waitUntil(5_000) { c.state.value.accounts.single().configEpoch >= 1 }

        compose.onNodeWithText("测试").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("连上了，但它不调用工具，没法执行任务").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun movingTheAddressToAnotherOriginAsksForTheKeyInTheSameSave() {
        val c = controller(true)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("地址").performClick()
        compose.waitForIdle()
        val field = compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction())[0]
        field.performTextClearance()
        field.performTextInput("https://other.example.com/v1")
        compose.waitForIdle()
        compose.onNodeWithText("更改服务地址后，请重新填写该地址的密钥。旧密钥仅用于原地址。").assertExists()
        compose.onAllNodesWithText("保存")[0].assertIsNotEnabled()
        compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction())[1].performTextInput("sk-other-not-real")
        compose.waitForIdle()
        compose.onAllNodesWithText("保存")[0].assertIsEnabled().performClick()
        compose.waitUntil(5_000) { c.state.value.accounts.single().baseUrl.contains("other.example.com") }
        val moved = c.state.value.accounts.single()
        assertEquals("the new key went with the new address", "sk-other-not-real", providerStore.key(moved))
    }

    @Test fun onlyAToolCallEarnsTheToolTestedMark() {
        val c = controller(true)
        val a = c.state.value.accounts.single()
        runBlocking { c.testTools(a.id, "deepseek-v4") }
        show(c)
        compose.onNodeWithText("DeepSeek · 工具调用已测通", substring = true).assertExists()
    }

    @Test fun aProseAnswerNeverShowsTheToolTestedMark() {
        val c = controller(true)
        val a = c.state.value.accounts.single()
        // What an ordinary run leaves behind: the connection proven, no tool call proven.
        providerStore.write(providerStore.read().let { st ->
            st.copy(accounts = st.accounts.map { it.copy(verifiedModels = setOf("deepseek-v4"), toolVerifiedModels = emptySet()) })
        })
        runBlocking { c.updateAccount(a.id, name = "DeepSeek") } // any edit republishes the state
        assertEquals(setOf("deepseek-v4"), c.state.value.accounts.single().verifiedModels)
        show(c)
        compose.onNodeWithText("工具调用已测通", substring = true).assertDoesNotExist()
        compose.onNodeWithText("DeepSeek · 已连通 · 工具调用未测", substring = true).assertExists()
        // Reopening the detail page shows no green mark either.
        compose.onNodeWithText("服务商").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("工具调用已测通", substring = true).assertDoesNotExist()
    }

    @Test fun levelChipsAreNamedRadioButtons() {
        val c = controller(true)
        show(c)
        compose.onAllNodes(androidx.compose.ui.test.hasText("主模型"))[1].performScrollTo().performClick()
        compose.waitForIdle()
        for (word in listOf("默认", "关闭", "高")) {
            compose.onNodeWithText(word).assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.RadioButton))
        }
        compose.onNodeWithText("默认").assert(androidx.compose.ui.test.isSelected())
    }

    @Test fun deletingAProviderGoesBackOnePage() {
        val c = controller(true)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("删除服务商").performScrollTo().performClick()
        compose.onNodeWithText("再点一次确认删除").performClick()
        compose.waitUntil(5_000) { c.state.value.accounts.isEmpty() }
        compose.waitForIdle()
        // Back on the providers list, not two pages back on the roles.
        compose.onNodeWithText("添加服务商").assertExists()
        compose.onNodeWithText("角色").assertDoesNotExist()
    }

    @Test fun pickingAModelSetsTheRole() {
        val c = controller(true)
        show(c)
        compose.onAllNodes(androidx.compose.ui.test.hasText("主模型"))[0].performClick()
        compose.waitForIdle()
        shot("pick")
        compose.onNodeWithText("deepseek-r2").performClick()
        compose.waitUntil(5_000) { c.state.value.roles.main?.modelId == "deepseek-r2" }
        assertEquals("deepseek-r2", c.state.value.roles.main?.modelId)
    }

    @Test fun providerDetailAndItsTest() {
        val c = controller(true)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.waitForIdle()
        shot("providers")
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("测试").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("能用", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        shot("detail")
    }

    @Test fun addingStartsFromTheGroupedList() {
        val c = controller(false)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.onNodeWithText("添加服务商").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("官方 API").assertExists()
        shot("add")
        compose.onNodeWithText("完全自定义").performClick()
        compose.waitForIdle()
        shot("custom")
    }

    private fun field(label: String) = compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasContentDescription(label))
    private fun shows(text: String) = compose.onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    /** Ported from the old page: an address that cannot be used is said, and nothing is saved. */
    @Test fun aBadAddressIsSaid() {
        val c = controller(false)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.onNodeWithText("添加服务商").performClick()
        compose.onNodeWithText("完全自定义").performClick()
        compose.waitForIdle()
        field("地址").performTextInput("ftp://example.com")
        compose.onNodeWithText("保存并拉取模型").performClick()
        compose.waitUntil(5_000) { shows("地址用不了") }
        assertEquals(0, c.state.value.accounts.size)
    }

    /** Ported: a key the store refuses shows why, and nothing is saved. */
    @Test fun aRefusedKeyShowsWhy() {
        val c = controller(false)
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.onNodeWithText("添加服务商").performClick()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()
        // The field's cursor / page ambient animation is endless by design; drive the frame clock here instead of
        // waiting for an idle tree that a live text field never reaches.
        compose.mainClock.autoAdvance = false
        field("密钥").performTextInput("sk-has a space")
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("保存并拉取模型").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        assertTrue(shows("密钥不能包含空格或换行"))
        assertEquals(0, c.state.value.accounts.size)
    }

    /** Ported: with no key stored, "test" asks for the key instead of sending a request that can only fail. */
    @Test fun testingWithoutAKeyAsksForOne() {
        val c = controller(false)
        runBlocking { c.addAccount("deepseek").getOrThrow() }
        show(c)
        compose.onNodeWithText("服务商").performClick()
        compose.onNodeWithText("DeepSeek").performClick()
        compose.waitForIdle()
        assertTrue(shows("缺密钥"))
        compose.onNodeWithText("测试").performClick()
        compose.waitForIdle()
        field("密钥").assertExists()
    }

    @Test fun darkRoles() {
        show(controller(true), dark = true)
        shot("roles-dark")
    }
}
