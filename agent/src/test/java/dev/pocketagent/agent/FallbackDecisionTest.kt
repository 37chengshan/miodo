package dev.pocketagent.agent

import dev.pocketagent.agent.confirm.ConfirmWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AUTO-STALL: what Auto does with no hidden screen, and who is in front.
 *
 * The shipped behaviour was "say it from another coroutine, then open the target anyway": on the reported run
 * neither sentence nor card appeared, and Settings was pulled over the chat 124 seconds after the owner sent.
 * The two rules that fix it are pure decisions, so they are pinned here without a device:
 *
 *  - a task must be told about the switch **before** the target replaces the conversation, which is only true
 *    when the owner is in the chat to read it;
 *  - when they are elsewhere, the run asks, and opening needs an actual yes.
 */
class FallbackDecisionTest {

    @Test
    fun autoWithTheChatInFrontSaysTheLineThenOpens() {
        // The owner is looking at the chat: the sentence lands in the conversation, then the app opens over it.
        assertEquals(ForegroundFallback.SayThenOpen, fallbackDecision(RunMode.Auto, chatVisible = true))
    }

    @Test
    fun autoWithTheOwnerElsewhereAsksFirst() {
        // Opening here would put a window in front of whatever they are doing: that is the interruption the
        // report is about, and the answer is the card, not a sentence nobody is there to read.
        assertEquals(ForegroundFallback.AskFirst, fallbackDecision(RunMode.Auto, chatVisible = false))
    }

    @Test
    fun foregroundModeOpensWithoutAskingBecauseTheOwnerChoseTheScreen() {
        assertEquals(ForegroundFallback.JustOpen, fallbackDecision(RunMode.Foreground, chatVisible = false))
        assertEquals(ForegroundFallback.JustOpen, fallbackDecision(RunMode.Foreground, chatVisible = true))
    }

    @Test
    fun virtualOnlyNeverReachesTheOwnerScreen() {
        // It cannot: TaskDisplay hands the run back (a HandedBack start). If it ever got here, asking is the safe
        // answer, and this pins that it is never the silent one.
        assertEquals(ForegroundFallback.AskFirst, fallbackDecision(RunMode.VirtualOnly, chatVisible = false))
    }

    @Test
    fun onlyAnActualYesOpensTheTarget() {
        listOf("yes", "Yes.", "ok", "Go ahead", "好", "好的。", "可以", " 好 ").forEach {
            assertTrue("'$it' is a yes", ConfirmWords.isYes(it))
        }
        // Everything else is a no: an instruction, a question, a maybe, or something that merely contains a yes.
        listOf("", "no", "not now", "yes but later", "打开微信给妈妈发一句", "ok?", "what?", "为什么", "。")
            .forEach { assertFalse("'$it' must not open a window", ConfirmWords.isYes(it)) }
    }
}
