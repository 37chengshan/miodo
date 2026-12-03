package dev.pocketagent.agent

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmPlannerTest {

    private val configPrefs = MemoryKeyValueStore()
    private val config = ModelConfigStore(configPrefs)
    private val secretPrefs = MemoryKeyValueStore()
    private val secrets = SecretStore(secretPrefs, AesGcmCrypto())
    private val seenKeys = ArrayList<dev.pocketagent.secrets.PlannerCredential>()
    private val seenSettings = ArrayList<ModelSettings>()
    private val requests = ArrayList<ChatRequest>()

    private val planJson = """
        {"title":"发消息","app":"M0 Inbox","pkg":"dev.pocketagent.m0target","to":"测试收件人",
         "body":"你好","steps":["打开 M0 Inbox","填写正文","发送"]}
    """.trimIndent()

    private fun planner(stop: StopReason = StopReason.EndTurn, text: String? = planJson): LlmPlanner =
        LlmPlanner(config, secrets) { settings, key ->
            seenSettings.add(settings)
            seenKeys.add(key)
            fakeClient(text, stop)
        }

    private fun fakeClient(text: String?, stop: StopReason): ChatClient = object : ChatClient {
        override fun start(request: ChatRequest): PendingTurn {
            requests.add(request)
            return object : PendingTurn {
                override fun await(): Turn = Turn(text, null, emptyList(), stop, Usage(1, 1, 0, 0), 1)
                override fun cancel() {}
            }
        }
    }

    @Test
    fun readsTheKeyAndSettingsOnEveryPlan() {
        secrets.put(SecretStore.LLM, "sk-test-first")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val planner = planner()

        planner.plan("first", PlanContext())
        secrets.put(SecretStore.LLM, "sk-test-second")
        config.save("anthropic", "https://api.anthropic.com", "claude-sonnet-4-5")
        planner.plan("second", PlanContext())

        assertEquals(listOf("sk-test-first", "sk-test-second"), seenKeys.map { it.value })
        assertEquals(listOf("deepseek", "anthropic"), seenSettings.map { it.provider })
        assertEquals(listOf("deepseek-chat", "claude-sonnet-4-5"), seenSettings.map { it.model })
        assertEquals("https://api.anthropic.com", seenSettings[1].baseUrl)
    }

    @Test
    fun withoutAKeyItIsUnavailable() {
        val error = assertThrows(PlannerUnavailable::class.java) { planner().plan("hi", PlanContext()) }
        assertTrue(error.message!!.contains("not configured"))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun sendsThePlannerPromptAndAOneTurnRequest() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("openai", "https://api.openai.com", "gpt-4o-mini")
        planner().plan("给妈妈发晚安", PlanContext())

        val request = requests.single()
        assertEquals("gpt-4o-mini", request.model)
        // THINK: planning streams so the reasoning arrives while the answer is written.
        assertEquals(true, request.stream)
        assertTrue(request.tools.isEmpty())
        val system = request.messages.first() as Message.System
        assertTrue(system.text.contains("Reply with one JSON object only"))
        // M10a: the dynamic context (the date here) is its own message after the prefix; the owner's sentence is
        // always the last one.
        val user = request.messages.last() as Message.User
        assertEquals("给妈妈发晚安", (user.parts.single() as Part.Text).text)
        assertEquals("one context message before the request", 3, request.messages.size)
        // 120 s total while it streams (15 s first byte + 15 s idle are the client's).
        assertEquals(120_000, request.timeoutMs)
    }

    /**
     * M10b: the planner really sends the clock and the names — not just that the builder can.
     *
     * The online round's "in three hours" failure was the context lacking a time, so this goes through the same
     * `plan()` the phone calls and reads the request it built.
     */
    @Test
    fun contextCarriesLocalTimeAndNames() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val planner = LlmPlanner(
            config,
            secrets,
            now = { "2026-11-20T14:35:00+08:00" },
            names = { "喵办" to "小橘" },
        ) { _, _ -> fakeClient("""{"reply":"你好"}""", StopReason.EndTurn) }

        planner.plan("你好", PlanContext(language = "zh", reasoning = {}))

        val request = requests.single()
        val system = (request.messages.first() as Message.System).text
        assertTrue("the fixed prefix must not carry the clock", !system.contains("14:35"))
        assertTrue("the fixed prefix must not carry the names", !system.contains("小橘"))
        val context = (request.messages[1] as Message.User).parts.joinToString("\n") { (it as Part.Text).text }
        assertTrue("the context carries the local time", context.contains("14:35"))
        assertTrue("the context carries the weekday", context.contains("星期五"))
        assertTrue("the context carries the assistant name", context.contains("喵办"))
        assertTrue("the context carries the owner name", context.contains("小橘"))
        assertEquals("the owner sentence is last", "你好", (request.messages.last() as Message.User).parts.single().let { (it as Part.Text).text })
    }

    @Test
    fun parsesThePlan() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val plan = planner().plan("发消息", PlanContext())
        assertEquals("发消息", plan.title)
        assertEquals("M0 Inbox", plan.app)
        assertEquals("dev.pocketagent.m0target", plan.pkg)
        assertEquals("测试收件人", plan.to)
        assertEquals("你好", plan.body)
        assertEquals(3, plan.steps.size)
    }

    @Test
    fun unfinishedOrBrokenRepliesAreUnavailable() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        // G3c: a reply that ran into the token cap is shown as the chat answer it is when it reads as prose — the
        // owner asked a question and the model was answering it. A *plan-shaped* fragment is still a failure: half
        // a plan does not say what to do, and showing it would be showing a broken task as if it were an answer.
        assertThrows(PlannerUnavailable::class.java) {
            planner(text = "{\"title\":\"x\"", stop = StopReason.MaxTokens).plan("x", PlanContext())
        }.also { assertTrue(it.message!!.contains("finish")) }
        assertThrows(PlannerUnavailable::class.java) {
            planner(text = "{\"title\":\"x\"", stop = StopReason.EndTurn).plan("x", PlanContext())
        }
        // No text at all is not an answer in any reading.
        assertThrows(PlannerUnavailable::class.java) {
            planner(text = null).plan("x", PlanContext())
        }
        // A short sentence that could not be a plan is now the answer the model wrote, not a failure.
        assertEquals("not json at all", planner(text = "not json at all").plan("x", PlanContext()).reply)
    }

    @Test
    fun aRotatedKeyIsNotRetriedFromAnOldCopy() {
        secrets.put(SecretStore.LLM, "sk-test-old")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val planner = planner()
        planner.plan("a", PlanContext())
        secrets.remove(SecretStore.LLM)
        assertThrows(PlannerUnavailable::class.java) { planner.plan("b", PlanContext()) }
        assertEquals(listOf("sk-test-old"), seenKeys.map { it.value })
    }

    @Test
    fun anUnusableAddressRefusesToPlanInsteadOfUsingADefault() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        configPrefs.put(ModelConfigStore.KEY_BASE_URL, "ftp://nope")
        val error = assertThrows(PlannerUnavailable::class.java) { planner().plan("x", PlanContext()) }
        assertTrue(error.message!!.contains("repair"))
        assertTrue("no client may be built", seenKeys.isEmpty())
    }

    @Test
    fun anUnreadableKeyRefusesToPlan() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val unreadable = SecretStore(secretPrefs, dev.pocketagent.secrets.AesGcmCrypto())
        val unavailable = LlmPlanner(config, unreadable)
        assertThrows(PlannerUnavailable::class.java) { unavailable.plan("x", PlanContext()) }
    }

    @Test
    fun invalidJsonTriggersBoundedRepairRetryAndSucceeds() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val replies = ArrayDeque(
            listOf(
                """{"title":"给爸发微信","steps":["打开微信""",
                """{"title":"给爸发微信","app":"微信","pkg":"com.tencent.mm","to":"爸","body":"我是37","steps":["打开微信","找到爸","发送消息"]}""",
            ),
        )
        var elapsedMs = 0L
        val planner = LlmPlanner(config, secrets, monotonicMs = { elapsedMs }) { _, _ ->
            object : ChatClient {
                override fun start(request: ChatRequest): PendingTurn {
                    requests.add(request)
                    val text = replies.removeFirst()
                    return object : PendingTurn {
                        override fun await(): Turn {
                            elapsedMs = 35_000L
                            return Turn(text, null, emptyList(), StopReason.EndTurn, Usage(1, 1, 0, 0), 1)
                        }
                        override fun cancel() {}
                    }
                }
            }
        }

        val plan = planner.plan("打开微信给爸发消息", PlanContext(language = "zh"))
        assertEquals("com.tencent.mm", plan.pkg)
        assertEquals("爸", plan.to)
        assertEquals("first failed parse + 1 repair retry", 2, requests.size)
        assertEquals(requests.first().timeoutMs - 35_000L, requests.last().timeoutMs)
        val repairMsg = (requests.last().messages.last() as Message.User).parts.single() as Part.Text
        assertTrue("repair prompt should ask for valid JSON", repairMsg.text.contains("valid JSON"))
    }

    @Test
    fun repeatedInvalidJsonStopsAtBoundedRetryCap() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val planner = planner(text = """{"broken":""", stop = StopReason.EndTurn)

        assertThrows(PlannerUnavailable::class.java) { planner.plan("查拼多多订单", PlanContext(language = "zh")) }
        assertEquals("initial attempt + MAX_JSON_REPAIR_RETRIES", 1 + LlmPlanner.MAX_JSON_REPAIR_RETRIES, requests.size)
    }

    @Test
    fun incompletePlanObjectUsesTheSameBoundedRepair() {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save("deepseek", "https://api.deepseek.com", "deepseek-chat")
        val planner = planner(text = """{"title":"查拼多多订单","app":"拼多多","pkg":"com.xunmeng.pinduoduo"}""")

        assertThrows(PlannerUnavailable::class.java) { planner.plan("查拼多多订单", PlanContext(language = "zh")) }
        assertEquals(1 + LlmPlanner.MAX_JSON_REPAIR_RETRIES, requests.size)
    }
}
