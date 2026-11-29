package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.selfcheck.SelfCheckElements
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W5e: the rules the device port applies to what it observes.
 *
 * These are the parts of the port that are *decisions* rather than calls. They matter more than they look: each one
 * is the difference between a check that proves something and a check that reports a green tick it did not earn.
 */
class SelfCheckElementsTest {

    private val display = 4

    private fun element(
        ref: String = "n1",
        role: ElementRole = ElementRole.BUTTON,
        label: String? = null,
        value: String? = null,
        actionable: Boolean = true,
        visible: Boolean = true,
        displayId: Int = display,
        windowId: Int = 7,
        bounds: Bounds = Bounds(0, 0, 10, 10),
        sensitiveField: Boolean = false,
    ) = Element(
        ref = ref,
        role = role,
        label = label,
        value = value,
        pkg = "dev.pocketagent.appui.proto",
        windowId = windowId,
        bounds = bounds,
        visible = visible,
        actionable = actionable,
        displayId = displayId,
        sensitiveField = sensitiveField,
    )

    // --- naming an element ------------------------------------------------------------------------------

    @Test
    fun aLabelMatchesExactlyAndByContainment() {
        // Exact first: accessibility merges a row's title and summary, so "输入消息 发送" must answer to "输入消息".
        assertTrue(SelfCheckElements.matches(element(label = "发送"), "发送"))
        assertTrue(SelfCheckElements.matches(element(label = "输入消息 发送"), "输入消息"))
        assertTrue(SelfCheckElements.matches(element(label = "Send"), "send"), "case does not matter")
        assertFalse(SelfCheckElements.matches(element(label = "继续"), "发送"))
    }

    @Test
    fun aFieldWhoseNameIsItsHintStillAnswersToAnEarlierType() {
        // The one that makes the second type check work: an EditText's label is its hint until text replaces it, so
        // after typing "Agent self check" the field no longer answers to 输入消息 but must still be findable.
        val typed = element(role = ElementRole.EDIT_TEXT, label = "Agent self check", value = "Agent self check")
        assertTrue(
            SelfCheckElements.matches(typed, "Agent self check"),
            "the field must answer to the text it now shows",
        )
        // And the value is searched as well as the label, because that is where the platform puts typed text.
        val valueOnly = element(role = ElementRole.EDIT_TEXT, label = null, value = "自检通过")
        assertTrue(SelfCheckElements.matches(valueOnly, "自检通过"))
    }

    @Test
    fun aBlankLabelMatchesNothing() {
        // "the element with no name" is not a thing a check can act on; a blank name must not match the first
        // unnamed element on the screen.
        assertFalse(SelfCheckElements.matches(element(label = ""), ""))
        assertFalse(SelfCheckElements.matches(element(label = null), "   "))
    }

    @Test
    fun theFieldIsFoundByRoleWhenNoLabelIsGiven() {
        val field = element(ref = "input", role = ElementRole.EDIT_TEXT, label = "输入消息")
        val found = SelfCheckElements.find(
            listOf(element(ref = "send", label = "发送"), field),
            label = null,
            displayId = display,
        )
        assertEquals("input", found?.ref)
    }

    @Test
    fun aNamedSearchOnlyOffersActionableElements() {
        // A check must not try to tap what the platform says cannot be tapped: the gate would refuse it and the
        // failure would look like the check's own.
        val label = element(ref = "label", label = "发送", actionable = false)
        assertNull(SelfCheckElements.find(listOf(label), "发送", display))
    }

    @Test
    fun nothingOnAnotherDisplayIsEverFound() {
        // The whole point of the self-check is that it works on the hidden display; an element on the owner's screen
        // answering to the same label would make it tap there.
        val elsewhere = element(label = "发送", displayId = 0)
        assertNull(SelfCheckElements.find(listOf(elsewhere), "发送", display))
        assertNull(SelfCheckElements.find(listOf(elsewhere), null, display))
    }

    @Test
    fun anInvisibleElementIsNotFound() {
        assertNull(SelfCheckElements.find(listOf(element(label = "发送", visible = false)), "发送", display))
    }

    // --- did the text land ------------------------------------------------------------------------------

    @Test
    fun typedTextIsJudgedByTheSameRuleTheAgentUses() {
        assertTrue(SelfCheckElements.textLanded("Agent self check", "Agent self check"))
        // A trailing space from an IME is not a failed write (TextLanded's rule, not this file's).
        assertTrue(SelfCheckElements.textLanded("自检通过", "自检通过 "))
        assertFalse(SelfCheckElements.textLanded("Agent self check", "Agent self chec"))
        assertFalse(SelfCheckElements.textLanded("Agent self check", "agent self check"))
    }

    @Test
    fun anUnreadableFieldIsAFailureNotAnEmptyPass() {
        // Just after typing, null means the field could not be read at all — a device complaint worth reporting, not
        // "nothing typed yet" which would pass.
        assertFalse(SelfCheckElements.textLanded("anything", null))
    }

    // --- did the scroll move ----------------------------------------------------------------------------

    @Test
    fun aScrollIsProvenByADifferentTree() {
        assertTrue(SelfCheckElements.scrolled(listOf("送达", "输入消息"), listOf("输入消息", "滚出来的一项")))
        assertFalse(SelfCheckElements.scrolled(listOf("送达"), listOf("送达")), "the same tree is not a move")
    }

    @Test
    fun comparingATreeWithItselfIsNotAMove() {
        // The tautology this function exists to make impossible to write by accident: one list passed twice.
        val tree = listOf("发送", "输入消息")
        assertFalse(SelfCheckElements.scrolled(tree, tree.toList()))
    }

    // --- new target-page helpers ------------------------------------------------------------------------

    @Test
    fun theInputIsFoundByRoleAfterItsLabelBecomesTheTypedText() {
        val typed = element(ref = "input", role = ElementRole.EDIT_TEXT, label = "Agent self check", value = "Agent self check")
        assertEquals("input", SelfCheckElements.input(listOf(typed), display)?.ref)
        assertNull(SelfCheckElements.input(listOf(typed), displayId = 0), "another display is never the field")
        val credential = element(ref = "password", role = ElementRole.EDIT_TEXT, sensitiveField = true)
        assertNull(SelfCheckElements.input(listOf(credential), display), "a credential field is not this check's field")
    }

    @Test
    fun theLargestVisibleScrollableControlIsTheOneToScrollAndItMustBeOnThisDisplay() {
        val small = element(ref = "small", role = ElementRole.OTHER, actionable = false, bounds = Bounds(0, 0, 10, 10))
            .copy(scrollable = true)
        val large = element(ref = "large", role = ElementRole.OTHER, actionable = false, bounds = Bounds(0, 0, 100, 100))
            .copy(scrollable = true)
        assertEquals("large", SelfCheckElements.scrollable(listOf(small, large), display)?.ref)
        assertNull(SelfCheckElements.scrollable(listOf(large.copy(displayId = 0)), display))
    }

    @Test
    fun focusIsThePlatformsOwnFlagOnAnEditableFieldOfThisDisplay() {
        val focused = element(ref = "input", role = ElementRole.EDIT_TEXT, label = null, value = null).copy(focused = true)
        assertTrue(SelfCheckElements.focusedField(listOf(focused), display))
        assertFalse(SelfCheckElements.focusedField(listOf(focused.copy(focused = false)), display))
        assertFalse(SelfCheckElements.focusedField(listOf(focused.copy(displayId = 0)), display))
    }

    @Test
    fun aNumberedLabelYieldsItsLastNumber() {
        val count = element(ref = "count", role = ElementRole.TEXT, label = "点击次数 12")
        val tick = element(ref = "tick", role = ElementRole.TEXT, label = "自检刷新 987")
        assertEquals(12, SelfCheckElements.numberAfter(listOf(count, tick), "点击次数", display))
        assertEquals(987, SelfCheckElements.numberAfter(listOf(count, tick), "自检刷新", display))
        assertNull(SelfCheckElements.numberAfter(listOf(count), "自检刷新", display))
    }
}
