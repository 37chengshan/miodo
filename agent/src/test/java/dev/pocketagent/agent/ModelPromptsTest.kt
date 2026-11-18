package dev.pocketagent.agent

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
        assertTrue("the supported app is named", prompt.contains("dev.pocketagent.m0target"))
        assertTrue("another app must keep its real package", prompt.contains("不要改写成 M0 Inbox"))
        assertTrue("the prompt itself is Chinese", hasCjk(prompt))
    }

    @Test
    fun theEnglishPromptAsksForEnglishReasoning() {
        val prompt = ModelPrompts.plannerSystem("en")
        assertTrue(prompt.contains("Write all of your reasoning in English, because the user reads it."))
        assertTrue(prompt.contains("do not pretend it is M0 Inbox"))
        // The demo recipient is a name the model must echo exactly, so it appears verbatim in both languages.
        assertTrue("the recipient is a name, not a translation", prompt.contains("测试收件人"))
        assertFalse("nothing else may be Chinese", hasCjk(prompt.replace("测试收件人", "")))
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
}
