package dev.pocketagent.agent

import dev.pocketagent.agent.confirm.ConfirmWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ENGINE-1124 §1: with no hidden screen, Auto **asks**, and only an actual yes moves a window in front of the owner.
 *
 * The shipped behaviour was "say one line from another coroutine, then open the target anyway". On the reported run
 * neither the sentence nor a card appeared and Settings was pulled over the chat — and when the owner was not in
 * our chat at all, the app opened in front of something they were reading. `SayThenOpen` is gone; whether they
 * happen to be looking at the chat does not make another app on their screen their idea.
 */
class FallbackDecisionTest {

    @Test
    fun autoWithNoHiddenScreenAlwaysAsks() {
        // No `chatVisible` any more: there is no state of the world in which Auto opens over the owner unasked.
        assertEquals(ForegroundFallback.AskFirst, fallbackDecision(RunMode.Auto))
    }

    @Test
    fun foregroundModeOpensWithoutAskingBecauseTheOwnerChoseTheScreen() {
        assertEquals(ForegroundFallback.JustOpen, fallbackDecision(RunMode.Foreground))
    }

    @Test
    fun virtualOnlyNeverReachesTheOwnerScreen() {
        // It cannot: TaskDisplay hands the run back (a HandedBack start). If it ever got here, asking is the safe
        // answer, and this pins that it is never the silent one.
        assertEquals(ForegroundFallback.AskFirst, fallbackDecision(RunMode.VirtualOnly))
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

    // ---- the state the UI reads (ENGINE-1124 §1) ----

    @Test
    fun aSessionThatCannotDrawSaysSoWithItsModeAndReadiness() {
        val session = FakeAgentSession()
        assertEquals("nothing is drawing before a task", ScreenActual.None, session.screenStatus.value.actual)
        assertEquals(null, session.degrade.value)

        session.publishScreen(ScreenStatus(RunMode.VirtualOnly, ScreenReadiness.NotPaired, ScreenActual.None))
        assertEquals(ScreenReadiness.NotPaired, session.screenStatus.value.readiness)
        assertEquals(RunMode.VirtualOnly, session.screenStatus.value.mode)
    }

    @Test
    fun aNoToTheQuestionEndsTheTaskAndAYYesRecordsTheMainScreen() {
        val session = FakeAgentSession()
        session.publishDegrade(DegradeNotice("run-1", DegradeCause.NOT_PAIRED, "设置", asksMain = true))

        session.answerDegrade(true)

        assertEquals("the question is gone", null, session.degrade.value)
        assertEquals("and the run is on the owner's screen", ScreenActual.Main, session.screenStatus.value.actual)
    }

    @Test
    fun anAnswerWithNothingAskingChangesNothing() {
        val session = FakeAgentSession()
        val before = session.screenStatus.value
        session.answerDegrade(true)
        assertEquals(before, session.screenStatus.value)
        assertEquals(null, session.degrade.value)
    }
}
