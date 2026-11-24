package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * TOOLS-1124 §2.4 (coordinator, 11-24): the sheets that stand between a task and its screen.
 *
 * The component only *chooses* a control; the tap goes through the same gate as any other action. Everything here is
 * therefore about choosing correctly, and the tests are the four ways choosing goes wrong: tapping an unknown word,
 * tapping a word that is also an action, tapping one of two identical answers, and tapping a moving target.
 *
 * The vocabulary and the sensitive-word list are ours (they were written for Android from Poki's constants); the new
 * material is the graphic × and the words a vivo/淘宝 update sheet uses.
 */
class PopupDismissTest {

    private fun control(label: String, clickable: Boolean = true, enabled: Boolean = true) =
        PopupDismiss.Control(label, clickable, enabled)

    private fun decide(vararg controls: PopupDismiss.Control, still: Long = 1_000) =
        PopupDismiss.decide(controls.toList(), stillForMillis = still, closedThisStep = 0, closedThisRun = 0)

    @Test
    fun theUpgradeSheetWordsThisPhoneUsesAreKnown() {
        // Measured on vivo 11-23 (VIVO-FINDINGS-1123PM): the 大众点评 upgrade sheet and 淘宝's own
        // "以后再说"/"暂不需要" variants. None of these was in the first vocabulary, so the sheet stood until the owner
        // acted.
        listOf("以后再说", "稍后再说", "暂不需要", "暂不", "跳过广告", "关闭广告", "下次再说", "残忍拒绝")
            .forEach { word ->
                val outcome = decide(control(word))
                assertTrue("should close \"$word\": $outcome", outcome is PopupDismiss.Outcome.Close)
            }
    }

    @Test
    fun aGraphicCloseButtonIsClosedByItsAccessibilityName() {
        // The × on these sheets is a drawn glyph with no text; what it has is a content description. The old
        // vocabulary could not see it at all, which is why a sheet whose only exit is the × was never closable.
        listOf("关闭", "close", "dismiss", "×", "✕", "关闭弹窗")
            .forEach { name ->
                val outcome = decide(control(name))
                assertTrue("should close \"$name\": $outcome", outcome is PopupDismiss.Outcome.Close)
            }
    }

    @Test
    fun aSheetWithNoTextAtAllIsNotClosed() {
        // An empty label is a clickable area we know nothing about. It might be the × and it might be "buy now".
        assertEquals(PopupDismiss.Outcome.Nothing, decide(control("")))
    }

    @Test
    fun installAndPayWordsAreNeverTapped() {
        // The coordinator's rule, in one place: an upgrade sheet's primary button is exactly the control that must
        // never be pressed by this component.
        listOf("立即升级", "立即安装", "同意", "支付", "同意并继续", "允许", "立即购买", "确定升级")
            .forEach { word ->
                val outcome = decide(control(word))
                assertTrue("\"$word\" must never be closed by us: $outcome", outcome !is PopupDismiss.Outcome.Close)
            }
    }

    @Test
    fun aDismissWordBesideADangerousOneIsRefusedAndReported() {
        // "取消订单" contains a dismiss word; closing it would destroy something the owner paid for.
        val outcome = decide(control("取消订单"))

        assertTrue("\"取消订单\" must be refused, not closed: $outcome", outcome is PopupDismiss.Outcome.RefusedSensitive)
    }

    @Test
    fun twoIdenticalDismissButtonsAreNotAGuess() {
        // A dialog with two 取消 is a question whose answer we do not know.
        assertEquals(PopupDismiss.Outcome.Nothing, decide(control("取消"), control("取消")))
    }

    @Test
    fun aStillMovingSheetIsNotTapped() {
        assertEquals(PopupDismiss.Outcome.NotStill, decide(control("跳过"), still = 100))
    }

    @Test
    fun theBudgetsStillStopARunawayLoop() {
        val spent = PopupDismiss.decide(
            listOf(control("跳过")), stillForMillis = 1_000,
            closedThisStep = 0, closedThisRun = PopupDismiss.MAX_PER_RUN,
        )

        assertTrue("the run's budget must stop it: $spent", spent is PopupDismiss.Outcome.BudgetSpent)
    }

    @Test
    fun anOrdinaryButtonIsNotDismissed() {
        listOf("搜索", "下一步", "确定", "打开", "Settings").forEach { word ->
            assertEquals("\"$word\" is not a popup control", PopupDismiss.Outcome.Nothing, decide(control(word)))
        }
    }

    @Test
    fun aDisabledDismissControlIsNotTapped() {
        assertEquals(PopupDismiss.Outcome.Nothing, decide(control("跳过", enabled = false)))
    }
}
