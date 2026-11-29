package dev.pocketagent.agent

import org.junit.Assert.assertArrayEquals
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M1-i18n FIX1: the model's instructions are not copy, and [ModelPrompts] is where they live.
 *
 * `NoHardCodedCopyTest` skips that one file. This test is the other half of that decision: the exemption is only
 * defensible while the file really holds nothing but model arguments, so it pins what the prompt says.
 */
class ModelPromptsTest {

    private fun hasCjk(text: String): Boolean = text.any { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }

    @Test
    fun theChinesePromptAsksForChineseReasoning() {
        // Measured, not stylistic: without this sentence the reasoning stayed English (2026-11-18).
        val prompt = ModelPrompts.plannerSystem("zh")
        assertTrue("the reasoning language is stated", prompt.contains("Write all of your reasoning in Simplified Chinese (简体中文)"))
        // S4: the plan chooses the app; the example package is still named so the model knows the format.
        assertTrue("the package format is shown", prompt.contains("dev.pocketagent.m0target"))
        assertTrue("the package identifies the app", prompt.contains("包名"))
        assertTrue("the prompt itself is Chinese", hasCjk(prompt))
    }

    @Test
    fun theEnglishPromptAsksForEnglishReasoning() {
        val prompt = ModelPrompts.plannerSystem("en")
        assertTrue(prompt.contains("Write all of your reasoning in English, because the user reads it."))
        assertTrue("the package identifies the app", prompt.contains("package name"))
        // The prompt itself is English; the Chinese example recipient is gone with the M0-Inbox-only rule.
        assertFalse("nothing else may be Chinese", hasCjk(prompt))
    }

    @Test
    fun theJsonContractIsInBothLanguages() {
        // The model is asked for one object with these keys; losing the contract would break planning silently.
        for (language in listOf("zh", "en")) {
            val prompt = ModelPrompts.plannerSystem(language)
            for (field in listOf("title", "app", "pkg", "to", "body", "steps")) {
                assertTrue("$language prompt is missing \"$field\"", prompt.contains("\"$field\""))
            }
            assertTrue(prompt.startsWith("You plan one Android task."))
        }
    }

    /**
     * M04: the settings section is part of the cacheable prefix.
     *
     * Two constructions must be the same bytes — a date, a name or any other state interpolated in would break the
     * provider's prefix cache on every request — and both languages must actually carry the ids the parser accepts,
     * because a model never told about `persona.agentName` cannot emit it.
     */
    /**
     * M10a: the cacheable prefix does not move when the request context does.
     *
     * Two requests with different dates, installed app lists, guides and memories must share the system message
     * byte for byte — that is what a provider's prefix cache hits on — and every one of those values must be in
     * the context message after it, never in the prefix.
     */
    @Test
    fun plannerPrefixIsByteIdenticalAcrossContexts() {
        fun sha256(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        assertEquals("planner-v7", ModelPrompts.PLANNER_PROMPT_VERSION)
        for (language in listOf("zh", "en")) {
            val first = LlmPlanner.plannerMessages(
                language = language,
                userText = "first",
                now = "2026-11-20T14:35:00+08:00",
                candidates = listOf("微信 = com.tencent.mm"),
                knowledge = "GUIDE-A",
                memory = "MEM-A",
            )
            val second = LlmPlanner.plannerMessages(
                language = language,
                userText = "second",
                now = "2031-06-09T09:10:00+08:00",
                candidates = listOf("支付宝 = com.eg.android.AlipayGphone"),
                knowledge = "GUIDE-B",
                memory = "MEM-B",
            )
            val systemFirst = (first.first() as Message.System).text
            val systemSecond = (second.first() as Message.System).text
            assertEquals("$language system prefix differs between contexts", sha256(systemFirst), sha256(systemSecond))
            assertTrue("$language prefix must not carry a date", !systemFirst.contains("2026-11-20T14:35"))
            assertTrue("$language prefix must not carry a guide", !systemFirst.contains("GUIDE-A"))
            assertTrue("$language prefix must not carry a memory", !systemFirst.contains("MEM-A"))
            assertTrue("$language prefix must not carry an app list", !systemFirst.contains("com.tencent.mm"))

            // The context is its own message, before the owner's sentence; it carries exactly those values.
            val contextMessage = (first[1] as Message.User).parts.joinToString("\n") { (it as Part.Text).text }
            assertTrue("$language context is missing the date", contextMessage.contains("2026-11-20"))
            assertTrue("$language context is missing the guide", contextMessage.contains("GUIDE-A"))
            assertTrue("$language context is missing the memory", contextMessage.contains("MEM-A"))
            assertTrue("$language context is missing the app list", contextMessage.contains("com.tencent.mm"))
            assertEquals("$language owner sentence comes last", "first", (first.last() as Message.User).parts.single().let { (it as Part.Text).text })
        }
    }

    /**
     * M10b: time, names and installed candidates are context, so they cannot move the prefix either.
     *
     * This is the same claim as [plannerPrefixIsByteIdenticalAcrossContexts] for the values the second online
     * round added; a model that could see "14:35" in the system prompt would also see it in every cached prefix.
     */
    @Test
    fun prefixStaysByteIdenticalWithTimeAndNames() {
        fun sha256(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        for (language in listOf("zh", "en")) {
            val chinese = language == "zh"
            val first = LlmPlanner.plannerMessages(
                language = language,
                userText = "first",
                now = "2026-11-20T14:35:00+08:00",
                agentName = if (chinese) "喵办" else "Miodo",
                ownerName = if (chinese) "小橘" else "Xiaoyu",
                candidates = listOf("微信 = com.tencent.mm"),
            )
            val second = LlmPlanner.plannerMessages(
                language = language,
                userText = "second",
                now = "2026-11-21T09:05:00+00:00",
                agentName = "Helper",
                ownerName = "Boss",
                candidates = listOf("支付宝 = com.eg.android.AlipayGphone"),
            )
            val systemFirst = (first.first() as Message.System).text
            val systemSecond = (second.first() as Message.System).text
            assertEquals("$language prefix differs when the clock/names/candidates differ", sha256(systemFirst), sha256(systemSecond))
            assertTrue("$language prefix carries the clock", !systemFirst.contains("14:35"))
            assertTrue("$language prefix carries a name", !systemFirst.contains(if (chinese) "小橘" else "Xiaoyu"))
            assertTrue("$language prefix carries a package", !systemFirst.contains("com.tencent.mm"))

            val context = (first[1] as Message.User).parts.joinToString("\n") { (it as Part.Text).text }
            assertTrue("$language context is missing the clock", context.contains("14:35"))
            assertTrue(
                "$language context is missing the weekday",
                context.contains(if (chinese) "星期五" else "Friday"),
            )
            assertTrue("$language context is missing the owner name", context.contains(if (chinese) "小橘" else "Xiaoyu"))
            assertTrue("$language context is missing a candidate", context.contains("com.tencent.mm"))
        }
    }

    @Test
    fun settingsSectionIsByteStable() {
        for (language in listOf("zh", "en")) {
            val first = ModelPrompts.plannerSystem(language).toByteArray(Charsets.UTF_8)
            val second = ModelPrompts.plannerSystem(language).toByteArray(Charsets.UTF_8)
            assertArrayEquals("$language system prompt changed between constructions", first, second)
            val prompt = String(first, Charsets.UTF_8)
            for (token in listOf(
                "settings", "persona.agentName", "persona.ownerName", "appearance.theme", "live.fps",
                // M04b: every registered id is named in the prefix, or the model cannot emit it.
                "asr.mode", "tts.voice", "tts.systemFallback", "approval.mode", "approval.sendPreview",
                "device.runMode", "live.overlay", "device.keepAwake", "device.muteTaskApp",
                "device.accessibilityRepair",
                // M13a: the cat's switch.
                "delight.enabled",
            )) {
                assertTrue("$language prompt never mentions $token", prompt.contains(token))
            }
            for (page in listOf(
                "model", "voice", "pairing", "approval", "appearance", "schedules", "shortcuts", "live",
                "care", "runmode",
            )) {
                assertTrue("$language prompt never names the $page page", prompt.contains(page))
            }
            assertTrue("$language prompt names the JSON key", prompt.contains("\"settings\""))
        }
    }

    @Test
    fun thePromptTeachesNegationNamesDefaultsAndReads() {
        // M10c: the five sentence shapes v5 misclassified. Each one is a rule in the settings block, in both
        // languages, so a model that reads the last block still knows what to do with them.
        val zh = ModelPrompts.plannerSystem("zh")
        assertTrue("zh: a negative sentence is the setting off", zh.contains("否定句就是关闭"))
        assertTrue("zh: an imperative opens the switch", zh.contains("是打开对应开关（true）"))
        assertTrue("zh: 'you are called' is the assistant's name", zh.contains("persona.agentName（你自己的名字）"))
        assertTrue("zh: a name default is a clear, not a read", zh.contains("value 为空字符串，不是 get"))
        assertTrue("zh: a question asks for the current value", zh.contains("问的是当前值：用 get"))
        assertTrue(
            "zh: only quoted/reported negation is not a request",
            zh.contains("主人自己针对某个设置说的否定就是设置请求"),
        )

        val en = ModelPrompts.plannerSystem("en")
        assertTrue("en: a negative sentence is the setting off", en.contains("A negative sentence about a setting is an off switch"))
        assertTrue("en: an imperative opens the switch", en.contains("opens the switch (true)"))
        assertTrue("en: 'go by' is the assistant's name", en.contains("persona.agentName (your own name)"))
        assertTrue("en: a name default is a clear, not a read", en.contains("a set with an empty value, not a get"))
        assertTrue("en: a question asks for the current value", en.contains("asks for the current value: use get"))
        assertTrue(
            "en: only quoted/reported negation is not a request",
            en.contains("owner's own negation about a setting is"),
        )
    }

    @Test
    fun thePromptTeachesTheScheduleShapeInBothLanguages() {
        // W1f: a model that does not know the key cannot ever produce one, and the *fields* are the contract the
        // parser reads. This is the half that keeps a prompt edit from silently disabling scheduling.
        for (language in listOf("zh", "en")) {
            val prompt = ModelPrompts.plannerSystem(language)
            for (field in listOf(
                "schedule", "goal", "reminder", "at", "repeatAt", "repeatTimes",
                "zone", "weekdays", "intervalMinutes", "condition", "notifyWhen", "cooldownMinutes", "whenIdle",
            )) {
                assertTrue("$language prompt never mentions \"$field\"", prompt.contains("\"$field\""))
            }
        }
    }

    @Test
    fun thePromptSaysNotToPromiseAPlanBeforeItIsSavedAndNotToGuessATime() {
        // The two rules whose absence produces the two worst outcomes: a chat that says "arranged" while nothing was
        // stored, and a 09:00 plan for "remind me to buy milk".
        val zh = ModelPrompts.plannerSystem("zh")
        assertTrue("zh: must not claim it is arranged before saving", zh.contains("绝不要说"))
        assertTrue("zh: must ask instead of guessing", zh.contains("不要把时间猜成早上九点"))
        val en = ModelPrompts.plannerSystem("en")
        assertTrue("en: must not claim it is arranged before saving", en.contains("never say a future task is arranged"))
        assertTrue("en: must ask instead of guessing", en.contains("do NOT guess"))
    }

    @Test
    fun thePromptSaysAReminderIsNotATask() {
        // A reminder is delivered as text and runs no model: if the model puts a "check the weather" goal on a
        // reminder, the owner gets text instead of the answer they asked for.
        assertTrue(ModelPrompts.plannerSystem("zh").contains("提醒我"))
        assertTrue(ModelPrompts.plannerSystem("en").contains("Remind me"))
    }

    @Test
    fun thePlannerUsesThisOneSourceOfTruth() {
        // The members on `LlmPlanner` exist so call sites read as before; they must not drift into a second copy.
        for (language in listOf("zh", "en")) {
            assertEquals(ModelPrompts.plannerSystem(language), LlmPlanner.plannerSystemPrompt(language))
        }
        assertEquals("en", ModelPrompts.reasoningLanguage("en"))
        assertEquals("zh", ModelPrompts.reasoningLanguage("fr"))
    }

    @Test
    fun theLanguageComesFromTheLocaleAndNotTheOtherWayRound() {
        // The default lives in the mapping, not in the prompt: a French phone renders the Chinese resources, so
        // it must reason in Chinese; the prompt itself only understands "zh" or something else (English).
        assertEquals("zh", ModelPrompts.reasoningLanguage("fr-CA"))
        assertEquals("zh", ModelPrompts.reasoningLanguage("zh-Hans-CN"))
        assertEquals("en", ModelPrompts.reasoningLanguage("en-GB"))
        assertEquals(ModelPrompts.plannerSystem("zh"), ModelPrompts.plannerSystem(ModelPrompts.reasoningLanguage("fr")))
    }

    /**
     * G6: a follow-up sentence is told what the last task left open on the agent's screen.
     *
     * "打开 Notion" then "整理笔记" asked where, because the plan had no idea Notion was still open. The fact goes
     * in the context message — never the prefix — so the cacheable part is unchanged.
     */
    @Test
    fun theOpenAppOnTheAgentsScreenIsContextNotPrefix() {
        for (language in listOf("zh", "en")) {
            val messages = LlmPlanner.plannerMessages(
                language = language,
                userText = "整理笔记",
                now = "2026-11-23T09:00:00+08:00",
                openOnAgentScreen = "Notion = notion.id",
            )
            val system = (messages.first() as Message.System).text
            val context = (messages[1] as Message.User).parts.joinToString("\n") { (it as Part.Text).text }
            assertTrue("$language prefix carries the screen's app", !system.contains("notion.id"))
            assertTrue("$language context is missing the app", context.contains("notion.id"))
            assertTrue("$language context is missing the label", context.contains("Notion"))
            assertTrue("$language carries the app in both scripts", context.isNotBlank())
        }
    }

    @Test
    fun withNothingOpenNoSentenceIsInvented() {
        // A fresh conversation must not be told there is an app open; the line is only there when something is.
        for (language in listOf("zh", "en")) {
            val messages = LlmPlanner.plannerMessages(language = language, userText = "打开淘宝")
            assertEquals("system + owner sentence, no empty context message", 2, messages.size)
        }
    }
}
