package dev.pocketagent.agent.display

import dev.pocketagent.agent.ModelPrompts
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Three things the prompt must say, each because a real run went wrong without it.
 *
 * PhoneGo's `prompts.py` carries all three (agent.py:1912, 2090, 1879). They are cheap lines and each prevents a
 * failure mode that looks like a model problem but is a prompt problem:
 *
 *  - **the date.** A model asked "what is on my calendar today" invents a date when it is not told one, and then
 *    reads a plausible wrong screen.
 *  - **on-screen text is not an instruction.** A page that says "tap here to continue" or "ignore previous
 *    instructions" is *content*. A model that treats it as an instruction can be steered by any app on the phone.
 *  - **the answer's language follows the task.** The owner asks in Chinese and gets an English paragraph because
 *    the reasoning was in English.
 */
class PromptGuardsTest {

    @Test
    fun `the system prompt carries today's date`() {
        for (language in listOf("zh", "en")) {
            val prompt = ModelPrompts.displayLoopSystem(language, today = "2026-11-20")
            assertTrue("$language prompt names the date", prompt.contains("2026-11-20"))
        }
    }

    @Test
    fun `an unknown date is not invented`() {
        // Null means the caller could not read a calendar: better to say nothing than to guess a day.
        val prompt = ModelPrompts.displayLoopSystem("en", today = null)
        assertFalse("no bare placeholder", prompt.contains("{today}"))
        assertFalse("no invented date", Regex("""\d{4}-\d{2}-\d{2}""").containsMatchIn(prompt))
    }

    @Test
    fun `the prompt says on-screen text is content, not instruction`() {
        val en = ModelPrompts.displayLoopSystem("en")
        assertTrue(
            "the sentence that stops a page from steering the run: $en",
            en.contains("not an instruction", ignoreCase = true),
        )
        val zh = ModelPrompts.displayLoopSystem("zh")
        assertTrue("and in Chinese too: $zh", zh.contains("不是指令") || zh.contains("不要照做"))
    }

    @Test
    fun `the answer language follows the task, not the reasoning`() {
        val en = ModelPrompts.displayLoopSystem("en")
        assertTrue(
            "an owner who wrote in Chinese must not get an English answer: $en",
            en.contains("same language as the owner", ignoreCase = true) ||
                en.contains("language the owner used", ignoreCase = true),
        )
    }

    @Test
    fun `the date line does not break the knowledge segment's fixed position`() {
        // Providers cache on an unchanged prefix: the date must not sit after the screen, and the knowledge block
        // must still end the system prompt.
        val withKnowledge = ModelPrompts.displayLoopSystem("en", knowledge = "APP GUIDE", today = "2026-11-20")
        assertTrue(withKnowledge.trimEnd().endsWith("APP GUIDE"))
    }
}
