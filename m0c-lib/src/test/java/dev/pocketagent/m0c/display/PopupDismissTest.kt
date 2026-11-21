package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.PopupDismiss.Control
import dev.pocketagent.m0c.display.PopupDismiss.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1c: the ad / upgrade / permission sheet is closed, within limits, and never at a cost.
 *
 * Every test here is a limit rather than a feature. An automatic tap that lands on the wrong control is not
 * recoverable — nobody chose it — so the interesting cases are the ones where the honest answer is "do not tap".
 */
class PopupDismissTest {

    private val still = PopupDismiss.STILL_MILLIS

    private fun decide(
        vararg controls: Control,
        stillFor: Long = still,
        perStep: Int = 0,
        perRun: Int = 0,
    ) = PopupDismiss.decide(controls.toList(), stillFor, perStep, perRun)

    @Test
    fun aSkipButtonOnASettledScreenIsClosed() {
        assertEquals(Outcome.Close("跳过"), decide(Control("跳过", clickable = true)))
    }

    @Test
    fun aScreenThatIsStillMovingIsNotTouched() {
        // A page still animating has controls that are about to move, and tapping a moving target presses whatever
        // slid under the finger.
        assertEquals(Outcome.NotStill, decide(Control("跳过", clickable = true), stillFor = still - 1))
    }

    @Test
    fun twoDismissButtonsIsAQuestionWeCannotAnswer() {
        // Two "取消" rows is a dialog where the right answer is not obvious; a coin flip is worse than stopping.
        assertEquals(
            Outcome.Nothing,
            decide(Control("取消", clickable = true), Control("取消", clickable = true)),
        )
    }

    @Test
    fun thePerStepBudgetIsTwoAndThePerRunBudgetIsFive() {
        assertEquals(Outcome.BudgetSpent(PopupDismiss.Scope.STEP), decide(Control("跳过", clickable = true), perStep = 2))
        assertEquals(Outcome.BudgetSpent(PopupDismiss.Scope.RUN), decide(Control("跳过", clickable = true), perRun = 5))
        assertEquals("the run budget is checked first", PopupDismiss.Scope.RUN,
            (decide(Control("跳过", clickable = true), perStep = 2, perRun = 5) as Outcome.BudgetSpent).scope)
    }

    @Test
    fun aSensitiveActionIsRefusedNotSkipped() {
        // 取消订单 contains 取消. Closing it would destroy something the owner paid for, silently, by a component
        // whose only purpose was to be harmless. Reported rather than ignored: the screen plainly offered a way
        // out, so "there was nothing to close" would be a lie.
        val outcome = decide(Control("取消订单", clickable = true))
        assertTrue("a sensitive control must be reported: $outcome", outcome is Outcome.RefusedSensitive)
        assertEquals("取消订单", (outcome as Outcome.RefusedSensitive).label)
    }

    @Test
    fun aSensitiveActionIsRefusedEvenNextToAnInnocentSkip() {
        // The ad is there, so something would be closed — but the screen also offers an irreversible action, and a
        // component that silently picks the "safe" one is still deciding for the owner. Stop instead.
        val outcome = decide(Control("跳过", clickable = true), Control("取消订单", clickable = true))
        assertTrue(outcome is Outcome.RefusedSensitive)
    }

    @Test
    fun aLabelThatOnlyStartsWithADismissWordIsNotClosed() {
        // 跳过登录 contains 跳过 but is a way *past the sign-in step* — tapping it skips something the task needed.
        assertEquals(Outcome.Nothing, decide(Control("跳过登录", clickable = true)))
    }

    @Test
    fun aNonTappableLabelIsNeverClosed() {
        // The body of an ad says 跳过 too; only a control that takes a tap may be tapped.
        assertEquals(Outcome.Nothing, decide(Control("跳过", clickable = false)))
        assertEquals(Outcome.Nothing, decide(Control("跳过", clickable = true, enabled = false)))
    }

    @Test
    fun nothingOnTheScreenIsTheCommonAnswer() {
        assertEquals(Outcome.Nothing, decide(Control("登录", clickable = true), Control("注册", clickable = true)))
    }

    @Test
    fun theEnglishVocabularyWorksToo() {
        assertEquals(Outcome.Close("Not now"), decide(Control("Not now", clickable = true)))
        assertEquals(Outcome.Close("skip"), decide(Control("skip", clickable = true)))
    }

    @Test
    fun noWordOutsideTheListIsEverClosed() {
        // The list is the entire vocabulary: no heuristic over "looks dismissive" is allowed, because the cost of a
        // false positive is an action nobody chose.
        val wild = listOf("确定", "允许", "同意并继续", "立即更新", "马上体验", "开始使用")
        wild.forEach { label ->
            assertEquals("$label must not be closed", Outcome.Nothing, decide(Control(label, clickable = true)))
        }
    }
}
