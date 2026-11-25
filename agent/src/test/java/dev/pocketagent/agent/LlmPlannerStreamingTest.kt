package dev.pocketagent.agent

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.TurnListener
import dev.pocketagent.llm.Usage
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** THINK clause 4: the planner streams, asks for the reasoning language, and scopes the apps. */
class LlmPlannerStreamingTest {

    private val configPrefs = MemoryKeyValueStore()
    private val config = ModelConfigStore(configPrefs)
    private val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
    private val requests = ArrayList<ChatRequest>()
    private val listeners = ArrayList<TurnListener?>()
    private var reasoningPieces: List<String> = emptyList()
    private val failures = ArrayDeque<LlmError>()

    private val planJson = """
        {"title":"发消息","app":"M0 Inbox","pkg":"dev.pocketagent.m0target","to":"测试收件人",
         "body":"你好","steps":["打开 M0 Inbox"]}
    """.trimIndent()

    private fun planner(): LlmPlanner {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-reasoner")
        return LlmPlanner(config, secrets) { _, _ ->
            object : ChatClient {
                override fun start(request: ChatRequest): PendingTurn = start(request, object : TurnListener {})

                override fun start(request: ChatRequest, listener: TurnListener): PendingTurn {
                    requests.add(request)
                    listeners.add(listener)
                    return object : PendingTurn {
                        override fun await(): Turn {
                            failures.removeFirstOrNull()?.let { throw it }
                            reasoningPieces.forEach { listener.onReasoning(it) }
                            return Turn(planJson, reasoningPieces.joinToString(""), emptyList(), StopReason.EndTurn, Usage(1, 1, 0, 0), 1)
                        }

                        override fun cancel() {}
                    }
                }
            }
        }
    }

    @Test
    fun thePlanRequestStreamsAndDeliversReasoningThroughTheContext() {
        reasoningPieces = listOf("先看", "任务")
        val seen = ArrayList<String>()
        planner().plan("给妈妈发消息", PlanContext(language = "zh") { seen.add(it) })

        val request = requests.single()
        assertTrue("the planner asks for a stream so reasoning arrives live", request.stream)
        assertEquals(120_000L, request.timeoutMs)
        assertEquals(listOf("先看", "任务"), seen)
    }

    @Test
    fun aPlanThatNeverCameIsAskedForOnceMore() {
        for (error in listOf(LlmError.Timeout(), LlmError.Empty(), LlmError.Malformed("x"), LlmError.Truncated("x"))) {
            requests.clear()
            failures += error
            planner().plan("x", PlanContext(language = "zh"))
            assertEquals("$error", 2, requests.size)
        }
    }

    @Test
    fun aPlanIsAskedForAtMostTwiceAndAProviderThatSaidNoOnce() {
        for ((errors, asked) in listOf(
            List(2) { LlmError.Timeout() } to 2,
            listOf(LlmError.Http(401, "", 1)) to 1,
            listOf(LlmError.Cancelled()) to 1,
        )) {
            requests.clear()
            failures += errors
            val thrown = runCatching { planner().plan("x", PlanContext(language = "zh")) }.exceptionOrNull()
            assertTrue("$thrown", thrown is LlmError)
            assertEquals("$errors", asked, requests.size)
        }
    }

    @Test
    fun theSystemPromptAsksForTheReasoningLanguageExplicitly() {
        planner().plan("x", PlanContext(language = "zh"))
        val system = (requests.single().messages.first() as dev.pocketagent.llm.Message.System).text
        assertTrue(system.contains("Write all of your reasoning in Simplified Chinese (简体中文), because the user reads it."))
        // S4: the plan chooses the app and names its package; the loop works the screen from there.
        assertTrue("the package format is shown", system.contains("dev.pocketagent.m0target"))
        assertTrue("the model picks the app", system.contains("包名"))

        requests.clear()
        planner().plan("x", PlanContext(language = "en"))
        val english = (requests.single().messages.first() as dev.pocketagent.llm.Message.System).text
        assertTrue(english.contains("Write all of your reasoning in English, because the user reads it."))
        assertFalse(english.contains("简体中文"))
        assertTrue("the model picks the app", english.contains("package name"))
    }

    @Test
    fun aPlanForAnotherAppStillCarriesItsRealPackage() {
        // The prompt tells the model to keep the real package; the engine (not the planner) explains
        // the limitation. Parsing must not rewrite it to M0 Inbox.
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-reasoner")
        val otherPlan = """{"title":"t","app":"微信","pkg":"com.tencent.mm","to":"妈妈","body":"hi","steps":["打开微信"]}"""
        val planner = LlmPlanner(config, secrets) { _, _ ->
            object : ChatClient {
                override fun start(request: ChatRequest): PendingTurn = object : PendingTurn {
                    override fun await(): Turn = Turn(otherPlan, null, emptyList(), StopReason.EndTurn, null, 1)
                    override fun cancel() {}
                }
            }
        }
        assertEquals("com.tencent.mm", planner.plan("给妈妈发微信", PlanContext()).pkg)
    }
}
