package dev.pocketagent.agent.display

import dev.pocketagent.agent.ModelPrompts
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c10, requirement 5: the prompt says when handing back is the right move.
 *
 * The measured run had the model reply once and then the task went to WaitingForOwner four seconds later. Even if
 * that particular stop turns out to be the gate's (see the report for what was and was not established), the other
 * half is worth pinning: a model that reads "ask the owner when you are unsure" will ask about ordinary navigation,
 * and every such question is a task the person has to finish by hand.
 */
class HandbackPromptTest {

    private val zh = ModelPrompts.displayLoopSystem("zh")
    private val en = ModelPrompts.displayLoopSystem("en")

    @Test
    fun ordinaryNavigationIsATapAndNotAQuestion() {
        listOf("zh" to zh, "en" to en).forEach { (lang, prompt) ->
            assertTrue(
                "$lang must say a settings sub-page is a tap: $prompt",
                prompt.contains("设置子页") || prompt.contains("settings sub-page"),
            )
            assertTrue(
                "$lang must name tabs/menu rows as ordinary navigation too",
                prompt.contains("菜单") || prompt.contains("menu row") || prompt.contains("tab"),
            )
        }
    }

    @Test
    fun aRealSystemCheckIsStillAHandBack() {
        // The rule must not swing the other way: a captcha or a payment confirmation is exactly what need_verification
        // is for, and the prompt has to keep saying so.
        listOf(zh, en).forEach { prompt ->
            assertTrue(prompt.contains("need_verification"))
            assertTrue(
                "it must still name what a check is",
                prompt.contains("验证") || prompt.contains("captcha") || prompt.contains("verification"),
            )
        }
    }

    @Test
    fun askingIsReservedForWhatOnlyTheOwnerKnows() {
        listOf("zh" to zh, "en" to en).forEach { (lang, prompt) ->
            assertTrue(
                "$lang must scope ask_user to owner-only facts",
                prompt.contains("只有真的缺用户才知道的信息") ||
                    prompt.contains("only when something only the owner knows"),
            )
            assertTrue("$lang keeps ask_user", prompt.contains("ask_user"))
        }
    }

    @Test
    fun thePromptStillDoesNotTellTheModelToPlanAgainstAnOldScreen() {
        // Unrelated to c10 but next to it: the loop hands the model one screen at a time, and the fix for the
        // cross-package work must not have quietly turned this into "make a plan".
        assertFalse("no planning language leaked in", en.contains("make a plan"))
        assertTrue("the one-action rule is intact", en.contains("Exactly one action per turn") || en.contains("Do exactly one action per turn"))
    }
}
