package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b20: what the model is told about a control's state.
 *
 * The measured failure was two answers to one question: a task ran twice, and the model said Clock once and Alarm
 * once, because nothing said which tab was selected. "Is Wi-Fi on" and "is this button greyed out" were guesses too.
 */
class StateLineTest {

    private fun state(
        checkable: Boolean = false,
        checked: Boolean? = null,
        selected: Boolean = false,
        enabled: Boolean = true,
        focused: Boolean = false,
        description: String? = null,
        secret: Boolean = false,
    ) = StateLine.of(checkable, checked, selected, enabled, focused, description, secret)

    @Test
    fun anOrdinaryControlSaysNothing() {
        // `enabled = true` is the norm; printing it on every row would add a word per line and no information.
        assertNull(state())
    }

    @Test
    fun aSwitchSaysOnOrOff() {
        assertEquals("on", state(checkable = true, checked = true))
        assertEquals("off", state(checkable = true, checked = false))
    }

    @Test
    fun aPartlyCheckedRowSaysPartial() {
        // The platform's mixed state: a checklist group with some items on.
        assertEquals("partial", state(checkable = true, checked = null))
    }

    @Test
    fun aSelectedTabSaysSelected() {
        // The Clock/Alarm case: a bottom tab bar where one tab is the open one.
        assertEquals("selected", state(selected = true))
    }

    @Test
    fun aDisabledButtonSaysDisabled() {
        assertEquals("disabled", state(enabled = false))
    }

    @Test
    fun aFocusedFieldSaysFocused() {
        assertEquals("focused", state(focused = true))
    }

    @Test
    fun severalFactsAreJoinedInOneShortLine() {
        assertEquals("on selected", state(checkable = true, checked = true, selected = true))
        assertEquals("selected disabled", state(selected = true, enabled = false))
    }

    @Test
    fun theAppsOwnSentenceComesLast() {
        assertEquals("on Connected to AndroidWifi", state(checkable = true, checked = true, description = "Connected to AndroidWifi"))
    }

    @Test
    fun onlyACheckableControlIsOnOrOff() {
        // The platform says "not checked" of a plain row and of a text.
        assertNull(state(checkable = false, checked = false))
        assertNull(state(checkable = false, checked = true))
    }

    @Test
    fun aSecretFieldKeepsOnlyWhetherItIsReachable() {
        // A password or OTP field: what it holds is never state the model may see, but "can this be typed into" is.
        assertEquals("focused", state(focused = true, secret = true))
        assertEquals("focused disabled", state(focused = true, enabled = false, secret = true))
        assertNull("and its checked flag is not printed", state(checkable = true, checked = true, secret = true))
        assertNull("nor the app's sentence about it", state(description = "123456 entered", secret = true))
    }

    @Test
    fun aSwitchIsNotSaidTwice() {
        assertEquals("off", state(checkable = true, checked = false, description = "OFF"))
    }

    @Test
    fun anEmptyDescriptionIsNotAWord() {
        assertEquals("on", state(checkable = true, checked = true, description = "   "))
        assertNull(state(description = ""))
    }

    @Test
    fun theWordsAreShortEnoughNotToCostAScreen() {
        // The whole point is that a per-row word is cheap: the longest combination a single control uses is a handful
        // of characters. (Measured against a real settings screen in the report.)
        val longest = state(checkable = true, checked = true, selected = true, focused = true, enabled = false)
        assertTrue("a control's state stays short: $longest", (longest?.length ?: 0) <= 32)
    }
}
