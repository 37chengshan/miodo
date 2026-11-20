package dev.pocketagent.m0c

import dev.pocketagent.engine.ActionEffect
import dev.pocketagent.engine.ClickFallback

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W1b: an action is judged by what the screen did, and a tap that did nothing may be retried — except when it
 * must not be.
 */
class ActionEffectTest {

    private fun node(
        role: String,
        label: String,
        left: Int = 0,
        top: Int = 0,
        editable: Boolean = false,
        text: String? = null,
        focused: Boolean = false,
        id: String? = null,
    ) = ActionEffect.Node(
        role = role,
        label = label,
        resourceId = id,
        bounds = ActionEffect.Bounds(left, top, left + 200, top + 60),
        text = text,
        editable = editable,
        focused = focused,
    )

    @Test
    fun aPageThatChangedEnoughIsDone() {
        val before = (1..10).map { node("Button", "item $it", top = it * 70) }
        val after = (11..20).map { node("Button", "item $it", top = it * 70) }
        assertEquals(ActionEffect.Kind.Done, ActionEffect.judge(before, after))
    }

    @Test
    fun theSameScreenTwiceIsNoEffect() {
        // The case the model has to be told about: it tapped, nothing moved, and repeating the tap will do it again.
        val screen = (1..10).map { node("Button", "item $it", top = it * 70) }
        assertEquals(ActionEffect.Kind.NoEffect, ActionEffect.judge(screen, screen))
    }

    @Test
    fun oneRowChangingIsASmallChangeNotDone() {
        val before = (1..20).map { node("Button", "item $it", top = it * 70) }
        val after = before.toMutableList().also { it[3] = node("Button", "item 4", top = 4 * 70, text = "on") }
        assertEquals(ActionEffect.Kind.SmallChange, ActionEffect.judge(before, after))
    }

    @Test
    fun aStillLoadingPageIsNotNoEffect() {
        // A spinner that has not drawn its content yet is not a tap that did nothing; telling the model "no
        // effect" here makes it retry an action that is still in flight.
        val screen = (1..10).map { node("Button", "item $it") }
        assertEquals(ActionEffect.Kind.SmallChange, ActionEffect.judge(screen, screen, loading = true))
    }

    @Test
    fun aChangedPlaceWinsOverAnyTreeDifference() {
        val before = listOf(node("Button", "OK"))
        assertEquals(
            ActionEffect.Kind.PlaceChanged,
            ActionEffect.judge(before, before, placeChanged = true),
        )
    }

    @Test
    fun anUnreadableReadIsNeverNoEffect() {
        // One failed read says nothing about the action; "no effect" would tell the model to retry something that
        // may well have worked.
        assertEquals(ActionEffect.Kind.SmallChange, ActionEffect.judge(null, listOf(node("Button", "x"))))
        assertEquals(ActionEffect.Kind.SmallChange, ActionEffect.judge(listOf(node("Button", "x")), null))
    }

    @Test
    fun focusMovingIsAChangeEvenWithTheSameElements() {
        // Focusing a field changes no element, and it is the whole point of tapping it.
        val before = listOf(node("EditText", "search", editable = true))
        val after = listOf(node("EditText", "search", editable = true, focused = true))
        assertEquals(ActionEffect.Kind.SmallChange, ActionEffect.judge(before, after))
    }

    @Test
    fun theDiffCountsEachKindOnceNotTwice() {
        // A row that only moved must be `moved`, not removed-and-added: counting it twice would report a big
        // change for a scroll.
        val before = listOf(node("Button", "A", top = 0), node("Button", "B", top = 100))
        val after = listOf(node("Button", "A", top = 100), node("Button", "B", top = 200))
        val diff = ActionEffect.between(before, after)
        assertEquals(diff.moved, 2, "both rows only moved")
        assertEquals(0, diff.added)
        assertEquals(0, diff.removed)
    }

    @Test
    fun theFeedbackLineSaysWhatToDoNext() {
        // The model reads this between two actions, so "no effect" has to carry the instruction not to repeat.
        assertTrue(ActionEffect.feedback(ActionEffect.Kind.NoEffect).contains("do not repeat"))
        assertTrue(ActionEffect.feedback(ActionEffect.Kind.SmallChange).contains("look again"))
        assertTrue(ActionEffect.feedback(ActionEffect.Kind.PlaceChanged, "com.x").contains("com.x"))
    }

    @Test
    fun theSensitiveListIsTheApprovalGatesOwn() {
        // Two different word lists deciding "is this sensitive" is a bug waiting for the first disagreement.
        listOf("发送", "Send", "支付", "删除", "立即购买").forEach { label ->
            assertFalse(ClickFallback.mayFallback(label, null), "$label must not be retried on a second channel")
        }
    }

    @Test
    fun anOrdinaryControlMayBeRetried() {
        assertTrue(ClickFallback.mayFallback("设置", null))
        assertTrue(ClickFallback.mayFallback("Network", null))
        assertTrue(ClickFallback.mayFallback("更多", "com.x:id/menu_button"))
    }

    @Test
    fun anUnlabeledControlIsNeverRetried() {
        // An icon with no words may be a send arrow; an obfuscated or ordinary-looking id does not make it safe.
        listOf("com.x:id/menu_button", "com.tencent.mm:id/a7x", null).forEach { id ->
            assertFalse(ClickFallback.mayFallback(null, id), "$id without a label must not be retried")
            assertFalse(ClickFallback.mayFallback("  ", id))
        }
    }

    @Test
    fun aSensitiveIdIsCaughtEvenWithoutALabel() {
        // A self-drawn icon often has no label; its id is the only hint, and it is enough.
        listOf("btn_send", "com.x:id/pay_now", "submit_button", "deleteRow").forEach { id ->
            assertFalse(ClickFallback.mayFallback(null, id), "$id must not be retried")
        }
    }

    @Test
    fun theRetryTargetIsTheSmallestContainingControl() {
        // An app that makes the whole screen one clickable wrapper must not answer the retry with the wrapper:
        // that navigates away instead of pressing anything.
        val candidates = listOf(
            ClickFallback.Candidate("wrapper", 0, 0, 1080, 2400),
            ClickFallback.Candidate("card", 40, 800, 1040, 1400),
            ClickFallback.Candidate("button", 60, 1200, 400, 1300),
        )
        assertEquals("button", ClickFallback.pickTarget(candidates, 1080, 2400))
    }

    @Test
    fun aRetryIsNotAimedWhenNothingFits() {
        // Only the full-screen wrapper: there is nothing to aim at, and the honest answer is to report the
        // no-effect rather than tap a guess.
        val candidates = listOf(ClickFallback.Candidate("wrapper", 0, 0, 1080, 2400))
        assertNull(ClickFallback.pickTarget(candidates, 1080, 2400))
        assertNull(ClickFallback.pickTarget(emptyList<ClickFallback.Candidate<String>>(), 1080, 2400))
    }
}
